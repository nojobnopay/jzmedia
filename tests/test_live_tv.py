"""End-to-end catalogue, trust, session and viewing semantics with no external I/O."""
import asyncio
from contextlib import contextmanager
import sqlite3
import time
from types import SimpleNamespace

from fastapi.testclient import TestClient
import httpx
import pytest

from app import library_paths, secrets, store, viewing
from app.config import settings
from app.live import LiveError, catalog, checks, domestic, gateway, playback, sources, storage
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
    return check(api.get("/api/live/channels?include_unavailable=true"))["channels"]


def play(api, **body):
    return check(api.post("/api/live/sessions", json={"channel_id": "cctv_1", **body}))


def test_official_pages_are_separate_from_streams_and_require_live_access(api):
    path = "/api/live/channels"
    assert not check(api.get(path)).get("official_pages")
    check(api.patch("/api/live/settings", json={"enabled": True}))
    listing = check(api.get(path))
    pages = listing["official_pages"]
    assert not listing["channels"] and not any(listing["summary"].values())
    assert {page["name"]: page["url"] for page in pages} == {
        "临安综合": "https://web.guangdianyun.tv/tv/2747?uin=3568",
        "杭州综合": "https://tv.hoolo.tv/",
        "杭州西湖明珠": "https://tv.hoolo.tv/xhmz/",
        "杭州生活": "https://tv.hoolo.tv/hzsh/",
        "杭州影视": "https://tv.hoolo.tv/utv/",
        "杭州青少·体育": "https://tv.hoolo.tv/hzse/",
        "苏州新闻综合": "https://www.csztv.com/zhibo1.shtml",
        "苏州社会经济": "https://www.csztv.com/zhibo2.shtml",
        "苏州文化生活": "https://www.csztv.com/zhibo3.shtml",
        "苏州生活资讯": "https://www.csztv.com/zhibo4.shtml",
    }
    for page in pages:
        city = "苏州" if page["name"].startswith("苏州") else "杭州"
        assert any(city in alias for alias in page["aliases"])
    assert "苏州一套" in next(p["aliases"] for p in pages if p["name"] == "苏州新闻综合")
    assert "www.csztv.com" not in domestic.regional_playlist().hosts | domestic.playlist().hosts
    publish(api)
    all_lines = check(api.get(path + "?include_unavailable=true"))
    assert all_lines["official_pages"] == pages
    assert len(all_lines["channels"]) == 2 and all_lines["summary"]["pending"] == 3
    check(api.patch("/api/live/settings", json={"enabled": False}))
    assert not check(api.get(path)).get("official_pages")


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


def test_domestic_is_offline_opt_in_and_merges_independent_lines(api):
    data = domestic.playlist()
    assert not data.skipped
    assert not check(api.get("/api/live/sources"))["sources"]
    for _ in range(2):
        items = check(api.post("/api/live/sources/domestic"))["sources"]
        assert len(items) == 1 and items[0]["directory"] == "domestic"
        assert items[0]["summary"]["pending"] == len(data.entries)
        assert not items[0]["pending_hosts"]
    sid = catalog.DOMESTIC_ID
    check(api.post(f"/api/live/sources/{sid}/refresh"))
    names = {row["name"]: row for row in channels(api)}
    assert {"CCTV-1 综合", "CCTV-13 新闻", "湖南卫视", "江苏卫视", "浙江卫视"} <= names.keys()
    assert {"CCTV-3 综艺", "北京卫视", "河南卫视", "清河经济综艺", "平泉影视", "浙江教科影视",
            "内蒙古文体娱乐", "金鹰卡通", "北京卡酷少儿"} <= names.keys()
    assert names["CCTV-5 体育"]["number"] == 5
    assert names["CCTV-6 电影"]["number"] == 6
    assert names["CCTV-5+ 体育赛事"]["id"] == "cctv_5plus"
    assert len({row["number"] for row in names.values()}) == len(names)
    for cid, key in (("cctv_5", "G_CCTV-5-HQ"), ("cctv_5plus", "G_CCTV-5PLUS"), ("cctv_6", "G_CCTV-6-HQ")):
        line, = [entry for entry in data.entries if entry.channel_id == cid]
        assert line.height == 1080 and line.url.endswith(f"/{key}/{key}.m3u8")
    assert not check(api.get("/api/live/channels"))["channels"]
    for name in ("浙江卫视", "河北卫视", "甘肃卫视"):
        assert len({entry.host for entry in data.entries if entry.name == name}) >= 2
    publish(api)
    assert len(channels(api)[0]["lines"]) == 3
    assert check(api.post(f"/api/live/sources/{sid}/probe"))["started"]
    assert not check(api.post(f"/api/live/sources/{sid}/probe"))["started"]


def test_startup_syncs_enabled_presets_before_probing_and_preserves_consent(api, monkeypatch):
    sid = catalog.DOMESTIC_ID
    data = domestic.playlist()
    old = catalog.Catalogue([e for e in data.entries if e.channel_id in {"cctv_1", "cctv_3"}], 0)
    storage.publish(sid, "国内电视台精选", "builtin", "", old, activate=True)
    check(api.put("/api/live/channels/cctv_1/favorite", json={"enabled": True}))
    first, = checks.due(1)
    assert checks.finish(first, int(time.time()), speed=2.0)
    monkeypatch.setattr(checks, "monitor", lambda stop: stop.wait())

    async def restart():
        await playback.start()
        await playback.shutdown()

    asyncio.run(restart())
    ready, = check(api.get("/api/live/channels"))["channels"]
    assert ready["favorite"] and ready["lines"][0]["id"] == first["id"]
    by_id = {row["id"]: row for row in channels(api)}
    assert {"cctv_5", "cctv_5plus", "cctv_6"} <= by_id.keys()
    assert by_id["cctv_6"]["lines"][0]["state"] == "pending"
    item, = storage.sources()["sources"]
    host = "jwcdnqx.hebyun.com.cn"
    assert set(item["pending_channels"][host]) == {"平泉影视", "清河经济综艺"}
    with storage.connection() as db:
        synced = storage.source(db, sid)
    asyncio.run(restart())
    with storage.connection() as db:
        assert storage.source(db, sid) == synced
    check(api.patch(f"/api/live/sources/{sid}", json={"allow_hosts": [host]}))
    assert {"平泉影视", "清河经济综艺"} <= {row["name"] for row in channels(api)}


def test_hd_bundled_lines_keep_existing_station_and_host_approval(api):
    data = domestic.playlist()
    host = "ali-xwl.cztv.com"
    added = [line for line in data.entries
             if line.host == host and line.height >= 1080 and line.name != "浙江教科影视"]
    assert len(added) == 8
    assert all(line.url.startswith(f"https://{host}/live/") and "?" not in line.url for line in added)
    assert {line.name for line in added if line.height == 1080} == {
        "浙江卫视", "浙江钱江都市", "浙江经济生活", "浙江民生休闲", "浙江新闻", "浙江少儿", "浙江国际"}
    previous = catalog.Catalogue([line for line in data.entries if line not in added], 0)
    assert previous.hosts == data.hosts
    storage.publish(catalog.DOMESTIC_ID, "国内电视台精选", "builtin", "", previous, activate=True)
    old = next(item for item in channels(api) if item["name"] == "浙江卫视")
    check(api.put("/api/live/channels/sat_zhejiang/favorite", json={"enabled": True}))
    sources.sync_bundled()
    stations = {item["name"]: item for item in channels(api)}
    current = stations["浙江卫视"]
    assert current["id"] == old["id"] and current["favorite"]
    assert {line["id"] for line in current["lines"]} > {line["id"] for line in old["lines"]}
    assert sorted(line["height"] for line in current["lines"]) == [720, 1080, 1080]
    assert stations["浙江卫视 4K"]["id"] != current["id"]
    assert stations["浙江卫视 4K"]["lines"][0]["height"] == 2160
    assert not storage.sources()["sources"][0]["pending_hosts"]


def test_bundled_sync_skips_disabled_and_removed_sources(api):
    sid = catalog.DOMESTIC_ID
    old = catalog.Catalogue([e for e in domestic.playlist().entries if e.channel_id == "cctv_1"], 0)
    storage.publish(sid, "国内电视台精选", "builtin", "", old, activate=True)
    check(api.patch("/api/live/settings", json={"enabled": False}))
    sources.sync_bundled()
    assert not storage.sources()["enabled"] and storage.sources()["sources"][0]["count"] == 1
    check(api.patch(f"/api/live/sources/{sid}", json={"enabled": False}))
    check(api.patch("/api/live/settings", json={"enabled": True}))
    assert not channels(api) and storage.sources()["sources"][0]["count"] == 1
    check(api.patch(f"/api/live/sources/{sid}", json={"enabled": True}))
    assert "cctv_5" in {row["id"] for row in channels(api)}
    check(api.delete(f"/api/live/sources/{sid}"))
    sources.sync_bundled()
    assert not storage.sources()["sources"]


def test_probe_sustainability_and_feedback_priority(api):
    publish(api)
    access = capture_access(SimpleNamespace(headers={}, cookies=api.cookies))
    lines = storage.lines(access, "cctv_1")
    assert check(api.get("/api/live/channels"))["summary"] == dict(ready=0, pending=3, failed=0)
    for item in lines:
        line = next(row for row in checks.due(2) if row["id"] == item["id"])
        assert checks.finish(line, int(time.time()), speed=0.8 if line["height"] else 2.0)
    assert play(api)["line_id"] == lines[1]["id"]
    storage.connection_failed(lines[1], int(time.time()) - 10)
    assert channels(api)[0]["lines"][1]["available"]
    assert len(check(api.get("/api/live/channels"))["channels"]) == 1


def test_recheck_failure_backoff_expiration_and_revision_fence(api, monkeypatch):
    source = publish(api)
    now = int(time.time())
    first, second = checks.due(2)
    assert checks.finish(first, now, "视频分片请求超时")
    assert checks.finish(second, now, speed=2)
    assert not checks.finish(first, now, speed=1)
    # The second line on the same host is already being sampled.
    active_ids = [row["id"] for row in checks.due(2)]
    assert active_ids and first["id"] not in active_ids
    assert channels(api)[0]["lines"][0]["state"] == "failed"
    monkeypatch.setattr(time, "time", lambda: now + 1810)
    retry, = checks.due(2, active_ids)
    assert retry["id"] == first["id"]
    assert retry["attempts"] == 1 and not channels(api)[0]["lines"][0]["available"]
    assert check(api.post("/api/live/channels/cctv_1/probe"))["started"]
    assert not check(api.post("/api/live/channels/cctv_1/probe"))["started"]
    assert not checks.finish(retry, now)
    renewed = checks.due(1)[0]
    assert renewed["id"] == first["id"]
    storage.patch_source(source["id"], False, [])
    assert checks.read(renewed) is None and not checks.finish(renewed, now)
    storage.patch_source(source["id"], True, [])
    monkeypatch.setattr(time, "time", lambda: now + 21660)
    assert not check(api.get("/api/live/channels"))["channels"]


@pytest.mark.parametrize("sequence,changed,ready", [(10, True, False), (11, False, False), (11, True, True)])
def test_advancing_media_requires_new_segment_and_bytes(api, monkeypatch, sequence, changed, ready):
    publish(api)
    line = checks.due(1)[0]
    reads = []

    @contextmanager
    def stream(client, method, url, **kwargs):
        reads.append(url)
        part = "sample.ts" in url
        seq = 10 if len(reads) <= 2 else sequence
        if part:
            data = (b"\x47" + bytes(187)) * 4 + bytes([changed and len(reads) > 2])
        else:
            data = (f"#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:{seq}\n"
                    f"#EXTINF:6,\nsample.ts?token={len(reads)}\n").encode()
        yield httpx.Response(200, stream=httpx.ByteStream(data), request=httpx.Request(method, url),
                             headers={"Content-Type": "video/mp2t" if part else "application/vnd.apple.mpegurl",
                                      "Content-Length": str(len(data))})

    class NoDelay:
        def is_set(self):
            return False

        async def wait(self):
            raise asyncio.TimeoutError

    monkeypatch.setattr("app.network.client.NetworkClient.stream", stream)
    asyncio.run(checks.inspect_line(line, asyncio.Semaphore(1), NoDelay(), asyncio.Lock()))
    assert len(reads) == 4
    assert bool(check(api.get("/api/live/channels"))["channels"]) == ready
    result = channels(api)[0]["lines"][0]
    assert result["available"] == ready
    assert result["media_kbps"] == (1.0 if ready else None)
    assert ready or "冻结" in result["reason"]


def test_changed_network_before_registration_cannot_open_old_session(api, monkeypatch):
    publish(api)
    create = gateway.create

    def changed(**kwargs):
        with storage.connection(True) as db:
            db.execute("UPDATE live_sources SET revision=revision+1")
        return create(**kwargs)

    monkeypatch.setattr(gateway, "create", changed)
    assert api.post("/api/live/sessions", json={"channel_id": "cctv_1"}).status_code == 403
    assert not gateway.registry.stats()["sessions"]


def test_manual_recheck_keeps_ready_until_failure_and_rejects_stale_writes(api, monkeypatch):
    publish(api)
    now = int(time.time())
    assert checks.finish(checks.due(1)[0], now)
    active = play(api)
    assert checks.request(channel="cctv_1")
    inflight = checks.due(1)[0]
    assert inflight["id"] == active["line_id"]
    info = check(api.get("/api/live/channels"))
    assert info["rechecking"] and info["channels"]
    monkeypatch.setattr(time, "time", lambda: now + 35)
    assert not checks.request(channel="cctv_1")
    check(api.post("/api/live/sessions/" + active["session_id"] + "/feedback", json={"event": "failed"}))
    assert not checks.finish(inflight, now, speed=4)
    assert not check(api.get("/api/live/channels"))["channels"]
    assert api.post("/api/live/sessions", json={"channel_id": "cctv_1"}).status_code == 404
    assert play(api, line_id=active["line_id"])["line_id"] == active["line_id"]


def test_disabling_source_between_manifest_and_segment_cancels_io(api, monkeypatch):
    source = publish(api)
    line = checks.due(1)[0]
    calls = []

    @contextmanager
    def stream(client, method, url, **kwargs):
        calls.append(url)
        data = b"#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6,\nx.ts\n"
        yield httpx.Response(200, stream=httpx.ByteStream(data), request=httpx.Request(method, url),
                             headers={"Content-Type": "application/vnd.apple.mpegurl",
                                      "Content-Length": str(len(data))})
        storage.patch_source(source["id"], False, [])

    monkeypatch.setattr("app.network.client.NetworkClient.stream", stream)
    assert checks.read(line) is None and len(calls) == 1


def test_corrupt_line_credentials_fail_once_and_back_off(api):
    publish(api)
    line = checks.due(1)[0]
    line["address"] = "invalid-token"
    asyncio.run(checks.inspect_line(line, asyncio.Semaphore(1), asyncio.Event(), asyncio.Lock()))
    result = channels(api)[0]["lines"][0]
    assert result["state"] == "failed" and "凭据" in result["reason"]
    assert all(x["id"] != line["id"] for x in checks.due(2))


def test_v42_migration_keeps_subscriptions_and_watch_state_pending(api):
    publish(api)
    check(api.put("/api/live/channels/cctv_1/favorite", json={"enabled": True}))
    with sqlite3.connect(_base.DB_PATH) as db:
        db.execute("DROP TABLE live_checks")
        db.execute("PRAGMA user_version=42")
    store.init_db()
    store.init_db()
    assert channels(api)[0]["favorite"]
    assert check(api.get("/api/live/channels"))["summary"]["pending"] == 3


def test_v41_migration_is_idempotent(api):
    with sqlite3.connect(_base.DB_PATH) as db:
        for table in ("live_checks", "live_health", "live_watch", "live_lines", "live_channels", "live_sources"):
            db.execute(f"DROP TABLE {table}")
        db.execute("PRAGMA user_version=41")
    store.init_db()
    store.init_db()
    assert storage.sources() == {"enabled": False, "sources": []}


def test_regional_directory_is_opt_in_idempotent_and_retains_local_ids(api):
    data = domestic.regional_playlist()
    assert not data.skipped and len(data.entries) == 9
    assert data.hosts == {"live-auth.51kandianshi.com", "l.cztvcloud.com"}
    assert not check(api.get("/api/live/sources"))["sources"]
    original = publish(api, '#EXTM3U\n#EXTINF:-1 group-title="苏州",苏州4K 影像长廊 (720p)\n'
                            'https://other.example/backup.m3u8\n')
    cid = channels(api)[0]["id"]
    check(api.put(f"/api/live/channels/{cid}/favorite", json={"enabled": True}))
    for _ in range(2):
        result = check(api.post("/api/live/sources/regional"))
        assert result["enabled"] and len(result["sources"]) == 2
        assert result["sources"][0]["id"] == original["id"]
        item = result["sources"][1]
        assert item["directory"] == "regional" and item["count"] == 7
        assert not item["pending_hosts"] and item["summary"]["pending"] == 9
    by_name = {row["name"]: row for row in channels(api)}
    assert len(by_name) == 7
    assert len(by_name["杭州萧山综合"]["lines"]) == 2
    assert by_name["苏州4K 影像长廊"]["favorite"]
    assert [r["height"] for r in by_name["苏州4K 影像长廊"]["lines"]] == [720, 720, 2160]
    check(api.post("/api/live/sources/" + catalog.REGIONAL_ID + "/refresh"))
    check(api.patch("/api/live/sources/" + catalog.REGIONAL_ID, json={"enabled": False}))
    assert len(channels(api)) == 1
    check(api.post("/api/live/sources/regional"))
    assert len(channels(api)) == 7


def test_single_channel_uses_preview_without_downloading_or_echoing_media(api):
    url = "https://test.example/stream.m3u8?sig=private-test"
    item = preview(api, name="本地测试台 (720p)", stream_url=url)
    assert item["hosts"] == ["test.example"] and not item["skipped"]
    assert item["channels"] == [{"name": "本地测试台", "group": "地方台"}]
    assert not channels(api)
    body = {"ticket": item["ticket"]}
    source = check(api.post("/api/live/sources", json=body))["sources"][0]
    assert source["kind"] == "file" and source["summary"]["pending"] == 1
    assert api.post("/api/live/sources", json=body).status_code == 409
    line = channels(api)[0]["lines"][0]
    assert line["height"] == 720 and not line["available"]
    with storage.connection() as db:
        cipher = db.execute("SELECT address FROM live_lines").fetchone()[0]
        assert cipher != url and secrets.decrypt_str(cipher) == url
    assert api.post(f"/api/live/sources/{source['id']}/refresh").status_code == 422


def test_single_channel_rejects_unsafe_input_before_network_or_storage(api):
    valid = {"name": "测试", "stream_url": "https://tv.example/stream.m3u8"}
    for more in ({"url": "https://tv.example/list"}, {"content": LIST}, {"name": "测试\n#EXTINF:-1,台"},
                 {"stream_url": "https://tv.example/list.m3u"}, {"stream_url": "http://127.0.0.1/live"},
                 {"stream_url": "https://tv.example/show.html"}, {"stream_url": "https://user:pass@tv.example/live"},
                 {"stream_url": "https://tv.example/show.m3u8\nhttp://other.example/extra"}):
        assert api.post("/api/live/sources/preview", json={**valid, **more}).status_code == 422
    assert not check(api.get("/api/live/sources"))["sources"]


def test_websites_are_manageable_without_stream_permissions(api):
    path = "/api/live/pages"
    original = check(api.get("/api/live/sources"))
    assert not original["pages_modified"]
    default = original["official_pages"]
    assert len(default) == 10 and all(not p["custom"] for p in default)
    body = {"name": "新增频道", "url": "https://LIVE.example.com:443/watch?channel=12"}
    added = check(api.post(path, json=body))
    assert added["pages_modified"] and not added["enabled"] and not added["sources"]
    page = added["official_pages"][-1]
    assert page["custom"] and page["url"] == "https://live.example.com/watch?channel=12"
    assert api.post(path, json=body).status_code == 409
    assert api.post(path, json={**body, "name": "另一名称"}).status_code == 409
    assert not check(api.get("/api/live/channels")).get("official_pages")
    check(api.patch("/api/live/settings", json={"enabled": True}))
    listing = check(api.get("/api/live/channels"))
    assert listing["official_pages"][-1] == page and not listing["channels"]
    stale = path + "/" + default[0]["id"]
    new = check(api.put(stale, json={"name": "新名称", "url": "https://new.example.com/"}))
    assert new["official_pages"][0]["custom"] and not new["official_pages"][0]["aliases"]
    assert api.delete(stale).status_code == 409
    for entry in new["official_pages"]:
        check(api.delete(path + "/" + entry["id"]))
    assert not check(api.get("/api/live/channels"))["official_pages"]
    reset = check(api.post(path + "/reset"))
    assert reset["official_pages"] == default and not reset["pages_modified"]
    assert reset["enabled"] and not reset["sources"]


def test_websites_reject_non_public_links_and_private_credentials(api):
    for url in ("http://example.com/", "https://localhost/", "https://a.local/", "https://[::1]/",
                "https://127.0.0.1/", "https://192.168.1.1/", "https://8.8.8.8/", "https://tv.lan/",
                "https://live.example.com:8080/", "https://a:b@example.com/", "https://example.com/%5c",
                "https://example.com/live.m3u8", "javascript:void(0)", "https://example.com/#live",
                "https://example.com/%ff", "https://example.com/%C2%80",
                "https://example.com/live?%74oken=private-test", "https://example.com/?auth_key=private-test"):
        response = api.post("/api/live/pages", json={"name": "测试", "url": url})
        assert response.status_code == 422 and "private-test" not in response.text
    assert not check(api.get("/api/live/sources"))["pages_modified"]


def test_management_routes_are_closed_to_children(api):
    with storage.connection(True) as db:
        db.execute("UPDATE protection_settings SET password_hash='active',revision=revision+1")
        db.execute("UPDATE viewing_sessions SET mode='children',generation=generation+1")
    for method, suffix in (("POST", "sources/regional"), ("POST", "pages"), ("DELETE", "pages/abc"),
                           ("PUT", "pages/abc"), ("POST", "pages/reset"), ("POST", "sources/preview"),
                           ("POST", "backup/export"), ("POST", "backup/preview"), ("POST", "backup/confirm")):
        assert api.request(method, "/api/live/" + suffix, json={}).status_code == 403
