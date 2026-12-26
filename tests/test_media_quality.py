"""All samples are synthetic, including the playable MPEG-TS/fMP4 and MP4 headers."""

from contextlib import closing, contextmanager
from types import SimpleNamespace
import time

import httpx
import pytest

from app import store
from app.live import checks, storage
from app.online import diagnostic_probes, discovery_media, maccms, media_quality
import test_live_tv
import test_online_cache_media
import test_online_playback_api


clips = test_online_cache_media.clips
api = test_live_tv.api
environment = test_online_playback_api.environment
client = test_online_playback_api.client
identity = test_online_playback_api.identity
resolved = test_online_playback_api.resolved


@pytest.mark.parametrize("kind", ["mp4", "ts", "fmp4"])
def test_video_headers_from_existing_prefix(clips, kind):
    root, _ = clips
    if kind == "mp4":
        body = (root / "entry.mp4").read_bytes()
        # Partial and overlapping range reads must not distort the total.
        sample = media_quality.Mp4Sample()
        sample.observe(400, len(body), body[400:900])
        assert sample.read() == {"size_bytes": len(body)}
        sample.observe(0, len(body), body[:400])
        sample.observe(200, len(body), body[200:])
        result = sample.read()
        assert result["size_bytes"] == len(body) and result["quality_basis"] == "file"
        assert result["media_kbps"] == pytest.approx(len(body) * 8 / 4000, abs=.1)
        sample.close()
        assert not sample._prefix
    else:
        init = (root / kind / "init.mp4").read_bytes() if kind == "fmp4" else b""
        body = next((root / kind).glob("*.m4s" if init else "*.ts")).read_bytes()
        result = media_quality.describe(body, size=len(body), duration=1, init=init)
        assert result["quality_basis"] == "segment"
        assert result["media_kbps"] == round(len(body) * 8 / 1000, 1)
    assert (result["width"], result["height"], result["fps"], result["codec"]) == (160, 90, 12, "H.264")


def test_optional_probe_never_opens_an_address_or_blocks_rate_on_failure(monkeypatch):
    observed = []

    def missing(command, **kwargs):
        observed.append(command)
        assert kwargs["timeout"] <= 1
        assert command[command.index("-protocol_whitelist") + 1] == "pipe"
        assert command[-1] == "pipe:0" and command[command.index("-f") + 1] == "mpegts"
        assert all("://" not in arg for arg in command)
        raise OSError()

    monkeypatch.setattr(media_quality.shutil, "which", lambda _: "test-ffprobe")
    monkeypatch.setattr(media_quality.subprocess, "run", missing)
    declared = media_quality.declared({"BANDWIDTH": "2900000", "AVERAGE-BANDWIDTH": "2400000",
        "RESOLUTION": "1920x1080", "FRAME-RATE": "50", "CODECS": "mp4a.40.2,hvc1.1.6", "VIDEO": "private"})
    assert declared == dict(media_kbps=2400, quality_basis="declared", width=1920, height=1080, fps=50, codec="HEVC")
    assert media_quality.describe(b"#EXTM3U\nhttps://private.invalid/", size=None, duration=None, variant=declared) == declared
    result = media_quality.describe((b"\x47" + bytes(187)) * 2, size=600000, duration=4, variant=declared)
    assert result == {**declared, "media_kbps": 1200, "quality_basis": "segment"}
    assert len(observed) == 1


def test_quality_probe_reads_only_top_variant_and_reports_validated_range(monkeypatch):
    master = b'''#EXTM3U
#EXT-X-STREAM-INF:BANDWIDTH=750000,RESOLUTION=640x360
lo.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=5400000,RESOLUTION=1920x1080,FRAME-RATE=50,CODECS="avc1.4d401f,mp4a.40.2"
hi.m3u8
'''
    variant = b'''#EXTM3U
#EXT-X-TARGETDURATION:4
#EXTINF:4,
#EXT-X-BYTERANGE:1500000@6000
all.ts
#EXT-X-ENDLIST
'''
    reads = []

    @contextmanager
    def stream(method, url, *, headers=None):
        name = url.rsplit("/", 1)[-1]
        reads.append(name)
        if name == "all.ts":
            length = discovery_media.SAMPLE_BYTES
            assert headers == {"Range": f"bytes=6000-{5999 + length}"}
            data = (b"\x47" + bytes(187)) * (length // 188 + 1)
            status, content, meta = 206, data[:length], {
                "Content-Type": "video/mp2t", "Content-Range": f"bytes 6000-{5999 + length}/9000000"}
        else:
            status, content, meta = 200, master if name == "index.m3u8" else variant, {
                "Content-Type": "application/vnd.apple.mpegurl"}
        yield httpx.Response(status, headers={**meta, "Content-Length": str(len(content))},
                             stream=httpx.ByteStream(content), request=httpx.Request(method, url))

    @contextmanager
    def client_for(*args):
        yield SimpleNamespace(stream=stream, targets=SimpleNamespace(_canonical_url=lambda url: (url, None)))

    monkeypatch.setattr(diagnostic_probes, "client_for", client_for)
    monkeypatch.setattr(media_quality, "_video", lambda _: {})
    entry = maccms.Entry("正片", "https://test.invalid/index.m3u8", "hls")
    result = discovery_media.sample_media({"allowed_hosts": ["test.invalid"]}, entry, None, compare_quality=True)
    assert reads == ["index.m3u8", "hi.m3u8", "all.ts"]
    assert result["media_kbps"] == 3000 and result["quality_basis"] == "segment"
    assert result["fps"] == 50 and result["height"] == 1080 and result["codec"] == "H.264"
    reads.clear()
    legacy = discovery_media.sample_media({"allowed_hosts": ["test.invalid"]}, entry, None)
    assert reads[1] == "lo.m3u8" and "media_kbps" not in legacy


def test_mp4_information_is_scoped_and_passive(environment, client, identity, resolved):
    path = client.post("/api/online/sessions", json=identity).json()["media_url"].removesuffix("/media")
    session = environment.registry.sessions()[0]
    assert client.get(path + "/quality").json() == {"size_bytes": None}
    session.mp4_sample.observe(0, 1000000, b"test" * 80000)
    assert len(session.mp4_sample._prefix) == 256 * 1024
    with closing(test_online_playback_api.TestClient(test_online_playback_api.app)) as stranger:
        stranger.get("/api/viewing/session")
        test_online_playback_api.assert_private_response(stranger.get(path + "/quality"), 404)
    result = client.get(path + "/quality")
    test_online_playback_api.assert_private_response(result, 200)
    assert result.json() == {"size_bytes": 1000000}
    assert not environment.deliveries
    assert client.delete(path).status_code == 204
    assert client.get(path + "/quality").status_code == 404


def test_live_choose_quality_and_migrate_without_losing_history(api):
    test_live_tv.publish(api, test_live_tv.LIST.replace("央视1 高清", "央视1 (1080p)"))
    now = int(time.time())
    test_live_tv.check(api.put("/api/live/channels/cctv_1/favorite", json={"enabled": True}))
    assert checks.finish(checks.due(1)[0], now, speed=2)
    with storage.connection(True) as db:
        for name in ("media_kbps", "fps", "codec", "sample_height", "sample_width"):
            db.execute(f"ALTER TABLE live_checks DROP COLUMN {name}")
        db.execute("PRAGMA user_version=43")
    store.init_db()
    store.init_db()
    initial = test_live_tv.channels(api)[0]
    assert initial["favorite"] and initial["lines"][0]["available"]
    assert initial["lines"][0]["media_kbps"] is None
    assert checks.request(channel="cctv_1")
    for rate, fps, speed in ((1160, 25, 40), (3320, 50, 3)):
        row = checks.due(1)[0]
        assert checks.finish(row, int(time.time()) + 1, speed=speed, quality=dict(
            media_kbps=rate, fps=fps, codec="H.264", width=1920, height=1080))
    first, second = test_live_tv.channels(api)[0]["lines"]
    assert first["media_kbps"] == 1160 and second["fps"] == 50 and first["codec"] == "H.264"
    assert second["width"] == 1920

    def select(quality, **kwargs):
        descriptor = test_live_tv.play(api, quality=quality, **kwargs)
        assert test_live_tv.check(api.delete("/api/live/sessions/" + descriptor["session_id"])) == {"ok": True}
        return descriptor["line_id"]

    for preference in ("auto", "hd"):
        assert select(preference) == second["id"]
    assert select("smooth") == first["id"]
    with storage.connection(True) as db:
        db.execute("UPDATE live_health SET speed=0.5 WHERE line_id=?", (second["id"],))
    assert select("hd") == first["id"]
    assert select("hd", line_id=second["id"]) == second["id"]
    with storage.connection(True) as db:
        db.execute("UPDATE live_health SET measured_height=720,speed=3 WHERE line_id=?", (second["id"],))
    other_level = test_live_tv.channels(api)[0]["lines"][1]
    assert other_level["height"] == 720
    assert all(other_level[key] is None for key in ("width", "media_kbps", "fps", "codec"))
    assert select("hd") == first["id"]
