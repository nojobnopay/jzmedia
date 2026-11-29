"""Household watchlists scoped to one media library and viewing mode."""

import time

from .. import viewing
from ._base import _conn, _lock


_SCOPE_CHANGED = "观看模式已变化，请返回并重试"
_KEY = "media_library_id=? AND viewing_mode=? AND library_id=? AND kind=?"


def prune_orphan_shows(c, library_id=None):
    """A binding undo can restore its original show ID, even across a restart."""
    scope = " AND library_id=?" if library_id is not None else ""
    c.execute("DELETE FROM tv_local_watchlist WHERE kind='show'" + scope + """
        AND NOT EXISTS (SELECT 1 FROM main.tv_shows s WHERE s.id=tv_local_watchlist.target_id
                        AND s.library_id=tv_local_watchlist.library_id)
        AND NOT EXISTS (
            SELECT 1 FROM tv_binding_history h, json_each(h.payload,'$.before.shows') s
            WHERE h.state='applied' AND h.library_id=tv_local_watchlist.library_id
                  AND json_extract(s.value,'$.id')=tv_local_watchlist.target_id)
    """, (library_id,) if library_id is not None else ())


def resolve_matched_movies(c, movie_id=None):
    """Replace local row keys with matched title keys in the caller's write transaction."""
    where = " AND w.target_id=-?" if movie_id is not None else ""
    rows = c.execute("""
        SELECT w.media_library_id,w.viewing_mode,w.library_id,w.kind,w.target_id,m.tmdb_id,w.added_at
        FROM tv_local_watchlist w JOIN main.movies m ON m.id=-w.target_id AND m.library_id=w.library_id
        WHERE w.kind='movie' AND w.target_id<0 AND m.tmdb_id>0
    """ + where, (movie_id,) if movie_id is not None else ()).fetchall()
    for media_library, mode, library, kind, local_id, tmdb_id, added_at in rows:
        scope = (media_library, mode, library, kind)
        c.execute("""
            INSERT INTO tv_local_watchlist(media_library_id,viewing_mode,library_id,kind,target_id,added_at)
            VALUES(?,?,?,?,?,?)
            ON CONFLICT(media_library_id,viewing_mode,library_id,kind,target_id)
            DO UPDATE SET added_at=MIN(added_at,excluded.added_at)
        """, (*scope, tmdb_id, added_at))
        c.execute("DELETE FROM tv_local_watchlist WHERE " + _KEY + " AND target_id=?", (*scope, local_id))


def _mode(c, expected_mode, expected_generation, session_hash):
    if (expected_mode is None) != (expected_generation is None):
        viewing.error("invalid_watchlist_scope", "观看模式与版本必须一同提供", 422)
    viewing.verify_current_scope(_SCOPE_CHANGED)
    context = viewing.current.get()
    mode = context.mode if context else "normal"
    if expected_mode is None:
        return mode
    if context:
        generation = context.generation if context.session_hash else None
    elif session_hash:
        row = c.execute("SELECT mode,generation FROM viewing_sessions WHERE token_hash=?", (session_hash,)).fetchone()
        generation = row["generation"] if row and row["mode"] == mode else None
    else:
        generation = 0
    if (mode, generation) != (expected_mode, expected_generation):
        viewing.error("watchlist_scope_changed", _SCOPE_CHANGED, 409)
    return mode


def list_items(media_library, limit, offset, expected_mode, expected_generation, session_hash):
    """Resolve stored identities to visible titles before selecting the result page."""
    with _lock, _conn() as c:
        mode = _mode(c, expected_mode, expected_generation, session_hash)
        rows = c.execute("""
            WITH scope AS (
                SELECT w.* FROM tv_local_watchlist w
                JOIN libraries l ON l.id=w.library_id AND l.media_library_id=w.media_library_id
                JOIN media_libraries ml ON ml.id=w.media_library_id
                WHERE w.media_library_id=? AND w.viewing_mode=? AND l.enabled=1 AND ml.enabled=1
            ), movie_versions AS (
                SELECT m.id,m.title,m.poster_path,m.year,m.updated_at,w.library_id,w.target_id,w.added_at
                -- Start with the saved titles, including when a viewing-mode filter is active.
                FROM scope w CROSS JOIN movies m ON m.library_id=w.library_id AND m.tmdb_id=w.target_id
                WHERE w.kind='movie' AND w.target_id>0
                UNION ALL
                SELECT m.id,m.title,m.poster_path,m.year,m.updated_at,w.library_id,w.target_id,w.added_at
                FROM scope w JOIN movies m ON m.id=-w.target_id AND m.library_id=w.library_id
                WHERE w.kind='movie' AND w.target_id<0
            ), ranked AS (
                SELECT id,title,poster_path,year,added_at,
                       ROW_NUMBER() OVER (PARTITION BY library_id,target_id ORDER BY updated_at DESC,id DESC) AS rank
                FROM movie_versions
            ), cards AS (
                SELECT id,'movie' AS kind,title,poster_path,year,added_at FROM ranked WHERE rank=1
                UNION ALL
                SELECT s.id,'show',s.title,s.poster_path,s.year,w.added_at FROM scope w
                JOIN tv_shows s ON s.id=w.target_id AND s.library_id=w.library_id WHERE w.kind='show'
            )
            SELECT id,kind,title,poster_path,year FROM cards
            ORDER BY added_at DESC,kind,id DESC LIMIT ? OFFSET ?
        """, (media_library, mode, limit + 1, offset)).fetchall()
        _mode(c, expected_mode, expected_generation, session_hash)
    return {"items": [dict(row) for row in rows[:limit]],
            "has_more": len(rows) > limit, "limit": limit, "offset": offset}


def _item_key(c, media_library, mode, kind, item_id):
    # Match movies within their video library, like the TV search and version picker.
    # Negative keys preserve the identity of an unmatched movie's local row.
    table, target = ("movies", "CASE WHEN m.tmdb_id>0 THEN m.tmdb_id ELSE -m.id END") if kind == "movie" else (
        "tv_shows", "m.id")
    row = c.execute(f"""
        SELECT l.id AS library_id, {target} AS target_id FROM {table} m
        JOIN libraries l ON l.id=m.library_id JOIN media_libraries ml ON ml.id=l.media_library_id
        WHERE m.id=? AND ml.id=? AND l.enabled=1 AND ml.enabled=1
    """, (item_id, media_library)).fetchone()
    if row is None:
        raise LookupError("local title is unavailable in this scope")
    return (media_library, mode, row["library_id"], kind, row["target_id"])


def item_state(media_library, kind, item_id, saved, expected_mode, expected_generation, session_hash):
    with _lock, _conn() as c:
        if saved is not None:
            # A library or protection policy cannot change between validation and the write.
            c.execute("BEGIN IMMEDIATE")
        mode = _mode(c, expected_mode, expected_generation, session_hash)
        item_key = _item_key(c, media_library, mode, kind, item_id)
        where = _KEY + " AND target_id=?"
        if saved is None:
            saved = c.execute("SELECT 1 FROM tv_local_watchlist WHERE " + where, item_key).fetchone() is not None
        elif saved:
            c.execute("INSERT OR IGNORE INTO tv_local_watchlist"
                      "(media_library_id,viewing_mode,library_id,kind,target_id,added_at) VALUES(?,?,?,?,?,?)",
                      (*item_key, time.time()))
        else:
            c.execute("DELETE FROM tv_local_watchlist WHERE " + where, item_key)
        _mode(c, expected_mode, expected_generation, session_hash)
    return {"saved": saved}
