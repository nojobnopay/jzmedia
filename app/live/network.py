"""Route selection for live TV and bounded, read-only comparisons on approved lines."""

import json
import re
import threading
import time

from .. import secrets, viewing
from ..network.models import NetworkRule
from ..network.policy import NetworkPolicyError
from ..online import diagnostic_probes as probes, discovery_media, gateway as relay, hls
from ..store import online_network
from ..store.online import OnlineNotFound
from . import LiveError, gateway, sources, storage


_comparisons = threading.BoundedSemaphore(2)


def _proxy_revision(db, profile_id):
    row = db.execute("SELECT revision FROM network_profiles WHERE id=? AND mode='proxy'", (profile_id,)).fetchone()
    if not row:
        raise LiveError("live_proxy_missing", "请选择已保存的共享代理", 422)
    return row[0]


def _describe(db, rule):
    effective = rule.mode
    if effective == "inherit":
        try:
            default = online_network._application(db)["rule"]
            effective = online_network._validate_rule(db, default)["mode"]
        except (ValueError, OnlineNotFound):
            raise LiveError("live_default_invalid", "服务默认网络配置无效，请先检查共享网络设置", 409) from None
    elif effective == "proxy":
        _proxy_revision(db, rule.profile_id)
    profiles = [dict(row) for row in db.execute(
        "SELECT id,name FROM network_profiles WHERE mode='proxy' ORDER BY created_at,id")]
    return {"mode": "profile" if rule.mode == "proxy" else rule.mode, "profile_id": rule.profile_id,
            "profiles": profiles, "effective": effective}


def read():
    with storage.connection() as db:
        try:
            rule = online_network.live_network_rule(db)
        except ValueError:
            raise LiveError("live_network_invalid", "直播网络配置无效，请重新保存网络设置", 409) from None
        return _describe(db, rule)


def update(rule):
    with storage.connection(True) as db:
        result = _describe(db, rule)
        try:
            previous = online_network.live_network_rule(db)
        except ValueError:
            previous = None  # An explicit replacement can repair damaged settings.
        if previous == rule:
            return result
        db.execute("INSERT INTO app_settings(key,value,updated_at) VALUES (?,?,?) "
                   "ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at",
                   (online_network.LIVE_KEY, rule.model_dump_json(), int(time.time())))
        online_network.invalidate_live_network(db)
    gateway.revoke()
    return result


def reason(error, stage="直播清单"):
    # Return only fixed descriptions. Transport errors can include private addresses.
    code = str(error)
    if re.fullmatch(r"http_[1-5][0-9]{2}", code):
        return f"{stage}返回 HTTP {code[-3:]}"
    if code == "target_host_not_allowed":
        return "媒体主机未批准，请在直播来源中核对"
    if code == "non_public_target_address":
        return "媒体主机解析到非公网地址，已停止访问"
    if code == "target_dns_timeout":
        return "媒体主机域名解析超时"
    if code.startswith("target_dns_"):
        return "媒体主机域名解析失败"
    if code.endswith("_timeout"):
        return f"{stage}请求超时"
    if code == "proxy_connection_failed":
        return "无法连接代理或代理拒绝请求"
    if code == "unsupported_hls_encryption":
        return "暂不支持该直播的加密方式"
    if code == "invalid_media_sample":
        return "视频分片内容不完整或无法识别"
    if isinstance(error, NetworkPolicyError):
        return "网络档案或凭据无效"
    if isinstance(error, (hls.ManifestError, probes.ProbeFailure, relay.GatewayError)):
        return f"{stage}格式错误或暂不支持"
    return f"{stage}请求失败"


class CheckFailed(Exception):
    """A fixed explanation safe to show to a viewer."""


def sample(line, guard, *, route=None, on_live_edge=None, sample_hash=None, inspect_video=False):
    """Use the same HLS and byte checks for route comparisons and periodic probes."""
    stage = "直播清单"
    try:
        with sources.bounded(6 if route else 8), probes.guarded_reads(guard), sources.network_client(
                line["source_id"], json.loads(line["hosts"]), "media", route=route) as client:
            address = secrets.decrypt_str(line["address"])
            quality = {} if route is None else None
            for _ in range(2):
                kind, (address, restriction), init, duration = probes._manifest(
                    client, address, live=True, on_live_edge=on_live_edge, quality=quality)
                if kind != "segment":
                    continue
                stage = "视频分片"
                header = probes._sample(client, "init", *init, limit=32768 if inspect_video else 512) if init else b""
                return discovery_media._timed_prefix(client, kind, address, restriction, duration,
                                                     sample_hash=sample_hash, quality=quality, init=header,
                                                     inspect_video=inspect_video)
            raise probes.ProbeFailure("live_no_variant")
    except secrets.SecretError:
        raise CheckFailed("无法读取线路凭据") from None
    except (probes.ProbeFailure, relay.GatewayError, hls.ManifestError, *sources.NETWORK_ERRORS) as error:
        raise CheckFailed(reason(error, stage)) from None


def _test_route(line, route, guard):
    started = time.monotonic()
    try:
        sample(line, guard, route=route)
    except CheckFailed as exc:
        ok, detail = False, str(exc)
    else:
        ok, detail = True, "清单和视频分片短样本可读，未确认持续更新"
    return {"ok": ok, "ms": round(1000 * (time.monotonic() - started)), "reason": detail}


def compare(access, channel_id, line_id, profile_id):
    def selected():
        for row in storage.lines(access, channel_id):
            if row["id"] == line_id:
                return row
        raise LiveError("live_line_missing", "未找到已批准的直播线路，请刷新后重试", 404)

    line = selected()
    with storage.connection() as db:
        revision = _proxy_revision(db, profile_id)

    def guard():
        viewing.require_management(viewing.session_by_hash(access.owner))
        current = selected()
        with storage.connection() as db:
            if current["revision"] != line["revision"] or _proxy_revision(db, profile_id) != revision:
                raise LiveError("live_compare_changed", "直播来源或代理已变化，请重新对照", 409)

    if not _comparisons.acquire(blocking=False):
        raise LiveError("live_compare_busy", "已有线路在对照测试，请稍后重试", 429)
    try:
        direct = _test_route(line, NetworkRule(mode="direct"), guard)
        proxy = _test_route(line, NetworkRule(mode="proxy", profile_id=profile_id), guard)
        guard()
        return {"direct": direct, "proxy": proxy}
    finally:
        _comparisons.release()
