"""Atomic live subscriptions. Only the management projection contains host names."""

from contextlib import closing, contextmanager, nullcontext
import hashlib
import json
import time

from .. import secrets, viewing
from ..store import _base
from ..store.online_state import _scope
from . import LiveError, catalog, pages


@contextmanager
def connection(write=False):
    with viewing.unrestricted(), _base._lock, closing(_base._conn()) as db, db:
        db.execute("PRAGMA foreign_keys=ON")
        db.execute("BEGIN IMMEDIATE" if write else "BEGIN")
        yield db


def enabled(db):
    row = db.execute("SELECT value FROM app_settings WHERE key='live_enabled'").fetchone()
    return bool(row and row[0] == "true")


def set_enabled(db, value):
    db.execute("INSERT INTO app_settings(key,value,updated_at) VALUES ('live_enabled',?,?) "
               "ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at",
               (json.dumps(value), int(time.time())))


def source(db, sid):
    row = db.execute("SELECT * FROM live_sources WHERE id=?", (sid,)).fetchone()
    if row is None:
        raise LiveError("live_source_missing", "直播来源已删除", 404)
    return dict(row)


def _summary():
    return dict(ready=0, pending=0, failed=0)


def _state(row, now):
    # Playback feedback and a host approval alone cannot certify an advancing signal.
    if not row["state"] or row["state"] == "pending" or row["checked_at"] < now - 21600:
        return "pending", "等待检测直播信号"
    if row["state"] == "failed":
        return "failed", row["reason"]
    if (row["cooldown_until"] or 0) > now:
        return "failed", "最近播放中断，稍后重试"
    return "ready", "已确认分片可读且直播在更新"


def sources(*, include_pages=False):
    with connection() as db:
        rows = db.execute("""SELECT s.id,s.name,s.kind,s.enabled,s.updated_at,s.error,s.pending,
            (SELECT count(DISTINCT l.channel_id) FROM live_lines l WHERE l.source_id=s.id
             AND l.host IN (SELECT value FROM json_each(s.hosts))) AS count
            FROM live_sources s ORDER BY s.rowid""")
        items = []
        now = int(time.time())
        for row in rows:
            item = dict(row)
            item["directory"] = catalog.DIRECTORIES.get(item["id"])
            item["summary"] = _summary()
            for result in db.execute("""SELECT x.state,x.reason,x.checked_at,h.cooldown_until
                    FROM live_lines l JOIN live_sources s ON l.source_id=s.id
                    LEFT JOIN live_checks x ON x.line_id=l.id LEFT JOIN live_health h ON h.line_id=l.id
                    WHERE s.id=? AND l.host IN (SELECT value FROM json_each(s.hosts))""", (item["id"],)):
                item["summary"][_state(result, now)[0]] += 1
            item["enabled"] = bool(row["enabled"])
            item["pending_hosts"] = json.loads(item.pop("pending"))
            candidates = {}
            if item["pending_hosts"]:
                for host, name in db.execute("""SELECT DISTINCT l.host,c.name FROM live_lines l
                        JOIN live_channels c ON c.id=l.channel_id
                        WHERE l.source_id=? AND l.host IN (SELECT value FROM json_each(?))
                        ORDER BY c.sort_order,c.name""", (item["id"], row["pending"])):
                    candidates.setdefault(host, []).append(name)
            item["pending_channels"] = candidates
            if not item["count"] and item["pending_hosts"] and not item["error"]:
                item["error"] = "尚无已批准的线路，请先审核候选主机。"
            items.append(item)
        result = {"enabled": enabled(db), "sources": items}
        if include_pages:
            result.update(official_pages=pages.listing(db), pages_modified=pages.modified(db))
        return result


def _prune(db):
    db.execute("DELETE FROM live_channels WHERE NOT EXISTS "
               "(SELECT 1 FROM live_lines WHERE channel_id=live_channels.id) "
               "AND NOT EXISTS (SELECT 1 FROM live_watch WHERE channel_id=live_channels.id)")


def _line_id(sid, url):
    return hashlib.sha256((sid + "\n" + url).encode()).hexdigest()[:32]


def playlist_matches(db, sid, playlist):
    # Encrypted addresses change on every write. Compare stable IDs and the
    # per-source metadata, not shared channel names from other subscriptions.
    rows = db.execute("SELECT id,channel_id,height FROM live_lines WHERE source_id=? ORDER BY ordinal", (sid,))
    return [tuple(row) for row in rows] == [
        (_line_id(sid, entry.url), entry.channel_id, entry.height) for entry in playlist.entries]


def publish(sid, name, kind, address, playlist, *, previous=None, activate=False, db=None, preserve_channels=False):
    """Encrypt before taking the write lock, or join an atomic multi-source restore."""
    now = int(time.time())
    rows, channels = [], {}
    for i, entry in enumerate(playlist.entries):
        lid = _line_id(sid, entry.url)
        rows.append((lid, entry.channel_id, sid, secrets.encrypt_str(entry.url), entry.host, entry.height, i))
        if entry.channel_id not in channels:
            channels[entry.channel_id] = (entry.name, entry.group, set(), entry.order)
        channels[entry.channel_id][2].update(entry.aliases)
    encrypted = secrets.encrypt_str(address)
    with (connection(True) if db is None else nullcontext(db)) as db:
        if previous:
            current = source(db, sid)
            if current["revision"] != previous["revision"] or not activate and not enabled(db):
                raise LiveError("live_source_changed", "配置已变化，请重新刷新", 409)
            allowed = set(json.loads(current["hosts"]))
            pending = (playlist.hosts | set(json.loads(current["pending"]))) - allowed
            if not playlist.hosts.intersection(allowed):
                # Keep all previous working channels until the administrator reviews the change.
                db.execute("UPDATE live_sources SET pending=?,attempted_at=?,error=? WHERE id=?",
                           (json.dumps(sorted(pending)[:catalog.MAX_HOSTS]), now,
                            "新目录的主机尚未批准，保留原频道。批准后请再次刷新。", sid))
                return
            db.execute("""UPDATE live_sources SET pending=?,enabled=?,updated_at=?,attempted_at=?,
                          revision=revision+1,error='' WHERE id=?""",
                       (json.dumps(sorted(pending)[:catalog.MAX_HOSTS]), activate or current["enabled"], now, now, sid))
        else:
            if db.execute("SELECT count(*) FROM live_sources").fetchone()[0] >= catalog.MAX_SOURCES:
                raise LiveError("live_source_limit", f"最多添加 {catalog.MAX_SOURCES} 个直播来源")
            allowed = (catalog.BUILTIN_HOSTS.intersection(playlist.hosts)
                       if sid == catalog.BUILTIN_ID else playlist.hosts)
            db.execute("""INSERT INTO live_sources(id,name,kind,address,hosts,pending,updated_at,attempted_at)
                          VALUES(?,?,?,?,?,?,?,?)""",
                       (sid, name, kind, encrypted, json.dumps(sorted(allowed)),
                        json.dumps(sorted(playlist.hosts - allowed)), now, now))
        conflict = "DO NOTHING" if preserve_channels else (
            "DO UPDATE SET name=excluded.name,category=excluded.category,"
            "aliases=excluded.aliases,sort_order=excluded.sort_order")
        db.executemany("""INSERT INTO live_channels(id,name,category,aliases,sort_order) VALUES(?,?,?,?,?)
            ON CONFLICT(id) """ + conflict,
            [(key, cn, group, json.dumps(sorted(aliases)[:16], ensure_ascii=False), order)
             for key, (cn, group, aliases, order) in channels.items()])
        db.executemany("""INSERT INTO live_lines(id,channel_id,source_id,address,host,height,ordinal)
            VALUES(?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET address=excluded.address,
            channel_id=excluded.channel_id,height=excluded.height,ordinal=excluded.ordinal""", rows)
        db.execute("DELETE FROM live_lines WHERE source_id=? AND id NOT IN (SELECT value FROM json_each(?))",
                   (sid, json.dumps([item[0] for item in rows])))
        _prune(db)
        if activate:
            set_enabled(db, True)


def patch_source(sid, active, hosts):
    with connection(True) as db:
        row = source(db, sid)
        allowed, pending = set(json.loads(row["hosts"])), set(json.loads(row["pending"]))
        if not set(hosts) <= pending:
            raise LiveError("live_pending_changed", "候选主机已变化，请重新核对", 409)
        allowed.update(hosts)
        if len(allowed) > catalog.MAX_HOSTS:
            raise LiveError("live_host_limit", "已达到来源主机上限，请精简订阅")
        db.execute("UPDATE live_sources SET enabled=?,hosts=?,pending=?,revision=revision+1 WHERE id=?",
                   (row["enabled"] if active is None else active, json.dumps(sorted(allowed)),
                    json.dumps(sorted(pending - allowed)), sid))
        if hosts or active and not row["enabled"]:
            db.execute("DELETE FROM live_checks WHERE line_id IN "
                       "(SELECT id FROM live_lines WHERE source_id=?) AND state='failed'", (sid,))


def delete_source(sid):
    with connection(True) as db:
        source(db, sid)
        db.execute("DELETE FROM live_sources WHERE id=?", (sid,))
        _prune(db)


def record_pending(sid, host):
    with connection(True) as db:
        row = source(db, sid)
        pending = set(json.loads(row["pending"]))
        if host not in json.loads(row["hosts"]) and host not in pending and len(pending) < catalog.MAX_HOSTS:
            db.execute("UPDATE live_sources SET pending=? WHERE id=?", (json.dumps(sorted(pending | {host})), sid))


_ACTIVE = """ FROM live_lines l JOIN live_sources s ON s.id=l.source_id
    LEFT JOIN live_health h ON h.line_id=l.id
    LEFT JOIN live_checks x ON x.line_id=l.id
    WHERE s.enabled=1 AND l.host IN (SELECT value FROM json_each(s.hosts)) """


def _require_enabled(db):
    if not enabled(db):
        raise LiveError("live_disabled", "电视直播已关闭", 403)


def _sample_fields(row):
    # ABR can play a different rendition from the one sampled by the server.
    # Do not label or rank a 720p rendition using a 1080p sample, or vice versa.
    measured, sampled = row["measured_height"], row["sample_height"]
    if measured and sampled and measured != sampled:
        return dict(width=None, media_kbps=None, fps=None, codec=None)
    return dict(width=row["sample_width"], media_kbps=row["media_kbps"], fps=row["fps"], codec=row["codec"])


def channels(access, include_unavailable=False):
    with connection() as db:
        owner, mode, _ = _scope(db, access)
        if not enabled(db):
            return {"enabled": False, "channels": [], "summary": _summary(), "rechecking": False}
        items = {}
        for row in db.execute("""SELECT c.*,w.favorite,w.last_played FROM live_channels c
            LEFT JOIN live_watch w ON w.channel_id=c.id AND w.owner=? AND w.mode=?
            ORDER BY c.sort_order, c.name, c.id""", (owner, mode)):
            items[row["id"]] = {"id": row["id"], "name": row["name"], "group": row["category"],
                                "aliases": json.loads(row["aliases"]), "favorite": bool(row["favorite"]),
                                "last_played": row["last_played"] or 0, "lines": []}
        now = int(time.time())
        summary = _summary()
        rechecking = False
        for row in db.execute("""SELECT l.id,l.channel_id,s.name,l.height,h.measured_height,h.cooldown_until,
                              x.state,x.reason,x.checked_at,x.next_at,x.requested_at,
                              x.media_kbps,x.fps,x.codec,x.sample_width,x.sample_height"""
                              + _ACTIVE + " ORDER BY s.rowid,l.ordinal"):
            lines = items[row["channel_id"]]["lines"]
            state, reason = _state(row, now)
            summary[state] += 1
            if row["next_at"] == 0 and row["requested_at"]:
                rechecking = True
            lines.append({"id": row["id"], "name": f"{row['name']} · {len(lines)+1}",
                          "height": row["measured_height"] or row["sample_height"] or row["height"],
                          **_sample_fields(row),
                          "state": state, "reason": reason, "checked_at": row["checked_at"] or 0,
                          "available": state == "ready"})
        entries = [item for item in items.values() if item["lines"]]
        next_number = 18
        for item in entries:
            channel = item["id"].removeprefix("cctv_")
            if item["id"].startswith("cctv_") and channel.isdigit():
                item["number"] = int(channel)
            else:
                item["number"] = next_number
                next_number += 1
        if not include_unavailable:
            for item in entries:
                item["lines"] = [line for line in item["lines"] if line["available"]]
            entries = [item for item in entries if item["lines"]]
        return {"enabled": True, "official_pages": pages.listing(db),
                "channels": sorted(entries, key=lambda row: row["number"]),
                "summary": summary, "rechecking": rechecking}


def favorite(access, channel, value):
    with connection(True) as db:
        _require_enabled(db)
        owner, mode, _ = _scope(db, access)
        if not db.execute("SELECT 1" + _ACTIVE + "AND l.channel_id=?", (channel,)).fetchone():
            raise LiveError("live_channel_missing", "频道已下线", 404)
        db.execute("""INSERT INTO live_watch(owner,mode,channel_id,favorite) VALUES(?,?,?,?)
            ON CONFLICT(owner,mode,channel_id) DO UPDATE SET favorite=excluded.favorite""",
                   (owner, mode, channel, value))
        return {"favorite": value}


def lines(access, channel):
    with connection() as db:
        _require_enabled(db)
        _scope(db, access)
        rows = db.execute("""SELECT l.*,s.hosts,s.revision,h.measured_height,
            x.media_kbps,x.codec,x.fps,x.sample_width,x.sample_height,
            h.checked_at AS health_at,h.cooldown_until,h.failures,h.startup_ms,h.speed,x.state,x.reason,x.checked_at,x.next_at,x.requested_at"""
            + _ACTIVE + "AND l.channel_id=? ORDER BY s.rowid,l.ordinal", (channel,))
        now = int(time.time())
        return [dict(row, verified=_state(row, now)[0] == "ready", checked_at=row["health_at"], **_sample_fields(row))
                for row in rows]


def validate(session, *, initial_revision=None):
    with connection() as db:
        _scope(db, session.access)
        row = db.execute("SELECT s.revision" + _ACTIVE +
            "AND l.id=? AND l.channel_id=? AND s.id=?", (session.line_id, session.channel_id,
                                                        session.source_id)).fetchone()
        # A route change may have revoked sessions just before this one was
        # registered. Once opened, ordinary directory refreshes can keep it.
        return bool(row and enabled(db) and (initial_revision is None or session.checked_at
                                              or row["revision"] == initial_revision))


def feedback(session, event, height=None, startup_ms=None):
    with connection(True) as db:
        _require_enabled(db)
        owner, mode, _ = _scope(db, session.access)
        now = int(time.time())
        if event == "playing":
            db.execute("""INSERT INTO live_watch(owner,mode,channel_id,last_played) VALUES(?,?,?,?)
                ON CONFLICT(owner,mode,channel_id) DO UPDATE SET last_played=excluded.last_played""",
                       (owner, mode, session.channel_id, now))
            db.execute("""INSERT INTO live_health(line_id,checked_at,measured_height,startup_ms) VALUES(?,?,?,?)
                ON CONFLICT(line_id) DO UPDATE SET checked_at=excluded.checked_at,failures=0,cooldown_until=0,
                measured_height=coalesce(excluded.measured_height,measured_height),
                startup_ms=coalesce(excluded.startup_ms,startup_ms)""", (session.line_id, now, height, startup_ms))
        else:
            _failure(db, session.line_id, now, event == "failed")


def _failure(db, lid, now, hard):
    delay = 60 if hard else 10
    db.execute("""INSERT INTO live_health(line_id,checked_at,cooldown_until,failures) VALUES(?,?,?,1)
        ON CONFLICT(line_id) DO UPDATE SET checked_at=excluded.checked_at,
        cooldown_until=max(cooldown_until, excluded.cooldown_until+min(240,failures*?)),
        failures=min(10,failures+1)""", (lid, now, now + delay, delay))

    if hard:
        # A failed tune should be checked again soon, before the normal 3h interval.
        db.execute("""UPDATE live_checks SET next_at=min(next_at,?),state='failed',reason='最近播放中断，等待复测'
                      WHERE line_id=? AND state='ready'""", (now + delay, lid))


def connection_failed(line, started):
    with connection(True) as db:
        if not db.execute("SELECT 1" + _ACTIVE + " AND l.id=? AND s.revision=? AND coalesce(h.checked_at,0)<?",
                          (line["id"], line["revision"], started)).fetchone() or not enabled(db):
            return
        now = int(time.time())
        _failure(db, line["id"], now, True)
