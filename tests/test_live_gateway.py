"""Live-only HLS semantics, bounded sessions and isolated HTTP streaming."""

import asyncio
from contextlib import ExitStack
from dataclasses import replace
from http.server import BaseHTTPRequestHandler
import re
import ssl
import threading
import time
from types import SimpleNamespace
from urllib.parse import urlsplit

from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse
from fastapi.testclient import TestClient
import pytest

from app.live import gateway
from app.network.client import create_client
from app.network.policy import NetworkSnapshot
from app.online import gateway as relay, hls
from app.online.service import PlaybackAccess
from app.online.sessions import SessionError
from test_network_transport import LoopbackPolicy, running_server


SOURCE = "src_" + "a" * 32
ACCESS = PlaybackAccess("private-device-secret", 3, 7)
ROOT = "http://127.0.0.1/master.m3u8?sig=secret"
LIVE = (b"#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:70\n"
        b"#EXT-X-ALLOW-CACHE:NO\n#EXT-X-PROGRAM-DATE-TIME:2023-09-11T12:59:18+0800\n"
        b'#EXT-X-MAP:URI="init.mp4?sig=hidden"\n#EXTINF:4,\n#EXT-X-BYTERANGE:8@4\n'
        b"media.bin?sig=hidden\n#EXTINF:4,\nsegment.ts?sig=hidden\n")
MASTER = b"#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=3000000,RESOLUTION=1920x1080\nlive.m3u8?key=hidden\n"
DATA = bytes(range(100))


@pytest.fixture
def isolated(monkeypatch):
    registry = gateway.LiveRegistry(gateway.LIMITS)
    monkeypatch.setattr(gateway, "registry", registry)
    relay.start_workers()
    yield registry
    gateway.shutdown()
    assert registry.stats()["sessions"] == registry.stats()["resources"] == 0
    assert registry.stats()["active_requests"] == registry.stats()["reserved_bytes"] == 0


def open_session(url=ROOT, validate=lambda _session: True):
    snapshot = NetworkSnapshot(
        source_id=SOURCE, purpose="media", selected_by="application", mode="direct", profile_id=None,
        application_revision=1, source_revision=1, profile_revision=0, connect_timeout_seconds=3,
        read_timeout_seconds=10, max_connections=4, proxy_url="", certificate_source="default",
        fingerprint="fixture", proxy_auth=None, ssl_context=ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT),
        ca_file="", ca_dir="")
    reader = create_client(snapshot, targets=LoopbackPolicy(SOURCE, ["127.0.0.1"]))
    return gateway.create(access=ACCESS, source_id=SOURCE, channel_id="station", line_id="line",
                          url=url, client=reader, validate=validate)


def test_live_parser_is_opt_in_and_rejects_finished_encrypted_or_low_latency_playlists():
    def register(*_args, **_kwargs):
        return "/checked"

    with pytest.raises(hls.ManifestError):
        hls.rewrite_manifest(LIVE.replace(b"#EXT-X-ALLOW-CACHE:NO\n", b""), ROOT, register)
    for cache in (b"YES", b"NO"):
        result = hls.rewrite_manifest(LIVE.replace(b":NO", b":" + cache), ROOT, register, live=True)
        assert b"ALLOW-CACHE" not in result and b"+0800" in result and b"hidden" not in result
    for invalid in (b"#EXT-X-ENDLIST", b"#EXT-X-PLAYLIST-TYPE:VOD", b"#EXT-X-KEY:METHOD=AES-128,URI=\"key\"",
                    b"#EXT-X-PART:DURATION=0.5,URI=\"part\"", b"#EXT-X-ALLOW-CACHE:YES"):
        with pytest.raises(hls.ManifestError):
            hls.rewrite_manifest(LIVE + invalid + b"\n", ROOT, register, live=True)
    with pytest.raises(hls.ManifestError):
        hls.rewrite_manifest(LIVE.replace(b"ALLOW-CACHE:NO", b"ALLOW-CACHE:INVALID"), ROOT, register, live=True)


@pytest.mark.parametrize("clock", [b"17:12:34", b"18:3:28", b"8:3:9", b"00:00:00", b"23:59:59"])
def test_live_encoder_metadata_is_validated_and_stripped_before_relay(clock):
    metadata = (b"#EXT-X-BVJWZTUUID:0123456789abcdef0123456789abcdef\n"
                b"#EXT-X-INTCreateTime:1234567890\n#EXT-X-CreateTime:17:12:34\n"
                b"#EXT-X-BeginIndex:70\n#EXT-X-EndIndex:71\n"
                b"#EXT-X-VodBeginIndex:1\n#EXT-X-ShiftTime:7200\n")
    original = b"#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\nvideo.ts\n"
    annotated = original.replace(b"#EXTINF", metadata.replace(b"17:12:34", clock) + b"#EXTINF")
    registered = []

    def register(*args, **_kwargs):
        registered.append(args)
        return "/checked"

    result = hls.rewrite_manifest(annotated, ROOT, register, live=True)
    assert result == original.replace(b"video.ts", b"/checked")
    assert len(registered) == 1
    with pytest.raises(hls.ManifestError):
        hls.rewrite_manifest(annotated + b"#EXT-X-ENDLIST\n", ROOT, register)
    for invalid in (b"#EXT-X-ShiftTime:1", b"#EXT-X-Unknown:1", b"#EXT-X-BeginIndex:URI=\"evil\""):
        with pytest.raises(hls.ManifestError):
            hls.rewrite_manifest(annotated + invalid + b"\n", ROOT, register, live=True)
    assert len(registered) == 1


@pytest.mark.parametrize("clock", [b"24:0:0", b"8:60:4", b"1:3:60", b"8::5", b"8:3:9,URI=other"])
def test_live_encoder_rejects_invalid_clock_before_registering_resources(clock):
    body = LIVE.replace(b"#EXT-X-ALLOW-CACHE:NO", b"#EXT-X-CreateTime:" + clock)
    with pytest.raises(hls.ManifestError):
        hls.rewrite_manifest(body, ROOT, lambda *_args, **_kw: pytest.fail("unexpected registration"), live=True)


def test_long_playback_rotates_urls_and_idle_maintenance_reclaims_the_client(isolated):
    now = [120.]
    isolated._clock = lambda: now[0]
    session = open_session()
    assert session.descriptor == {"session_id": session.id, "channel_id": "station", "line_id": "line",
                                  "transport": "hls", "media_url": f"/api/live/sessions/{session.id}/media"}
    assert (session.channel_id, session.line_id, session.access) == ("station", "line", ACCESS)
    assert not session.seekable and "secret" not in repr(session)
    first = None
    for index in range(3601):
        now[0] += 4
        gateway.maintain()
        assert gateway.get(session.id, ACCESS) is session
        data = LIVE.replace(b":70\n", f":{index}\n".encode())
        with isolated.acquire(session, 8192, kind="manifest") as lease:
            result = isolated.publisher(session, session.entry)(data, ROOT, lease).decode()
        last = result.splitlines()[-1].rsplit("/", 1)[1]
        if not index:
            first = last
        if index == 1:
            assert isolated.resource(session, first).kind == "segment" and last != first
        assert isolated.stats()["resources"] <= 6
        assert isolated.stats()["resource_url_bytes"] < 512
    assert now[0] - session.created_monotonic > 4 * 3600
    with pytest.raises(SessionError, match="resource_not_found"):
        isolated.resource(session, first)
    now[0] += 90
    gateway.maintain()
    assert session.client._client.is_closed and not isolated.stats()["resource_url_bytes"]


def test_per_session_and_source_admission_preserve_slots_until_workers_drain(isolated):
    primary, other = open_session(), open_session()
    with ExitStack() as workers:
        for _ in range(4):
            workers.enter_context(isolated.acquire(primary, 1024, kind="segment"))
        with pytest.raises(SessionError, match="request_limit"):
            isolated.acquire(primary, 256, kind="manifest")
        for _ in range(2):
            workers.enter_context(isolated.acquire(other, 1024, kind="segment"))
        with pytest.raises(SessionError, match="request_limit"):
            isolated.acquire(other, 256, kind="manifest")
        gateway.revoke(SOURCE)
        assert isolated.stats()["active_requests"] == 6 and isolated.stats()["reserved_bytes"] == 6144
    assert isolated.stats()["active_requests"] == isolated.stats()["reserved_bytes"] == 0


def test_late_playlist_bad_target_and_resource_pressure_cannot_replace_a_valid_window(isolated):
    session = open_session()
    with isolated.acquire(session, 8192, kind="manifest") as lease:
        older = isolated.publisher(session, session.entry)
        new = isolated.publisher(session, session.entry)(LIVE, ROOT, lease)
        saved = dict(session._resources)
        with pytest.raises(relay.GatewayError, match="superseded"):
            older(LIVE.replace(b":70", b":69"), ROOT, lease)
        with pytest.raises(SessionError, match="target_host_not_allowed"):
            isolated.publisher(session, session.entry)(LIVE + b"#EXTINF:1,\nhttps://unapproved.invalid/secret\n",
                                                       ROOT, lease)
        isolated.limits = replace(isolated.limits, max_resources=len(saved))
        with pytest.raises(SessionError, match="resource_limit"):
            isolated.publisher(session, session.entry)(LIVE.replace(b":70", b":75"), ROOT, lease)
        assert session._resources == saved
        assert isolated.publisher(session, session.entry)(LIVE, ROOT, lease) == new


def test_rotating_signatures_do_not_hide_a_frozen_or_regressing_live_edge(isolated):
    now = [1.]
    isolated._clock = lambda: now[0]
    session = open_session()

    def render(sequence, signature):
        with isolated.acquire(session, 8192, kind="manifest") as lease:
            content = LIVE.replace(b":70", f":{sequence}".encode()).replace(b"hidden", signature)
            return isolated.publisher(session, session.entry)(content, ROOT, lease)

    assert render(70, b"one")
    now[0] += 8
    assert render(70, b"two")
    now[0] += 4
    with pytest.raises(gateway.LiveGatewayError, match="live_playlist_stalled"):
        render(70, b"three")
    assert render(71, b"four")
    with pytest.raises(gateway.LiveGatewayError, match="live_playlist_superseded"):
        render(70, b"five")


def test_ownership_limits_validation_and_maintenance(isolated):
    allowed = [True]
    session = open_session(validate=lambda _s: allowed[0])
    other = open_session()
    with pytest.raises(gateway.LiveGatewayError, match="session_limit"):
        open_session()
    for stranger in (replace(ACCESS, owner="other"), replace(ACCESS, generation=9),
                     replace(ACCESS, protection_revision=99)):
        with pytest.raises(gateway.LiveGatewayError, match="session_not_found"):
            gateway.close(session.id, stranger)
    gateway.close(other.id, ACCESS)
    allowed[0] = False
    gateway.maintain()
    assert session.cancelled.is_set() and other.cancelled.is_set()
    with pytest.raises(gateway.LiveGatewayError, match="live_access_revoked"):
        open_session(validate=lambda _s: False)
    assert isolated.stats()["sessions"] == 0


def test_permissions_rechecked_during_a_transfer_and_expiry_does_not_release_pending_io(isolated):
    now = [1.]
    isolated._clock = lambda: now[0]
    allowed = [True]
    session = open_session(validate=lambda _s: allowed[0])
    with isolated.acquire(session, 256, kind="segment") as lease:
        lease.consume(32)
        allowed[0] = False
        now[0] += 1
        with pytest.raises(gateway.LiveGatewayError, match="live_access_revoked"):
            lease.consume(16)
        assert lease.cancelled.is_set() and isolated.stats()["reserved_bytes"] == 208
    assert isolated.stats()["consumed_bytes"] == 48
    with isolated.acquire(open_session(), 256, kind="segment") as lease:
        now[0] += 8
        gateway.maintain()
        with pytest.raises(SessionError, match="request_timeout"):
            lease.check()
        assert isolated.stats()["active_requests"] == 1


def test_retiring_master_variant_releases_descendants_without_leaking_urls(isolated):
    session = open_session()
    with isolated.acquire(session, 8192, kind="manifest") as lease:
        def master(signature):
            body = MASTER.replace(b"hidden", signature)
            return isolated.publisher(session, session.entry)(body, ROOT, lease).decode()

        original = master(b"first").splitlines()[-1].rsplit("/", 1)[1]
        variant = isolated.resource(session, original)
        child = isolated.publisher(session, variant)
        with pytest.raises(hls.ManifestError, match="live_manifest_depth"):
            child(MASTER, ROOT, lease)
        child(LIVE, ROOT, lease)
        assert isolated.stats()["resources"] == 5
        master(b"second")
        assert isolated.stats()["resources"] == 6
        master(b"third")
        assert isolated.stats()["resources"] == 3
        with pytest.raises(SessionError, match="resource_not_found"):
            isolated.resource(session, original)


@pytest.fixture
def bridge(isolated):
    records = []
    release, blocked = threading.Event(), threading.Event()

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_args):
            pass

        def do_HEAD(self):
            self.do_GET()

        def do_GET(self):
            path = urlsplit(self.path).path
            records.append((self.command, self.path, dict(self.headers)))
            if path == "/segment.ts":
                blocked.set()
                release.wait(timeout=4)
            body = {"/master.m3u8": MASTER, "/live.m3u8": LIVE}.get(path, DATA)
            mime = "application/vnd.apple.mpegurl" if path.endswith(".m3u8") else "video/mp2t"
            requested = self.headers.get("Range")
            try:
                if requested:
                    start, end = (int(v) for v in requested.removeprefix("bytes=").split("-"))
                    self.send_response(206)
                    self.send_header("Content-Range", f"bytes {start}-{end}/{len(body)}")
                    body = body[start:end + 1]
                else:
                    self.send_response(200)
                self.send_header("Content-Type", mime)
                self.send_header("Set-Cookie", "secret=do-not-copy")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                if self.command != "HEAD":
                    self.wfile.write(body)
            except OSError:
                pass

    with running_server(Handler) as url:
        session = open_session(url + "/master.m3u8?sig=secret")
        app = FastAPI()

        @app.api_route("/api/live/sessions/{sid}/media", methods=["GET", "HEAD"])
        @app.api_route("/api/live/sessions/{sid}/resources/{rid}", methods=["GET", "HEAD"])
        async def proxy(request: Request, sid: str, rid: str | None = None):
            try:
                return await gateway.stream_response(request, gateway.get(sid, ACCESS), rid)
            except gateway.LiveGatewayError as error:
                return JSONResponse({"code": error.category}, status_code=error.status)

        try:
            with TestClient(app) as http:
                yield SimpleNamespace(http=http, session=session, root=f"/api/live/sessions/{session.id}/media",
                                      records=records, blocked=blocked)
        finally:
            release.set()


def test_http_master_map_single_range_no_forwarded_cookie_and_no_prefetch(bridge, isolated, monkeypatch):
    monkeypatch.setattr(relay, "_submit", lambda *_: pytest.fail("live must not queue behind VOD prefetch"))
    http = bridge.http
    head = http.head(bridge.root)
    assert head.status_code == 200 and "content-length" not in head.headers
    master = http.get(bridge.root, headers={"Range": "bytes=0-1", "Cookie": "viewer=private"})
    assert master.status_code == 200 and "set-cookie" not in master.headers
    assert master.headers["cache-control"] == "no-store" and "hidden" not in master.text
    assert "Range" not in bridge.records[-1][2] and "Cookie" not in bridge.records[-1][2]
    child = master.text.splitlines()[-1]
    assert re.fullmatch(rf"/api/live/sessions/{bridge.session.id}/resources/[\w-]{{32,128}}", child)
    live = http.get(child)
    assert live.status_code == 200 and "hidden" not in live.text and "#EXT-X-ENDLIST" not in live.text
    assert len(bridge.records) == 3 and isolated._media_cache is None
    init = re.search(r'URI="([^"]+)"', live.text)[1]
    assert http.get(init).content == DATA
    part = live.text.splitlines()[-3]
    assert http.get(part, headers={"Range": "bytes=0-7"}).status_code == 416
    assert http.get(init, headers={"Range": "bytes=0-7,10-12"}).status_code == 416
    result = http.get(part, headers={"Range": "bytes=4-11"})
    assert result.status_code == 206 and result.content == DATA[4:12]
    assert bridge.records[-1][2]["Range"] == "bytes=4-11" and len(bridge.records) == 5
    assert isolated._media_cache is None


def test_source_revoke_interrupts_inflight_read_and_releases_lease(bridge, isolated):
    child = bridge.http.get(bridge.root).text.splitlines()[-1]
    segment = bridge.http.get(child).text.splitlines()[-1]
    replies = []
    worker = threading.Thread(target=lambda: replies.append(bridge.http.get(segment)), daemon=True)
    worker.start()
    assert bridge.blocked.wait(timeout=2)
    assert isolated.stats()["active_requests"] == 1 and isolated.stats()["reserved_bytes"] > 0
    gateway.revoke(SOURCE)
    worker.join(timeout=2)
    assert not worker.is_alive() and replies[0].status_code >= 400
    deadline = time.monotonic() + 1
    while isolated.stats()["active_requests"] and time.monotonic() < deadline:
        time.sleep(.01)
    assert isolated.stats()["sessions"] == isolated.stats()["active_requests"] == 0
    assert bridge.session.client._client.is_closed


@pytest.mark.parametrize("duration", [b"6.000, \t", b"8.00"])
def test_broadcaster_empty_titles_are_normalized_only_for_live_media(duration):
    body = b"#EXTM3U\n#EXT-X-TARGETDURATION:8\n#EXTINF:" + duration + b"\nsegment.ts\n"
    def register(*_args, **_kwargs):
        return "/local"

    expected = b"#EXTINF:" + duration.partition(b",")[0] + b",\n/local\n"
    assert hls.rewrite_manifest(body, ROOT, register, live=True).endswith(expected)
    with pytest.raises(hls.ManifestError):
        hls.rewrite_manifest(body + b"#EXT-X-ENDLIST\n", ROOT, register)
    with pytest.raises(hls.ManifestError):
        hls.rewrite_manifest(body.replace(b".ts", b".ts "), ROOT, register, live=True)


def test_channel_change_checks_queued_bytes_but_allows_completed_body_to_finish():
    async def read(complete):
        revoked = False

        def check():
            if revoked:
                raise SessionError("session_closed")

        lease = SimpleNamespace(check=check, abort=lambda: None)
        transfer = relay._Transfer(None, None, None, "GET", {}, None, lease)
        stream = transfer.body()
        transfer.messages.put_nowait(b"first")
        assert await anext(stream) == b"first"
        next_item = asyncio.create_task(anext(stream, None))
        await asyncio.sleep(0)
        revoked = True
        transfer.messages.put_nowait(None if complete else b"late")
        if complete:
            assert await next_item is None
        else:
            with pytest.raises(SessionError):
                await next_item

    asyncio.run(read(True))
    asyncio.run(read(False))
