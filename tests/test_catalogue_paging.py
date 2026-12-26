"""首页查询回归：先按观看范围筛选，版本和计数保持原口径，查询次数不随返回项数增加。"""
from contextlib import closing

import pytest

from app import store, viewing
from app.routers import libraries, media_libraries
from app.store import _base
from app.store.viewing_scope import ScopedConnection


@pytest.fixture
def queries(tmp_path, monkeypatch):
    monkeypatch.setattr(_base, "DB_PATH", str(tmp_path / "paging.db"))
    store.init_db()
    with closing(_base._conn()) as c, c:
        c.execute("INSERT INTO media_libraries(id,name,path) VALUES(2,'Second',?)", (str(tmp_path),))
        c.executemany(
            "INSERT INTO libraries(id,media_library_id,name,path,kind,subpath,enabled) VALUES(?,2,?,?,?,?,?)",
            [(2, "Films", str(tmp_path / "films"), "movie", "films", 0),
             (3, "Shows", str(tmp_path / "shows"), "tv", "shows", 1)])
        c.executemany(
            "INSERT INTO movies(id,library_id,tmdb_id,file_path,title,year,is_private) VALUES(?,?,?,?,?,?,?)",
            [(1, 1, 100, "z.mkv", "Film A", 2024, 0),
             (2, 1, 100, "a.mkv", "Alternate", 2020, 0),
             (3, 2, 100, "b.mkv", "Film B", 2023, 0),
             (4, 1, None, "c.mkv", "Film C", None, 0),
             (5, 1, 100, "hidden.mkv", "Film Hidden", 2025, 1)])
        c.execute("INSERT INTO playback_progress(kind,item_id,position,duration,updated_at)"
                  " SELECT 'movie', id, 100, 7200, id FROM movies")
        c.executemany(
            "INSERT INTO tv_shows(id,library_id,title,year,is_private,tmdb_id,needs_review) VALUES(?,3,?,?,?, ?,0)",
            [(1, "Series A", 2024, 0, 1), (2, "Series B", None, 0, 2), (3, "Hidden", 2025, 1, 3)])
        c.executemany(
            "INSERT INTO tv_episodes(library_id,file_path,show_id,season,episode,watched,needs_review)"
            " VALUES(3,?,?,?,1,?,?)",
            [("a.mkv", 1, 1, 1, 0), ("b.mkv", 1, 2, 0, 1), ("hidden.mkv", 3, 1, 0, 1)])
    for movie_id in range(1, 6):
        store.resync_fts(movie_id)
    sql = []
    execute = ScopedConnection.execute

    def trace(self, statement, params=(), /):
        if statement.lstrip().startswith(("SELECT", "WITH")):
            sql.append(statement)
        return execute(self, statement, params)

    monkeypatch.setattr(ScopedConnection, "execute", trace)
    token = viewing.current.set(viewing.ContentAccessContext())
    try:
        yield sql
    finally:
        viewing.current.reset(token)


def test_movie_pages_keep_distinct_libraries_all_visible_versions_and_resume_target(queries):
    page = store.list_movies(sort="year")
    assert [row["id"] for row in page] == [2, 3, 4]
    assert len(queries) == 3
    assert store.list_movies(sort="year", limit=1, offset=1) == page[1:2]
    for read in (lambda: store.search_fts("Film"), store.list_recent_played):
        queries.clear()
        rows = read()
        assert len(queries) == 3
        assert sorted([v["id"] for v in r["versions"]] for r in rows) == [[2, 1], [3], [4]]
        assert sorted(r["version_count"] for r in rows) == [1, 1, 2]
    assert [r["progress"]["version_id"] for r in rows] == [4, 3, 2]
    assert all("versions" not in r for r in store.list_movies(grouped=False))


def test_show_page_counts_include_empty_shows_and_filter_before_limit(queries):
    first, second = store.list_shows(sort="year")
    fields = ("id", "episode_count", "season_count", "watched_count", "episode_review_count")
    assert [first[k] for k in fields] == [1, 2, 2, 1, 1]
    assert [second[k] for k in fields] == [2, 0, 0, 0, 0]
    assert store.list_shows(sort="year", offset=1, limit=1) == [second]
    assert store.list_shows(sort="title", order="desc", pending=1, limit=1) == [first]


def test_library_totals_include_disabled_libraries_but_exclude_private_content(queries):
    data = media_libraries.list_media_libraries()
    assert len(queries) == 5
    assert data["default_id"] == 1
    by_id = {m["id"]: m for m in data["items"]}
    assert by_id[1]["movie_count"] == 3
    assert [by_id[2][k] for k in ("movie_count", "episode_count", "show_count")] == [1, 2, 2]
    assert "path" not in by_id[2]
    queries.clear()
    videos = libraries.list_libraries()["items"]
    assert len(queries) == 4
    assert [(v["movie_count"], v["episode_count"]) for v in videos] == [(3, 0), (1, 0), (0, 2)]
    assert all("show_count" not in v and "path" not in v for v in videos)
