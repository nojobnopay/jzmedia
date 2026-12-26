"""Serve local artwork, restoring missing TMDB covers from the saved match."""
from collections import OrderedDict
from contextlib import closing
import os
from pathlib import Path
import re
import sqlite3
import tempfile
import threading
import time

import anyio
import httpx
from starlette.datastructures import Headers, QueryParams
from starlette.exceptions import HTTPException
from starlette.responses import Response
from starlette.staticfiles import NotModifiedResponse, StaticFiles

from . import config
from .fsutil import rename_no_replace
from .poster_thumbnails import CardThumbnails
from .store._base import _conn


_COVER = re.compile(
    r"(?:movies/([1-9]\d{0,9})|tv/([1-9]\d{0,9})(?:_s(0|[1-9]\d{0,4}))?"
    r"|backdrops/tv_([1-9]\d{0,9}))\.jpg", re.ASCII)
_REMOTE = re.compile(r"/[A-Za-z0-9_-]{1,150}\.(?:jpg|jpeg|png)")
_MAX_BYTES = 10 * 1024 * 1024


def _source(name, match):
    """The scoped owner must still reference this exact file. Never match by title."""
    movie, show, season, backdrop = match.groups()
    paths = (name, "posters/" + name)
    with closing(_conn()) as db:
        if season is not None:
            row = db.execute(
                "SELECT json_extract(c.seasons_json, ?) FROM tv_seasons s"
                " JOIN tv_shows t ON s.show_id=t.id JOIN tmdb_cache c ON c.tmdb_id=t.tmdb_id"
                " WHERE c.media_type='tv' AND t.tmdb_id=? AND s.season=?"
                " AND s.poster_path IN (?,?) LIMIT 1",
                (f'$."{int(season)}".poster_path', show, season, *paths)).fetchone()
            size = "w300"
        elif backdrop:
            row = db.execute(
                "SELECT c.backdrop_tmdb_path FROM tv_shows t JOIN tmdb_cache c ON c.tmdb_id=t.tmdb_id"
                " WHERE c.media_type='tv' AND t.tmdb_id=? AND t.backdrop_path IN (?,?) LIMIT 1",
                (backdrop, *paths)).fetchone()
            size = "w780"
        else:
            table, kind = ("movies", "movie") if movie else ("tv_shows", "tv")
            row = db.execute(
                "SELECT coalesce(nullif(c.poster_override,''),c.poster_tmdb_path)"
                f" FROM {table} t JOIN tmdb_cache c ON c.tmdb_id=t.tmdb_id"
                " WHERE c.media_type=? AND t.tmdb_id=? AND t.poster_path IN (?,?) LIMIT 1",
                (kind, movie or show, *paths)).fetchone()
            size = "w500"
    if row and isinstance(row[0], str) and _REMOTE.fullmatch(row[0]):
        return row[0], size


def _fetch(remote, size):
    url = config.effective_tmdb_image_base().rstrip("/") + "/t/p/" + size + remote
    with httpx.stream("GET", url, proxy=config.effective_tmdb_proxy() or None,
                      timeout=10, headers={"Accept-Encoding": "identity"}) as response:
        if response.status_code != 200:
            return b""
        data = bytearray()
        for chunk in response.iter_bytes():
            if len(data) + len(chunk) > _MAX_BYTES:
                return b""
            data.extend(chunk)
        return bytes(data)


def _valid_image(data):
    return len(data) >= 32 and (
        data.startswith(b"\xff\xd8\xff") and data.endswith(b"\xff\xd9")
        or data.startswith(b"\x89PNG\r\n\x1a\n") and data[12:16] == b"IHDR"
        and data.endswith(b"IEND\xaeB\x60\x82"))


class PosterFiles(StaticFiles):
    """Keep ordinary StaticFiles handling for hits, range requests and revalidation."""

    def __init__(self, directory):
        super().__init__(directory=directory, check_dir=False)
        self._slots = anyio.CapacityLimiter(4)
        self._locks = [threading.Lock() for _ in range(32)]
        self._failed = OrderedDict()
        self._guard = threading.Lock()
        self._cards = CardThumbnails()

    async def get_response(self, path, scope):
        if (not path.lower().endswith((".jpg", ".jpeg", ".png"))
                or QueryParams(scope.get("query_string", b"")).getlist("thumb") != ["card"]):
            return await self._original(path, scope)

        # Resolve the same authorized, local source, including missing-cover repairs.
        # Apply conditional headers only after selecting the representation.
        source = await self._original(path, {**scope, "headers": []})
        card = await self._cards.get(source.path, source.stat_result)
        if card is None:
            # A poster replacement can race decoding. Refresh the file metadata.
            return await self._original(path, scope)
        data, mime, etag = card
        headers = Headers({"etag": etag, "cache-control": "no-cache", "content-length": str(len(data))})
        if self.is_not_modified(headers, Headers(scope=scope)):
            return NotModifiedResponse(headers)
        return Response(b"" if scope["method"] == "HEAD" else data, media_type=mime, headers=headers)

    async def _original(self, path, scope):
        try:
            return await super().get_response(path, scope)
        except HTTPException as exc:
            name = path.replace(os.sep, "/")
            match = _COVER.fullmatch(name)
            if exc.status_code != 404 or not match or scope["path"] != "/posters/" + name:
                raise
            await anyio.to_thread.run_sync(self._restore, name, match, limiter=self._slots)
        return await super().get_response(path, scope)

    def _restore(self, name, match):
        # Serialize duplicate misses without retaining one lock per library item.
        with self._locks[hash(name) % len(self._locks)]:
            dest = Path(self.directory) / name
            if os.path.lexists(dest) or dest.parent.is_symlink():
                return
            try:
                source = _source(name, match)
                if not source:
                    return
                dest.parent.mkdir(exist_ok=True)
                with self._guard:
                    if self._failed.get(source, 0) > time.monotonic():
                        return
                try:
                    data = _fetch(*source)
                except (httpx.HTTPError, httpx.InvalidURL, OSError, ValueError):
                    data = b""
                if not _valid_image(data):
                    with self._guard:
                        self._failed[source] = time.monotonic() + 60
                        if len(self._failed) > 512:
                            self._failed.popitem(last=False)
                    return
                # The user may have picked a new poster while the download ran.
                if _source(name, match) != source or dest.parent.is_symlink():
                    return
                with tempfile.TemporaryDirectory(dir=dest.parent) as temp:
                    path = Path(temp) / "poster"
                    path.write_bytes(data)
                    rename_no_replace(str(path), str(dest))
            except (OSError, sqlite3.Error):
                # A competing writer wins. A read-only or offline cache stays a miss.
                return
