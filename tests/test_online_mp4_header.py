"""Synthetic fast-start prefixes only. No external downloads or media files."""

from struct import pack

import pytest

from app.online import mp4_header
import test_online_cache_media


clips = test_online_cache_media.clips


def box(kind, body):
    return pack(">I4s", len(body) + 8, kind) + body


def movie(*, version=0, handler=b"vide", codec=b"hvc1", runs=((360, 1001),), ticks=6006):
    def clock(kind, scale, duration):
        head = bytes([version]) + bytes(19 if version else 11)
        value = head + pack(">IQ" if version else ">II", scale, duration)
        return box(kind, value.ljust((100 if kind == b"mvhd" else 24) + version * 12, b"\x00"))

    header = bytes([version]) + bytes(87 if version else 75) + pack(">II", 1280 << 16, 720 << 16)
    visual = box(codec, bytes(24) + pack(">HH", 1920, 1080) + bytes(50))
    description = box(b"stsd", pack(">II", 0, 1) + visual)
    timing = box(b"stts", pack(">II", 0, len(runs)) + b"".join(pack(">II", *run) for run in runs))
    table = box(b"stbl", description + timing + box(b"free", bytes(2048)))
    media = clock(b"mdhd", 60000, 360360) + box(b"hdlr", bytes(8) + handler + bytes(12))
    track = box(b"trak", box(b"tkhd", header) + box(b"mdia", media + box(b"minf", table)))
    body = clock(b"mvhd", 1000, ticks) + track
    return box(b"ftyp", b"isom" + bytes(4)) + pack(">I4sQ", 1, b"moov", len(body) + 16) + body


def test_real_faststart_with_partial_movie(clips):
    prefix = (clips[0] / "entry.mp4").read_bytes()
    expected = dict(width=160, height=90, codec="H.264", fps=12, duration=4)
    assert mp4_header.inspect(prefix) == expected
    assert mp4_header.inspect(prefix[:prefix.index(b"stts") + 20]) == expected


@pytest.mark.parametrize("version", [0, 1])
def test_complete_leaves_inside_partial_extended_movie(version):
    prefix = movie(version=version)
    expected = dict(width=1920, height=1080, duration=6.006, codec="HEVC", fps=59.94)
    assert mp4_header.inspect(prefix) == mp4_header.inspect(prefix[:1024]) == expected
    assert mp4_header.inspect(prefix[:prefix.index(b"stts") + 19]) == {
        key: value for key, value in expected.items() if key != "fps"}
    assert mp4_header.inspect(prefix[:prefix.index(b"stsd") + 12]) == dict(
        duration=6.006, width=1280, height=720)


@pytest.mark.parametrize("runs", [(), ((1, 1000),), ((20, 0),), ((3, 5),), ((20, 1000), (40, 1300))])
def test_no_guesses_for_unrecognised_or_variable_data(runs):
    prefix = movie(codec=b"xxxx", runs=runs, ticks=0xffffffff)
    assert mp4_header.inspect(prefix) == dict(width=1280, height=720)


def test_bounded_traversal_ignores_malformed_audio_and_embedded_headers():
    prefix = movie()
    assert mp4_header.inspect(movie(handler=b"soun")) == {}
    assert mp4_header.inspect(box(b"ftyp", bytes(8)) + box(b"mdat", prefix)) == {}
    assert mp4_header.inspect(box(b"ftyp", bytes(256 * 1024)) + prefix) == {}
    assert mp4_header.inspect(box(b"ftyp", b"") + box(b"free", b"") * 130 + prefix) == {}
    offset = prefix.index(b"trak") - 4
    for size in (0, 7, 40, 0xffffffff):
        assert mp4_header.inspect(prefix[:offset] + pack(">I", size) + prefix[offset + 4:]) == {}
    for end in range(0, prefix.index(b"hdlr") + 20):
        assert mp4_header.inspect(prefix[:end]) == {}
