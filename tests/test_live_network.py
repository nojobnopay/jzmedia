"""Live-only routing, consent, credentials and bounded diagnostics with no upstream I/O."""

from contextlib import contextmanager
import json

import httpx
import pytest

from app import config, viewing
from app.live import gateway, network, sources, storage
from app.network.client import NetworkClient
from app.network.policy import NetworkPolicyError
from app.store import online_network
from test_live_tv import channels, check, play, publish


pytest_plugins = ["test_live_tv"]
PATH = "/api/live/network"
COMPARE = PATH + "/compare"
PROFILES = "/api/online/network/profiles"
PROXY = {"name": "共享测试代理", "mode": "proxy", "proxy_url": "http://127.0.0.1:17890",
         "username": "private-test-user", "password": "private-test-password"}
PLAYLIST = b"#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:21\n#EXTINF:6,\nx.ts\n"
SEGMENT = (b"\x47" + bytes(187)) * 4


def proxy(api):
    return check(api.post(PROFILES, json=PROXY))["id"]


def selection(api):
    publish(api)
    # A newly approved line can be compared even while waiting for its first background check.
    channel = channels(api)[0]
    return {"channel_id": channel["id"], "line_id": channel["lines"][0]["id"], "profile_id": proxy(api)}


def test_live_errors_distinguish_network_and_media_faults_without_echoing_input():
    for code, detail in [("target_dns_timeout", "解析超时"), ("non_public_target_address", "非公网地址"),
                         ("target_host_not_allowed", "未批准"), ("network_timeout", "请求超时"),
                         ("proxy_connection_failed", "代理"), ("unsupported_hls_encryption", "加密")]:
        assert detail in network.reason(Exception(code))
    assert "private-test" not in network.reason(Exception("http_404?token=private-test"))


def test_live_route_inherits_service_and_overrides_subscription_and_media_only(api):
    assert check(api.get(PATH)) == {"mode": "inherit", "profile_id": None, "profiles": [], "effective": "direct"}
    pid = proxy(api)
    online_network.create_network_profile({"name": "直接", "mode": "direct"})
    default = online_network.update_online_network_default({"mode": "proxy", "profile_id": pid})
    result = check(api.get(PATH))
    assert result == {"mode": "inherit", "profile_id": None, "profiles": [{"id": pid, "name": PROXY["name"]}],
                      "effective": "proxy"}
    sid = publish(api)["id"]
    for mode, expected in [("inherit", "proxy"), ("direct", "direct"), ("profile", "proxy")]:
        profile_id = pid if mode == "profile" else None
        result = check(api.patch(PATH, json={"mode": mode, "profile_id": profile_id}))
        assert result["mode"] == mode and result["effective"] == expected
        assert result == check(api.get(PATH))
        for purpose in ("subscription", "media"):
            with sources.network_client(sid, ["tv.example"], purpose) as client:
                assert client.snapshot.mode == expected
                assert bool(client.snapshot.proxy_auth) == (expected == "proxy")
                assert client.snapshot.selected_by == ("application" if mode == "inherit" else "source")
    assert default == online_network.get_online_network_default()
    online_network.update_online_network_default({"mode": "direct"})
    assert api.delete(PROFILES + "/" + pid).status_code == 409
    check(api.patch(PATH, json={"mode": "inherit"}))
    assert api.delete(PROFILES + "/" + pid).status_code == 204


def test_live_route_rejects_invalid_or_unavailable_profiles_and_never_silently_falls_back(api):
    pid = proxy(api)
    sid = publish(api)["id"]
    direct = online_network.create_network_profile({"name": "直连", "mode": "direct"})["id"]
    before = check(api.patch(PATH, json={"mode": "profile", "profile_id": pid}))
    for data in ({}, {"mode": "profile"}, {"mode": "profile", "profile_id": direct},
                 {"mode": "profile", "profile_id": "np_" + "0" * 32}, {"mode": "inherit", "profile_id": pid},
                 {"mode": "direct", "profile_id": pid}, {"mode": "direct", "proxy_url": "private-test"}):
        failed = api.patch(PATH, json=data)
        assert failed.status_code == 422 and "private-test" not in failed.text
        assert check(api.get(PATH)) == before
    with storage.connection(True) as db:
        saved = db.execute("SELECT value FROM app_settings WHERE key=?", (online_network.LIVE_KEY,)).fetchone()[0]
        assert json.loads(saved) == {"mode": "proxy", "profile_id": pid}
        db.execute("UPDATE network_profiles SET credentials_encrypted='broken' WHERE id=?", (pid,))
    with pytest.raises(NetworkPolicyError, match="invalid_network_credentials"):
        sources.network_client(sid, ["tv.example"], "media")
    with storage.connection(True) as db:
        db.execute("UPDATE app_settings SET value='{}' WHERE key=?", (online_network.LIVE_KEY,))
    assert api.get(PATH).status_code == 409
    with pytest.raises(NetworkPolicyError):
        sources.network_client(sid, ["tv.example"], "subscription")
    assert check(api.patch(PATH, json={"mode": "direct"}))["effective"] == "direct"


def test_live_route_change_revokes_existing_sessions_and_invalidates_old_evidence(api):
    sid = publish(api)["id"]
    active = play(api)
    check(api.post("/api/live/sessions/" + active["session_id"] + "/feedback", json={"event": "failed"}))
    with storage.connection(True) as db:
        revision = storage.source(db, sid)["revision"]
        assert db.execute("SELECT count(*) FROM live_health").fetchone()[0] == 1
        db.execute("INSERT OR REPLACE INTO live_checks(line_id,state) VALUES (?,'failed')", (active["line_id"],))
    check(api.patch(PATH, json={"mode": "inherit"}))
    assert gateway.registry.stats()["sessions"] == 1
    check(api.patch(PATH, json={"mode": "direct"}))
    assert gateway.registry.stats()["sessions"] == 0
    assert api.get(active["media_url"]).status_code == 404
    with storage.connection() as db:
        assert storage.source(db, sid)["revision"] == revision + 1
        assert db.execute("SELECT count(*) FROM live_health").fetchone()[0] == 0
        assert db.execute("SELECT count(*) FROM live_checks").fetchone()[0] == 0


def test_service_default_and_shared_proxy_changes_only_invalidate_referencing_routes(api):
    sid = publish(api)["id"]
    pid, other = proxy(api), proxy(api)
    default = "/api/online/network/default"
    rule = {"rule": {"mode": "proxy", "profile_id": pid}}

    def evidence():
        with storage.connection() as db:
            return storage.source(db, sid)["revision"], db.execute("SELECT count(*) FROM live_checks").fetchone()[0]

    def start():
        active = play(api)
        with storage.connection(True) as db:
            db.execute("INSERT OR REPLACE INTO live_checks(line_id,state) VALUES (?,'ready')", (active["line_id"],))
        return evidence()

    revision, count = start()
    check(api.patch(default, json=rule))
    assert not gateway.registry.stats()["sessions"] and evidence() == (revision + 1, 0)
    revision, count = start()
    check(api.patch(default, json=rule))
    check(api.patch(PROFILES + "/" + pid, json={"name": "仅更名"}))
    check(api.patch(PROFILES + "/" + other, json={"proxy_url": "http://127.0.0.1:18885"}))
    assert gateway.registry.stats()["sessions"] == 1 and evidence() == (revision, count)
    check(api.patch(PROFILES + "/" + pid, json={"password": "new-private-test-password"}))
    assert not gateway.registry.stats()["sessions"] and evidence() == (revision + 1, 0)
    check(api.patch(PATH, json={"mode": "profile", "profile_id": pid}))
    revision, count = start()
    check(api.patch(default, json={"rule": {"mode": "direct"}}))
    assert gateway.registry.stats()["sessions"] == 1 and evidence() == (revision, count)
    check(api.patch(PROFILES + "/" + pid, json={"proxy_url": "http://127.0.0.1:18881"}))
    assert not gateway.registry.stats()["sessions"] and evidence() == (revision + 1, 0)


def test_live_compare_explicit_routes_verify_real_manifest_and_video_signature_without_writes(api, monkeypatch):
    options = selection(api)
    pid = options["profile_id"]
    other = proxy(api)
    settings = check(api.patch(PATH, json={"mode": "profile", "profile_id": other}))
    before = storage.sources()
    calls = []

    @contextmanager
    def stream(client, method, url, **kwargs):
        assert method == "GET"
        calls.append((client.snapshot.mode, client.snapshot.profile_id))
        client.targets.resolve(url)
        part = url.endswith("x.ts")
        status = 403 if client.snapshot.mode == "direct" else 200
        data = SEGMENT if part else PLAYLIST
        yield httpx.Response(status, stream=httpx.ByteStream(data), request=httpx.Request(method, url),
                             headers={"Content-Type": "video/mp2t" if part else "application/vnd.apple.mpegurl",
                                      "Content-Length": str(len(data))})

    monkeypatch.setattr(NetworkClient, "stream", stream)
    result = check(api.post(COMPARE, json=options))
    assert calls == [("direct", None), ("proxy", pid), ("proxy", pid)]
    assert result["direct"]["ok"] is False and "403" in result["direct"]["reason"]
    assert result["proxy"]["ok"] is True and "短样本" in result["proxy"]["reason"]
    assert all(type(r["ms"]) is int and r["ms"] >= 0 for r in result.values())
    assert check(api.get(PATH)) == settings and storage.sources() == before
    assert not gateway.registry.stats()["sessions"]
    with storage.connection() as db:
        assert db.execute("SELECT count(*) FROM live_health").fetchone()[0] == 0
        assert db.execute("SELECT count(*) FROM live_checks").fetchone()[0] == 0
        assert db.execute("SELECT count(*) FROM live_watch").fetchone()[0] == 0


def test_live_compare_rejects_unknown_cdn_and_invalid_segment_without_queueing_a_host(api, monkeypatch):
    options = selection(api)
    before = storage.sources()

    @contextmanager
    def stream(client, method, url, **kwargs):
        assert client.targets.resolve(url).host == "tv.example"
        if client.snapshot.mode == "proxy":
            data = PLAYLIST.replace(b"x.ts", b"https://new.example/x.ts?key=private-test")
        else:
            data = b"<p>private-test</p>" if url.endswith("x.ts") else PLAYLIST
        yield httpx.Response(200, stream=httpx.ByteStream(data), request=httpx.Request(method, url),
                             headers={"Content-Type": "application/octet-stream", "Content-Length": str(len(data))})

    monkeypatch.setattr(NetworkClient, "stream", stream)
    result = check(api.post(COMPARE, json=options))
    assert "视频分片" in result["direct"]["reason"] and not result["direct"]["ok"]
    assert "未批准" in result["proxy"]["reason"] and not result["proxy"]["ok"]
    assert storage.sources() == before


def test_live_compare_uses_approved_lines_only_and_requires_explicit_proxy(api):
    options = selection(api)
    for change in ({"channel_id": "other"}, {"line_id": "missing"}, {"url": "private-test"},
                   {"profile_id": None}, {"profile_id": "np_" + "0" * 32}):
        response = api.post(COMPARE, json={**options, **change})
        assert response.status_code in {404, 422}
        assert "private-test" not in response.text
    with storage.connection(True) as db:
        db.execute("UPDATE live_sources SET hosts='[]'")
    assert api.post(COMPARE, json=options).status_code == 404
    check(api.patch("/api/live/settings", json={"enabled": False}))
    assert api.post(COMPARE, json=options).status_code == 403


def test_live_compare_stops_when_selected_proxy_changes_between_requests(api, monkeypatch):
    options = selection(api)
    calls = []

    @contextmanager
    def stream(client, method, url, **kwargs):
        calls.append(client.snapshot.mode)
        online_network.update_network_profile(options["profile_id"], {"proxy_url": "http://127.0.0.1:18881"})
        yield httpx.Response(403, request=httpx.Request(method, url))

    monkeypatch.setattr(NetworkClient, "stream", stream)
    response = api.post(COMPARE, json=options)
    assert response.status_code == 409 and response.json()["code"] == "live_compare_changed"
    assert calls == ["direct"]


def test_live_network_requires_management_and_api_token(api, monkeypatch):
    options = selection(api)
    monkeypatch.setattr(config, "effective_jzmedia_token", lambda: "testing")
    for method, path, body in [("GET", PATH, None), ("PATCH", PATH, {"mode": "direct"}), ("POST", COMPARE, options)]:
        assert viewing.management_path(path, method)
        assert api.request(method, path, json=body).status_code == 401
    assert api.get(PATH, headers={"x-api-token": "testing"}).is_success
    with storage.connection(True) as db:
        db.execute("UPDATE protection_settings SET password_hash='active', revision=revision+1")
    assert api.get(PATH, headers={"x-api-token": "testing"}).status_code == 403
