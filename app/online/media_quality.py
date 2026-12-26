"""Optional video metadata from already authorised samples. Never open a URL."""

import json
import re
import shutil
import subprocess
import threading

from .. import media
from ..network.guard import limit_timeout
from . import mp4_header


# A metadata probe is never required for playback or a successful signal check.
# Protect low-memory hosts when discovery and live checks overlap.
_slots = threading.BoundedSemaphore(2)
_CODECS = {"avc1": "H.264", "avc3": "H.264", "h264": "H.264", "hvc1": "HEVC",
           "hev1": "HEVC", "hevc": "HEVC", "av01": "AV1", "av1": "AV1",
           "vp09": "VP9", "vp9": "VP9", "mpeg2video": "MPEG-2"}


def _fps(value):
    try:
        numerator, _, denominator = str(value).partition("/")
        number = float(numerator) / float(denominator or "1")
        if 1 <= number <= 240:
            return round(number, 3)
    except (ValueError, OverflowError, ZeroDivisionError):
        pass
    return None


def _dimensions(width, height):
    if isinstance(width, int) and isinstance(height, int) and 0 < width <= 16384 and 0 < height <= 16384:
        return {"width": width, "height": height}
    return {}


def _rate(size, duration):
    if size and duration and duration > 0:
        kbps = 8 * size / duration / 1000
        if 0.1 <= kbps <= 1_000_000:
            return round(kbps, 1)
    return None


def declared(attributes):
    """Only publish recognised scalars, never arbitrary master attributes."""
    hint = {}
    dimensions = re.fullmatch(r"([0-9]{1,5})x([0-9]{1,5})", attributes.get("RESOLUTION", ""))
    if dimensions:
        hint.update(_dimensions(int(dimensions[1]), int(dimensions[2])))
    for name in attributes.get("CODECS", "").split(","):
        codec = _CODECS.get(name.strip().lower().split(".")[0])
        if codec:
            hint["codec"] = codec
            break
    fps = _fps(attributes.get("FRAME-RATE"))
    if fps:
        hint["fps"] = fps
    kbps = int(attributes.get("AVERAGE-BANDWIDTH") or attributes["BANDWIDTH"]) / 1000
    if 0.1 <= kbps <= 1_000_000:
        hint.update(media_kbps=round(kbps, 1), quality_basis="declared")
    return hint


def _video(data):
    if data.startswith(b"\x47") and data[188:189] == b"\x47":
        container = "mpegts"
    elif data[4:8] in (b"ftyp", b"moov"):
        container = "mov"
    else:
        return {}
    timeout = limit_timeout(1)
    if timeout < .2 or not _slots.acquire(blocking=False):
        return {}
    try:
        binary = shutil.which("ffprobe") or media._static_bins_if_present().get("ffprobe")
        if not binary:
            return {}
        # Force the demuxer and stdin. In particular, a disguised playlist or
        # MOV data reference must never cause a local file or network read.
        cmd = [binary, "-v", "quiet", "-max_alloc", "16777216", "-protocol_whitelist", "pipe",
               "-f", container, "-threads", "1", "-probesize", "294912", "-analyzeduration", "500000",
               "-select_streams", "v:0", "-show_entries",
               "stream=codec_name,width,height,avg_frame_rate,r_frame_rate:format=duration",
               "-of", "json", "pipe:0"]
        result = subprocess.run(cmd, input=data, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                timeout=timeout - .1, check=True)
        info = json.loads(result.stdout)
        stream = info["streams"][0]
        parsed = _dimensions(stream.get("width"), stream.get("height"))
        codec = _CODECS.get(stream.get("codec_name"))
        if codec:
            parsed["codec"] = codec
        fps = _fps(stream.get("avg_frame_rate")) or _fps(stream.get("r_frame_rate"))
        if fps:
            parsed["fps"] = fps
        if info.get("format", {}).get("duration"):
            parsed["duration"] = float(info["format"]["duration"])
        return parsed
    except (OSError, subprocess.SubprocessError, ValueError, KeyError, IndexError, TypeError):
        return {}
    finally:
        _slots.release()


def describe(prefix, *, size, duration, init=b"", variant=None, mp4=False, inspect=True):
    """Segment size is the entire validated byte range, not the sampled prefix."""
    data = dict(variant or {})
    header = {}
    if inspect:
        if mp4:
            header = mp4_header.inspect(prefix)
        if not all(key in header for key in ("duration", "codec", "width", "height", "fps")):
            header = {**_video(init + prefix), **header}
    file_duration = header.pop("duration", None)
    data.update(header)
    kbps = _rate(size, file_duration if mp4 else duration)
    if kbps:
        data.update(media_kbps=kbps, quality_basis="file" if mp4 else "segment")
    return data


def detail_rank(info):
    """Compare like resolutions by source rate, then motion and codec.

    This is a preference, not a perceptual score. Never substitute network
    throughput for an unknown encoding rate.
    """
    return (info.get("media_kbps") or 0, info.get("fps") or 0,
            info.get("codec") in ("HEVC", "AV1", "VP9"))


class Mp4Sample:
    """Retain at most the opening 256 KiB seen on this session's playback reads.

    Keep inspection off the playback thread. A non-faststart file may have no
    video metadata in its prefix, in which case only its byte size is known.
    """

    LIMIT = 256 * 1024

    def __init__(self):
        self._lock = threading.Lock()
        self._prefix = bytearray()
        self._size = None
        self._info = None
        self._closed = False

    def observe(self, offset, total, part):
        with self._lock:
            if self._closed or self._info is not None:
                return
            if self._size is not None and total != self._size:
                self._prefix.clear()
            self._size = total
            start = len(self._prefix) - offset
            if 0 <= start < len(part) and len(self._prefix) < self.LIMIT:
                self._prefix.extend(part[start:start + self.LIMIT - len(self._prefix)])

    def read(self):
        with self._lock:
            if self._info is not None:
                return self._info
            answer = {"size_bytes": self._size}
            if len(self._prefix) < min(self._size or self.LIMIT, 8192):
                return answer
            data = bytes(self._prefix)
            self._prefix.clear()
            # Concurrent opens receive the size immediately. No reader ever
            # blocks the delivery of the next chunk on ffprobe.
            self._info = answer
        info = describe(data, size=answer["size_bytes"], duration=None, mp4=True)
        with self._lock:
            self._info = {**answer, **info}
            return self._info

    def close(self):
        with self._lock:
            self._closed = True
            self._prefix.clear()
