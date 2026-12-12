"""Select one channel line and probe a bounded number of alternatives."""
import asyncio
from contextlib import suppress
import json
import logging
import sqlite3
import threading
import time

from fastapi.concurrency import run_in_threadpool

from .. import secrets
from ..online import diagnostic_probes as probes, discovery_media, gateway as relay, hls
from ..store.online_state import OnlineStateError
from . import LiveError, gateway, sources, storage


_logger = logging.getLogger("jzmedia.live")
_workers = set()
_probing = {}
_sample_lock = threading.Lock()
_maintenance = None
_refresh = None


def rank(line, quality, now):
    """A declared resolution alone never outranks healthy, sustainable delivery."""
    height = line["measured_height"] or line["height"] or 0
    fresh = now - (line["checked_at"] or 0) < 1800
    speed = line["speed"] if fresh else None
    slow = speed is not None and speed < 1.25
    cooling = (line["cooldown_until"] or 0) > now
    reliability = (line["failures"] or 0) if fresh else 0
    startup = line["startup_ms"] if fresh else None
    cost = (slow, reliability, not fresh, startup or 3000, -(speed or 0))
    if quality == "hd":
        return (cooling, -height, *cost)
    if quality == "smooth":
        return (cooling, *cost, abs(height - 720))
    return (cooling, slow, reliability, abs(height - 1080) if height else 720, *cost[2:])


def create_session(access, channel_id, line_id, quality, excluded):
    lines = [row for row in storage.lines(access, channel_id)
             if row["id"] not in excluded and (not line_id or row["id"] == line_id)]
    if not lines:
        raise LiveError("live_no_line", "没有其他可用线路，请重试或更换频道", 404)
    now = time.time()
    deadline = time.monotonic() + 4
    for line in sorted(lines, key=lambda row: rank(row, quality, now))[:3]:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        source = line["source_id"]
        try:
            with sources.bounded(remaining):
                url = secrets.decrypt_str(line["address"])
                client = sources.network_client(source, json.loads(line["hosts"]), "media")
                session = gateway.create(access=access, source_id=source, channel_id=channel_id,
                                         line_id=line["id"], url=url, client=client, validate=storage.validate)
        except (gateway.LiveGatewayError, *sources.NETWORK_ERRORS) as error:
            if isinstance(error, gateway.LiveGatewayError) and error.status in {401, 403, 429, 503}:
                raise
            storage.sample_result(line, False, None, int(now))
            continue
        return session.descriptor
    raise LiveError("live_unreachable", "直播线路暂时不可用，请检查网络或更换频道", 502)


def sample(line):
    with sources.bounded(6), sources.network_client(
            line["source_id"], json.loads(line["hosts"]), "media") as client:
        address = secrets.decrypt_str(line["address"])
        for _ in range(2):
            kind, (address, restriction), init, duration = probes._manifest(client, address, live=True)
            if kind == "segment":
                if init:
                    probes._sample(client, "init", *init)
                return discovery_media._timed_prefix(client, kind, address, restriction, duration)["realtime_ratio"]
        raise probes.ProbeFailure("live_no_variant")


def _probe(access, channel_id):
    with _sample_lock:
        lines = storage.lines(access, channel_id)
        # Favor under-tested lines. Do not pull the full channel list or a complete broadcast.
        candidates = sorted(lines, key=lambda row: row["checked_at"] or 0)[:3]
        for line in candidates:
            started = int(time.time())
            if (line["checked_at"] or 0) > started - 15 and not line["failures"]:
                continue
            if not any(row["id"] == line["id"] and row["revision"] == line["revision"]
                       for row in storage.lines(access, channel_id)):
                continue
            try:
                speed = sample(line)
            except (probes.ProbeFailure, relay.GatewayError, hls.ManifestError, *sources.NETWORK_ERRORS):
                storage.sample_result(line, False, None, started)
            else:
                storage.sample_result(line, True, speed, started)


async def _background(function, *args):
    try:
        await run_in_threadpool(function, *args)
    except (LiveError, OnlineStateError, sqlite3.Error, secrets.SecretError):
        _logger.warning("Live TV background operation unavailable")


def probe(access, channel_id):
    now = time.monotonic()
    for key, expiry in list(_probing.items()):
        if expiry <= now:
            del _probing[key]
    if channel_id in _probing or len(_workers) >= 2 or len(_probing) >= 16:
        return False
    _probing[channel_id] = now + 30
    task = asyncio.create_task(_background(_probe, access, channel_id), name="live-line-probe")
    _workers.add(task)
    task.add_done_callback(_workers.discard)
    return True


async def _maintain():
    global _refresh
    next_refresh = 0
    while True:
        await asyncio.sleep(5)
        try:
            await run_in_threadpool(gateway.maintain)
        except Exception:
            await run_in_threadpool(gateway.revoke)
            _logger.warning("Live TV access check failed, closed live sessions")
        if time.monotonic() >= next_refresh and (_refresh is None or _refresh.done()):
            sources.clear_tickets(expired_only=True)
            next_refresh = time.monotonic() + 60
            _refresh = asyncio.create_task(_background(sources.refresh_due), name="live-directory-refresh")


def start():
    global _maintenance
    if _maintenance is None or _maintenance.done():
        _maintenance = asyncio.create_task(_maintain(), name="live-tv-maintenance")


async def shutdown():
    global _maintenance, _refresh
    if _maintenance:
        _maintenance.cancel()
        with suppress(asyncio.CancelledError):
            await _maintenance
    await asyncio.gather(*_workers, *([_refresh] if _refresh else []), return_exceptions=True)
    _maintenance = _refresh = None
    _probing.clear()
    sources.clear_tickets()
    await run_in_threadpool(gateway.shutdown)
