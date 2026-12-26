"""The card variant shares the original static path, with its own bytes and validators."""
from concurrent.futures import ThreadPoolExecutor
from io import BytesIO
import os
import threading

from PIL import Image
import pytest
from starlette.applications import Starlette
from starlette.routing import Mount
from starlette.testclient import TestClient

from app import poster_thumbnails as thumbnails
from app.poster_files import PosterFiles


@pytest.fixture
def client(tmp_path):
    files = PosterFiles(str(tmp_path))
    with TestClient(Starlette(routes=[Mount("/posters", files)])) as session:
        yield session


def test_card_validators_and_original_paths_are_independent(client, tmp_path):
    path = tmp_path / "cover.jpg"
    Image.new("RGB", (800, 1200), "blue").save(path)
    original = path.read_bytes()
    url = "/posters/cover.jpg"
    source = client.get(url)
    for query in ("", "?thumb=unknown", "?thumb=card&thumb=unknown", "?v=1"):
        assert client.get(url + query).content == original
    partial = client.get(url, headers={"Range": "bytes=0-9"})
    assert partial.status_code == 206 and partial.content == original[:10]

    card = url + "?v=2&thumb=card"
    response = client.get(card, headers={"If-None-Match": source.headers["etag"]})
    assert response.status_code == 200 and 0 < len(response.content) < len(original)
    assert response.headers["content-type"] == "image/jpeg"
    assert response.headers["cache-control"] == "no-cache"
    assert Image.open(BytesIO(response.content)).size == (427, 640)
    head = client.head(card)
    assert head.status_code == 200 and not head.content
    assert head.headers["content-length"] == str(len(response.content))
    etag = head.headers["etag"]
    assert etag == response.headers["etag"] != source.headers["etag"]
    check = {"If-None-Match": "W/" + etag}
    assert client.get(card, headers=check).status_code == 304
    assert client.head(card, headers=check).status_code == 304
    assert client.get(url, headers=check).content == original == path.read_bytes()
    assert list(tmp_path.iterdir()) == [path]

    # Replacing an image while preserving its modification time also invalidates the card.
    stat = path.stat()
    replacement = tmp_path / "replacement.jpg"
    Image.new("RGB", (800, 1200), "red").save(replacement)
    os.utime(replacement, ns=(stat.st_atime_ns, stat.st_mtime_ns))
    replacement.replace(path)
    changed = client.get(card, headers=check)
    assert changed.status_code == 200 and changed.headers["etag"] != etag
    assert Image.open(BytesIO(changed.content)).getpixel((1, 1))[0] > 240
    path.unlink()
    assert client.get(card, headers=check).status_code == 404


def test_card_applies_orientation_and_preserves_transparency(client, tmp_path):
    exif = Image.Exif()
    exif[274] = 6
    Image.new("RGB", (1200, 900), "red").save(tmp_path / "rotate.jpg", exif=exif)
    rotated = client.get("/posters/rotate.jpg?thumb=card")
    assert Image.open(BytesIO(rotated.content)).size == (480, 640)
    Image.new("RGBA", (1600, 1200), (0, 0, 255, 180)).save(tmp_path / "alpha.png")
    transparent = client.get("/posters/alpha.png?thumb=card")
    assert transparent.headers["content-type"] == "image/png"
    image = Image.open(BytesIO(transparent.content))
    assert image.size == (640, 480) and image.getpixel((1, 1))[3] == 180


def test_small_invalid_or_oversized_images_keep_original_response(client, tmp_path, monkeypatch):
    Image.new("RGB", (320, 480), "blue").save(tmp_path / "small.jpg")
    (tmp_path / "broken.jpg").write_bytes(b"invalid")
    Image.new("RGB", (800, 1200), "blue").save(tmp_path / "large.jpg")
    monkeypatch.setattr(thumbnails, "_MAX_SOURCE_PIXELS", 200_000)
    for filename in ("small.jpg", "broken.jpg", "large.jpg"):
        url = "/posters/" + filename
        full = client.get(url)
        card = client.get(url + "?thumb=card")
        assert card.content == full.content
        assert card.headers["etag"] == full.headers["etag"]
        assert client.get(url + "?thumb=card", headers={"If-None-Match": full.headers["etag"]}).status_code == 304
    monkeypatch.setattr(thumbnails, "_MAX_SOURCE_BYTES", 8)
    monkeypatch.setattr(thumbnails, "_MAX_SOURCE_PIXELS", 1_000_000)
    Image.new("RGB", (800, 1200), "blue").save(tmp_path / "oversize.jpg")
    assert client.get("/posters/oversize.jpg?thumb=card").content == (tmp_path / "oversize.jpg").read_bytes()


def test_animation_and_images_that_would_grow_use_original_bytes(client, tmp_path):
    # A one-bit source compresses better than the JPEG variant.
    Image.new("1", (800, 1200)).save(tmp_path / "tiny.png")
    frames = [Image.new("RGB", (800, 1200), color) for color in ("red", "blue")]
    frames[0].save(tmp_path / "animated.png", save_all=True, append_images=frames[1:])
    for name in ("tiny.png", "animated.png"):
        assert client.get(f"/posters/{name}?thumb=card").content == (tmp_path / name).read_bytes()


def test_identical_requests_share_one_decode_and_cache_is_bounded(client, tmp_path, monkeypatch):
    original = thumbnails._render
    calls = []
    started = threading.Event()
    finish = threading.Event()

    def render(source, size):
        calls.append(source.name)
        started.set()
        assert finish.wait(timeout=5)
        return original(source, size)

    monkeypatch.setattr(thumbnails, "_render", render)
    for name in ("a", "b", "c"):
        Image.new("RGB", (800, 1200), "blue").save(tmp_path / f"{name}.jpg")

    def get(name):
        return client.get(f"/posters/{name}.jpg?thumb=card").content

    with ThreadPoolExecutor(max_workers=2) as executor:
        a = executor.submit(get, "a")
        assert started.wait(timeout=5)
        b = executor.submit(get, "a")
        finish.set()
        first = a.result()
        assert b.result() == first and len(first) < (tmp_path / "a.jpg").stat().st_size
    assert len(calls) == 1
    monkeypatch.setattr(thumbnails, "_MAX_BYTES", 2 * len(first))
    for name in ("b", "a", "c", "a", "b"):
        assert get(name) == first
    assert len(calls) == 4  # C evicts the least recently requested B.
    monkeypatch.setattr(thumbnails, "_MAX_ENTRIES", 1)
    assert get("c") == get("b") == first
    assert len(calls) == 6


def test_replacement_during_render_does_not_cache_or_serve_stale_card(client, tmp_path, monkeypatch):
    path = tmp_path / "cover.jpg"
    Image.new("RGB", (1200, 900), "blue").save(path)
    original = thumbnails._render

    def render(source, size):
        result = original(source, size)
        Image.new("RGB", (200, 300), "red").save(path)
        return result

    monkeypatch.setattr(thumbnails, "_render", render)
    response = client.get("/posters/cover.jpg?thumb=card")
    assert response.content == path.read_bytes()
    assert response.headers["content-length"] == str(len(response.content))
