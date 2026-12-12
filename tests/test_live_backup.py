"""Move only live source settings between servers with independent data keys."""

import json
from pathlib import Path
from types import SimpleNamespace

from fastapi.testclient import TestClient
import pytest

from app import secrets, store, viewing
from app.config import settings
from app.live import backup, catalog, pages, sources, storage
from app.main import app
from app.store import _base


PASSWORD = "备份 private-test 密码"
ADDRESS = "https://subscription.example/channels?access_token=private-test"
CHANNELS = """#EXTM3U
#EXTINF:-1 tvg-id="custom1" group-title="江苏",本地频道 (1080p)
https://media.example/one.m3u8?sig=private-test
#EXTINF:-1 tvg-id="custom1" group-title="江苏",本地频道 (720p)
https://media.example/two.m3u8
"""
WEB = {"name": "自定义台", "url": "https://tv.example.org/"}


@pytest.fixture
def server(tmp_path, monkeypatch):
    clients = []
    monkeypatch.setattr(secrets, "_key_cache", None)
    monkeypatch.setattr(settings, "media_root", str(tmp_path / "media"))
    monkeypatch.setattr("app.network.targets._system_addresses", lambda *_: pytest.fail("unexpected DNS"))
    monkeypatch.setattr("app.network.client.NetworkClient.stream", lambda *a, **k: pytest.fail("unexpected request"))

    def create(name):
        monkeypatch.setattr(_base, "DB_PATH", str(tmp_path / (name + ".sqlite")))
        monkeypatch.setattr(settings, "data_dir", str(tmp_path / name))
        secrets.reset_cache()
        store.init_db()
        client = TestClient(app)
        clients.append(client)
        assert client.get("/api/viewing/session").is_success
        return client

    yield create
    backup.clear_tickets()
    for client in clients:
        client.close()


def post(api, path, data, code=200):
    response = api.post("/api/live/backup/" + path, json=data)
    assert response.status_code == code, response.text[:120]
    assert response.headers.get("cache-control") == "no-store"
    assert "private-test" not in response.text
    return response.json()


def export(api):
    return post(api, "export", {"password": PASSWORD})["content"]


def preview(api, content, code=200):
    return post(api, "preview", {"password": PASSWORD, "content": content}, code)


def confirm(api, info, code=200):
    return post(api, "confirm", {"ticket": info["ticket"]}, code)


def add(api, name, **fields):
    data = api.post("/api/live/sources/preview", json=dict(name=name, **fields)).json()
    result = api.post("/api/live/sources", json={"ticket": data["ticket"]})
    assert result.is_success
    return result.json()["sources"][-1]["id"]


def test_encrypted_backup_roundtrip_all_kinds_and_fresh_key(server, monkeypatch):
    origin = server("old")

    def download(sid, address, builtin):
        if builtin:
            assert (sid, address) == (catalog.BUILTIN_ID, catalog.BUILTIN_URL)
            channels = [f"#EXTINF:-1,{label}\nhttps://pending.example/{i}.m3u8"
                        for i, label in enumerate(["CCTV-1", "CCTV-4K", "CCTV5+", "CCTV-8K"])]
            return catalog.parse(("#EXTM3U\n" + "\n".join(channels)).encode(), builtin=True)
        assert address == ADDRESS
        return catalog.parse(CHANNELS.replace("custom1", "other").encode())

    monkeypatch.setattr(sources, "download", download)
    for key in ["domestic", "regional", "builtin"]:
        assert origin.post("/api/live/sources/" + key).is_success
    sid = add(origin, "网络列表", url=ADDRESS)
    storage.record_pending(sid, "approved.example")
    storage.patch_source(sid, False, ["approved.example"])
    storage.record_pending(sid, "pending.example")
    add(origin, "文件列表", content=CHANNELS)
    for quality in ("720p", "4k"):
        add(origin, "单频道", stream_url=f"https://single.example/{quality}.m3u8?auth=private-test")
    with storage.connection(True) as db:
        pages.replace(db, [WEB])
        db.execute("UPDATE live_sources SET error='unrelated-live-failure'")
        db.execute("INSERT INTO live_checks(line_id,state) SELECT id,'ready' FROM live_lines")
        before = [tuple(r) for r in db.execute("SELECT * FROM live_channels ORDER BY id")]
    old_key = Path(secrets.key_path()).read_bytes()
    content = export(origin)
    assert content != export(origin) and "media.example" not in content and "单频道" not in content
    monkeypatch.setattr(sources, "download", lambda *a: pytest.fail("unexpected download"))
    target = server("new")
    info = preview(target, content)
    assert not storage.sources()["sources"] and not Path(secrets.key_path()).exists()
    assert info["enabled"] and info["enable_changed"] and info["replace_pages"]
    assert len(info["sources"]) == 7
    assert info["sources"][2]["count"] == 4
    assert info["sources"][2]["hosts"] == ["iptv-org.github.io"]
    assert info["sources"][2]["pending_hosts"] == ["pending.example"]
    assert info["sources"][3]["hosts"] == ["approved.example", "media.example", "subscription.example"]
    assert info["sources"][3]["pending_hosts"] == ["pending.example"]
    assert info["sources"][4]["count"] == 1
    assert confirm(target, info) == {"added_sources": 7, "added_pages": 1, "skipped": 0}
    assert old_key != Path(secrets.key_path()).read_bytes()
    with storage.connection() as db:
        assert [tuple(r) for r in db.execute("SELECT * FROM live_channels ORDER BY id")] == before
        assert [p["name"] for p in pages.listing(db)] == [WEB["name"]]
        assert storage.enabled(db)
        row = db.execute("SELECT * FROM live_sources WHERE kind='url'").fetchone()
        assert not row["enabled"] and not row["error"]
        assert secrets.decrypt_str(row["address"]) == ADDRESS
        assert set(json.loads(row["hosts"])) == {"approved.example", "media.example"}
        assert json.loads(row["pending"]) == ["pending.example"]
        assert all(secrets.is_encrypted(line[0]) for line in db.execute("SELECT address FROM live_lines"))
        assert db.execute("SELECT count(*) FROM live_checks").fetchone()[0] == 0
        assert db.execute("""SELECT count(*) FROM live_lines l JOIN live_channels c ON l.channel_id=c.id
                             WHERE c.name='单频道'""").fetchone()[0] == 2
    assert confirm(target, preview(target, content)) == {"added_sources": 0, "added_pages": 0, "skipped": 8}


def test_merge_preserves_existing_sources_pages_and_switch(server):
    origin = server("old")
    add(origin, "文件列表", content=CHANNELS)
    add(origin, "重名", stream_url="https://stream.example/a.m3u8")
    add(origin, "原名称", stream_url="https://stream.example/b.m3u8")
    with storage.connection(True) as db:
        pages.replace(db, [WEB, {"name": "新台", "url": "https://new.example.org/"}])
    content = export(origin)
    target = server("new")
    add(target, "重名", stream_url="https://stream.example/untouched.m3u8")
    add(target, "改名", stream_url="https://stream.example/b.m3u8")
    add(target, "已有文件", content=CHANNELS.replace("本地频道", "现用台名").replace("media.", "existing."))
    assert target.patch("/api/live/settings", json={"enabled": False}).is_success
    with storage.connection(True) as db:
        pages.add(db, WEB["name"], "https://keep.example.org/")
        existing = [tuple(r) for r in db.execute("SELECT * FROM live_sources ORDER BY rowid")]
    info = preview(target, content)
    assert not info["enabled"] and not info["replace_pages"] and not info["enable_changed"]
    assert confirm(target, info) == {"added_sources": 1, "added_pages": 1, "skipped": 3}
    with storage.connection() as db:
        assert not storage.enabled(db)
        assert [tuple(r) for r in db.execute("SELECT * FROM live_sources ORDER BY rowid LIMIT 3")] == existing
        assert db.execute("SELECT count(*) FROM live_channels WHERE name='现用台名'").fetchone()[0] == 1
        assert [p["url"] for p in pages.listing(db)][-2:] == ["https://keep.example.org/", "https://new.example.org/"]


def test_bad_password_invalid_payload_and_protection(server):
    api = server("old")
    add(api, "单频道", stream_url="https://media.example/one.m3u8")
    content = export(api)
    for value in [" ", "短密码", " " * 8, "a" * 129]:
        post(api, "export", {"password": value}, 422)
    post(api, "preview", {"password": "wrong-password", "content": content}, 422)
    preview(api, content[:-8] + "ABCD1234", 422)
    preview(api, "invalid-private-test", 422)
    archive = backup._decode(PASSWORD, content)
    archive.sources[0].lines[0].url = "http://127.0.0.1/live.m3u8"
    preview(api, backup._encode(PASSWORD, archive), 422)
    archive.sources[0].lines[0].url = "https://media.example/channel.m3u8"
    archive.sources[0].hosts.append("127.0.0.1")
    preview(api, backup._encode(PASSWORD, archive), 422)
    archive.sources[0].hosts.pop()
    archive.sources[0].id = catalog.BUILTIN_ID
    archive.sources[0].kind = "builtin"
    archive.sources[0].address = ADDRESS
    preview(api, backup._encode(PASSWORD, archive), 422)
    archive.sources[0].id = catalog.REGIONAL_ID
    archive.sources[0].address = ""
    preview(api, backup._encode(PASSWORD, archive), 422)
    with backup._exclusive():
        preview(api, content, 429)
    assert not backup._tickets
    for path in ("export", "preview", "confirm"):
        assert viewing.management_path("/api/live/backup/" + path, "POST")
    with storage.connection(True) as db:
        db.execute("UPDATE protection_settings SET password_hash='active',revision=revision+1")
    assert api.post("/api/live/backup/export", json={"password": PASSWORD}).status_code == 403


def test_restore_ticket_scoped_one_time_and_detects_new_conflict(server, monkeypatch):
    origin = server("old")
    add(origin, "原台", stream_url="https://stream.example/first.m3u8")
    content = export(origin)
    target = server("new")
    info = preview(target, content)
    other = TestClient(app)
    try:
        assert other.get("/api/viewing/session").is_success
        confirm(other, info, 409)
        add(target, "原台", stream_url="https://stream.example/other.m3u8")
        assert confirm(target, info, 409)["code"] == "live_backup_changed"
        confirm(target, info, 409)
        info = preview(target, content)
        now = backup.time.monotonic()
        monkeypatch.setattr(backup, "time", SimpleNamespace(monotonic=lambda: now + 301, time=backup.time.time))
        confirm(target, info, 409)
        backup.clear_tickets(expired_only=True)
        assert not backup._tickets
    finally:
        other.close()


def test_failed_restore_rolls_back_prior_inserts(server, monkeypatch):
    origin = server("old")
    for i in range(2):
        add(origin, f"台{i}", stream_url=f"https://stream.example/{i}.m3u8")
    content = export(origin)
    target = server("new")
    info = preview(target, content)
    publish = storage.publish

    def fail_second(sid, name, *args, **kwargs):
        if name == "台1":
            raise secrets.SecretError("private-test")
        publish(sid, name, *args, **kwargs)

    monkeypatch.setattr(storage, "publish", fail_second)
    confirm(target, info, 503)
    assert not storage.sources()["sources"] and not storage.sources()["enabled"]
    confirm(target, info, 409)
