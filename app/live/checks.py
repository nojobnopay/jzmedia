"""Check approved HLS lines in two passes, independent of viewer sessions."""

import asyncio
from dataclasses import dataclass
import hashlib
import json
import logging
import sqlite3
import time

from fastapi.concurrency import run_in_threadpool

from .. import secrets
from . import LiveError, catalog, network, storage


_logger = logging.getLogger("jzmedia.live")
# Only network reads take a slot. Waiting for the live edge never occupies a worker.
MAX_READS = 2
MAX_PENDING = 12
READY_INTERVAL = 3 * 3600
MAX_FAILURE_INTERVAL = 4 * 3600


@dataclass(frozen=True)
class Sample:
    sequence: int | None
    period: int
    fingerprint: bytes
    speed: float | None
    quality: dict


class Superseded(Exception):
    """Source, route or check changed while a read was running."""


def advanced(first, second):
    # Rotating URL signatures or a new sequence on identical bytes do not suffice.
    return (first.fingerprint != second.fingerprint and
            (first.sequence is None or second.sequence is not None and second.sequence > first.sequence))


def request(*, channel=None, source=None):
    """Promote a channel or source in the bounded queue. Coalesce repeated taps."""
    assert bool(channel) != bool(source)
    now = int(time.time())
    with storage.connection(True) as db:
        storage._require_enabled(db)
        clause = "AND l.channel_id=?" if channel else "AND s.id=?"
        if source:
            storage.source(db, source)
        count = db.execute("""INSERT INTO live_checks(line_id,state,requested_at)
            SELECT l.id,'pending',? """ + storage._ACTIVE + clause + """
            ON CONFLICT(line_id) DO UPDATE SET next_at=0,requested_at=excluded.requested_at,
            state=CASE WHEN state='ready' THEN 'ready' ELSE 'pending' END
            WHERE next_at>0 AND requested_at<=?""", (now, channel or source, now - 30)).rowcount
        return count > 0


def due(limit, excluded=()):
    now = int(time.time())
    with storage.connection() as db:
        if not storage.enabled(db):
            return []
        rows = db.execute("""SELECT l.*,s.hosts,s.revision,x.requested_at,x.checked_at AS last_check,
            x.state AS last_state,x.failures AS attempts FROM live_lines l
            JOIN live_sources s ON s.id=l.source_id JOIN live_channels c ON c.id=l.channel_id
            LEFT JOIN live_checks x ON x.line_id=l.id
            WHERE s.enabled=1 AND (x.next_at IS NULL OR x.next_at<=?)
            AND l.id NOT IN (SELECT value FROM json_each(?))
            AND l.host IN (SELECT value FROM json_each(s.hosts))
            ORDER BY (x.next_at=0 AND x.requested_at>0) IS NOT TRUE,
                     (x.next_at IS NULL AND s.id=? AND c.id IN
                      ('cctv_1','cctv_3','cctv_5','cctv_5plus','cctv_6','cctv_13',
                       'sat_hunan','sat_jiangsu','sat_zhejiang')) IS NOT TRUE,
                     coalesce(x.next_at,s.updated_at),
                     c.sort_order,l.ordinal LIMIT 64""",
            (now, json.dumps(list(excluded)), catalog.DOMESTIC_ID))
        selected = {}
        for row in rows:
            selected.setdefault(row["host"], dict(row))
            if len(selected) == limit:
                break
        return list(selected.values())


def current(db, line):
    return storage.enabled(db) and db.execute("SELECT 1" + storage._ACTIVE + """
        AND l.id=? AND s.revision=? AND x.requested_at IS ? AND x.checked_at IS ? AND x.state IS ?""",
        (line["id"], line["revision"], line["requested_at"], line["last_check"], line["last_state"])).fetchone()


def read(line, inspect_video=False):
    def guard():
        with storage.connection() as db:
            if not current(db, line):
                raise Superseded

    edge = []
    digest = hashlib.sha256()
    try:
        result = network.sample(line, guard, on_live_edge=lambda seq, period: edge.append((seq, period)),
                                sample_hash=digest, inspect_video=inspect_video)
    except Superseded:
        return None
    return Sample(*edge[0], digest.digest(), result["realtime_ratio"], result)


def finish(line, started, reason="", speed=None, quality=None):
    """Ignore late writes after removal, reconfiguration or an explicit recheck."""
    now = int(time.time())
    failures = min(8, (line["attempts"] or 0) + 1) if reason else 0
    delay = min(MAX_FAILURE_INTERVAL, 1800 * 2 ** (failures - 1)) if reason else READY_INTERVAL
    with storage.connection(True) as db:
        if not current(db, line):
            return False
        quality = quality or {}
        db.execute("""INSERT INTO live_checks(line_id,state,reason,checked_at,next_at,failures,
            media_kbps,fps,codec,sample_width,sample_height)
            VALUES (?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(line_id) DO UPDATE SET state=excluded.state,
            reason=excluded.reason, checked_at=excluded.checked_at, next_at=excluded.next_at,
            failures=excluded.failures,media_kbps=excluded.media_kbps,fps=excluded.fps,codec=excluded.codec,
            sample_width=excluded.sample_width,sample_height=excluded.sample_height""",
            (line["id"], "failed" if reason else "ready", reason, now, now + delay, failures,
             quality.get("media_kbps"), quality.get("fps"), quality.get("codec"),
             quality.get("width"), quality.get("height")))
        if not reason:
            # In-flight checks must not clear a newer playback failure.
            db.execute("""INSERT INTO live_health(line_id,checked_at,speed) VALUES(?,?,?)
                ON CONFLICT(line_id) DO UPDATE SET checked_at=excluded.checked_at,speed=excluded.speed,
                cooldown_until=0,failures=0 WHERE checked_at<?""", (line["id"], now, speed, started))
        return True


async def inspect_line(line, slots, stop, host_lock):
    started = int(time.time())

    async def take(inspect_video=False):
        async with host_lock, slots:
            if not stop.is_set():
                return await run_in_threadpool(read, line, inspect_video)

    try:
        first = await take()
        if first is None:
            return
        # Allow a complete new segment and CDN propagation. Bound malformed target durations.
        try:
            await asyncio.wait_for(stop.wait(), timeout=min(60, max(3, first.period + 2)))
            return
        except asyncio.TimeoutError:
            pass
        second = await take(inspect_video=True)
        if second is None:
            return
        if not advanced(first, second):
            raise network.CheckFailed("两次采样未发现直播更新，可能是冻结的信号")
        speeds = [s.speed for s in (first, second) if s.speed is not None]
        quality = second.quality.copy()
        rates = [s.quality["media_kbps"] for s in (first, second) if s.quality.get("quality_basis") == "segment"]
        quality["media_kbps"] = round(sum(rates) / len(rates), 1) if rates else None
        await run_in_threadpool(finish, line, started, "", min(speeds, default=None), quality)
    except network.CheckFailed as exc:
        await run_in_threadpool(finish, line, started, str(exc))


async def monitor(stop):
    """Stagger starts by host. Share a host lock only while reading, never while waiting for a segment."""
    tasks = {}
    locks = {}
    slots = asyncio.Semaphore(MAX_READS)
    try:
        while not stop.is_set():
            for key, (task, _) in list(tasks.items()):
                if task.done():
                    _, host = tasks.pop(key)
                    if not any(other == host for _, other in tasks.values()):
                        locks.pop(host)
                    if not task.cancelled() and task.exception():
                        _logger.warning("Live TV line check unavailable")
            count = MAX_PENDING - len(tasks)
            if count:
                try:
                    rows = await run_in_threadpool(due, min(count, 3), list(tasks))
                except (LiveError, sqlite3.Error, secrets.SecretError):
                    rows = []
                    _logger.warning("Live TV check queue unavailable")
                for line in rows:
                    lock = locks.setdefault(line["host"], asyncio.Lock())
                    task = asyncio.create_task(inspect_line(line, slots, stop, lock), name="live-signal-check")
                    tasks[line["id"]] = task, line["host"]
            try:
                await asyncio.wait_for(stop.wait(), timeout=1 if tasks else 3)
            except asyncio.TimeoutError:
                pass
    finally:
        stop.set()
        await asyncio.gather(*(task for task, _ in tasks.values()), return_exceptions=True)
