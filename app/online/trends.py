"""One optional TMDB weekly chart. All source matching stays in this process."""

import asyncio
from collections import Counter
from datetime import date
import hashlib
import json
import threading
import time
import unicodedata

from .. import config, tmdb
from ..log import get_logger


TTL_SECONDS = 3600
RETRY_SECONDS = 300
MAX_BYTES = 512 * 1024
FETCH_SECONDS = 8
logger = get_logger("online.trends")


def _configuration():
    token = config.effective_tmdb_read_token()
    key = config.effective_tmdb_api_key()
    if not (token or key):
        return None
    values = [token, key, config.effective_tmdb_proxy(), config.effective_tmdb_language()]
    return hashlib.sha256(json.dumps(values).encode()).digest()


def _title(value):
    if not isinstance(value, str) or len(value) > 256:
        return ""
    return " ".join(unicodedata.normalize("NFKC", value).casefold().split())


def _index(rows):
    if not isinstance(rows, list) or len(rows) > 100:
        raise ValueError("invalid weekly chart")
    ranks = {}
    for rank, row in enumerate(rows, 1):
        kind = row.get("media_type") if isinstance(row, dict) else None
        if kind not in ("movie", "tv") or row.get("adult"):
            continue
        released = row.get("release_date" if kind == "movie" else "first_air_date")
        try:
            if date.fromisoformat(released).isoformat() != released:
                continue
        except (TypeError, ValueError):
            continue
        field = "title" if kind == "movie" else "name"
        for title in {_title(row.get(field)), _title(row.get("original_" + field))}:
            if title:
                identity = kind, released[:4], title
                # Two distinct entries can have the same translated title.
                ranks[identity] = rank if identity not in ranks else None
    return ranks


async def _fetch(configuration):
    # Fixed endpoint and TMDB's own language and authentication parameters only.
    # The per-read timeout alone cannot stop a slow response that keeps sending
    # bytes. Bound the whole stream including headers and the wait for EOF.
    deadline = asyncio.get_running_loop().time() + FETCH_SECONDS
    async with asyncio.timeout_at(deadline), tmdb._async_client() as client:
        params = tmdb._params()
        if configuration != _configuration():
            return {}
        async with client.stream("GET", "/trending/all/week", params=params, timeout=5.0) as response:
            tmdb._raise_for_status(response)
            body = bytearray()
            async for chunk in response.aiter_bytes():
                if len(body) + len(chunk) > MAX_BYTES:
                    raise ValueError("weekly chart read limit")
                body.extend(chunk)
    if asyncio.get_running_loop().time() >= deadline:
        raise TimeoutError("weekly chart deadline")
    return _index(json.loads(body)["results"])


class _WeeklyChart:
    def __init__(self, clock=time.monotonic):
        self._clock = clock
        self._lock = threading.Lock()
        self._configuration = None
        self._ranks = {}
        self._next = 0
        self._worker = None

    def _refresh(self, configuration):
        ranks = {}
        try:
            result = asyncio.run(_fetch(configuration))
            if _configuration() == configuration:
                ranks = result
        except Exception as error:
            # Remote exceptions may contain credentials. Never log the URL.
            logger.warning("Weekly chart unavailable (%s)", type(error).__name__)
        finally:
            with self._lock:
                if self._configuration == configuration:
                    self._ranks = ranks
                    self._next = self._clock() + (TTL_SECONDS if ranks else RETRY_SECONDS)
                self._worker = None

    def read(self):
        try:
            configuration = _configuration()
        except Exception as error:
            logger.warning("Weekly chart settings unavailable (%s)", type(error).__name__)
            configuration = None
        with self._lock:
            if self._configuration != configuration:
                self._configuration = configuration
                self._ranks = {}
                self._next = 0
            if configuration is None or self._clock() < self._next:
                return self._ranks
            if self._worker is None:
                self._ranks = {}
                self._worker = threading.Thread(target=self._refresh, args=(configuration,),
                                                name="online-weekly-chart", daemon=True)
                try:
                    self._worker.start()
                except RuntimeError:
                    self._worker = None
                    self._next = self._clock() + RETRY_SECONDS
                    logger.warning("Could not start weekly chart refresh")
            return {}


_chart = _WeeklyChart()


def warm() -> None:
    """Start refreshing alongside the source read without waiting for TMDB."""
    _chart.read()


def matches(items: list[dict]) -> dict[str, int]:
    """Return only unique, same-kind, same-year matches to the cached chart."""
    ranks = _chart.read()
    if not ranks:
        return {}
    found = {}
    for item in items:
        if (any(word in item.get("category", "") for word in ("解说", "预告", "花絮"))
                or item.get("remarks", "").startswith(("预告", "花絮", "解说", "电影解说", "影视解说"))):
            continue
        rank = ranks.get((item.get("kind"), item.get("year"), _title(item.get("title"))))
        if rank:
            found[item["external_id"]] = rank
    counts = Counter(found.values())
    return {identity: rank for identity, rank in found.items() if counts[rank] == 1}
