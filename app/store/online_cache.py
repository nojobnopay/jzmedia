"""Small transactional ledger; signed playback URLs are never persisted."""

from contextlib import closing, contextmanager
import hashlib
import json
import re
import time

from .. import viewing
from . import _base
from .online_cache_schema import CACHE_SUMMARY, INLINE_TITLE, SNAPSHOT_TITLE


@contextmanager
def _connection():
    with viewing.unrestricted(), _base._lock, closing(_base._conn()) as connection, connection:
        connection.execute("BEGIN IMMEDIATE")
        yield connection


@contextmanager
def _read():
    with viewing.unrestricted(), closing(_base._conn()) as connection:
        connection.execute("BEGIN")
        yield connection


def _row(row, connection):
    if row is None:
        return None
    value = {**json.loads(row["payload"]), "id": row["id"], "state": row["state"],
             "created_at": row["created_at"], "updated_at": row["updated_at"]}
    if value.get("detail_id"):
        snapshot = connection.execute("SELECT payload FROM online_cache_snapshots WHERE id=?",
                                      (value["detail_id"],)).fetchone()
        value["detail"] = json.loads(snapshot["payload"])
    return value


def _snapshot(connection, detail):
    payload = json.dumps(detail, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
    key = hashlib.sha256(payload.encode()).hexdigest()
    connection.execute("INSERT OR IGNORE INTO online_cache_snapshots(id,payload) VALUES(?,?)", (key, payload))
    return key


def save_snapshot(detail):
    with _connection() as connection:
        return _snapshot(connection, detail)


def root_identity(initial=None):
    """Keep mount identity even after the final download has been deleted."""
    with (_read() if initial is None else _connection()) as connection:
        row = connection.execute("SELECT value FROM app_settings WHERE key='online_cache_root_identity'").fetchone()
        if row is not None:
            if not re.fullmatch(r"[0-9a-f]{32}", row["value"]):
                raise ValueError("invalid online cache storage identity")
            return row["value"]
        if initial is not None:
            if not isinstance(initial, str) or not re.fullmatch(r"[0-9a-f]{32}", initial):
                raise ValueError("invalid online cache storage identity")
            connection.execute("INSERT INTO app_settings(key,value) VALUES('online_cache_root_identity',?)", (initial,))
            return initial
        return None


def _dump(connection, value):
    value = dict(value)
    detail = value.pop("detail", None)
    if detail is not None and not value.get("detail_id"):
        value["detail_id"] = _snapshot(connection, detail)
    return json.dumps(value, ensure_ascii=False)


def _summary_rows(connection, item_id=None):
    # Force the compact index even when the planner favours the single-column
    # item index. The latter would fetch and parse the original large payloads.
    sql = (f"SELECT id,state,{CACHE_SUMMARY} AS summary,{INLINE_TITLE} AS inline_title "
           "FROM online_cache_tasks INDEXED BY idx_online_cache_summary ")
    if item_id is not None:
        sql += "WHERE item_id=? "
    cursor = connection.execute(sql + "ORDER BY created_at,rowid", () if item_id is None else (item_id,))
    for row in cursor:
        yield {**json.loads(row["summary"]), "id": row["id"], "state": row["state"], "title": row["inline_title"]}


def summary_rows(item_id=None):
    with _read() as connection:
        return list(_summary_rows(connection, item_id))


def list_rows():
    with _read() as connection:
        titles = dict(connection.execute(f"SELECT id,{SNAPSHOT_TITLE} FROM online_cache_snapshots "
                                         "INDEXED BY idx_online_cache_titles"))
        rows = list(_summary_rows(connection))
        for row in rows:
            if row.get("detail_id"):
                row["title"] = titles[row["detail_id"]]
        return rows


def item_rows(item_id):
    with _read() as connection:
        rows = list(_summary_rows(connection, item_id))
        snapshots = {}
        for row in rows:
            key = row.get("detail_id")
            if key:
                if key not in snapshots:
                    snapshot = connection.execute("SELECT payload FROM online_cache_snapshots WHERE id=?", (key,))
                    snapshots[key] = json.loads(snapshot.fetchone()[0])
                row["detail"] = snapshots[key]
            else:
                # Older rows may still contain the original inline snapshot.
                detail = connection.execute("SELECT json_extract(payload,'$.detail') FROM online_cache_tasks "
                                            "WHERE id=?", (row["id"],))
                row["detail"] = json.loads(detail.fetchone()[0])
        return rows


def _find(query, params=()):
    with _read() as connection:
        return _row(connection.execute(query, params).fetchone(), connection)


def get(task_id):
    return _find("SELECT * FROM online_cache_tasks WHERE id=?", (task_id,))


def retry_rows(ids):
    # A shared series snapshot and large HLS checkpoints are unnecessary to
    # decide which tasks can be retried or which files need to be discarded.
    with _read() as connection:
        rows = connection.execute(
            "SELECT id,state,json_extract(payload,'$.error_code') AS error_code,"
            "json_extract(payload,'$.storage_identity') AS storage_identity,"
            "json_extract(payload,'$.poster_name') AS poster_name FROM online_cache_tasks "
            "WHERE id IN (SELECT value FROM json_each(?))", (json.dumps(ids),))
        return {row["id"]: dict(row) for row in rows}


def requeue(tasks, *, expected_state):
    """Queue prepared tasks in one transaction, preserving resumable downloads."""
    queued = set()
    now = int(time.time())
    with _connection() as connection:
        for task_id, reset_package in tasks.items():
            reset = (",'$.package',json('{}'),'$.downloaded_bytes',0,'$.total_bytes',NULL,"
                     "'$.completed_resources',0,'$.total_resources',0") if reset_package else ""
            updated = connection.execute(
                "UPDATE online_cache_tasks SET state='queued',updated_at=?,"
                f"payload=json_set(payload,'$.state','queued','$.error_code','','$.speed_bytes_per_second',0{reset}) "
                "WHERE id=? AND state=?", (now, task_id, expected_state))
            if updated.rowcount:
                queued.add(task_id)
    return queued


def by_identity(identity_key):
    return _find("SELECT * FROM online_cache_tasks WHERE identity_key=?", (identity_key,))


def next_queued():
    return _find("SELECT * FROM online_cache_tasks WHERE rowid=(SELECT rowid FROM online_cache_tasks "
                 "WHERE state='queued' ORDER BY created_at,rowid LIMIT 1)")


def insert(value, identity_key):
    with _connection() as connection:
        old = connection.execute("SELECT * FROM online_cache_tasks WHERE identity_key=?", (identity_key,)).fetchone()
        if old is not None:
            return _row(old, connection)
        now = int(time.time())
        connection.execute(
            "INSERT INTO online_cache_tasks(id,identity_key,item_id,source_id,state,payload,created_at,updated_at)"
            " VALUES(?,?,?,?,?,?,?,?)", (value["id"], identity_key, value["identity"]["item_id"],
            value["identity"]["source_id"], value["state"], _dump(connection, value), now, now))
        return {**value, "created_at": now, "updated_at": now}


def update(task_id, *, expected_state=None, **changes):
    with _connection() as connection:
        row = connection.execute("SELECT * FROM online_cache_tasks WHERE id=?", (task_id,)).fetchone()
        if row is None:
            return None
        if expected_state is not None and row["state"] != expected_state:
            return _row(row, connection)
        value = {**_row(row, connection), **changes}
        connection.execute("UPDATE online_cache_tasks SET state=?,payload=?,updated_at=? WHERE id=?",
                           (value["state"], _dump(connection, value), int(time.time()), task_id))
        return value


def update_progress(task_id, *, downloaded, total, resources, completed, speed, package=None):
    # Keep the final checkpoint after a pause or stop, with zero transfer speed.
    changes = ("'$.downloaded_bytes',?,'$.total_bytes',?,'$.total_resources',?,"
               "'$.completed_resources',?,'$.speed_bytes_per_second',CASE WHEN state='downloading' THEN ? ELSE 0 END")
    values = [downloaded, total, resources, completed, speed]
    if package is not None:
        changes += ",'$.package',json(?)"
        values.append(json.dumps(package, ensure_ascii=False, separators=(",", ":")))
    with _connection() as connection:
        connection.execute(f"UPDATE online_cache_tasks SET payload=json_set(payload,{changes}),updated_at=? WHERE id=?",
                           (*values, int(time.time()), task_id))


def remove(task_id):
    with _connection() as connection:
        connection.execute("DELETE FROM online_cache_tasks WHERE id=?", (task_id,))
        connection.execute("DELETE FROM online_cache_snapshots WHERE NOT EXISTS (SELECT 1 FROM online_cache_tasks"
                           " WHERE json_extract(online_cache_tasks.payload,'$.detail_id')=online_cache_snapshots.id)")


def recover():
    with _connection() as connection:
        connection.execute("UPDATE online_cache_tasks SET state='queued',"
                           "payload=json_set(payload,'$.speed_bytes_per_second',0) WHERE state='downloading'")
