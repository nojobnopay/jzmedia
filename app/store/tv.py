"""store.tv：TV 剧/季/集三层（T1 扫描入库；T2 起 TMDB 刮削回填元数据）。

- 剧名分组键 `(library_id, title, COALESCE(year,0))`（SQLite UNIQUE 对 NULL 不去重，
  因此 upsert 手动查重，不用内联 UNIQUE）。
- 集以 `(library_id, file_path)` 幂等；file_path 为库内相对路径。
- 重扫只更新季/集/路径/区间，**不覆盖已刮削的标题/简介等元数据**（空值才补）。
"""
import os
from contextlib import nullcontext
import re
import sqlite3
import time

from ._base import DEFAULT_LIBRARY_ID, _attach_media_libraries, _conn, _like_esc, _lock, logger
from .search import (_query_terms, _split_ints, _split_multi, normalize_sort)
from .tv_watchlist import prune_orphan_shows
from ..playback_completion import is_playback_complete

__all__ = ['upsert_show', 'upsert_episode', 'upsert_season', 'list_shows', 'get_show',
           'list_episodes', 'get_episode', 'tv_library_stats', 'count_shows', 'count_episodes',
           'delete_episode_by_path', 'delete_episodes_not_in', 'prune_empty_shows',
           'update_show_meta', 'update_episode_meta', 'season_offsets',
           'remap_absolute_episodes', 'list_shows_for_scrape', 'set_show_match',
           'mark_episode_watched', 'mark_show_watched', 'next_episode',
           'episode_after', 'episode_neighbors', 'season_versions', 'get_show_meta', 'episode_progress_map',
           'list_episode_versions', 'list_seasons',            'get_episode_by_path',
           'find_show_by_dir_prefix', 'reattach_tv_extras', 'move_tv_paths',
           'repath_tv_episodes_prefix', 'episode_version',
           'has_other_show_under_prefix',
           'record_organize_moves', 'list_organize_moves', 'list_organize_batches',
           'subsequent_directory_moves', 'legacy_restore_evidence', 'finish_organize_restore',
           'rebind_organize_identity', 'rebind_copied_organize_identities',
           'mark_organize_undone', 'delete_scan_state_paths', 'delete_scan_state_prefix',
           'pair_moved_tv_paths', 'backfill_legacy_organize_moves',
           'get_tv_facets', 'suggest_tv_shows', 'suggest_tv_people',
           'tv_status_bucket', 'TV_RATING_SOURCES', 'TV_RATING_STEPS',
           'TV_STATUS_CONTINUING', 'TV_STATUS_ENDED',
           'parse_season_cast', 'parse_episode_credits',
           'get_season', 'list_season_episodes', 'season_next_episode',
           'mark_season_watched', 'similar_shows', 'episode_cast',
           'count_season_episodes', 'count_season_watched', 'count_show_episodes',
           'count_show_watched', 'count_show_review', 'show_season_stats',
           'TV_META_FIELDS', 'EPISODE_META_FIELDS', 'reconcile_tv_paths',
           'TVShowIdentityConflict', 'ensure_show_identity_available']

import json as _json

# 可写元数据列（TMDB 镜像/本地字段；file_path/library_id 不可经此改）
TV_META_FIELDS = {"title", "sort_title", "original_title", "year", "overview",
                  "overview_override", "tmdb_id", "imdb_id", "tvdb_id", "tmdb_rating",
                  "custom_rating", "poster_path", "backdrop_path", "genres", "genre_ids",
                  "tags", "person_names", "origin_country", "origin_countries",
                  "original_language", "region", "status", "first_air_date",
                  "last_air_date", "number_of_seasons", "number_of_episodes",
                  "episode_run_time", "networks", "created_by", "title_auto",
                  "needs_review", "match_source", "fetched_at", "watched", "watched_at",
                  "nfo_hash", "content_evidence", "children_auto_status", "children_reason"}

EPISODE_META_FIELDS = {"title", "overview", "still_path", "air_date", "runtime",
                       "tmdb_rating", "tmdb_episode_id", "season", "episode",
                       "episode_end", "absolute_number", "watched", "watched_at",
                       "missing", "needs_review", "local_only", "nfo_hash",
                       "episode_credits", "match_source", "binding_conflict",
                       "content_evidence", "children_auto_status", "children_reason"}

_LIST_COLS = {"genres", "genre_ids", "tags", "origin_countries", "networks", "created_by"}


def _meta_values(fields: dict, allowed: set) -> tuple[list[str], list]:
    cols, vals = [], []
    for k, v in (fields or {}).items():
        if k not in allowed:
            continue
        if k in _LIST_COLS and not isinstance(v, str):
            try:
                v = _json.dumps(v or [], ensure_ascii=False)
            except (TypeError, ValueError):
                v = "[]"
        cols.append(k)
        vals.append(v)
    return cols, vals


class TVShowIdentityConflict(ValueError):
    """A metadata change would occupy another show's same-library identity."""

    def __init__(self):
        super().__init__('当前视频库中已存在同名同年的剧集。请通过“归属与季号”核对目录和季号后预览处理；系统不会自动合并。')


def _ensure_show_identity_available(c, old, fields):
    if old is None:
        return
    title = fields.get('title', old['title'])
    year = fields.get('year', old['year'])
    # SQLite UNIQUE permits repeated keys when any component is NULL. Query
    # the real columns so their TEXT/INTEGER affinities also match the write.
    if title is None or year is None:
        return
    # The constraint covers private rows too; expose only a generic conflict,
    # never the other show's metadata or ID, to the caller.
    conflict = c.execute('SELECT id FROM main.tv_shows WHERE library_id=? AND title=?'
                         ' AND year=? AND id<>? LIMIT 1',
                         (old['library_id'], title, year, old['id'])).fetchone()
    if conflict:
        raise TVShowIdentityConflict()


def ensure_show_identity_available(show_id: int, **fields) -> None:
    """Preflight effective metadata without changing ownership or any records."""
    with _lock, _conn() as c:
        old = c.execute('SELECT * FROM tv_shows WHERE id=?', (int(show_id),)).fetchone()
        _ensure_show_identity_available(c, old, fields)


def update_show_meta(show_id: int, **fields) -> bool:
    """剧元数据写入（TMDB 镜像/待确认/匹配来源等；allowlist 过滤）。"""
    from ..viewing import policy_metadata, effective_show_classification
    with _lock, _conn() as c:
        old = c.execute("SELECT * FROM tv_shows WHERE id=?", (show_id,)).fetchone()
        _ensure_show_identity_available(c, old, fields)
        fields.update(policy_metadata("tv", dict(old) if old else {}, fields))
        if old and "tmdb_id" in fields and fields["tmdb_id"] != old["tmdb_id"]:
            # Episode evidence belongs to the previous show identity. Keep its
            # display metadata and all parent choices, but discard that evidence
            # before applying episode vetoes to the newly matched show.
            empty = policy_metadata("episode", {}, {"content_evidence": {}})
            c.execute("UPDATE tv_episodes SET content_evidence=?,children_auto_status=?,children_reason=?"
                      " WHERE show_id=?", (empty["content_evidence"], empty["children_auto_status"],
                                           empty["children_reason"], int(show_id)))
        if "children_auto_status" in fields:
            fields["children_auto_status"], fields["children_reason"] = effective_show_classification(
                c, show_id, fields["children_auto_status"], fields["children_reason"], show_fields=fields)
        cols, vals = _meta_values(fields, TV_META_FIELDS)
        if not cols:
            return False
        sets = ", ".join(f"{c}=?" for c in cols) + ", updated_at=?"
        try:
            cur = c.execute(f"UPDATE tv_shows SET {sets} WHERE id=?",
                            (*vals, int(time.time()), int(show_id)))
        except sqlite3.IntegrityError as error:
            # Keep the real UNIQUE constraint as the final authority if a
            # concurrent writer changes the identity after the preflight.
            if (getattr(error, 'sqlite_errorcode', None) == sqlite3.SQLITE_CONSTRAINT_UNIQUE
                    and str(error) == ('UNIQUE constraint failed: tv_shows.library_id, '
                                       'tv_shows.title, tv_shows.year')):
                raise TVShowIdentityConflict() from error
            raise
        if old and fields.get("children_auto_status", old["children_auto_status"]) != old["children_auto_status"]:
            from ..viewing import invalidate_content_access
            invalidate_content_access(c)
        return int(cur.rowcount or 0) > 0


def update_episode_meta(episode_id: int, **fields) -> bool:
    """集元数据写入（刮削回填/编号重映射/已看；allowlist 过滤）。"""
    old = None
    if "content_evidence" in fields or "tmdb_episode_id" in fields:
        from ..viewing import policy_metadata
        with _lock, _conn() as c:
            old = c.execute("SELECT * FROM tv_episodes WHERE id=?", (episode_id,)).fetchone()
        fields.update(policy_metadata("episode", dict(old) if old else {}, fields))
    cols, vals = _meta_values(fields, EPISODE_META_FIELDS)
    if not cols:
        return False
    sets = ", ".join(f"{c}=?" for c in cols) + ", updated_at=?"
    with _lock, _conn() as c:
        cur = c.execute(f"UPDATE tv_episodes SET {sets} WHERE id=?",
                        (*vals, int(time.time()), int(episode_id)))
        updated = int(cur.rowcount or 0) > 0
    if old and "content_evidence" in fields:
        show = get_show_meta(old["show_id"])
        if show:
            update_show_meta(old["show_id"], content_evidence=show.get("content_evidence", "{}"))
    return updated


def season_offsets(show_id: int) -> list[tuple[int, int]]:
    """绝对集号映射偏移：[(season, tmdb_episode_count)]（仅正季，按季号升序）。"""
    with _lock, _conn() as c:
        rows = c.execute(
            "SELECT season, episode_count FROM tv_seasons WHERE show_id=? AND season>0"
            " ORDER BY season", (int(show_id),)).fetchall()
    return [(int(r["season"]), int(r["episode_count"] or 0)) for r in rows
            if int(r["episode_count"] or 0) > 0]


def remap_absolute_episodes(show_id: int) -> int:
    """按季集数偏移把绝对集号映射为 (season, episode)（幂等；无偏移不动）。"""
    from ..scanner.tv_parse import map_absolute
    from .tv_bindings import list_tv_bindings
    from ..tv_binding_rules import binding_for
    rules = list_tv_bindings(show_id=show_id)
    offsets = season_offsets(show_id)
    if not offsets:
        return 0
    changed = 0
    with _lock, _conn() as c:
        rows = c.execute("SELECT id, file_path, season, episode, absolute_number FROM tv_episodes"
                         " WHERE show_id=? AND absolute_number IS NOT NULL",
                         (int(show_id),)).fetchall()
        now = int(time.time())
        for r in rows:
            if binding_for(r['file_path'], rules):
                continue  # Confirmed directory numbering takes precedence over inference.
            m = map_absolute(int(r["absolute_number"]), offsets)
            if not m:
                continue
            season, episode = m
            if int(r["season"]) == season and int(r["episode"]) == episode:
                continue
            c.execute("UPDATE tv_episodes SET season=?, episode=?, updated_at=?"
                      " WHERE id=?", (season, episode, now, int(r["id"])))
            changed += 1
    return changed


def list_shows_for_scrape(library_ids=None, ids=None, force: bool = False) -> list[dict]:
    """待刮削剧：显式 ids 优先；否则库范围内 (tmdb_id IS NULL OR fetched_at=0)，
    force=True 时全量（跳过已刮削需要显式 force）。"""
    where, params = [], []
    if ids:
        idl = [int(x) for x in ids]
        where.append("id IN (%s)" % ",".join("?" * len(idl)))
        params.extend(idl)
    else:
        cond, cp = _lib_cond("tv_shows", library_ids)
        if cond:
            where.append(cond)
            params.extend(cp)
        if not force:
            where.append("(tmdb_id IS NULL OR COALESCE(fetched_at,0)=0)")
    wsql = (" WHERE " + " AND ".join(where)) if where else ""
    with _lock, _conn() as c:
        rows = c.execute("SELECT * FROM tv_shows" + wsql
                         + " ORDER BY sort_title, year IS NULL, year, id",
                         params).fetchall()
    return [_jsonify(dict(r)) for r in rows]


def set_show_match(show_id: int, tmdb_id: int, source: str = "manual",
                   needs_review: int = 0) -> bool:
    return update_show_meta(show_id, tmdb_id=int(tmdb_id), match_source=source,
                            needs_review=int(needs_review))


def mark_episode_watched(episode_id: int, watched: bool = True) -> bool:
    """标已看/未看；标已看同时清断点（不再出现在继续观看）。"""
    ep = get_episode(episode_id)
    if not ep:
        return False
    now = int(time.time())
    ok = update_episode_meta(episode_id, watched=1 if watched else 0,
                             watched_at=now if watched else 0)
    if watched:
        with _lock, _conn() as c:
            c.execute("DELETE FROM playback_progress WHERE kind='episode' AND item_id=?",
                      (int(episode_id),))
    return ok


def mark_show_watched(show_id: int, watched: bool = True) -> int:
    """整剧标已看/未看（返回受影响集数）；标已看清全部集断点。"""
    now = int(time.time())
    with _lock, _conn() as c:
        ids = [int(r["id"]) for r in c.execute(
            "SELECT id FROM tv_episodes WHERE show_id=?", (int(show_id),))]
        if not ids:
            return 0
        c.execute("UPDATE tv_episodes SET watched=?, watched_at=?, updated_at=?"
                  " WHERE show_id=?",
                  (1 if watched else 0, now if watched else 0, now, int(show_id)))
        if watched:
            for i in range(0, len(ids), 400):
                chunk = ids[i:i + 400]
                ph = ",".join("?" for _ in chunk)
                c.execute(f"DELETE FROM playback_progress WHERE kind='episode'"
                          f" AND item_id IN ({ph})", chunk)
    return len(ids)


def has_other_show_under_prefix(prefix: str, library_id=None, show_id=None) -> bool:
    """该目录前缀下是否存在**其它剧**的集/花絮（剧根/包装层判定用）。"""
    p = str(prefix or "").strip("/")
    if not p or not show_id:
        return False
    lib_id = int(library_id or DEFAULT_LIBRARY_ID)
    like = p.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "/%"
    sid = int(show_id)
    with _lock, _conn() as c:
        if c.execute("SELECT 1 FROM tv_episodes WHERE library_id=? AND show_id<>?"
                     " AND file_path LIKE ? ESCAPE '\\' LIMIT 1",
                     (lib_id, sid, like)).fetchone():
            return True
        if c.execute("SELECT 1 FROM extras WHERE library_id=? AND show_id IS NOT NULL"
                     " AND show_id<>? AND file_path LIKE ? ESCAPE '\\' LIMIT 1",
                     (lib_id, sid, like)).fetchone():
            return True
    return False


def episode_version(file_path) -> int:
    """集文件版本号：`剧名-V2-S01E01-…`（版本前缀）/ `…-V2`（旧后缀）；无标记=1。"""
    name = os.path.splitext(os.path.basename(
        str(file_path or "").replace("\\", "/")))[0]
    m = re.search(r"-V(\d+)(?:-|$)", name, re.I)
    try:
        v = int(m.group(1)) if m else 1
    except (TypeError, ValueError):
        v = 1
    return v if v >= 1 else 1


def _last_episode(row: dict) -> int:
    return max(int(row["episode"]), int(row.get("episode_end") or 0))


def episode_neighbors(episode_id: int) -> tuple[dict | None, dict | None]:
    """Neighbors stay in the same version and advance beyond the current file's coverage."""
    ep = get_episode(episode_id)
    if not ep:
        return None, None
    ver = episode_version(ep.get("file_path"))
    start = (int(ep["season"]), int(ep["episode"]))
    rows = [row for row in list_episodes(int(ep["show_id"]))
            if episode_version(row.get("file_path")) == ver]

    def end(row):
        return int(row["season"]), _last_episode(row)

    previous = max((row for row in rows if end(row) < start), key=end, default=None)
    return previous, _following_in_version(ep, rows)


def _following_in_version(current: dict, rows: list[dict]) -> dict | None:
    season = int(current["season"])
    last = _last_episode(current)

    def order(row):
        sn, first = int(row["season"]), int(row["episode"])
        # For the same next episode a playable compilation beats a missing single.
        # When both exist, start at that episode without replaying a shared prefix.
        return (sn, max(first, last + 1) if sn == season else first, bool(row.get("missing")),
                sn == season and first <= last)

    candidates = (row for row in rows if (int(row["season"]), _last_episode(row)) > (season, last))
    return min(candidates, key=order, default=None)


def episode_after(episode_id: int) -> dict | None:
    return episode_neighbors(episode_id)[1]


def _next_unwatched(rows: list[dict]) -> dict | None:
    rows = [row for row in rows if not row.get('missing')]

    def finished(e):
        return bool(e.get("watched")) or is_playback_complete(e.get("_pos"), e.get("_dur"))

    def start(e):
        return int(e["season"]), int(e["episode"])

    viewed = [e for e in rows if finished(e)]
    # Merge watched ranges so separate completed files can cover one compilation.
    covered = {}

    def edition(e):
        return int(e["season"]), episode_version(e.get("file_path"))

    for e in sorted(viewed, key=start):
        ranges = covered.setdefault(edition(e), [])
        first, last = int(e["episode"]), _last_episode(e)
        if ranges and first <= ranges[-1][1] + 1:
            ranges[-1] = (ranges[-1][0], max(last, ranges[-1][1]))
        else:
            ranges.append((first, last))
    def fully_covered(e):
        first, last = int(e["episode"]), _last_episode(e)
        return any(lo <= first and last <= hi for lo, hi in covered.get(edition(e), ()))

    remaining = [e for e in rows if not finished(e) and not fully_covered(e)]
    partial = [e for e in remaining if float(e.get("_pos") or 0) >= 15]
    if partial:
        return max(partial, key=lambda e: int(e.get("_played") or 0))
    if viewed:
        anchor = viewed[-1]
        ver = episode_version(anchor.get("file_path"))
        following = _following_in_version(anchor, [e for e in remaining if episode_version(e.get("file_path")) == ver])
        if following is not None:
            return following
    return remaining[0] if remaining else None


def next_episode(show_id: int) -> dict | None:
    """下一集（Plex 式）：① 有未看完断点的最近一集 → ② 最后看完的下一集
    → ③ 第一条未看。全部看完返回 None。"""
    with _lock, _conn() as c:
        rows = [dict(r) for r in c.execute(
            "SELECT e.*, p.position AS _pos, p.duration AS _dur,"
            " p.updated_at AS _played FROM tv_episodes e"
            " LEFT JOIN playback_progress p ON p.kind='episode' AND p.item_id=e.id"
            " WHERE e.show_id=? ORDER BY e.season, e.episode, e.id",
            (int(show_id),))]
    return _next_unwatched(rows)


def upsert_show(library_id: int, title: str, year: int | None = None,
                sort_title: str = "", hints: dict | None = None) -> int:
    """按 (library_id, title, year) 幂等建剧；hints 可带 tmdb/tvdb/imdb 目录提示。
    已存在时只刷新 sort_title/updated_at（不覆盖标题/年份等元数据）。"""
    lib_id = int(library_id or DEFAULT_LIBRARY_ID)
    title = " ".join(str(title or "").split())
    now = int(time.time())
    hints = hints or {}
    with _lock, _conn() as c:
        row = c.execute(
            "SELECT id FROM tv_shows WHERE library_id=? AND title=?"
            " AND COALESCE(year,0)=COALESCE(?,0)", (lib_id, title, year)).fetchone()
        if row:
            c.execute("UPDATE tv_shows SET sort_title=?, updated_at=? WHERE id=?",
                      (sort_title or title, now, int(row["id"])))
            return int(row["id"])
        tmdb_id = None
        if hints.get("tmdb"):
            try:
                tmdb_id = int(hints["tmdb"])
            except (TypeError, ValueError):
                tmdb_id = None
        tvdb_id = None
        if hints.get("tvdb"):
            try:
                tvdb_id = int(hints["tvdb"])
            except (TypeError, ValueError):
                tvdb_id = None
        match_source = "hint" if (tmdb_id or tvdb_id or hints.get("imdb")) else ""
        cur = c.execute(
            "INSERT INTO tv_shows(library_id, title, sort_title, year, tmdb_id, tvdb_id,"
            " imdb_id, match_source, title_auto, added_at, updated_at)"
            " VALUES(?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)",
            (lib_id, title, sort_title or title, year, tmdb_id, tvdb_id,
             str(hints.get("imdb") or ""), match_source, now, now))
        return int(cur.lastrowid)


def upsert_season(show_id: int, library_id: int, season: int, name: str = "",
                  overview: str = "", air_date: str = "", poster_path: str = "",
                  episode_count: int = 0, tmdb_season_id: int | None = None,
                  cast_json: str | None = None) -> int:
    """季元数据幂等写（T2 刮削用；空值不覆盖已有非空值）。

    `cast_json` 为本季常驻阵容 JSON（`tv_match.tv_season_credits` 形态）：
    非 None 即覆盖（`"[]"` 表示有数据但无常驻），None 保持旧值（离线/缺席）。"""
    lib_id = int(library_id or DEFAULT_LIBRARY_ID)
    now = int(time.time())
    with _lock, _conn() as c:
        row = c.execute("SELECT id FROM tv_seasons WHERE show_id=? AND season=?",
                        (int(show_id), int(season))).fetchone()
        if row:
            c.execute(
                "UPDATE tv_seasons SET name=CASE WHEN COALESCE(name,'')='' THEN ? ELSE name END,"
                " overview=CASE WHEN COALESCE(overview,'')='' THEN ? ELSE overview END,"
                " air_date=CASE WHEN COALESCE(air_date,'')='' THEN ? ELSE air_date END,"
                " poster_path=CASE WHEN COALESCE(poster_path,'')='' THEN ? ELSE poster_path END,"
                " episode_count=MAX(episode_count, ?), tmdb_season_id=COALESCE(?, tmdb_season_id),"
                ' "cast"=COALESCE(?, "cast"),'
                " updated_at=? WHERE id=?",
                (name or "", overview or "", air_date or "", poster_path or "",
                 int(episode_count or 0), tmdb_season_id, cast_json, now, int(row["id"])))
            return int(row["id"])
        cur = c.execute(
            "INSERT INTO tv_seasons(show_id, library_id, season, name, overview, air_date,"
            ' poster_path, episode_count, tmdb_season_id, "cast", updated_at)'
            " VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (int(show_id), lib_id, int(season), name or "", overview or "", air_date or "",
             poster_path or "", int(episode_count or 0), tmdb_season_id,
             cast_json if cast_json is not None else "[]", now))
        return int(cur.lastrowid)


def upsert_episode(show_id: int, library_id: int, file_path: str,
                   season: int, episode: int, title: str = "",
                   episode_end: int = 0, absolute_number: int | None = None) -> int:
    """集幂等写（file_path 唯一）。重扫只改归属/季集/区间；已刮削元数据不被覆盖。"""
    lib_id = int(library_id or DEFAULT_LIBRARY_ID)
    now = int(time.time())
    with _lock, _conn() as c:
        c.execute("BEGIN IMMEDIATE")
        row = c.execute("SELECT id, title, show_id FROM tv_episodes"
                        " WHERE library_id=? AND file_path=?",
                        (lib_id, file_path)).fetchone()
        if row:
            changed_owner = row["show_id"] != int(show_id)
            if changed_owner:
                from ..viewing import (merge_show_restrictions, policy_metadata,
                                       recompute_show_classification, invalidate_content_access)
                source = c.execute("SELECT * FROM main.tv_shows WHERE id=?", (row["show_id"],)).fetchone()
                merge_show_restrictions(c, int(show_id), [source])
                empty = policy_metadata("episode", {}, {"content_evidence": {}})
                c.execute("UPDATE tv_episodes SET content_evidence=?,children_auto_status=?,children_reason=? WHERE id=?",
                          (empty["content_evidence"], empty["children_auto_status"], empty["children_reason"], row["id"]))
            c.execute(
                "UPDATE tv_episodes SET show_id=?, season=?, episode=?, episode_end=?,"
                " absolute_number=COALESCE(?, absolute_number),"
                " title=CASE WHEN COALESCE(title,'')='' THEN ? ELSE title END,"
                " missing=0, updated_at=? WHERE id=?",
                (int(show_id), int(season), int(episode), int(episode_end or 0),
                 absolute_number, title or "", now, int(row["id"])))
            if changed_owner:
                recompute_show_classification(c, row["show_id"])
                recompute_show_classification(c, int(show_id))
                invalidate_content_access(c)
            return int(row["id"])
        cur = c.execute(
            "INSERT INTO tv_episodes(show_id, library_id, file_path, season, episode,"
            " episode_end, absolute_number, title, added_at, updated_at)"
            " VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (int(show_id), lib_id, file_path, int(season), int(episode),
             int(episode_end or 0), absolute_number, title or "", now, now))
        return int(cur.lastrowid)


_SHOW_JSON_COLS = ("genres", "genre_ids", "tags", "origin_countries",
                   "networks", "created_by")


def _jsonify(d: dict) -> dict:
    """剧行 JSON 列 → Python 列表（NFO/前端直接消费；原始库列是字符串）。"""
    for k in _SHOW_JSON_COLS:
        if k not in d:
            continue
        v = d.get(k)
        if isinstance(v, str):
            try:
                parsed = _json.loads(v or "[]")
            except (TypeError, ValueError):
                parsed = []
            d[k] = parsed if isinstance(parsed, list) else []
    return d


def _show_row(r) -> dict:
    d = _jsonify(dict(r))
    d["episode_count"] = int(d.get("episode_count") or 0)
    d["season_count"] = int(d.get("season_count") or 0)
    d["watched_count"] = int(d.get("watched_count") or 0)
    d["episode_review_count"] = int(d.get("episode_review_count") or 0)
    return d


def parse_season_cast(v) -> list[dict]:
    """tv_seasons.cast JSON → 列表（脏数据/空值返回 []，不抛）。"""
    if isinstance(v, list):
        return [x for x in v if isinstance(x, dict)]
    if not isinstance(v, str) or not v.strip():
        return []
    try:
        parsed = _json.loads(v)
    except (TypeError, ValueError):
        return []
    return [x for x in parsed] if isinstance(parsed, list) else []


def parse_episode_credits(v) -> dict:
    """tv_episodes.episode_credits JSON → {guests, directors}（脏数据返回空骨架）。"""
    empty = {"guests": [], "directors": []}
    if isinstance(v, dict):
        return {"guests": [x for x in v.get("guests", []) if isinstance(x, dict)],
                "directors": [x for x in v.get("directors", []) if isinstance(x, dict)]}
    if not isinstance(v, str) or not v.strip():
        return empty
    try:
        parsed = _json.loads(v)
    except (TypeError, ValueError):
        return empty
    return parse_episode_credits(parsed) if isinstance(parsed, dict) else empty


def _lib_cond(alias: str, library_ids) -> tuple[str, list]:
    """视频库范围条件片段：单个 id 或 id 列表（v18 媒体库聚合）；None=不过滤。"""
    if library_ids is None:
        return "", []
    ids = ([int(x) for x in library_ids]
           if isinstance(library_ids, (list, tuple, set)) else [int(library_ids)])
    if not ids:
        return "1=0", []
    ph = ",".join("?" for _ in ids)
    return f"{alias}.library_id IN ({ph})", ids


# ---- 剧集墙筛选/联想（对齐电影墙：facet 内 OR、跨维度 AND、tags 多选 AND） ----

# TMDB 剧集无豆瓣评分：只有 tmdb + 手工自评
TV_RATING_SOURCES = {"tmdb": "tmdb_rating", "custom": "custom_rating"}
TV_RATING_STEPS = (9, 8, 7, 6)

# 连载状态归一桶（Tmdb 原值杂，前端按桶筛选/展示）
TV_STATUS_CONTINUING = {"Continuing", "Returning Series", "In Production"}
TV_STATUS_ENDED = {"Ended", "Canceled", "Cancelled"}


def tv_status_bucket(status) -> str:
    """TMDB status 原值 → continuing|ended|other（空值归 other）。"""
    s = str(status or "").strip()
    if s in TV_STATUS_CONTINUING:
        return "continuing"
    if s in TV_STATUS_ENDED:
        return "ended"
    return "other"


def _tv_rating_col(source) -> str:
    return TV_RATING_SOURCES.get(str(source or "tmdb").lower(), "tmdb_rating")


def _tv_structured_where(alias: str, genres=None, regions=None,
                         countries=None, years=None, decades=None,
                         tags=None, min_rating=None, rating_source=None,
                         watched=None, status=None) -> tuple[str, tuple]:
    """剧集结构化过滤（语义与电影 `_structured_where` 一致，作用于 tv_shows）。

    `library_ids` 不在此处理（调用方经 `_lib_cond` 拼）。
    `watched=1` = 整剧已看完（有集且无未看集）；`watched=0` = 未看完。
    `status` 接受 continuing/ended/other 桶名（大小写不敏感）。
    无条件返回 ("1=1", ())。
    """
    from ..regions import REGION_UNKNOWN
    conds: list[str] = []
    params: list = []
    gs = _split_multi(genres)
    if gs:
        conds.append("(%s)" % " OR ".join(
            f"EXISTS (SELECT 1 FROM json_each({alias}.genres) je WHERE je.value=?)"
            for _ in gs))
        params.extend(gs)
    rs = _split_multi(regions)
    if rs:
        parts = []
        known = [r for r in rs if r != REGION_UNKNOWN]
        if known:
            parts.append(f"{alias}.region IN (%s)" % ",".join("?" * len(known)))
            params.extend(known)
        if REGION_UNKNOWN in rs:
            parts.append(f"({alias}.region IS NULL OR {alias}.region='')")
        conds.append("(%s)" % " OR ".join(parts))
    cs = [c.upper() for c in _split_multi(countries)]
    if cs:
        parts = []
        known = [c for c in cs if c not in (REGION_UNKNOWN, "")]
        if known:
            parts.append(f"{alias}.origin_country IN (%s)" % ",".join("?" * len(known)))
            params.extend(known)
            parts.append(
                "EXISTS (SELECT 1 FROM json_each(%s.origin_countries) je"
                " WHERE je.value IN (%s))"
                % (alias, ",".join("?" * len(known))))
            params.extend(known)
        if REGION_UNKNOWN in cs or "" in _split_multi(countries):
            parts.append(f"({alias}.origin_country IS NULL OR {alias}.origin_country='')")
        conds.append("(%s)" % " OR ".join(parts))
    ys = _split_ints(years)
    if ys:
        conds.append(f"{alias}.year IN (%s)" % ",".join("?" * len(ys)))
        params.extend(ys)
    ds = _split_ints(decades)
    if ds:
        parts = []
        for d in ds:
            parts.append(f"({alias}.year>=? AND {alias}.year<=?)")
            params.extend([d, d + 9])
        conds.append("(%s)" % " OR ".join(parts))
    for t in _split_multi(tags):  # 标签多选为 AND（逐个收窄）
        conds.append(
            f"EXISTS (SELECT 1 FROM json_each({alias}.tags) je WHERE je.value=?)")
        params.append(t)
    if min_rating is not None:
        try:
            conds.append(f"({alias}.{_tv_rating_col(rating_source)}>=?)")
            params.append(float(min_rating))
        except (TypeError, ValueError):
            pass
    if watched is not None:
        try:
            w = int(watched)
        except (TypeError, ValueError):
            w = None
        if w == 1:
            conds.append(
                f"(EXISTS (SELECT 1 FROM tv_episodes e WHERE e.show_id={alias}.id)"
                f" AND NOT EXISTS (SELECT 1 FROM tv_episodes e WHERE e.show_id={alias}.id"
                " AND COALESCE(e.watched,0)=0))")
        elif w == 0:
            conds.append(
                f"((NOT EXISTS (SELECT 1 FROM tv_episodes e WHERE e.show_id={alias}.id))"
                f" OR EXISTS (SELECT 1 FROM tv_episodes e WHERE e.show_id={alias}.id"
                " AND COALESCE(e.watched,0)=0))")
    sts = {str(s or "").strip().lower() for s in _split_multi(status)}
    sts.discard("")
    if sts:
        parts = []
        if "continuing" in sts:
            ph = ",".join("?" * len(TV_STATUS_CONTINUING))
            parts.append(f"{alias}.status IN ({ph})")
            params.extend(sorted(TV_STATUS_CONTINUING))
        if "ended" in sts:
            ph = ",".join("?" * len(TV_STATUS_ENDED))
            parts.append(f"{alias}.status IN ({ph})")
            params.extend(sorted(TV_STATUS_ENDED))
        if "other" in sts:
            all_known = sorted(TV_STATUS_CONTINUING | TV_STATUS_ENDED)
            ph = ",".join("?" * len(all_known))
            parts.append(f"({alias}.status IS NULL OR {alias}.status=''"
                         f" OR {alias}.status NOT IN ({ph}))")
            params.extend(all_known)
        if parts:
            conds.append("(%s)" % " OR ".join(parts))
    if not conds:
        return "1=1", ()
    return " AND ".join(f"({x})" for x in conds), tuple(params)


_TV_SORT_COLS = {"added": "s.added_at", "updated": "s.updated_at",
                 "year": "s.year", "title": "s.sort_title", "rating": None}


def _tv_order_clause(sort, order, rating_source) -> str:
    """剧集墙 ORDER BY：sort=None 保持历史默认（sort_title）；否则白名单排序，
    NULL/缺失沉底 + id 兜底（翻页稳定）。"""
    if sort is None and order is None:
        return "ORDER BY s.sort_title, s.year IS NULL, s.year, s.id"
    key, direction = normalize_sort(sort, order)
    col = _TV_SORT_COLS[key]
    if col is None:
        col = f"s.{_tv_rating_col(rating_source)}"
    return f"ORDER BY ({col} IS NULL), {col} {direction}, s.id DESC"


def get_tv_facets(library_ids=None) -> dict:
    """剧集动态分类计数（全库口径，不随筛选变化，只返 count>0 项）。

    `watched` 按整剧口径：有集且无未看集 = 已看完，其余 = 未看完。
    `status` 按 `tv_status_bucket` 三桶计数。`ratings` 只有 tmdb/custom。
    """
    from collections import Counter
    from ..regions import REGION_ORDER, REGION_UNKNOWN, country_name
    cond, params = _lib_cond("s", library_ids)
    where = (" WHERE " + cond) if cond else ""
    with _lock, _conn() as c:
        rows = c.execute(
            "SELECT s.genres, s.tags, s.region, s.origin_country,"
            " s.origin_countries, s.year, s.tmdb_rating, s.custom_rating,"
            " s.status, COUNT(e.id) AS _eps, COALESCE(SUM(e.watched),0) AS _ew"
            " FROM tv_shows s LEFT JOIN tv_episodes e ON e.show_id=s.id"
            + where + " GROUP BY s.id", params).fetchall()
    gc, rc, yc, dc, tc, ic, cc, sc, stc = (Counter() for _ in range(9))
    wc = Counter()
    for r in rows:
        d = _jsonify({"genres": r["genres"], "tags": r["tags"],
                      "origin_countries": r["origin_countries"]})
        eps = int(r["_eps"] or 0)
        ew = int(r["_ew"] or 0)
        wc[1 if (eps > 0 and ew == eps) else 0] += 1
        for g in d.get("genres") or []:
            gc[g] += 1
        reg = r["region"] or REGION_UNKNOWN
        rc[reg] += 1
        codes = d.get("origin_countries") or []
        primary = r["origin_country"] or (codes[0] if codes else "")
        cc[primary or REGION_UNKNOWN] += 1
        involved = set(codes) | ({primary} if primary else set())
        for code in involved or {REGION_UNKNOWN}:
            ic[code] += 1
        y = r["year"]
        if isinstance(y, int):
            yc[y] += 1
            dc[(y // 10) * 10] += 1
        for src in TV_RATING_SOURCES:
            v = r["tmdb_rating"] if src == "tmdb" else r["custom_rating"]
            if isinstance(v, (int, float)) and v > 0:
                for step in TV_RATING_STEPS:
                    if v >= step:
                        sc[(src, step)] += 1
        for t in d.get("tags") or []:
            tc[t] += 1
        stc[tv_status_bucket(r["status"])] += 1
    order = {v: i for i, v in enumerate(REGION_ORDER)}
    return {
        "genres": [{"value": k, "count": v} for k, v in gc.most_common()],
        "regions": sorted(({"value": k, "count": v} for k, v in rc.items()),
                          key=lambda x: (order.get(x["value"], 99), -x["count"])),
        "countries": [{"code": ("" if k == REGION_UNKNOWN else k),
                       "name": (REGION_UNKNOWN if k == REGION_UNKNOWN else country_name(k)),
                       "count": v} for k, v in ic.most_common()],
        "primary_countries": [{"code": ("" if k == REGION_UNKNOWN else k),
                       "name": (REGION_UNKNOWN if k == REGION_UNKNOWN else country_name(k)),
                       "count": v} for k, v in cc.most_common()],
        "years": [{"value": k, "count": v} for k, v in sorted(yc.items(), reverse=True)],
        "decades": [{"value": k, "count": v} for k, v in sorted(dc.items(), reverse=True)],
        "tags": [{"value": k, "count": v} for k, v in tc.most_common()],
        "watched": {"watched": wc.get(1, 0), "unwatched": wc.get(0, 0)},
        "status": [{"value": k, "count": v}
                   for k, v in sorted(stc.items(), key=lambda kv: -kv[1])],
        "ratings": {src: [{"min": s, "count": sc.get((src, s), 0)} for s in TV_RATING_STEPS]
                    for src in TV_RATING_SOURCES},
    }


def suggest_tv_shows(q: str, limit: int = 8, library_ids=None) -> list[dict]:
    """剧集搜索联想：本地剧名/原名子串匹配，前缀命中优先、年份降序。

    返回 [{id, tmdb_id, title, original_title, year}]。"""
    toks = _query_terms(q)
    if not toks:
        return []
    limit = max(1, min(int(limit or 8), 20))
    conds, params = [], []
    for t in toks:
        p = f"%{_like_esc(t)}%"
        conds.append("(s.title LIKE ? ESCAPE '\\' OR s.original_title LIKE ? ESCAPE '\\')")
        params.extend([p, p])
    cond, cparams = _lib_cond("s", library_ids)
    if cond:
        conds.append(cond)
        params.extend(cparams)
    where = " AND ".join(f"({x})" for x in conds)
    prefix = f"{_like_esc(toks[0])}%"
    with _lock, _conn() as c:
        rows = c.execute(
            "SELECT s.id, s.tmdb_id, s.title, s.original_title, s.year,"
            " MIN(CASE WHEN s.title LIKE ? ESCAPE '\\' THEN 0 ELSE 1 END) AS _pref"
            " FROM tv_shows s WHERE " + where +
            " GROUP BY s.id ORDER BY _pref, s.year DESC, s.id LIMIT ?",
            (prefix, *params, limit)).fetchall()
        return [{"id": r["id"], "tmdb_id": r["tmdb_id"], "title": r["title"],
                 "original_title": r["original_title"], "year": r["year"]}
                for r in rows]


def suggest_tv_people(q: str, limit: int = 5, library_ids=None) -> list[dict]:
    """剧集演员联想：剧集无 movie_person 式 join 表（演职员只存
    `tv_shows.person_names` 反范式串），按库内剧名下人名聚合计数。

    返回 [{name, count}]（无 tmdb_id；前端点击回填人名搜索，不跳人物页）。"""
    toks = _query_terms(q)
    if not toks:
        return []
    limit = max(1, min(int(limit or 5), 20))
    conds, params = [], []
    for t in toks:
        p = f"%{_like_esc(t)}%"
        conds.append("s.person_names LIKE ? ESCAPE '\\'")
        params.append(p)
    cond, cparams = _lib_cond("s", library_ids)
    if cond:
        conds.append(cond)
        params.extend(cparams)
    where = " AND ".join(f"({x})" for x in conds)
    with _lock, _conn() as c:
        rows = c.execute(
            "SELECT s.person_names FROM tv_shows s WHERE " + where
            + " LIMIT 500", params).fetchall()
    from collections import Counter
    cc: Counter = Counter()
    lowers = [t.casefold() for t in toks]
    for r in rows:
        for name in str(r["person_names"] or "").split(","):
            nm = " ".join(name.split())
            if not nm:
                continue
            fold = nm.casefold()
            if all(t in fold for t in lowers):
                cc[nm] += 1
    return [{"name": n, "count": c} for n, c in
            sorted(cc.items(), key=lambda kv: (-kv[1], kv[0]))[:limit]]


def _pending_show_sql(alias: str) -> str:
    """待处理剧条件：未匹配（无 tmdb_id）或待确认（剧级/集级 needs_review）。
    alias 为 tv_shows 的表别名（list_shows 用 s，count_shows 用 tv_shows）。"""
    return (f"({alias}.tmdb_id IS NULL OR {alias}.needs_review=1 OR EXISTS ("
            f"SELECT 1 FROM tv_episodes e2 WHERE e2.show_id={alias}.id"
            " AND e2.needs_review=1))")


def list_shows(library_ids=None, q: str = "", limit: int = 500,
               offset: int = 0, *, genres=None, regions=None,
               countries=None, years=None, decades=None, tags=None,
               min_rating=None, rating_source=None, watched=None,
               status=None, pending=None, sort=None, order=None) -> list[dict]:
    """剧集列表（海报墙）：库范围 + 本地搜索 + 结构化筛选 + 排序。

    过滤语义与电影墙一致：facet 内 OR、跨维度 AND、tags 多选 AND、
    min_rating 单阈值（>=）；`status` 为连载状态桶
   （continuing/ended/other，见 `tv_status_bucket`）；`watched=1` 为整剧
    已看完（有集且无未看集），`watched=0` 为未看完。
    `pending=1` 只返回待处理剧（未匹配/剧级待确认/有未匹配集），行上带
    `episode_review_count`（未匹配集数）。
    `sort=None` 时保持历史默认（sort_title）排序；传 sort 后走白名单排序。
    """
    where, params = [], []
    cond, cparams = _lib_cond("s", library_ids)
    if cond:
        where.append(cond)
        params.extend(cparams)
    if pending:
        where.append(_pending_show_sql("s"))
    fwhere, fparams = _tv_structured_where(
        "s", genres=genres, regions=regions, countries=countries,
        years=years, decades=decades, tags=tags, min_rating=min_rating,
        rating_source=rating_source, watched=watched, status=status)
    if fwhere != "1=1":
        where.append(fwhere)
        params.extend(fparams)
    if (q or "").strip():
        toks = _query_terms(q)
        if toks:
            # 词级 AND：标题/原名/演职员（person_names 含前 10 演员 + 创作者）
            for t in toks:
                p = f"%{_like_esc(t)}%"
                where.append("(s.title LIKE ? ESCAPE '\\'"
                             " OR s.original_title LIKE ? ESCAPE '\\'"
                             " OR s.person_names LIKE ? ESCAPE '\\')")
                params.extend([p, p, p])
        else:
            term = f"%{_like_esc(q.strip())}%"
            where.append("(s.title LIKE ? ESCAPE '\\'"
                         " OR s.original_title LIKE ? ESCAPE '\\'"
                         " OR s.person_names LIKE ? ESCAPE '\\')")
            params.extend([term, term, term])
    wsql = (" WHERE " + " AND ".join(where)) if where else ""
    limit = max(1, min(int(limit or 500), 2000))
    offset = max(0, int(offset or 0))
    order_sql = _tv_order_clause(sort, order, rating_source)
    with _lock, _conn() as c:
        # 已看、待处理等筛选仍在分页前判断，只汇总本页剧集的分季和观看计数。
        rows = c.execute(
            f"WITH page AS (SELECT s.id FROM tv_shows s{wsql} {order_sql} LIMIT ? OFFSET ?)"
            " SELECT s.*, COUNT(e.id) AS episode_count,"
            " COUNT(DISTINCT e.season) AS season_count,"
            " COALESCE(SUM(e.watched), 0) AS watched_count,"
            " COALESCE(SUM(e.needs_review), 0) AS episode_review_count"
            " FROM page CROSS JOIN tv_shows s ON s.id=page.id"
            " LEFT JOIN tv_episodes e ON e.show_id=s.id"
            f" GROUP BY s.id {order_sql}", (*params, limit, offset)).fetchall()
        return _attach_media_libraries(c, [_show_row(r) for r in rows])


def count_shows(library_ids=None, q: str = "", *, genres=None,
                regions=None, countries=None, years=None, decades=None,
                tags=None, min_rating=None, rating_source=None,
                watched=None, status=None, pending=None) -> int:
    """按同样过滤口径计剧数（分页 total 用；无过滤时退化为旧行为）。"""
    where, params = [], []
    cond, cparams = _lib_cond("tv_shows", library_ids)
    if cond:
        where.append(cond)
        params.extend(cparams)
    if pending:
        where.append(_pending_show_sql("tv_shows"))
    fwhere, fparams = _tv_structured_where(
        "tv_shows", genres=genres, regions=regions, countries=countries,
        years=years, decades=decades, tags=tags, min_rating=min_rating,
        rating_source=rating_source, watched=watched, status=status)
    if fwhere != "1=1":
        where.append(fwhere)
        params.extend(fparams)
    if (q or "").strip():
        toks = _query_terms(q)
        if toks:
            for t in toks:
                p = f"%{_like_esc(t)}%"
                where.append("(tv_shows.title LIKE ? ESCAPE '\\'"
                             " OR tv_shows.original_title LIKE ? ESCAPE '\\'"
                             " OR tv_shows.person_names LIKE ? ESCAPE '\\')")
                params.extend([p, p, p])
        else:
            term = f"%{_like_esc(q.strip())}%"
            where.append("(tv_shows.title LIKE ? ESCAPE '\\'"
                         " OR tv_shows.original_title LIKE ? ESCAPE '\\'"
                         " OR tv_shows.person_names LIKE ? ESCAPE '\\')")
            params.extend([term, term, term])
    wsql = (" WHERE " + " AND ".join(where)) if where else ""
    with _lock, _conn() as c:
        return int(c.execute("SELECT COUNT(*) FROM tv_shows" + wsql,
                             params).fetchone()[0])


def count_episodes(library_ids=None) -> int:
    cond, params = _lib_cond("tv_episodes", library_ids)
    where = (" WHERE " + cond) if cond else ""
    with _lock, _conn() as c:
        return int(c.execute("SELECT COUNT(*) FROM tv_episodes" + where,
                             params).fetchone()[0])


def get_show(show_id: int) -> dict | None:
    with _lock, _conn() as c:
        row = c.execute("SELECT * FROM tv_shows WHERE id=?", (int(show_id),)).fetchone()
        if not row:
            return None
        d = _jsonify(dict(row))
        eps = c.execute(
            "SELECT * FROM tv_episodes WHERE show_id=?"
            " ORDER BY season, episode, file_path", (int(show_id),)).fetchall()
        d["episodes"] = [dict(r) for r in eps]
        d["episode_count"] = len(d["episodes"])
        counts: dict[int, int] = {}
        for e in d["episodes"]:
            s = int(e.get("season") or 0)
            counts[s] = counts.get(s, 0) + 1
        meta: dict[int, dict] = {}
        for r in c.execute("SELECT * FROM tv_seasons WHERE show_id=?", (int(show_id),)):
            meta[int(r["season"])] = dict(r)
        seasons = []
        for s in sorted(set(counts) | set(meta)):
            m = meta.get(s, {})
            seasons.append({
                "season": s,
                "episode_count": counts.get(s, int(m.get("episode_count") or 0)),
                "name": m.get("name") or "",
                "overview": m.get("overview") or "",
                "air_date": m.get("air_date") or "",
                "poster_path": m.get("poster_path") or "",
                "cast": parse_season_cast(m.get("cast")),
            })
        d["seasons"] = seasons
        d["season_count"] = len(seasons)
        return d


def list_seasons(show_id: int) -> list[dict]:
    """季元数据行（轻量，不含集；cast 已解析为列表）。"""
    with _lock, _conn() as c:
        rows = c.execute("SELECT * FROM tv_seasons WHERE show_id=? ORDER BY season",
                         (int(show_id),)).fetchall()
    out = []
    for r in rows:
        d = dict(r)
        d["cast"] = parse_season_cast(d.get("cast"))
        out.append(d)
    return out


def get_season(show_id: int, season: int) -> dict | None:
    """单季元数据行（含解析后 cast；无行返回 None，调用方可用集列表合成）。"""
    with _lock, _conn() as c:
        row = c.execute("SELECT * FROM tv_seasons WHERE show_id=? AND season=?",
                        (int(show_id), int(season))).fetchone()
        if not row:
            return None
        d = dict(row)
        d["cast"] = parse_season_cast(d.get("cast"))
        return d


def season_versions(show_id: int, season: int) -> list[dict]:
    with _lock, _conn() as c:
        rows = c.execute("SELECT file_path, episode, episode_end FROM tv_episodes"
                         " WHERE show_id=? AND season=?", (int(show_id), int(season))).fetchall()
    groups = {}
    for row in rows:
        ver = episode_version(row["file_path"])
        group = groups.setdefault(ver, {"version": ver, "count": 0, "numbers": set()})
        group["count"] += 1
        first = int(row["episode"])
        group["numbers"].update(range(first, max(first, int(row["episode_end"] or 0)) + 1))
    return [{"version": v, "count": g["count"], "distinct": len(g["numbers"])}
            for v, g in sorted(groups.items())]


def list_season_episodes(show_id: int, season: int,
                          offset: int = 0, limit: int | None = None,
                          version: int | None = None) -> list[dict]:
    sql = ("SELECT * FROM tv_episodes WHERE show_id=? AND season=?"
           " ORDER BY episode, episode_end, file_path")
    params: list = [int(show_id), int(season)]
    if limit is not None and version is None:
        sql += " LIMIT ? OFFSET ?"
        params += [max(1, min(int(limit), 500)), max(0, int(offset))]
    with _lock, _conn() as c:
        rows = [dict(r) for r in c.execute(sql, params).fetchall()]
    if version is not None:
        rows = [r for r in rows if episode_version(r.get("file_path")) == int(version)]
        if limit is not None:
            rows = rows[max(0, offset):max(0, offset) + max(1, min(int(limit), 500))]
    return rows


def count_season_episodes(show_id: int, season: int) -> int:
    """某季集总数（分页 total 用，不拉行）。"""
    with _lock, _conn() as c:
        row = c.execute("SELECT COUNT(*) FROM tv_episodes WHERE show_id=? AND season=?",
                        (int(show_id), int(season))).fetchone()
        return int(row[0] or 0) if row else 0


def count_season_watched(show_id: int, season: int) -> int:
    """某季已看数（分页后表头总数仍按全季算）。"""
    with _lock, _conn() as c:
        row = c.execute("SELECT COUNT(*) FROM tv_episodes"
                        " WHERE show_id=? AND season=? AND watched!=0",
                        (int(show_id), int(season))).fetchone()
        return int(row[0] or 0) if row else 0


def count_show_episodes(show_id: int) -> int:
    """整剧集总数（剧详情瘦身后不再拉全量 episodes 行）。"""
    with _lock, _conn() as c:
        row = c.execute("SELECT COUNT(*) FROM tv_episodes WHERE show_id=?",
                        (int(show_id),)).fetchone()
        return int(row[0] or 0) if row else 0


def count_show_watched(show_id: int) -> int:
    """整剧已看数。"""
    with _lock, _conn() as c:
        row = c.execute("SELECT COUNT(*) FROM tv_episodes"
                        " WHERE show_id=? AND watched!=0",
                        (int(show_id),)).fetchone()
        return int(row[0] or 0) if row else 0


def count_show_review(show_id: int) -> int:
    """整剧待确认（needs_review）数。"""
    with _lock, _conn() as c:
        row = c.execute("SELECT COUNT(*) FROM tv_episodes"
                        " WHERE show_id=? AND needs_review!=0",
                        (int(show_id),)).fetchone()
        return int(row[0] or 0) if row else 0


def show_season_stats(show_id: int) -> list[dict]:
    """整剧按季聚合（剧详情季卡墙用，一次轻量查询代替全量 episodes 行）。

    每季返回 {season, total, watched, distinct, versions, has_partial,
    next_episode}：distinct=去重集数（同集多版本只算一集）、versions=版本数、
    has_partial=有未看完断点、next_episode=首个未看集号（供“从X开始”文案）。
    全部来自本地 DB，零远程 I/O。"""
    with _lock, _conn() as c:
        rows = [dict(r) for r in c.execute(
            "SELECT e.season AS season, e.episode AS episode,"
            " e.file_path, e.watched, e.episode_end, e.missing,"
            " p.position AS _pos, p.duration AS _dur, p.updated_at AS _played"
            " FROM tv_episodes e LEFT JOIN playback_progress p"
            " ON p.kind='episode' AND p.item_id=e.id"
            " WHERE e.show_id=? ORDER BY e.season, e.episode, e.id", (int(show_id),))]
    by_season: dict[int, list[dict]] = {}
    for r in rows:
        by_season.setdefault(int(r.get("season") or 0), []).append(r)

    out = []
    for sn in sorted(by_season):
        eps = by_season[sn]
        keys, vers = set(), set()
        watched = 0
        next_item = _next_unwatched(eps)
        for r in eps:
            start_ep = int(r.get("episode") or 0)
            keys.update(range(start_ep, max(start_ep, int(r.get("episode_end") or 0)) + 1))
            vers.add(episode_version(r.get("file_path")))
            if int(r.get("watched") or 0):
                watched += 1
        out.append({"season": sn, "total": len(eps), "watched": watched,
                    "distinct": len(keys), "versions": len(vers),
                    "done": len(eps) > 0 and watched == len(eps),
                    "has_partial": bool(next_item and float(next_item.get("_pos") or 0) >= 15),
                    "next_episode": int(next_item["episode"]) if next_item else None})
    return out


def season_next_episode(show_id: int, season: int, version: int | None = None) -> dict | None:
    """本季下一集（Plex 式季内连播）：① 本季未看完断点的最近一集 →
    ② 本季最后看完的下一集（同版本优先，同集另一版本不算）→ ③ 本季首条未看。
    规则与 `next_episode` 同构，仅作用域限本季。"""
    with _lock, _conn() as c:
        rows = [dict(r) for r in c.execute(
            "SELECT e.*, p.position AS _pos, p.duration AS _dur,"
            " p.updated_at AS _played FROM tv_episodes e"
            " LEFT JOIN playback_progress p ON p.kind='episode' AND p.item_id=e.id"
            " WHERE e.show_id=? AND e.season=? ORDER BY e.episode, e.episode_end, e.file_path",
            (int(show_id), int(season),))]
    if version is not None:
        rows = [e for e in rows if episode_version(e.get("file_path")) == int(version)]
    return _next_unwatched(rows)


def mark_season_watched(show_id: int, season: int, watched: bool = True) -> int:
    """标本季已看/未看（返回受影响集数）；标已看清本季全部集断点。"""
    now = int(time.time())
    with _lock, _conn() as c:
        ids = [int(r["id"]) for r in c.execute(
            "SELECT id FROM tv_episodes WHERE show_id=? AND season=?",
            (int(show_id), int(season),))]
        if not ids:
            return 0
        c.execute("UPDATE tv_episodes SET watched=?, watched_at=?, updated_at=?"
                  " WHERE show_id=? AND season=?",
                  (1 if watched else 0, now if watched else 0, now,
                   int(show_id), int(season)))
        if watched:
            for i in range(0, len(ids), 400):
                chunk = ids[i:i + 400]
                ph = ",".join("?" for _ in chunk)
                c.execute("DELETE FROM playback_progress WHERE kind='episode'"
                          f" AND item_id IN ({ph})", chunk)
    return len(ids)


def similar_shows(show_id: int, limit: int = 12) -> list[dict]:
    """库中类似剧集（详情页"相关节目"，纯本地不触网，对标电影 similar）。

    信号：同电视网 +30 / 同类型 +12·个 / 同主创 +15·个 / 同主演 +6·个 /
    同产地大区 +8 / 同主产国 +6 / 年份±3 +4。门槛 = 至少命中一个内容信号
    （电视网/类型/主创/主演）且总分 ≥15；返回含 `reason`（命中信号文案）。"""
    me = get_show_meta(show_id)
    if not me:
        return []
    me_genres = set(me.get("genres") or [])
    me_networks = set(me.get("networks") or [])
    me_cast = {n.strip() for n in str(me.get("person_names") or "").split(",")
               if n.strip()}
    me_creators = {str(c.get("name") or "").strip()
                   for c in (me.get("created_by") or []) if c.get("name")}
    try:
        me_year = int(me.get("year") or 0)
    except (TypeError, ValueError):
        me_year = 0
    try:
        lim = max(1, min(int(limit or 12), 30))
    except (TypeError, ValueError):
        lim = 12
    with _lock, _conn() as c:
        rows = c.execute(
            "SELECT s.*, l.name AS library_name, l.media_library_id,"
            " m.name AS media_name, m.name AS media_library_name, COUNT(e.id) AS episode_count,"
            " COUNT(DISTINCT e.season) AS season_count,"
            " COALESCE(SUM(e.watched), 0) AS watched_count"
            " FROM tv_shows s JOIN libraries l ON l.id=s.library_id"
            " JOIN media_libraries m ON m.id=l.media_library_id"
            " LEFT JOIN tv_episodes e ON e.show_id=s.id"
            " WHERE s.id<>? GROUP BY s.id LIMIT 1001",
            (int(show_id),)).fetchall()
    scored = []
    for r in rows:
        d = _jsonify(dict(r))
        score, reasons, signal = 0, [], False
        shared_net = me_networks & set(d.get("networks") or [])
        if shared_net:
            score += 30
            signal = True
            reasons.append("同电视网 " + sorted(shared_net)[0])
        shared_g = me_genres & set(d.get("genres") or [])
        if shared_g:
            score += 12 * len(shared_g)
            signal = True
            reasons.append("同类型 " + sorted(shared_g)[0])
        cand_creators = {str(x.get("name") or "").strip()
                         for x in (d.get("created_by") or []) if x.get("name")}
        shared_cr = me_creators & cand_creators
        if shared_cr:
            score += 15 * min(len(shared_cr), 2)
            signal = True
            reasons.append("同主创 " + sorted(shared_cr)[0])
        cand_cast = {n.strip() for n in str(d.get("person_names") or "").split(",")
                     if n.strip()}
        shared_cast = me_cast & cand_cast
        if shared_cast:
            score += 6 * min(len(shared_cast), 5)
            signal = True
            reasons.append("同主演 " + sorted(shared_cast)[0])
        if me.get("region") and d.get("region") == me.get("region"):
            score += 8
        if me.get("origin_country") and d.get("origin_country") == me.get("origin_country"):
            score += 6
        try:
            y = int(d.get("year") or 0)
        except (TypeError, ValueError):
            y = 0
        if me_year and y and abs(y - me_year) <= 3:
            score += 4
        if not signal or score < 15:
            continue
        out = _show_row(r)
        out["score"] = score
        out["reason"] = " · ".join(reasons[:2])
        scored.append(out)
    scored.sort(key=lambda x: (-x["score"], x.get("title") or ""))
    return scored[:lim]


def _norm_cast_entry(c: dict, guest: bool = False) -> dict:
    """演职单条归一（P1，与 routers.tv._norm_tv_person 同契约）：
    补 tmdb_id/character_name/avatar 别名，guest 透传。"""
    try:
        pid = int(c.get("id") or c.get("tmdb_id") or 0)
    except (TypeError, ValueError):
        pid = 0
    character = str(c.get("character") or c.get("character_name") or "")
    profile = c.get("profile_path") or c.get("avatar") or ""
    out = dict(c)
    out["id"] = pid
    out["tmdb_id"] = pid
    out["name"] = str(c.get("name") or "")
    out["character"] = character
    out["character_name"] = character
    out["profile_path"] = profile
    out["avatar"] = profile
    out["guest"] = bool(guest)
    return out


def _norm_director(d: dict) -> dict:
    """导演单条归一：补 tmdb_id 别名（集 credits 只有 id/name）。"""
    try:
        pid = int(d.get("id") or d.get("tmdb_id") or 0)
    except (TypeError, ValueError):
        pid = 0
    out = dict(d)
    out["id"] = pid
    out["tmdb_id"] = pid
    out["name"] = str(d.get("name") or "")
    return out


def episode_cast(episode_id: int) -> dict:
    """单集演职成品（集详情页用）：本季常驻 + 本集客串去重合并。

    返回 {cast: [归一 {id,tmdb_id,name,character,character_name,
    profile_path,avatar,guest}], directors: [归一 {id,tmdb_id,name}],
    cast_source: 'season'|'aggregate'|'none'}。常驻缺席时回退全剧聚合
    （aggregate），两者皆无为 none。"""
    ep = get_episode(episode_id)
    if not ep:
        return {"cast": [], "directors": [], "cast_source": "none"}
    season_row = get_season(int(ep.get("show_id") or 0), int(ep.get("season") or 0))
    regulars = list((season_row or {}).get("cast") or [])
    source = "season"
    if not regulars:
        show = get_show_meta(int(ep.get("show_id") or 0))
        tid = (show or {}).get("tmdb_id")
        if tid:
            with _lock, _conn() as c:
                row = c.execute("SELECT credits FROM tmdb_cache"
                                " WHERE media_type='tv' AND tmdb_id=?",
                                (int(tid),)).fetchone()
            if row and row["credits"]:
                try:
                    cr = _json.loads(row["credits"])
                except (TypeError, ValueError):
                    cr = {}
                regulars = [x for x in (cr.get("cast") or [])[:10]
                            if isinstance(x, dict) and x.get("name")]
                if regulars:
                    source = "aggregate"
    if not regulars:
        ec = parse_episode_credits(ep.get("episode_credits"))
        return {"cast": [_norm_cast_entry(g, True) for g in ec["guests"]
                         if isinstance(g, dict)],
                "directors": [_norm_director(d) for d in ec["directors"]
                              if isinstance(d, dict)], "cast_source": "none"}
    seen = {int(x.get("id") or 0) for x in regulars if x.get("id")}
    cast = [_norm_cast_entry(x, False) for x in regulars if isinstance(x, dict)]
    ec = parse_episode_credits(ep.get("episode_credits"))
    for g in ec["guests"]:
        if not isinstance(g, dict):
            continue
        try:
            gid = int(g.get("id") or 0)
        except (TypeError, ValueError):
            continue
        if gid and gid in seen:
            continue
        if gid:
            seen.add(gid)
        cast.append(_norm_cast_entry(g, True))
    return {"cast": cast,
            "directors": [_norm_director(d) for d in ec["directors"]
                          if isinstance(d, dict)],
            "cast_source": source}


def list_episode_versions(show_id: int, season: int, episode: int) -> list[dict]:
    """同剧同季同集的全部文件（多版本/多发布）。"""
    with _lock, _conn() as c:
        rows = c.execute(
            "SELECT * FROM tv_episodes WHERE show_id=? AND season=? AND episode=?"
            " ORDER BY file_path", (int(show_id), int(season), int(episode))).fetchall()
    return [dict(r) for r in rows]


def get_show_meta(show_id: int) -> dict | None:
    """仅剧行（不带集），供刮削/刷新等轻量路径用。"""
    with _lock, _conn() as c:
        row = c.execute("SELECT * FROM tv_shows WHERE id=?", (int(show_id),)).fetchone()
        return _jsonify(dict(row)) if row else None


def episode_progress_map(show_id: int) -> dict[int, dict]:
    """整剧集断点映射 {episode_id: progress}（一次查询，避免逐集 N 次）。"""
    with _lock, _conn() as c:
        rows = c.execute(
            "SELECT p.item_id, p.position, p.duration, p.updated_at"
            " FROM playback_progress p JOIN tv_episodes e ON e.id=p.item_id"
            " WHERE p.kind='episode' AND e.show_id=?", (int(show_id),)).fetchall()
    out: dict[int, dict] = {}
    for r in rows:
        pos, dur = float(r["position"] or 0), float(r["duration"] or 0)
        out[int(r["item_id"])] = {
            "position": round(pos, 3), "duration": round(dur, 3),
            "percent": round(min(1.0, pos / dur), 4) if dur > 0 else 0.0,
            "remaining_sec": max(0, int(dur - pos)) if dur > 0 else 0,
            "last_played_at": int(r["updated_at"] or 0),
        }
    return out


def list_episodes(show_id: int) -> list[dict]:
    with _lock, _conn() as c:
        return [dict(r) for r in c.execute(
            "SELECT * FROM tv_episodes WHERE show_id=?"
            " ORDER BY season, episode, file_path", (int(show_id),)).fetchall()]


def _move_scan_state(c, lib_id: int, old: str, new: str) -> None:
    """跟随路径搬移增量状态（否则下次扫描把已移动文件当新文件重解析）。"""
    try:
        c.execute("UPDATE OR IGNORE scan_state SET file_path=?"
                  " WHERE library_id=? AND file_path=?", (new, lib_id, old))
        c.execute("DELETE FROM scan_state WHERE library_id=? AND file_path=?",
                  (lib_id, old))
    except Exception as e:
        logger.debug("scan_state move failed %s -> %s: %s", old, new, e)


def move_tv_paths(library_id, mapping: dict, *, connection=None) -> int:
    """整理工具：批量把集/花絮行路径 old→new（一次事务；id 不变，断点/已看不丢）。

    链式/置换改名（A→B、B→C）下逐条 UPDATE 会互相撞 `(library_id, file_path)`
    UNIQUE → 两阶段更新：先全部改到按行 id 唯一的临时值，再落到终态。"""
    if not mapping:
        return 0
    lib_id = int(library_id or DEFAULT_LIBRARY_ID)
    now = int(time.time())
    n = 0
    with _lock, (nullcontext(connection) if connection is not None else _conn()) as c:
        pairs: list[tuple[str, int, str, str]] = []      # (table, id, old, new)
        for old, new in mapping.items():
            for t in ("tv_episodes", "extras"):
                for r in c.execute(
                        f"SELECT id FROM {t} WHERE library_id=? AND file_path=?",
                        (lib_id, old)):
                    pairs.append((t, int(r["id"]), old, new))
        for t, rid, _old, _new in pairs:
            c.execute(f"UPDATE {t} SET file_path=? WHERE id=?", (f"__move__{t}:{rid}__", rid))
        for t, rid, _old, new in pairs:
            cur = c.execute(f"UPDATE {t} SET file_path=?, updated_at=? WHERE id=?",
                            (new, now, rid))
            n += int(cur.rowcount or 0)
        for old, new in mapping.items():
            _move_scan_state(c, lib_id, old, new)
    return n


def repath_tv_episodes_prefix(library_id, old_dir: str, new_dir: str, *, connection=None) -> int:
    """目录整体改名后批量改集行路径（前缀替换；原路径审计字段 TV 侧无）。"""
    old = os.path.normpath((old_dir or "").strip().strip("/"))
    new = os.path.normpath((new_dir or "").strip().strip("/"))
    if old in ("", ".") or old == new:
        return 0
    like = old.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "/%"
    lib_id = int(library_id)
    with _lock, (nullcontext(connection) if connection is not None else _conn()) as c:
        from .tv_bindings import repath_tv_bindings
        repath_tv_bindings(c, lib_id, old, new)
        rows = [str(r["file_path"]) for r in c.execute(
            "SELECT file_path FROM tv_episodes WHERE library_id=? AND file_path LIKE ?"
            " ESCAPE '\\'", (lib_id, like))]
        cur = c.execute(
            "UPDATE tv_episodes SET file_path = ? || substr(file_path, ?), updated_at=?"
            " WHERE library_id=? AND file_path LIKE ? ESCAPE '\\'",
            (new, len(old) + 1, int(time.time()), lib_id, like))
        for p in rows:
            _move_scan_state(c, lib_id, p, new + p[len(old):])
        return int(cur.rowcount or 0)


# ---- 整理审计（v24）：每次目录整理逐条留痕，支撑「整理历史 / 撤销整理」 ----
# 约定：`from_path → to_path` 就是文件/目录实际移动的方向；撤销 = 反向搬回。

def record_organize_moves(batch_id: str, moves, library_id=None, *, connection=None) -> int:
    """写入一批整理审计（moves: [{show_id,kind,action,from_path,to_path,library_id}]）。"""
    rows = list(moves or [])
    if not rows:
        return 0
    now = int(time.time())
    n = 0
    with _lock, (nullcontext(connection) if connection is not None else _conn()) as c:
        for m in rows:
            c.execute(
                "INSERT INTO organize_moves (library_id, show_id, batch_id, kind,"
                " obj, action, from_path, to_path, object_identity, created_at)"
                " VALUES (?,?,?,?,?,?,?,?,?,?)",
                (int(m.get("library_id") or library_id or DEFAULT_LIBRARY_ID),
                 int(m.get("show_id") or 0), str(batch_id),
                 str(m.get("kind") or "file"), str(m.get("obj") or "file"),
                 str(m.get("action") or ""),
                 str(m["from_path"]), str(m["to_path"]), str(m.get("object_identity") or ""), now))
            n += 1
    return n


def list_organize_moves(batch_id=None, library_id=None, include_undone=False,
                        limit: int = 5000) -> list[dict]:
    q = "SELECT * FROM organize_moves WHERE 1=1"
    args: list = []
    if batch_id:
        q += " AND batch_id=?"
        args.append(str(batch_id))
    if library_id is not None and int(library_id or 0) > 0:
        q += " AND library_id=?"
        args.append(int(library_id))
    if not include_undone:
        q += " AND COALESCE(undone_at,0)=0"
    q += " ORDER BY id LIMIT ?"
    args.append(max(1, min(int(limit), 20000)))
    with _lock, _conn() as c:
        return [dict(r) for r in c.execute(q, args)]


def finish_organize_restore(batch_id, move, *, copied=None):
    """Commit catalogue paths, original audit state and redo evidence together."""
    from .extras import repath_extras_prefix
    lid, src, dst = move["library_id"], move["from"], move["to"]
    with _lock, _conn() as c:
        changed = c.execute(
            "UPDATE organize_moves SET undone_at=? WHERE id=? AND library_id=? AND COALESCE(undone_at,0)=0",
            (int(time.time()), move["move_id"], lid)).rowcount
        if changed != 1:
            raise ValueError("该整理记录已被撤销")
        rebind_copied_organize_identities(lid, copied, connection=c)
        if move["action"] != "restore":
            return
        if move["obj"] == "dir":
            repath_tv_episodes_prefix(lid, src, dst, connection=c)
            repath_extras_prefix(lid, src, dst, connection=c)
        else:
            move_tv_paths(lid, {src: dst}, connection=c)
        record_organize_moves(batch_id, [{**move, "action": "restore", "from_path": src, "to_path": dst}],
                              library_id=lid, connection=c)


def rebind_organize_identity(move_id, before, after):
    """A cross-volume rollback restored the same data with a new physical identity."""
    with _lock, _conn() as c:
        c.execute("UPDATE organize_moves SET object_identity=? WHERE id=? AND object_identity IN ('',?)"
                  " AND COALESCE(undone_at,0)=0", (after, move_id, before))


def rebind_copied_organize_identities(library_id, copies, *, connection=None):
    """Follow verified physical copies of pending files and directories to their new volume."""
    if not copies:
        return
    with _lock, (nullcontext(connection) if connection is not None else _conn()) as c:
        rows = c.execute("SELECT id, object_identity FROM organize_moves WHERE library_id=?"
                         " AND COALESCE(undone_at,0)=0 AND object_identity!=''", (library_id,))
        changes = [(copies[r["object_identity"]], r["id"]) for r in rows if r["object_identity"] in copies]
        c.executemany("UPDATE organize_moves SET object_identity=? WHERE id=?", changes)


def subsequent_directory_moves(library_id: int, after_id: int) -> list[dict]:
    """Physical directory renames, including later undo/redo events outside the selected batch."""
    with _lock, _conn() as c:
        return [dict(r) for r in c.execute(
            'SELECT id, from_path AS "from", to_path AS "to" FROM organize_moves'
            " WHERE library_id=? AND id>? AND obj='dir' AND kind!='rmdir' AND to_path!='' ORDER BY id",
            (library_id, after_id))]


def legacy_restore_evidence(library_id, show_id, path, obj, recorded_at):
    """Old audit records need catalogue ownership plus a recorded size and timestamp."""
    scope = "substr(file_path,1,length(?))=?" if obj == "dir" else "file_path=?"
    paths = (path + "/", path + "/") if obj == "dir" else (path,)
    with _lock, _conn() as c:
        rows = c.execute(
            "WITH owners AS (SELECT file_path,show_id FROM main.tv_episodes WHERE library_id=? AND " + scope
            + " UNION ALL SELECT file_path,show_id FROM main.extras WHERE library_id=? AND " + scope
            + ") SELECT owners.*, s.size, s.mtime FROM owners LEFT JOIN scan_state s"
            " ON s.library_id=? AND s.file_path=owners.file_path AND s.updated_at<=?",
            (library_id, *paths, library_id, *paths, library_id, recorded_at))
        result = []
        for row in rows:
            if row["show_id"] != show_id:
                return []
            if row["size"] is not None and row["mtime"] is not None:
                result.append(dict(row))
        return result


def list_organize_batches(limit: int = 50, *, library_ids=None) -> list[dict]:
    ids = list(library_ids or [])
    if library_ids is not None and not ids:
        return []
    scope = " WHERE library_id IN (" + ",".join("?" for _ in ids) + ")" if ids else ""
    with _lock, _conn() as c:
        rows = c.execute(
            "SELECT batch_id, COUNT(*) AS total,"
            " SUM(CASE WHEN COALESCE(undone_at,0)>0 THEN 1 ELSE 0 END) AS undone,"
            " COUNT(DISTINCT library_id) AS libraries,"
            " MIN(created_at) AS created_at, MAX(created_at) AS updated_at"
            f" FROM organize_moves{scope} GROUP BY batch_id"
            " ORDER BY updated_at DESC, MAX(id) DESC LIMIT ?",
            (*ids, max(1, min(int(limit), 200)))).fetchall()
    return [dict(r) for r in rows]


def mark_organize_undone(move_ids, undone: bool = True) -> int:
    ids = [int(x) for x in (move_ids or [])]
    if not ids:
        return 0
    now = int(time.time()) if undone else 0
    n = 0
    with _lock, _conn() as c:
        for i in range(0, len(ids), 400):
            chunk = ids[i:i + 400]
            ph = ",".join("?" for _ in chunk)
            cur = c.execute(f"UPDATE organize_moves SET undone_at=? WHERE id IN ({ph})",
                            [now] + chunk)
            n += int(cur.rowcount or 0)
    return n


def delete_scan_state_prefix(library_id, prefix: str) -> int:
    """删掉某目录前缀下的增量状态（目录级还原后清扁平残留）。"""
    p = str(prefix or "").strip("/")
    if not p:
        return 0
    lib_id = int(library_id or DEFAULT_LIBRARY_ID)
    like = p.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "/%"
    with _lock, _conn() as c:
        cur = c.execute(
            "DELETE FROM scan_state WHERE library_id=? AND"
            " (file_path=? OR file_path LIKE ? ESCAPE '\\')", (lib_id, p, like))
        return int(cur.rowcount or 0)


def delete_scan_state_paths(library_id, paths) -> int:
    """还原后清掉扁平路径的增量状态（避免下次扫描把它们当新文件重解析）。"""
    items = [str(p) for p in (paths or []) if p]
    if not items:
        return 0
    lib_id = int(library_id or DEFAULT_LIBRARY_ID)
    n = 0
    with _lock, _conn() as c:
        for i in range(0, len(items), 400):
            chunk = items[i:i + 400]
            ph = ",".join("?" for _ in chunk)
            cur = c.execute(
                f"DELETE FROM scan_state WHERE library_id=? AND file_path IN ({ph})",
                [lib_id] + chunk)
            n += int(cur.rowcount or 0)
    return n


def pair_moved_tv_paths(library_id=None) -> list[dict]:
    """从 scan_state 重建「已移动文件」的旧→新配对（v24 之前整理未留痕的兜底）。

    只读：scan_state 保留了移动前的旧路径（size/mtime），与当前 `tv_episodes/extras`
    行按 `(basename, size, mtime)` 唯一配对；歧义/无法配对的不返回（日志提示）。
    """
    lib_id = int(library_id or 0)
    with _lock, _conn() as c:
        current: dict[str, tuple] = {}
        for r in c.execute("SELECT file_path, library_id, show_id FROM tv_episodes"):
            current[str(r["file_path"])] = ("episode", int(r["library_id"] or 0),
                                            int(r["show_id"] or 0))
        for r in c.execute("SELECT file_path, library_id, show_id FROM extras"
                           " WHERE show_id IS NOT NULL"):
            current.setdefault(str(r["file_path"]), ("extra", int(r["library_id"] or 0),
                                                     int(r["show_id"] or 0)))
        q = ("SELECT file_path, size, mtime, library_id, updated_at FROM scan_state"
             " WHERE status IN ('tv_ok','extra_tv')")
        args: list = []
        if lib_id > 0:
            q += " AND library_id=?"
            args.append(lib_id)
        old = [dict(r) for r in c.execute(q, args)]
    by_key: dict[tuple, list[dict]] = {}
    for r in old:
        by_key.setdefault(
            (os.path.basename(str(r["file_path"])).casefold(), r["size"], r["mtime"]),
            []).append(r)
    moves, skipped = [], 0
    for r in old:
        old_path = str(r["file_path"])
        if old_path in current:
            continue
        key = (os.path.basename(old_path).casefold(), r["size"], r["mtime"])
        cands = [c for c in by_key.get(key, [])
                 if str(c["file_path"]) != old_path and str(c["file_path"]) in current]
        if len(cands) != 1:
            skipped += 1
            continue
        new_path = str(cands[0]["file_path"])
        kind, _lib, show_id = current[new_path]
        moves.append({"library_id": int(r["library_id"] or DEFAULT_LIBRARY_ID),
                      "show_id": show_id,
                      "kind": kind, "obj": "file", "action": "legacy",
                      "from_path": old_path, "to_path": new_path})
    if skipped:
        logger.warning("pair_moved_tv_paths: %d 条旧路径无法唯一配对（跳过，不猜测）",
                       skipped)
    return moves


def backfill_legacy_organize_moves() -> int:
    """一次性回填：v24 之前整理未留审计，从 scan_state 配对补齐 legacy 批次。

    只有审计表里还没有任何 `legacy-*` 批次时才执行（之后启动直接跳过）。"""
    with _lock, _conn() as c:
        row = c.execute("SELECT COUNT(*) FROM organize_moves"
                        " WHERE batch_id LIKE 'legacy-%'").fetchone()
        if row and int(row[0] or 0) > 0:
            return 0
        stamp = c.execute("SELECT MAX(updated_at) FROM scan_state").fetchone()
    moves = pair_moved_tv_paths()
    if not moves:
        return 0
    ts = int(stamp[0] or 0) if stamp else 0
    day = time.strftime("%Y%m%d", time.localtime(ts or time.time()))
    return record_organize_moves(f"legacy-{day}", moves)


def find_show_by_dir_prefix(show_dir: str, library_id=None) -> int | None:
    """按剧根目录找已拥有正片的剧行（花絮归属优先用它，避免 TMDB 改名后按目录名
    新建重复剧行——如 `Breaking.Bad.2008` 下花絮挂到 `绝命毒师` 而非新行）。"""
    from .tv_bindings import tv_binding_for
    rule = tv_binding_for(library_id or DEFAULT_LIBRARY_ID, show_dir)
    if rule:
        return int(rule['show_id'])
    d = str(show_dir or "").replace("\\", "/").strip("/")
    if not d:
        return None
    lib_id = int(library_id or DEFAULT_LIBRARY_ID)
    like = d.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "/%"
    with _lock, _conn() as c:
        row = c.execute(
            "SELECT show_id, COUNT(*) AS n FROM tv_episodes"
            " WHERE library_id=? AND file_path LIKE ? ESCAPE '\\'"
            " GROUP BY show_id ORDER BY n DESC, show_id LIMIT 1",
            (lib_id, like)).fetchone()
        return int(row["show_id"]) if row else None


def reattach_tv_extras(library_id=None) -> int:
    """按剧根前缀重挂花絮行：修复「花絮先扫→按目录名建行→正片已被 TMDB 改名」的
    重复剧行（幂等，返回改挂条数）。"""
    from ..scanner.tv_nfo_link import show_dir_of
    lib_id = int(library_id or DEFAULT_LIBRARY_ID)
    with _lock, _conn() as c:
        c.execute('BEGIN IMMEDIATE')
        eps = c.execute("SELECT show_id, file_path FROM tv_episodes WHERE library_id=?",
                        (lib_id,)).fetchall()
        if not eps:
            return 0
        direct = {os.path.dirname(str(r["file_path"])) for r in eps}
        roots: dict[str, dict] = {}
        for r in eps:
            root = show_dir_of(str(r["file_path"]), direct)
            if not root:
                continue
            bucket = roots.setdefault(root, {})
            sid = int(r["show_id"])
            bucket[sid] = bucket.get(sid, 0) + 1
        target = {root: max(b.items(), key=lambda kv: (kv[1], -kv[0]))[0]
                  for root, b in roots.items()}
        if not target:
            return 0
        fixed = 0
        rows = c.execute("SELECT id, file_path, show_id FROM extras"
                         " WHERE library_id=? AND show_id IS NOT NULL",
                         (lib_id,)).fetchall()
        from .tv_bindings import list_tv_bindings
        from ..tv_binding_rules import binding_for
        rules = list_tv_bindings(lib_id)
        for x in rows:
            path = str(x["file_path"])
            best = ""
            for root in target:
                if path.startswith(root + "/") and len(root) > len(best):
                    best = root
            rule = binding_for(path, rules)
            want = rule['show_id'] if rule else target.get(best)
            if want and int(x["show_id"]) != int(want):
                from ..viewing import merge_show_restrictions
                source = c.execute('SELECT * FROM main.tv_shows WHERE id=?', (x['show_id'],)).fetchone()
                merge_show_restrictions(c, int(want), [source])
                c.execute("UPDATE extras SET show_id=?, updated_at=? WHERE id=?",
                          (int(want), int(time.time()), int(x["id"])))
                fixed += 1
        if fixed:
            from ..viewing import invalidate_content_access
            invalidate_content_access(c)
        return fixed


def get_episode_by_path(file_path: str, library_id=None) -> dict | None:
    """按库内相对路径取集行（fs 浏览/复制等路径入口用）。"""
    lib_id = int(library_id or DEFAULT_LIBRARY_ID)
    with _lock, _conn() as c:
        row = c.execute("SELECT * FROM tv_episodes WHERE library_id=? AND file_path=?",
                        (lib_id, file_path)).fetchone()
        return dict(row) if row else None


def get_episode(episode_id: int) -> dict | None:
    with _lock, _conn() as c:
        row = c.execute("SELECT * FROM tv_episodes WHERE id=?",
                        (int(episode_id),)).fetchone()
        return dict(row) if row else None


def delete_episode_by_path(file_path: str, library_id=None) -> bool:
    lib_id = int(library_id or DEFAULT_LIBRARY_ID)
    with _lock, _conn() as c:
        row = c.execute("SELECT id FROM tv_episodes WHERE library_id=? AND file_path=?",
                        (lib_id, file_path)).fetchone()
        if not row:
            return False
        _cascade_episode_ids(c, [int(row["id"])])
        return True


def reconcile_tv_paths(library_id, replacements, removed, retained):
    """Reconcile a verified external snapshot without moving any physical file."""
    lid = int(library_id)
    identity = ('show_id', 'file_path', 'season', 'episode', 'episode_end',
                'absolute_number', 'tmdb_episode_id', 'match_source', 'local_only', 'binding_conflict')
    with _lock, _conn() as c:
        c.execute('BEGIN IMMEDIATE')
        for old in [p['old'] for p in replacements] + list(removed) + list(retained):
            row = c.execute('SELECT * FROM tv_episodes WHERE id=? AND library_id=?',
                            (int(old['id']), lid)).fetchone()
            if row is None or any(row[key] != old.get(key) for key in identity):
                raise ValueError('剧集归属或编号已变化，请重新检查文件')
        for pair in replacements:
            old, new = pair['old'], pair['new']
            if c.execute('SELECT 1 FROM tv_episodes WHERE library_id=? AND file_path=?',
                         (lid, new)).fetchone():
                raise ValueError('新路径已登记，请重新核对替换版本')
            c.execute('UPDATE tv_episodes SET file_path=?,missing=0,updated_at=? WHERE id=?',
                      (new, int(time.time()), int(old['id'])))
            _move_scan_state(c, lid, old['file_path'], new)
            c.execute("DELETE FROM media_info WHERE kind='episode' AND item_id=?", (int(old['id']),))
        if removed:
            _cascade_episode_ids(c, [int(row['id']) for row in removed])
            for row in removed:
                c.execute('DELETE FROM scan_state WHERE library_id=? AND file_path=?',
                          (lid, row['file_path']))
        for row in retained:
            c.execute('UPDATE tv_episodes SET missing=1 WHERE id=?', (int(row['id']),))
    return {'replaced': len(replacements), 'removed': len(removed)}


def _cascade_episode_ids(c, ids: list[int]) -> None:
    """删集并清理其播放断点/媒体探测缓存（分块防 SQLite 变量上限）。"""
    for i in range(0, len(ids), 400):
        chunk = [int(x) for x in ids[i:i + 400]]
        ph = ",".join("?" for _ in chunk)
        c.execute(f"DELETE FROM playback_progress WHERE kind='episode'"
                  f" AND item_id IN ({ph})", chunk)
        c.execute(f"DELETE FROM media_info WHERE kind='episode'"
                  f" AND item_id IN ({ph})", chunk)
        c.execute(f"DELETE FROM tv_episodes WHERE id IN ({ph})", chunk)


def delete_episodes_not_in(keep_paths, library_id=None) -> int:
    """失效集 GC：删除库内不在 keep_paths（本次完整遍历快照）中的集行。
    仅在一次成功的完整遍历后调用（调用方保证）；级联清理断点/探测缓存。"""
    lib_id = int(library_id or DEFAULT_LIBRARY_ID)
    keep = set(keep_paths or ())
    with _lock, _conn() as c:
        rows = c.execute("SELECT id, file_path FROM tv_episodes WHERE library_id=?",
                         (lib_id,)).fetchall()
        gone = [int(r["id"]) for r in rows if r["file_path"] not in keep]
        if gone:
            _cascade_episode_ids(c, gone)
        return len(gone)


def prune_empty_shows(library_id=None) -> int:
    """删除既无集行也无花絮行的剧（含其季元数据行）。返回删除剧数。"""
    lib_id = int(library_id or DEFAULT_LIBRARY_ID)
    with _lock, _conn() as c:
        ids = [int(r["id"]) for r in c.execute(
            "SELECT id FROM tv_shows WHERE library_id=? AND id NOT IN"
            " (SELECT DISTINCT show_id FROM tv_episodes)"
            " AND id NOT IN (SELECT DISTINCT show_id FROM extras"
            "                WHERE show_id IS NOT NULL)"
            " AND id NOT IN (SELECT show_id FROM tv_directory_bindings)", (lib_id,))]
        for i in range(0, len(ids), 400):
            chunk = ids[i:i + 400]
            ph = ",".join("?" for _ in chunk)
            c.execute(f"DELETE FROM tv_seasons WHERE show_id IN ({ph})", chunk)
            c.execute(f"DELETE FROM tv_shows WHERE id IN ({ph})", chunk)
        prune_orphan_shows(c, lib_id)
        return len(ids)


def tv_library_stats(library_ids=None) -> dict:
    """Overview counts use the same pending condition as the library workflow."""
    fields = ("shows", "seasons", "episodes", "pending", "episode_review")
    total = dict.fromkeys(fields, 0)
    if library_ids == []:
        return {**total, "by_library": []}
    with _lock, _conn() as c:
        ids = [r[0] for r in c.execute("SELECT DISTINCT library_id FROM tv_shows")
               if library_ids is None or r[0] in library_ids]
        rows = []
        for lid in ids:
            shows = c.execute(f"SELECT COUNT(*), COALESCE(SUM({_pending_show_sql('s')}),0) FROM tv_shows s WHERE library_id=?", (lid,)).fetchone()
            episodes = c.execute("SELECT COUNT(*), COALESCE(SUM(needs_review!=0),0) FROM tv_episodes WHERE library_id=?", (lid,)).fetchone()
            seasons = c.execute("SELECT COUNT(*) FROM (SELECT show_id, season FROM tv_seasons WHERE library_id=? UNION SELECT show_id, season FROM tv_episodes WHERE library_id=?)", (lid, lid)).fetchone()[0]
            row = dict(zip(fields, (shows[0], seasons, episodes[0], shows[1], episodes[1])))
            rows.append({"library_id": lid, **row})
            for field in fields:
                total[field] += row[field]
    return {**total, "by_library": rows}
