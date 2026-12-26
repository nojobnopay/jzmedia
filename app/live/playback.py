"""Open live sessions and manage the lifecycle of directory and signal checks."""
import asyncio
from contextlib import suppress
from functools import partial
import json
import logging
import sqlite3
import time

from fastapi.concurrency import run_in_threadpool

from .. import secrets
from ..online.media_quality import detail_rank
from ..store.online_state import OnlineStateError
from . import LiveError, backup, checks, gateway, sources, storage


_logger = logging.getLogger("jzmedia.live")
_monitor = None
_stop = None
_maintenance = None
_refresh = None


def rank(line, quality, now):
    """A declared resolution alone never outranks healthy, sustainable delivery."""
    height = line["measured_height"] or line.get("sample_height") or line["height"] or 0
    fresh = now - (line["checked_at"] or 0) < 1800
    speed = line["speed"] if fresh else None
    slow = speed is not None and speed < 1.25
    cooling = (line["cooldown_until"] or 0) > now
    reliability = (line["failures"] or 0) if fresh else 0
    startup = line["startup_ms"] if fresh else None
    cost = (slow, reliability, not fresh, startup or 3000, -(speed or 0))
    detail = tuple(-value for value in detail_rank(line))
    if quality == "hd":
        return (cooling, slow, reliability, -height, *detail, *cost[2:])
    if quality == "smooth":
        return (cooling, *cost, abs(height - 720))
    return (cooling, slow, reliability, abs(height - 1080) if height else 720, *detail, *cost[2:])


def create_session(access, channel_id, line_id, quality, excluded):
    lines = [row for row in storage.lines(access, channel_id)
             if row["id"] not in excluded and (not line_id or row["id"] == line_id)]
    if not line_id:
        # Keep compatibility with clients opening a newly imported, untested
        # station. Once checked, failed lines require an explicit manual tune.
        verified = [row for row in lines if row["verified"]]
        lines = verified or [row for row in lines if row["state"] is None]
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
                                         line_id=line["id"], url=url, client=client,
                                         validate=partial(storage.validate, initial_revision=line["revision"]))
        except (gateway.LiveGatewayError, *sources.NETWORK_ERRORS) as error:
            if isinstance(error, gateway.LiveGatewayError) and error.status in {401, 403, 429, 503}:
                raise
            storage.connection_failed(line, int(now))
            continue
        return session.descriptor
    raise LiveError("live_unreachable", "直播线路暂时不可用，请检查网络或更换频道", 502)


async def _background(function, *args):
    try:
        await run_in_threadpool(function, *args)
    except (LiveError, OnlineStateError, sqlite3.Error, secrets.SecretError):
        _logger.warning("Live TV background operation unavailable")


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
            backup.clear_tickets(expired_only=True)
            next_refresh = time.monotonic() + 60
            _refresh = asyncio.create_task(_background(sources.refresh_due), name="live-directory-refresh")


async def start():
    global _maintenance, _monitor, _stop
    if _monitor is None or _monitor.done():
        await _background(sources.sync_bundled)
        _stop = asyncio.Event()
        _monitor = asyncio.create_task(checks.monitor(_stop), name="live-line-monitor")
    if _maintenance is None or _maintenance.done():
        _maintenance = asyncio.create_task(_maintain(), name="live-tv-maintenance")


async def shutdown():
    global _maintenance, _refresh, _monitor, _stop
    if _stop:
        _stop.set()
    if _maintenance:
        _maintenance.cancel()
        with suppress(asyncio.CancelledError):
            await _maintenance
    await asyncio.gather(*(task for task in (_monitor, _refresh) if task), return_exceptions=True)
    _maintenance = _refresh = _monitor = _stop = None
    sources.clear_tickets()
    backup.clear_tickets()
    await run_in_threadpool(gateway.shutdown)
