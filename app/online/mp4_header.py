"""Read complete video metadata boxes from a bounded fast-start MP4 prefix."""

from struct import unpack_from


_LIMIT = 256 * 1024
_CONTAINERS = {b"moov", b"trak", b"mdia", b"minf", b"stbl"}
_CODECS = {b"avc1": "H.264", b"avc3": "H.264", b"hvc1": "HEVC",
           b"hev1": "HEVC", b"av01": "AV1", b"vp09": "VP9"}


def _children(parent):
    # A container's declared size can extend beyond the bytes we received.
    # Never read partial leaf boxes or let a child escape its declared parent.
    data, size = parent
    start = 0
    for _ in range(128):
        if start + 8 > len(data):
            if start < size < start + 8:
                raise ValueError
            return
        length, kind = unpack_from(">I4s", data, start)
        header = 8
        if length == 1:
            if start + 16 > len(data):
                return
            length, = unpack_from(">Q", data, start + 8)
            header = 16
        end = start + length
        if length < header or end > size:
            raise ValueError
        if end <= len(data) or kind in _CONTAINERS:
            yield kind, (data[start + header:end], length - header)
        start = end


def _child(parent, kind):
    return next((box for name, box in _children(parent) if name == kind), (b"", 0))


def _clock(body, *, movie=False):
    # Both mvhd and mdhd start with a full-box header and two timestamps.
    if not body or body[0] not in (0, 1) or body[1:4] != bytes(3):
        return 0, 0
    version = body[0]
    if len(body) < (100 if movie else 24) + 12 * version:
        return 0, 0
    scale, ticks = unpack_from(">IQ" if version else ">II", body, 20 if version else 12)
    unknown = (1 << (64 if version else 32)) - 1
    return scale, 0 if ticks == unknown else ticks


def _video(track, media):
    result = {}
    table = _child(_child(media, b"minf"), b"stbl")
    description, _ = _child(table, b"stsd")
    if len(description) >= 8 and unpack_from(">II", description) == (0, 1):
        # A single VisualSampleEntry gives coded dimensions, which may
        # differ from the presentation dimensions stored in tkhd.
        entry = description[8:]
        if len(entry) >= 86:
            length, name = unpack_from(">I4s", entry)
            if length == len(entry) and name in _CODECS:
                result["codec"] = _CODECS[name]
                width, height = unpack_from(">HH", entry, 32)
                if 0 < width <= 16384 and 0 < height <= 16384:
                    result.update(width=width, height=height)
    header, _ = _child(track, b"tkhd")
    if "width" not in result and header and header[0] in (0, 1):
        offset = 88 if header[0] else 76
        if len(header) >= offset + 8:
            width, height = unpack_from(">II", header, offset)
            if not ((width | height) & 0xffff) and 0 < width >> 16 <= 16384 and 0 < height >> 16 <= 16384:
                result.update(width=width >> 16, height=height >> 16)

    # Only one complete run of equal sample durations proves a fixed rate.
    timing, _ = _child(table, b"stts")
    if len(timing) == 16:
        flags, runs, samples, delta = unpack_from(">IIII", timing)
        scale, _ = _clock(_child(media, b"mdhd")[0])
        if flags == 0 and runs == 1 and samples > 1 and delta and 1 <= scale / delta <= 240:
            result["fps"] = round(scale / delta, 3)
    return result


def inspect(prefix: bytes) -> dict:
    """Use only the first video track. Do not follow offsets, URLs or data references."""
    if prefix[4:8] not in (b"ftyp", b"moov"):
        return {}
    try:
        movie = _child((memoryview(prefix)[:_LIMIT], (1 << 64) - 1), b"moov")
        scale, ticks = _clock(_child(movie, b"mvhd")[0], movie=True)
        for name, track in _children(movie):
            if name != b"trak":
                continue
            media = _child(track, b"mdia")
            handler, _ = _child(media, b"hdlr")
            if len(handler) < 24 or handler[:4] != bytes(4) or handler[8:12] != b"vide":
                continue
            result = _video(track, media)
            if scale and ticks:
                result["duration"] = ticks / scale
            return result
    except ValueError:
        pass
    return {}
