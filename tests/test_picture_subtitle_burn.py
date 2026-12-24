"""ffprobe subtitle indices are absolute; exercise actual PGS overlay as well as argv."""
import shutil
import struct
import subprocess
from types import SimpleNamespace

import pytest

from app import media
from app.playback import cmd as playback_cmd
from app.routers.stream import session


@pytest.mark.parametrize("segment_type", ["fmp4", "ts"])
def test_embedded_burn_uses_absolute_stream_index(monkeypatch, segment_type):
    monkeypatch.setattr(playback_cmd, "ffmpeg_bin", lambda: "ffmpeg")
    plan = {"seg": segment_type, "sub": "burn", "sub_ff_index": 5,
            "vcopy": False, "acopy": True, "audios": []}
    command = playback_cmd.build_cmd("/synthetic.mkv", plan, force_sw=True)
    overlay = command[command.index("-filter_complex") + 1]
    assert "[0:v:0][0:5]overlay=" in overlay
    assert "[0:s:5]" not in overlay


@pytest.mark.parametrize(("codec", "width", "height", "target"), [
    ("pgs", 1920, 1080, (1920, 1080)),
    ("pgs", 0, 1080, None),
    ("pgs", 1920, None, None),
    ("vobsub", 1920, 1080, None),
])
def test_only_pgs_burn_uses_source_dimensions_in_artifact_key(monkeypatch, tmp_path, codec, width, height, target):
    info = {"playable": True, "width": width, "height": height, "vcodec": "h264",
            "subs": [{"image": 1, "codec": codec, "ff_index": 5}]}
    monkeypatch.setattr(session, "_version_source", lambda *args: ({"id": 1}, SimpleNamespace()))
    monkeypatch.setattr(session, "_media_cached_or_probe", lambda *args: info)
    monkeypatch.setattr(session, "_media_payload", lambda *args: info)
    monkeypatch.setattr(session, "_sub_list", lambda *args: info["subs"])
    monkeypatch.setattr(session, "_ffmpeg_ok", lambda: True)
    monkeypatch.setattr(session, "_purge_old", lambda: None)
    monkeypatch.setattr(session, "_session_dir", lambda *args: str(tmp_path))
    monkeypatch.setattr(session, "_session_complete", lambda *args: True)
    monkeypatch.setattr(session, "_sessions", {})
    sid, _, result = session._spawn_session(1, "720p", 0, 0, 0, force_burn=True)
    plan = result["plan"]
    assert plan.get("pgs_target_size") == target
    assert ("pgs_target_size" in session._sessions[sid]["plan_key"]) == bool(target)
    if target:
        monkeypatch.setattr(playback_cmd, "ffmpeg_bin", lambda: "ffmpeg")
        command = playback_cmd.build_cmd("/movie.mkv", plan, force_sw=True)
        graph = command[command.index("-filter_complex") + 1]
        assert "[0:5]scale=1920:1080" in graph
        assert graph.startswith("[0:v:0]null[main];")
        assert "[main][pgs]overlay=eof_action=pass,scale=-2:720" in graph


def _picture_subtitle():
    """Original PGS: a white 32x16 rectangle on a 160x90 canvas, from 1s to 3s.

    Segments follow FFmpeg's pgssubdec PCS/WDS/PDS/ODS/display parser. No media
    download or third-party fixture is needed to validate an actual bitmap stream.
    """
    def segment(kind, payload, pts=90000):
        return b"PG" + struct.pack(">IIBH", pts, pts, kind, len(payload)) + payload

    initial = struct.pack(">HHBHBBBB", 160, 90, 0x10, 0, 0x80, 0, 0, 0)
    presentation = (struct.pack(">HHBHBBBB", 160, 90, 0x10, 1, 0x80, 0, 0, 1)
                    + struct.pack(">HBBHH", 0, 0, 0, 32, 40))
    window = struct.pack(">BBHHHH", 1, 0, 32, 40, 32, 16)
    palette = bytes([0, 0, 0, 16, 128, 128, 0, 1, 235, 128, 128, 255])
    pixels = (bytes([1]) * 32 + b"\x00\x00") * 16
    picture = (struct.pack(">HBB", 0, 0, 0xC0) + (len(pixels) + 4).to_bytes(3, "big")
               + struct.pack(">HH", 32, 16) + pixels)
    clear = struct.pack(">HHBHBBBB", 160, 90, 0x10, 2, 0, 0, 0, 0)
    display = b"".join(segment(kind, payload) for kind, payload in [
        (0x16, presentation), (0x17, window), (0x14, palette),
        (0x15, picture), (0x80, b""),
    ])
    return (segment(0x16, initial, 0) + segment(0x80, b"", 0)
            + display + segment(0x16, clear, 270000) + segment(0x80, b"", 270000))


@pytest.mark.parametrize("segment_type", ["fmp4", "ts"])
@pytest.mark.parametrize(("target", "sidecar"), [(None, False), ((64, 36), False), ((64, 36), True)])
def test_real_pgs_after_video_and_audio_burns_into_hls(monkeypatch, tmp_path, segment_type, target, sidecar):
    ffmpeg = shutil.which("ffmpeg") or media._static_bins_if_present().get("ffmpeg")
    if not ffmpeg:
        pytest.skip("ffmpeg unavailable; do not download binaries")
    monkeypatch.setattr(playback_cmd, "ffmpeg_bin", lambda: ffmpeg)
    subtitle = tmp_path / "box.sup"
    subtitle.write_bytes(_picture_subtitle())
    source = tmp_path / "source.mkv"
    # The original y=40 is entirely outside the 36-pixel-high video.
    width, height = target or (160, 90)
    sub_input = [] if sidecar else ["-i", str(subtitle)]
    sub_map = [] if sidecar else ["-map", "2:s", "-c:s", "copy"]
    subprocess.run([
        ffmpeg, "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i",
        f"color=gray:size={width}x{height}:rate=12", "-f", "lavfi", "-i",
        "anullsrc=sample_rate=48000:channel_layout=mono", *sub_input, "-t", "4",
        "-map", "0:v", "-map", "1:a", *sub_map, "-c:v", "libx264",
        "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac",
        str(source),
    ], check=True, capture_output=True, timeout=30)
    # The only subtitle is s:0, but ffprobe's absolute stream index is 2.
    plan = {"seg": segment_type, "sub": "burn",
            "vcopy": False, "acopy": True, "audio_idx": 0,
            "audios": [{"i": 0, "copy": True, "channels": 1, "default": 1}]}
    if sidecar:
        plan.update(sub_sidecar=subtitle.name, sub_sidecar_input=str(subtitle))
    else:
        plan["sub_ff_index"] = 2
    if target:
        plan["pgs_target_size"] = target
    subprocess.run(playback_cmd.build_cmd(str(source), plan, force_sw=True),
                   cwd=tmp_path, check=True, capture_output=True, timeout=30)
    playlist = tmp_path / ("out_video.m3u8" if segment_type == "fmp4" else "master.m3u8")
    assert "#EXT-X-ENDLIST" in playlist.read_text()
    frames = subprocess.run([
        ffmpeg, "-hide_banner", "-loglevel", "error", "-allowed_extensions", "ALL",
        "-i", str(playlist), "-vf", "fps=1", "-frames:v", "4", "-f", "rawvideo",
        "-pix_fmt", "gray", "-",
    ], check=True, capture_output=True, timeout=30).stdout
    size = width * height
    assert len(frames) == size * 4
    center = (48 * height // 90) * width + 48 * width // 160
    assert 110 < frames[center] < 145, "Before the first subtitle"
    assert frames[size + center] > 200, "White subtitle at scaled position"
    assert 110 < frames[size + 5 * width + 5] < 145, "Transparent canvas preserves gray video"
    assert 110 < frames[3 * size + center] < 145, "Display cleared after the last subtitle"
