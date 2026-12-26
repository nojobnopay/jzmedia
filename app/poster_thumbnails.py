"""Card-size artwork derived on demand, without writing to the poster directory."""
from collections import OrderedDict
import hashlib
from io import BytesIO
import os
import threading

import anyio


_EDGE = 640
_MAX_SOURCE_BYTES = 10 * 1024**2
_MAX_SOURCE_PIXELS = 8_000_000
_MAX_ENTRIES = 512
_MAX_BYTES = 16 * 1024**2
_MISS = object()


def _source_key(path, stat):
    return path, stat.st_ino, stat.st_ctime_ns, stat.st_mtime_ns, stat.st_size


def _render(source, size):
    # Import image codecs on first use in a worker, outside application startup.
    from PIL import Image, ImageOps

    # Only use poster codecs that expose dimensions before allocating the canvas.
    with Image.open(source, formats=("JPEG", "PNG")) as image:
        if (max(image.size) <= _EDGE or max(image.size) > 8192
                or image.width * image.height > _MAX_SOURCE_PIXELS
                or getattr(image, "is_animated", False)):
            return None
        # Let the JPEG decoder subsample before the final aspect-preserving resize.
        image.thumbnail((_EDGE, _EDGE), Image.Resampling.LANCZOS, reducing_gap=1.0)
        ImageOps.exif_transpose(image, in_place=True)
        output = BytesIO()
        if "A" in image.getbands() or "transparency" in image.info:
            image.convert("RGBA").save(output, format="PNG", compress_level=3)
            mime = "image/png"
        else:
            image.convert("RGB").save(output, format="JPEG", quality=85)
            mime = "image/jpeg"
    data = output.getvalue()
    if len(data) >= size:
        return None
    return data, mime, '"card-' + hashlib.sha256(data).hexdigest() + '"'


class CardThumbnails:
    """Bound decoded work separately from network fetches. Retain only encoded bytes."""

    def __init__(self):
        self._slots = anyio.CapacityLimiter(2)
        self._locks = [threading.Lock() for _ in range(32)]
        self._guard = threading.Lock()
        self._entries = OrderedDict()
        self._bytes = 0

    def _cached(self, key):
        with self._guard:
            if key not in self._entries:
                return _MISS
            self._entries.move_to_end(key)
            return self._entries[key]

    async def get(self, path, stat):
        if not 0 < stat.st_size <= _MAX_SOURCE_BYTES:
            return None
        key = _source_key(path, stat)
        cached = self._cached(key)
        if cached is not _MISS:
            return cached
        return await anyio.to_thread.run_sync(self._produce, key, limiter=self._slots)

    def _produce(self, key):
        with self._locks[hash(key) % len(self._locks)]:
            # Concurrent requests for the same source share the first result.
            cached = self._cached(key)
            if cached is not _MISS:
                return cached
            path = key[0]
            try:
                with open(path, "rb") as source:
                    stat = os.fstat(source.fileno())
                    if _source_key(path, stat) != key:
                        return None
                    card = _render(source, stat.st_size)
                if _source_key(path, os.stat(path)) != key:
                    return None
            except Exception:
                # Invalid or unsupported artwork must still use normal file serving.
                card = None
            with self._guard:
                # Cache skips too, so small sources don't reopen on each revalidation.
                self._entries[key] = card
                if card:
                    self._bytes += len(card[0])
                while len(self._entries) > _MAX_ENTRIES or self._bytes > _MAX_BYTES:
                    _, old = self._entries.popitem(last=False)
                    if old:
                        self._bytes -= len(old[0])
            return card
