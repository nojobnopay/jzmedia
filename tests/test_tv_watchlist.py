"""Local TV watchlist HTTP, persistence and permission regressions."""

from contextlib import closing
import sqlite3

import pytest
from fastapi.testclient import TestClient

from app import config, store, viewing
from app.main import app
from app.store import _base, search, tv_watchlist


WATCHLIST = "/api/tv-client/watchlist"
PASSWORD = "fixture-family-2026"
WRITE_TOKEN = "fixture-watchlist-write"


@pytest.fixture()
def catalogue(tmp_path, monkeypatch):
    monkeypatch.setattr(_base, "DB_PATH", str(tmp_path / "watchlist.db"))
    monkeypatch.setattr(config, "effective_jzmedia_token", lambda: WRITE_TOKEN)
    store.init_db()
    ids = {}
    for key in ("main", "other"):
        root = tmp_path / key
        root.mkdir()
        ids[key] = store.create_media_library(name=key, path=str(root), video_libraries=[
            {"name": "film", "kind": "movie", "subpath": "film"},
            {"name": "series", "kind": "tv", "subpath": "series"},
        ])["id"]
        ids.update({key + "_" + row["name"]: row["id"] for row in store.video_libraries_of(ids[key])})

    def movie(key, library, tmdb_id):
        item = store.upsert_movie_by_path(f"{key}.mkv", library)
        store.update_movie_meta(item, title=key, poster_path="fixture.jpg", tmdb_id=tmdb_id, year=2025)
        return item

    ids["film"] = movie("Lantern", ids["main_film"], 7411001)
    ids["copy"] = movie("Lantern 4K", ids["main_film"], 7411001)
    ids["unknown"] = movie("Seed", ids["main_film"], None)
    ids["private"] = movie("Vault", ids["main_film"], 7411002)
    ids["other_movie"] = movie("Lantern collection", ids["other_film"], 7411001)
    ids["show"] = store.upsert_show(ids["main_series"], "Fern farm", 2024)
    store.upsert_episode(ids["show"], ids["main_series"], "Fern.S01E01.mkv", 1, 1)
    with _base._conn() as c:
        c.execute("UPDATE movies SET is_private=1 WHERE id=?", (ids["private"],))
        c.execute("UPDATE movies SET children_override='allow' WHERE id IN (?,?)", (ids["film"], ids["copy"]))
    return ids


def client(token=WRITE_TOKEN):
    return closing(TestClient(app, headers={"X-Api-Token": token, "X-Viewing-Client": "tv"}))


def scope(state=None):
    state = state or {}
    return {"X-Watchlist-Mode": state.get("mode", "normal"),
            "X-Watchlist-Generation": str(state.get("generation", 0))}


def item_request(api, method, media, kind, item, state=None):
    return api.request(method, f"{WATCHLIST}/{kind}/{item}", params={"media_library": media}, headers=scope(state))


def state(api, method="get", path="session", **kwargs):
    result = api.request(method, f"/api/viewing/{path}", **kwargs)
    assert result.status_code == 200, result.text
    response = result.json()
    api.headers["X-Viewing-Session"] = response["session_token"]
    return response


def listing(api, media, **options):
    result = api.get(WATCHLIST, params={"media_library": media, **options})
    assert result.status_code == 200, result.text
    assert result.headers["cache-control"] == "no-store"
    return result.json()


def test_persistent_watchlist_groups_versions_and_checks_library(catalogue):
    data = catalogue
    with client() as api:
        media, movie, copy, show = (data[key] for key in ("main", "film", "copy", "show"))
        assert "local_watchlist" in api.get("/api/stream/client-info").json()["features"]
        assert item_request(api, "GET", media, "movie", movie).json() == {"saved": False}
        assert item_request(api, "PUT", media, "movie", movie).json() == {"saved": True}
        assert item_request(api, "PUT", media, "movie", copy).json() == {"saved": True}
        assert item_request(api, "PUT", media, "show", show).json() == {"saved": True}
        assert item_request(api, "PUT", media, "movie", data["other_movie"]).status_code == 404
        assert listing(api, data["other"])["items"] == []
        store.update_media_library(media, enabled=False)
        assert listing(api, media)["items"] == []
        assert item_request(api, "DELETE", media, "movie", movie).status_code == 404
        store.update_media_library(media, enabled=True)
        first = listing(api, media, limit=1)
        second = listing(api, media, limit=1, offset=1)
        assert first["has_more"] and not second["has_more"]
        assert {first["items"][0]["kind"], second["items"][0]["kind"]} == {"movie", "show"}
        assert api.get(WATCHLIST, params={"media_library": media, "limit": 61}).status_code == 422
        assert api.get(WATCHLIST).status_code == 422

        assert store.delete_movie(movie)
        store.init_db()
        with client() as another_tv:
            assert {item["id"] for item in listing(another_tv, media)["items"] if item["kind"] == "movie"} == {copy}
            assert item_request(another_tv, "GET", media, "movie", copy).json() == {"saved": True}
            assert item_request(another_tv, "DELETE", media, "movie", copy).json() == {"saved": False}
            assert item_request(another_tv, "DELETE", media, "movie", copy).json() == {"saved": False}
        assert [item["kind"] for item in listing(api, media)["items"]] == ["show"]
        assert store.delete_library(data["main_series"])
        with _base._conn() as c:
            assert c.execute("SELECT COUNT(*) FROM tv_local_watchlist").fetchone()[0] == 0


@pytest.mark.parametrize("already_saved", [False, True])
def test_new_metadata_preserves_an_unmatched_saved_movie(catalogue, already_saved):
    media, item, film = (catalogue[key] for key in ("main", "unknown", "film"))
    with client() as api:
        assert item_request(api, "PUT", media, "movie", item).json() == {"saved": True}
        if already_saved:
            assert item_request(api, "PUT", media, "movie", film).json() == {"saved": True}
        with _base._conn() as c:
            original_added_at = c.execute("SELECT MIN(added_at) FROM tv_local_watchlist").fetchone()[0]
        store.update_movie_meta(item, tmdb_id=7411001)
        assert item_request(api, "GET", media, "movie", film).json() == {"saved": True}
        assert store.delete_movie(item)
        assert len(listing(api, media)["items"]) == 1
        with _base._conn() as c:
            assert [tuple(row) for row in c.execute("SELECT target_id,added_at FROM tv_local_watchlist")] == [
                (7411001, original_added_at)
            ]
        assert item_request(api, "DELETE", media, "movie", film).json() == {"saved": False}
        assert listing(api, media)["items"] == []


def test_stale_generation_is_rejected_with_protection_disabled(catalogue):
    media, movie = (catalogue[key] for key in ("main", "film"))
    with client() as api:
        initial = state(api)
        assert not initial["enabled"]
        changed = state(api, "post", "lock")
        assert item_request(api, "PUT", media, "movie", movie, initial).status_code == 409
        assert item_request(api, "PUT", media, "movie", movie, changed).json() == {"saved": True}


def test_restart_reconciles_an_existing_watchlist_after_metadata_was_matched(catalogue):
    media, item, film = (catalogue[key] for key in ("main", "unknown", "film"))
    with client() as api:
        assert item_request(api, "PUT", media, "movie", item).json() == {"saved": True}
        # An earlier v41 database can still have a local row key for a matched movie.
        with _base._conn() as c:
            c.execute("UPDATE movies SET tmdb_id=? WHERE id=?", (7411001, item))
            c.execute("INSERT INTO tv_local_watchlist VALUES(?,'normal',?,'movie',-99999,0)",
                      (media, catalogue["main_film"]))
            c.execute("INSERT INTO tv_local_watchlist VALUES(?,'normal',?,'show',99999,0)",
                      (media, catalogue["main_series"]))
        store.init_db()
        assert store.delete_movie(item)
        assert item_request(api, "GET", media, "movie", film).json() == {"saved": True}
        with _base._conn() as c:
            assert c.execute("SELECT COUNT(*) FROM tv_local_watchlist").fetchone()[0] == 1


def test_catalogue_deletion_cleans_irrecoverable_movie_and_show_keys(catalogue):
    media, library, series = catalogue["main"], catalogue["main_film"], catalogue["main_series"]
    another = store.upsert_movie_by_path("unmatched.mkv", library)
    with client() as api:
        for kind, item in (("movie", catalogue["unknown"]), ("movie", another),
                           ("movie", catalogue["film"]), ("show", catalogue["show"])):
            assert item_request(api, "PUT", media, kind, item).json() == {"saved": True}
        assert store.delete_movie(another)
        assert store.delete_movies_not_in(["Lantern 4K.mkv"], library) > 0
        assert store.delete_episodes_not_in([], series) == 1
        assert store.prune_empty_shows(series) == 1
        assert [row["id"] for row in listing(api, media)["items"]] == [catalogue["copy"]]
        with _base._conn() as c:
            assert [tuple(row) for row in c.execute("SELECT kind,target_id FROM tv_local_watchlist")] == [
                ("movie", 7411001)
            ]


def test_protected_watchlist_does_not_scan_the_catalogue_per_saved_movie(catalogue, monkeypatch):
    media, library = catalogue["main"], catalogue["main_film"]
    viewing.set_password(PASSWORD)
    with _base._conn() as c:
        c.executemany("INSERT INTO movies(file_path,tmdb_id,library_id,title) VALUES(?,?,?,?)",
                      ((f"{i}.mkv", i // 2 + 1, library, f"Movie {i // 2}") for i in range(4096)))
        c.executemany("INSERT INTO tv_local_watchlist VALUES(?,'normal',?,'movie',?,?)",
                      ((media, library, i + 1, i) for i in range(48)))

    def bounded_query_connection():
        c = _base._conn()
        # An indexed page needs about 10k SQLite instructions. A catalogue scan per title needs millions.
        c.set_progress_handler(lambda: 1, 500_000)
        return c

    monkeypatch.setattr(tv_watchlist, "_conn", bounded_query_connection)
    with client() as api:
        page = listing(api, media)
        assert page["has_more"] and len(page["items"]) == 24


def test_modes_visibility_and_guarded_mutations(catalogue):
    media, film, hidden, show = (catalogue[key] for key in ("main", "film", "private", "show"))
    viewing.set_password(PASSWORD)
    with client() as api, client() as other, client(token="incorrect") as unauthorized:
        normal = state(api)
        state(other)
        assert item_request(api, "PUT", media, "movie", film, normal).json() == {"saved": True}
        assert item_request(api, "PUT", media, "movie", hidden, normal).status_code == 404
        assert item_request(api, "PUT", media, "show", show, normal).json() == {"saved": True}
        assert {item["kind"] for item in listing(other, media)["items"]} == {"movie", "show"}
        assert item_request(unauthorized, "PUT", media, "movie", catalogue["unknown"], normal).status_code == 401

        children = state(api, "post", "mode", json={"mode": "children"})
        assert listing(api, media)["items"] == []
        assert item_request(api, "PUT", media, "show", show, children).status_code == 404
        assert item_request(api, "PUT", media, "movie", film, normal).status_code == 409
        assert item_request(api, "GET", media, "movie", film, normal).status_code == 409
        assert item_request(api, "PUT", media, "movie", film, children).json() == {"saved": True}

        private = state(api, "post", "mode", json={"mode": "private", "password": PASSWORD})
        assert listing(api, media)["items"] == []
        assert item_request(api, "PUT", media, "movie", hidden, private).json() == {"saved": True}
        assert [item["id"] for item in listing(api, media)["items"]] == [hidden]
        assert all(item["id"] != hidden or item["kind"] != "movie" for item in listing(other, media)["items"])
        assert item_request(api, "PUT", media, "movie", film, private).status_code == 404
        with _base._conn() as c:
            c.execute("UPDATE viewing_sessions SET last_activity=0,playback_until=0 WHERE token_hash=?",
                      (viewing.token_hash(private["session_token"]),))
        expired = item_request(api, "DELETE", media, "movie", hidden, private)
        assert expired.status_code == 401 and expired.json()["code"] == "viewing_locked"

        new_normal = state(api, "post", "lock")
        assert new_normal["mode"] == "normal"
        assert item_request(api, "DELETE", media, "movie", film, normal).status_code == 409
        assert item_request(api, "DELETE", media, "movie", film, new_normal).json() == {"saved": False}
        assert listing(api, media)["items"][0]["kind"] == "show"
        children = state(api, "post", "mode", json={"mode": "children"})
        assert item_request(api, "GET", media, "movie", film, children).json() == {"saved": True}
        with _base._conn() as c:
            c.execute("UPDATE movies SET children_override='block' WHERE id IN (?,?)", (film, catalogue["copy"]))
        assert listing(api, media, limit=1)["items"] == []
        assert item_request(api, "DELETE", media, "movie", film, children).status_code == 404


def test_v40_upgrade_adds_watchlist_without_changing_existing_progress(catalogue, monkeypatch):
    film, media = catalogue["film"], catalogue["main"]
    store.save_progress(film, 100, 1000)
    with sqlite3.connect(_base.DB_PATH) as c:
        c.execute("DROP TABLE tv_local_watchlist")
        c.execute("PRAGMA user_version=40")
    monkeypatch.setattr(search, "rebuild_fts", lambda: pytest.fail("v41 must not rebuild healthy FTS"))
    store.init_db()
    with client() as api:
        assert listing(api, media)["items"] == []
        assert item_request(api, "PUT", media, "movie", film).json() == {"saved": True}
        store.init_db()
        assert item_request(api, "GET", media, "movie", film).json() == {"saved": True}
    with sqlite3.connect(_base.DB_PATH) as c:
        assert c.execute("PRAGMA user_version").fetchone()[0] == _base.SCHEMA_VERSION
        assert c.execute("SELECT position FROM playback_progress WHERE kind='movie' AND item_id=?",
                         (film,)).fetchone()[0] == 100
