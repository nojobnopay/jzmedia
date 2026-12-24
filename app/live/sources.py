"""Subscription preview, consent and refresh under the existing public-network policy."""

from contextlib import contextmanager
import secrets
import threading
import time
import uuid

from .. import secrets as credentials
from ..network.client import NetworkRequestError, create_client
from ..network.guard import NetworkOperation, NetworkOperationError, operation_context
from ..network.models import NetworkRule, SourceNetworkPolicy
from ..network.policy import NetworkPolicyError
from ..network.targets import TargetPolicy, TargetPolicyError
from ..online import diagnostic_probes
from ..store.online import OnlineNotFound
from ..store.online_network import live_network_rule, online_network_snapshot
from . import LiveError, catalog, domestic, gateway, storage


_tickets = {}
_lock = threading.Lock()
_download_slots = threading.BoundedSemaphore(2)
NETWORK_ERRORS = (NetworkOperationError, NetworkRequestError, NetworkPolicyError, TargetPolicyError)


@contextmanager
def bounded(seconds):
    operation = NetworkOperation(time.monotonic() + seconds)
    try:
        with operation_context(operation):
            yield
    finally:
        operation.close()


class MediaTargets(TargetPolicy):
    """Unapproved CDN references are suggestions only. Never dial them."""

    def _canonical_url(self, value):
        try:
            return super()._canonical_url(value)
        except TargetPolicyError as exc:
            if str(exc) == "target_host_not_allowed":
                try:
                    _, host = catalog.public_url(value)
                    storage.record_pending(self.source_id, host)
                except (ValueError, LiveError):
                    pass
            raise


def network_client(sid, hosts, purpose, *, route=None):
    try:
        with storage.connection() as db:
            rule = live_network_rule(db) if route is None else NetworkRule.model_validate(route)
            state = online_network_snapshot(db, sid, candidate={"id": sid},
                                            candidate_policy=SourceNetworkPolicy(default=rule))
    except (ValueError, OnlineNotFound):
        raise NetworkPolicyError("invalid_network_configuration") from None
    policy = diagnostic_probes.snapshot(state, purpose)
    # A temporary comparison cannot add unapproved CDN hosts to the review queue.
    targets = MediaTargets if purpose == "media" and route is None else TargetPolicy
    return create_client(policy, targets=targets(sid, list(hosts), dns_timeout_seconds=3))


def download(sid, address, builtin):
    try:
        url, host = catalog.public_url(address)
    except ValueError:
        raise LiveError("live_address", "请填写有效的公网 HTTP(S) 订阅地址") from None
    if not _download_slots.acquire(blocking=False):
        raise LiveError("live_busy", "正在读取其他订阅，请稍后重试", 429)
    try:
        with bounded(12), network_client(sid, [host], "subscription") as client:
            response = client.request("GET", url)
            if response.status_code != 200:
                raise LiveError("live_upstream", f"订阅服务返回 HTTP {response.status_code}", 502)
            return catalog.parse(response.content, builtin=builtin)
    except NETWORK_ERRORS:
        raise LiveError("live_network", "订阅读取失败，请检查公网地址、网络及跳转目标", 502) from None
    finally:
        _download_slots.release()


def clear_tickets(*, expired_only=False):
    with _lock:
        now = time.monotonic()
        for key, (expires, _, _) in list(_tickets.items()):
            if not expired_only or expires <= now:
                del _tickets[key]


def preview(access, name, url, content, stream_url=None):
    if sum(x is not None for x in (url, content, stream_url)) != 1 or not name.strip() or "://" in name:
        raise LiveError("live_input", "请填写来源名称，并选择一种导入方式")
    sid = "src_" + uuid.uuid4().hex
    if stream_url is not None:
        playlist = catalog.single(name, stream_url)
    elif url is not None:
        playlist = download(sid, url, False)
    else:
        playlist = catalog.parse(content.encode("utf-8"))
    ticket = secrets.token_urlsafe(32)
    now = time.monotonic()
    clear_tickets(expired_only=True)
    with _lock:
        if len(_tickets) >= 8:
            del _tickets[next(iter(_tickets))]
        _tickets[ticket] = (now + 300, access, (sid, name.strip(), "url" if url else "file", url or "", playlist))
    channels = {row.channel_id: {"name": row.name, "group": row.group} for row in playlist.entries}
    return {"ticket": ticket, "channels": list(channels.values()), "hosts": sorted(playlist.hosts),
            "skipped": playlist.skipped}


def confirm(access, ticket):
    with _lock:
        record = _tickets.get(ticket)
        if not record or record[1] != access or record[0] <= time.monotonic():
            raise LiveError("live_preview_expired", "导入预览已失效，请重新预览", 409)
        del _tickets[ticket]
    storage.publish(*record[2], activate=True)


def sync_bundled():
    """Apply release changes before the first guide read, without fetching subscriptions."""
    for sid, build in ((catalog.DOMESTIC_ID, domestic.playlist), (catalog.REGIONAL_ID, domestic.regional_playlist)):
        with storage.connection() as db:
            if not storage.enabled(db):
                return
            row = db.execute("SELECT * FROM live_sources WHERE id=? AND enabled=1", (sid,)).fetchone()
            if not row:
                continue
            playlist = build()
            if storage.playlist_matches(db, sid, playlist):
                continue
        storage.publish(sid, row["name"], row["kind"], "", playlist, previous=dict(row))
        gateway.maintain()


def refresh(sid, *, builtin=False):
    with storage.connection() as db:
        if builtin:
            previous = (storage.source(db, sid) if db.execute("SELECT 1 FROM live_sources WHERE id=?", (sid,)).fetchone()
                        else None)
            address, name = {
                catalog.DOMESTIC_ID: ("", "国内电视台精选"),
                catalog.REGIONAL_ID: ("", "地方台精选"),
                catalog.BUILTIN_ID: (catalog.BUILTIN_URL, "国内公开频道"),
            }[sid]
            kind = "builtin"
        else:
            previous = storage.source(db, sid)
            if previous["kind"] == "file" or not previous["enabled"] or not storage.enabled(db):
                raise LiveError("live_not_refreshable", "只能刷新已启用的网络订阅")
            address = credentials.decrypt_str(previous["address"])
            name, kind = previous["name"], previous["kind"]
    if builtin and previous:
        with storage.connection(True) as db:
            storage.set_enabled(db, True)
            db.execute("UPDATE live_sources SET enabled=1,revision=revision+1 WHERE id=?", (sid,))
        sync_bundled()
        return
    try:
        if sid == catalog.DOMESTIC_ID:
            playlist = domestic.playlist()
        elif sid == catalog.REGIONAL_ID:
            playlist = domestic.regional_playlist()
        else:
            playlist = download(sid, address, kind == "builtin")
        storage.publish(sid, name, kind, address, playlist, previous=previous, activate=builtin)
    except LiveError as exc:
        if previous:
            with storage.connection(True) as db:
                db.execute("UPDATE live_sources SET error=?,attempted_at=? WHERE id=? AND revision=?",
                           (exc.message, int(time.time()), sid, previous["revision"]))
        raise
    if previous:
        # Sessions whose line disappeared must stop. Unchanged channels continue uninterrupted.
        gateway.maintain()


def refresh_due():
    with storage.connection() as db:
        if not storage.enabled(db):
            return
        row = db.execute("SELECT id FROM live_sources WHERE enabled=1 AND kind!='file' AND "
                         "attempted_at<=? ORDER BY attempted_at LIMIT 1", (time.time() - 86400,)).fetchone()
    if row:
        refresh(row["id"])
