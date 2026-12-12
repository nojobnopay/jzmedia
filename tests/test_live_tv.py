"""End-to-end catalogue, trust, session and viewing semantics with no external I/O."""
import sqlite3
import time
from types import SimpleNamespace

from fastapi.testclient import TestClient
import pytest

from app import library_paths, secrets, store, viewing
from app.config import settings
from app.live import LiveError, catalog, gateway, playback, sources, storage
from app.main import app
from app.network.targets import TargetPolicyError
from app.online.service import capture_access
from app.store import _base


LIST = """#EXTM3U
#EXTINF:-1 tvg-id="CCTV1.cn@HD",CCTV-1 HD (1080p)
https://tv.example/hd/index.m3u8?sig=private-test
#EXTINF:-1,央视1 高清
https://tv.example/sd/index.m3u8
#EXTINF:-1 tvg-id="JiangsuSatelliteTV.cn@SD",Jiangsu Satellite TV (720p)
https://other.example/js.m3u8
#EXTINF:-1,内网
http://127.0.0.1/secret
#EXTINF:-1,错误
rtmp://abc.example/live
"""


@pytest.fixture
def api(tmp_path, monkeypatch):
    monkeypatch.setattr(_base, "DB_PATH", str(tmp_path / "live.sqlite"))
    monkeypatch.setattr(settings, "data_dir", str(tmp_path / "data"))
    monkeypatch.setattr(settings, "media_root", str(tmp_path / "media"))
    monkeypatch.setattr(secrets, "_key_cache", None)
    library_paths.invalidate_cache()
    store.init_db()
    # Never touch a real DNS server or public endpoint.
    monkeypatch.setattr("app.network.targets._system_addresses", lambda *_: ("8.8.8.8",))
    monkeypatch.setattr("app.network.client.NetworkClient.stream", lambda *_a, **_k: pytest.fail("external I/O"))
    client = TestClient(app)
    assert client.get("/api/viewing/session").is_success
    yield client
    gateway.shutdown()
    client.close()
    library_paths.invalidate_cache()


def check(response):
    assert response.is_success, response.text
    assert response.headers["cache-control"] == "no-store"
    assert "private-test" not in response.text
    return response.json()


def preview(api, **fields):
    return check(api.post("/api/live/sources/preview", json={"name": "测试", **fields}))


def publish(api, content=LIST):
    data = preview(api, content=content)
    return check(api.post("/api/live/sources", json={"ticket": data["ticket"]}))["sources"][-1]


def channels(api):
    return check(api.get("/api/live/channels"))["channels"]


def play(api, **body):
    return check(api.post("/api/live/sessions", json={"channel_id": "cctv_1", **body}))


def test_import_and_ownership(api):
    assert not channels(api)
    data = preview(api, content=LIST)
    assert data["skipped"] == 2 and data["hosts"] == ["other.example", "tv.example"]
    assert [item["name"] for item in data["channels"]] == ["CCTV-1 综合", "江苏卫视"]
    ticket = {"ticket": data["ticket"]}
    other = TestClient(app)
    assert other.get("/api/live/channels").status_code == 401
    other.get("/api/viewing/session")
    assert other.post("/api/live/sources", json=ticket).status_code == 409
    result = check(api.post("/api/live/sources", json=ticket))
    assert api.post("/api/live/sources", json=ticket).status_code == 409
    source = result["sources"][0]
    assert result["enabled"] and source["count"] == 2
    row = channels(api)[0]
    assert row["number"] == 1 and not row["favorite"] and not row["last_played"]
    check(api.put("/api/live/channels/cctv_1/favorite", json={"enabled": True}))
    first = play(api)
    assert first["line_id"] == row["lines"][0]["id"]
    assert first["media_url"] == "/api/live/sessions/" + first["session_id"] + "/media"
    assert other.get(first["media_url"]).status_code == 404
    sid = "/api/live/sessions/" + first["session_id"]
    assert not channels(api)[0]["last_played"]
    check(api.post(sid + "/feedback", json={"event": "playing", "startup_ms": 800, "height": 1080}))
    assert channels(api)[0]["last_played"] and channels(api)[0]["favorite"]
    assert not channels(other)[0]["last_played"] and not channels(other)[0]["favorite"]
    second = play(other)
    check(api.post(sid + "/feedback", json={"event": "failed"}))
    assert not channels(api)[0]["lines"][0]["available"]
    check(api.delete(sid))
    replacement = play(api)
    assert replacement["line_id"] != first["line_id"]
    check(api.delete("/api/live/sessions/" + replacement["session_id"]))
    assert gateway.registry.stats()["sessions"] == 1
    assert second["session_id"] != first["session_id"]
    check(api.patch("/api/live/sources/" + source["id"], json={"enabled": False}))
    assert not channels(api) and gateway.registry.stats()["sessions"] == 0
    assert other.get(second["media_url"]).status_code in {404, 410}
    with storage.connection() as db:
        assert all(secrets.is_encrypted(r[0]) for r in db.execute("SELECT address FROM live_lines"))
        assert db.execute("SELECT count(*) FROM online_progress").fetchone()[0] == 0
    other.close()


def test_manual_quality_exclusion_and_disabling(api):
    publish(api, LIST.replace("央视1 高清", "央视1 (720p)"))
    hd, sd = channels(api)[0]["lines"]
    for expected, params in [(sd, {"line_id": sd["id"]}), (hd, {"quality": "hd"}),
                             (sd, {"quality": "smooth"}), (sd, {"exclude_line_ids": [hd["id"]]})]:
        active = play(api, **params)
        assert active["line_id"] == expected["id"]
        check(api.delete("/api/live/sessions/" + active["session_id"]))
    assert api.post("/api/live/sessions", json={"channel_id": "cctv_1", "line_id": "bad"}).status_code == 404
    assert api.post("/api/live/sessions", json={"channel_id": "cctv_1", "url": "private-test"}).status_code == 422
    play(api)
    check(api.patch("/api/live/settings", json={"enabled": False}))
    assert not channels(api) and not gateway.registry.stats()["sessions"]


def test_refresh_failure_does_not_erase_previous_directory_or_favorites(api, monkeypatch):
    responses = [LIST, None, LIST.replace("tv.example", "new.example")]
    def fake_download(*_):
        value = responses.pop(0)
        if not value:
            raise LiveError("live_network", "读取失败", 502)
        return catalog.parse(value.encode())
    monkeypatch.setattr(sources, "download", fake_download)
    data = preview(api, url="https://directory.example/?token=private-test")
    sid = check(api.post("/api/live/sources", json={"ticket": data["ticket"]}))["sources"][0]["id"]
    check(api.put("/api/live/channels/cctv_1/favorite", json={"enabled": True}))
    path = "/api/live/sources/" + sid
    assert api.post(path + "/refresh").status_code == 502
    assert channels(api)[0]["favorite"]
    sources.refresh_due()
    assert len(responses) == 1
    with storage.connection(True) as db:
        db.execute("UPDATE live_sources SET attempted_at=0")
    sources.refresh_due()
    assert not responses and len(channels(api)) == 1
    assert check(api.get("/api/live/sources"))["sources"][0]["pending_hosts"] == ["new.example"]
    assert api.patch(path, json={"allow_hosts": ["unauthorized.example"]}).status_code == 409
    check(api.patch(path, json={"allow_hosts": ["new.example"]}))
    assert channels(api)[0]["favorite"]
    check(api.delete(path))
    assert not channels(api)
    publish(api)
    assert channels(api)[0]["favorite"]


def test_builtin_requires_review_for_other_hosts(api, monkeypatch):
    playlist = LIST.replace("other.example", "ali-m-l.cztv.com")
    def fake_download(sid, url, builtin):
        assert builtin and sid == catalog.BUILTIN_ID and url == catalog.BUILTIN_URL
        return catalog.parse(playlist.encode(), builtin=True)
    monkeypatch.setattr(sources, "download", fake_download)
    for _ in range(2):
        items = check(api.post("/api/live/sources/builtin"))["sources"]
        assert len(items) == 1 and items[0]["pending_hosts"] == ["tv.example"]
        assert [row["name"] for row in channels(api)] == ["江苏卫视"]
    with sources.network_client(catalog.BUILTIN_ID, ["ali-m-l.cztv.com"], "media") as client:
        with pytest.raises(TargetPolicyError):
            client.targets.resolve("https://cdn.example/seg.ts")
    assert items[0]["pending_channels"]["tv.example"] == ["CCTV-1 综合"]
    assert "cdn.example" in storage.sources()["sources"][0]["pending_hosts"]


@pytest.mark.parametrize("value", ["#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\na.ts",
                                    "#EXTM3U\n#EXTINF:-1,台\nhttp://127.1/a",
                                    "#EXTM3U\n#EXTINF:-1,台\nhttps://[::1]/live",
                                    "#EXTM3U\n#EXTINF:-1,台\nhttps://user:pass@tv.example/",
                                    "#EXTM3U\n#EXTINF:-1,台\nhttp://169.254.169.254/a",
                                    "#EXTM3U\n#EXTINF:-1,台\nhttps://tv.example/file.mp4"])
def test_bad_or_unsafe_catalogue(value):
    with pytest.raises(LiveError):
        catalog.parse(value.encode())


def test_station_variants_and_id_stability():
    names = ["CCTV-5", "CCTV-5+ 体育赛事", "CCTV-4K", "CCTV-4", "CCTV-4 Europe", "江苏卫视 高清", "CCTV-13 新闻"]
    body = "#EXTM3U\n" + "".join(f"#EXTINF:-1,{name}\nhttps://tv.example/{i}.m3u8\n" for i, name in enumerate(names))
    entries = catalog.parse(body.encode()).entries
    assert len({e.channel_id for e in entries}) == len(names)
    assert entries[1].channel_id == "cctv_5plus"
    assert entries[5].channel_id == catalog.parse(LIST.encode()).entries[2].channel_id
    assert entries[-1].channel_id == "cctv_13"


def test_cctv_chinese_names_merge_with_numbered_lines():
    names = ["央视综合", "中央一套", "中央电视台综合频道", "央视新闻", "央视十三套", "CCTV-13 新闻频道", "江苏新闻"]
    body = "#EXTM3U\n" + "".join(f"#EXTINF:-1,{name}\nhttps://tv.example/{i}.m3u8\n" for i, name in enumerate(names))
    entries = catalog.parse(body.encode()).entries
    assert [entry.channel_id for entry in entries[:-1]] == ["cctv_1"] * 3 + ["cctv_13"] * 3
    assert entries[-1].group == "地方台"
    assert "央视新闻" in entries[5].aliases


def test_ownership_revocation_management_and_children(api):
    publish(api)
    active = play(api)
    with storage.connection(True) as db:
        db.execute("UPDATE protection_settings SET password_hash='active',revision=revision+1")
        db.execute("UPDATE viewing_sessions SET mode='children',generation=generation+1")
    gateway.maintain()
    assert not gateway.registry.stats()["sessions"]
    assert api.get("/api/live/channels").status_code == 403
    assert api.get(active["media_url"]).status_code == 403
    assert api.get("/api/live/sources").status_code == 403
    assert viewing.management_path("/api/live/sources/preview", "POST")
    assert not viewing.management_path(active["media_url"], "GET")


def test_probe_sustainability_and_feedback_priority(api, monkeypatch):
    publish(api)
    with storage.connection() as db:
        owner = db.execute("SELECT token_hash FROM viewing_sessions").fetchone()[0]
    access = capture_access(SimpleNamespace(headers={}, cookies=api.cookies))
    assert owner == access.owner
    lines = storage.lines(access, "cctv_1")
    monkeypatch.setattr(playback, "sample", lambda row: 0.8 if row["height"] else 2.0)
    playback._probe(access, "cctv_1")
    assert play(api)["line_id"] == lines[1]["id"]
    storage.sample_result(lines[1], False, None, int(time.time())-10)
    assert channels(api)[0]["lines"][1]["available"]


def test_probe_rechecks_recent_failure_without_retesting_healthy_line(api, monkeypatch):
    publish(api)
    access = capture_access(SimpleNamespace(headers={}, cookies=api.cookies))
    lines = storage.lines(access, "cctv_1")
    now = int(time.time())
    monkeypatch.setattr(time, "time", lambda: now - 1)
    storage.sample_result(lines[0], False, None, now - 1)
    storage.sample_result(lines[1], True, 2.0, now - 1)
    monkeypatch.setattr(time, "time", lambda: now)
    sampled = []
    monkeypatch.setattr(playback, "sample", lambda row: sampled.append(row["id"]) or 2.0)
    playback._probe(access, "cctv_1")
    assert sampled == [lines[0]["id"]]
    assert all(line["available"] for line in channels(api)[0]["lines"])


def test_v41_migration_is_idempotent(api):
    with sqlite3.connect(_base.DB_PATH) as db:
        for table in ("live_health", "live_watch", "live_lines", "live_channels", "live_sources"):
            db.execute(f"DROP TABLE {table}")
        db.execute("PRAGMA user_version=41")
    store.init_db()
    store.init_db()
    assert storage.sources() == {"enabled": False, "sources": []}
