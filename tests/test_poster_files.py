"""Missing local artwork is repaired only for the requested, visible catalogue owner."""
from contextlib import nullcontext
from io import BytesIO
from types import SimpleNamespace

from PIL import Image
import pytest
from fastapi.testclient import TestClient

from app import db, poster_files, store, viewing
from app.config import settings
from app.main import app
from app.store import _base


def _jpeg(label):
    return b"\xff\xd8\xff\xe0" + label.encode().ljust(48) + b"\xff\xd9"


@pytest.mark.parametrize("status,limit,expected", [(200, 4, b"abcd"), (200, 3, b""), (503, 4, b"")])
def test_fetch_obeys_status_and_total_stream_size(monkeypatch, status, limit, expected):
    def stream(method, url, **kwargs):
        assert method == "GET" and url == "https://images.invalid/t/p/w500/test.jpg"
        return nullcontext(SimpleNamespace(status_code=status, iter_bytes=lambda: iter([b"ab", b"cd"])))

    monkeypatch.setattr(poster_files.httpx, "stream", stream)
    monkeypatch.setattr(poster_files.config, "effective_tmdb_image_base", lambda: "https://images.invalid/")
    monkeypatch.setattr(poster_files.config, "effective_tmdb_proxy", lambda: "")
    monkeypatch.setattr(poster_files, "_MAX_BYTES", limit)
    assert poster_files._fetch("/test.jpg", "w500") == expected


@pytest.fixture
def posters(tmp_path, monkeypatch):
    directory = tmp_path / "posters"
    monkeypatch.setattr(settings, "data_dir", str(tmp_path))
    monkeypatch.setattr(settings, "media_root", str(tmp_path / "media"))
    monkeypatch.setattr(_base, "DB_PATH", str(tmp_path / "test.db"))
    monkeypatch.setattr(db, "POSTER_DIR", str(directory))
    mount = next(route for route in app.routes if getattr(route, "name", "") == "posters")
    # Give each case its own directory and cooldown state.
    monkeypatch.setattr(mount, "app", type(mount.app)(str(directory)))
    downloads = []

    def fetch(remote, size):
        downloads.append((remote, size))
        return _jpeg(remote)

    monkeypatch.setattr(poster_files, "_fetch", fetch)
    with viewing.unrestricted():
        store.init_db()
        client = TestClient(app)
        try:
            yield SimpleNamespace(client=client, directory=directory, downloads=downloads)
        finally:
            client.close()


def _movie(tid, remote="/moviePoster.jpg"):
    mid = store.upsert_movie_by_path(f"movie-{tid}.mkv")
    store.update_movie_meta(mid, tmdb_id=tid, poster_path=f"posters/movies/{tid}.jpg")
    store.resync_fts(mid)
    store.upsert_tmdb_cache(tid, {"title": "Movie"}, poster_tmdb_path=remote)
    return mid


def test_restore_movie_and_tv_artwork_with_same_tmdb_id(posters):
    tid = 750001
    _movie(tid)
    show = store.upsert_show(1, "Show", 2021)
    store.update_show_meta(show, tmdb_id=tid, poster_path=f"tv/{tid}.jpg",
                           backdrop_path=f"backdrops/tv_{tid}.jpg")
    store.upsert_season(show, 1, 1, poster_path=f"tv/{tid}_s1.jpg")
    store.upsert_episode(show, 1, "show/S01E01.mkv", 1, 1)
    store.upsert_tmdb_cache(tid, {"title": "Show", "backdrop_tmdb_path": "/showBackdrop.jpg"},
                            poster_tmdb_path="/showPoster.jpg", media_type="tv")
    store.set_tmdb_cache_seasons(tid, {1: {"poster_path": "/firstSeason.jpg"}})
    files = {
        f"movies/{tid}.jpg": ("/moviePoster.jpg", "w500"),
        f"tv/{tid}.jpg": ("/showPoster.jpg", "w500"),
        f"tv/{tid}_s1.jpg": ("/firstSeason.jpg", "w300"),
        f"backdrops/tv_{tid}.jpg": ("/showBackdrop.jpg", "w780"),
    }
    for path, (remote, _) in files.items():
        url = f"/posters/{path}?v=1"
        response = posters.client.get(url)
        assert response.status_code == 200, path
        assert response.headers["content-type"] == "image/jpeg"
        assert response.content == (posters.directory / path).read_bytes() == _jpeg(remote)
        cached = posters.client.get(url, headers={"If-None-Match": response.headers["etag"]})
        assert cached.status_code == 304
    assert posters.downloads == list(files.values())


def test_head_restores_manually_selected_poster_and_get_reuses_it(posters):
    tid = 750002
    _movie(tid)
    assert store.set_poster_override(tid, "/handPicked.jpg")
    (posters.directory / "movies").rmdir()  # Empty subdirectory lost after startup.
    url = f"/posters/movies/{tid}.jpg"
    response = posters.client.head(url)
    assert response.status_code == 200 and response.content == b""
    assert response.headers["cache-control"] == "no-cache"
    assert posters.client.get(url).content == _jpeg("/handPicked.jpg")
    assert posters.downloads == [("/handPicked.jpg", "w500")]


def test_existing_local_poster_is_never_replaced(posters):
    _movie(750003)
    path = posters.directory / "movies/750003.jpg"
    image = _jpeg("local")
    path.write_bytes(image)
    assert posters.client.get("/posters/movies/750003.jpg").content == image
    assert path.read_bytes() == image
    assert not posters.downloads


def test_competing_file_written_during_download_wins(posters, monkeypatch):
    _movie(750010)
    path = posters.directory / "movies/750010.jpg"
    local = _jpeg("local")

    def fetch(remote, size):
        path.write_bytes(local)
        return _jpeg(remote)

    monkeypatch.setattr(poster_files, "_fetch", fetch)
    assert posters.client.get("/posters/movies/750010.jpg").content == local
    assert path.read_bytes() == local


def test_changed_poster_choice_discards_inflight_download(posters, monkeypatch):
    tid = 750011
    _movie(tid)
    url = f"/posters/movies/{tid}.jpg"

    def fetch(remote, size):
        posters.downloads.append((remote, size))
        if remote == "/moviePoster.jpg":
            assert store.set_poster_override(tid, "/newChoice.jpg")
        return _jpeg(remote)

    monkeypatch.setattr(poster_files, "_fetch", fetch)
    assert posters.client.get(url).status_code == 404
    assert not (posters.directory / f"movies/{tid}.jpg").exists()
    assert posters.client.get(url).content == _jpeg("/newChoice.jpg")
    assert posters.downloads == [("/moviePoster.jpg", "w500"), ("/newChoice.jpg", "w500")]


def test_hidden_poster_is_neither_restored_nor_served_after_switching_mode(posters):
    mid = _movie(750004)
    with store._conn() as connection:
        connection.execute("UPDATE movies SET is_private=1 WHERE id=?", (mid,))
    viewing.set_password("posters-test-password")
    client = posters.client
    url = "/posters/movies/750004.jpg"
    assert client.get(url).status_code == 404
    assert not posters.downloads
    response = client.post("/api/viewing/mode", json={"mode": "private", "password": "posters-test-password"})
    assert response.status_code == 200
    restored = client.get(url)
    assert restored.content == _jpeg("/moviePoster.jpg")
    assert restored.headers["cache-control"] == "no-store"
    assert client.post("/api/viewing/mode", json={"mode": "normal"}).status_code == 200
    assert client.get(url).status_code == 404
    assert posters.downloads == [("/moviePoster.jpg", "w500")]


def test_hidden_card_obeys_visibility_even_when_restored_and_cached(posters, monkeypatch):
    mid = _movie(750014)
    with store._conn() as connection:
        connection.execute("UPDATE movies SET is_private=1 WHERE id=?", (mid,))
    viewing.set_password("posters-test-password")
    original = BytesIO()
    Image.new("RGB", (800, 1200), "red").save(original, format="JPEG")

    def fetch(remote, size):
        posters.downloads.append((remote, size))
        return original.getvalue()

    monkeypatch.setattr(poster_files, "_fetch", fetch)
    client = posters.client
    url = "/posters/movies/750014.jpg?thumb=card"
    assert client.get(url).status_code == 404
    assert not posters.downloads
    assert client.post("/api/viewing/mode", json={
        "mode": "private", "password": "posters-test-password",
    }).status_code == 200
    card = client.get(url)
    assert card.status_code == 200 and card.headers["cache-control"] == "no-store"
    assert Image.open(BytesIO(card.content)).size == (427, 640)
    assert (posters.directory / "movies/750014.jpg").read_bytes() == original.getvalue()
    assert client.post("/api/viewing/mode", json={"mode": "normal"}).status_code == 200
    assert client.get(url, headers={"If-None-Match": card.headers["etag"]}).status_code == 404
    assert posters.downloads == [("/moviePoster.jpg", "w500")]


def test_orphaned_cache_and_noncanonical_paths_never_download(posters):
    _movie(750005)
    store.upsert_tmdb_cache(750006, {"title": "Orphan"}, poster_tmdb_path="/orphanPoster.jpg")
    _movie(750012, remote="https://example.invalid/remote.jpg")
    changed = _movie(750013)
    store.update_movie_meta(changed, poster_path="posters/movies/custom.jpg")
    store.resync_fts(changed)
    for path in ("movies/750006.jpg", "movies/0750005.jpg", "movies/750005.jpg.bak",
                 "movies/750012.jpg", "movies/750013.jpg",
                 "tv/750005.jpg", "orig/750005.jpg", "750005.jpg"):
        assert posters.client.get("/posters/" + path).status_code == 404, path
    assert not posters.downloads


@pytest.mark.parametrize("tid,body", [
    (750007, b""),
    (750008, b"<html>image provider temporarily unavailable</html>"),
    (750009, _jpeg("truncated")[:-2]),
])
def test_failed_repairs_leave_no_file_and_do_not_repeat_immediately(posters, monkeypatch, tid, body):
    _movie(tid)

    def fail(remote, size):
        posters.downloads.append((remote, size))
        return body

    monkeypatch.setattr(poster_files, "_fetch", fail)
    for _ in range(2):
        assert posters.client.get(f"/posters/movies/{tid}.jpg").status_code == 404
        assert not (posters.directory / f"movies/{tid}.jpg").exists()
    assert posters.downloads == [("/moviePoster.jpg", "w500")]
