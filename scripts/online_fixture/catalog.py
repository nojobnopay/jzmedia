"""Serve the real online catalogue, source settings and player with isolated MacCMS.

Generate media explicitly on the development host before serving. No production
application lifespan, NAS, public provider, media library or .env is used.
"""

import argparse
from contextlib import ExitStack, asynccontextmanager, closing, contextmanager
import importlib
import json
from pathlib import Path
import shutil
import tempfile
import threading
from typing import Literal
from unittest.mock import patch

from fastapi import FastAPI, HTTPException
from fastapi.exception_handlers import http_exception_handler
from fastapi.staticfiles import StaticFiles
from fastapi.responses import FileResponse
from pydantic import BaseModel, ConfigDict, Field

from app import config, library_paths, secrets, store
from app.network.client import create_client
from app.network.policy import NetworkPolicyError, resolve_policy_state
from app.network.targets import TargetPolicy, TargetPolicyError
from app.network.transport import PinnedBackend
from app.online import catalog, runtime, service
from app.routers import online, online_cache, online_network, online_playback, viewing
from app.store import _base
from app.store.online_network import load_online_network_state
from app.viewing_http import _error_response, middleware as viewing_middleware
from scripts.online_fixture.common import FixtureRegistry, FixtureTargetPolicy as BaseFixtureTargetPolicy
from scripts.online_fixture.catalog_origin import (DURATION, MARKER, MODES, RANGE_MARKER, FixtureOrigin,
                                       fixture_root, prepare_media, prepare_range_media)


FIXTURE_TOKEN = "online-catalog-fixture-only"
FIXTURE_HOSTS = frozenset({"fixture.invalid", "media.fixture.invalid"})


class FixtureTargetPolicy(BaseFixtureTargetPolicy):
    """Catalog fixture aliases, still constrained by each source's exact hosts."""

    def __init__(self, source_id, port, allowed_hosts=None):
        def addresses(host, requested_port):
            if host not in FIXTURE_HOSTS or requested_port != port:
                raise TargetPolicyError("fixture_target_not_allowed")
            return ("127.0.0.1",)

        hosts = ["fixture.invalid"] if allowed_hosts is None else allowed_hosts
        TargetPolicy.__init__(self, source_id, hosts, resolver=addresses)
        self._fixture_port = port


class Scenario(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    delay_ms: int = Field(default=0, ge=0, le=2000)
    next_mode: str = "normal"
    revision: int | None = Field(default=None, ge=1, le=1000)
    reverse_lines: bool | None = None
    media_alias: bool | None = None
    gallery: bool | None = None
    recommendations: bool | None = None
    taxonomy: bool | None = None
    taxonomy_unavailable: bool | None = None
    catalogue_version: int | None = Field(default=None, ge=0, le=3)
    related: bool | None = None
    detail_mode: bool | None = None
    page_resolver: bool | None = None
    page_mode: Literal["normal", "dynamic"] | None = None
    related_delay_ms: int | None = Field(default=None, ge=0, le=5000)
    related_failure: bool | None = None
    related_category_failure: bool | None = None
    detail_failures_remaining: int | None = Field(default=None, ge=0, le=2)
    detail_failure_status: Literal[200, 502, 503, 504] | None = None
    detail_failure_delay_ms: int | None = Field(default=None, ge=0, le=2000)
    detail_success_delay_ms: int | None = Field(default=None, ge=0, le=2000)
    metadata_failures_remaining: int | None = Field(default=None, ge=0, le=2)
    metadata_failure_status: Literal[200, 502, 503, 504] | None = None
    metadata_failure_delay_ms: int | None = Field(default=None, ge=0, le=2000)
    metadata_success_delay_ms: int | None = Field(default=None, ge=0, le=2000)
    clear_taxonomy_cache: bool = False
    clear_related_cache: bool = False
    clear_related_results: bool = False
    image_delay_ms: int | None = Field(default=None, ge=0, le=1500)
    poster_failure_id: Literal["urban-2026-1", ""] | None = None
    poster_failures_remaining: int | None = Field(default=None, ge=0, le=2)
    clear_artwork_cache: bool = False
    clear_artwork_memory: bool = False
    expire_sessions: bool = False


class FixtureState:
    def __init__(self, origin):
        self.origin = origin
        self.registry = FixtureRegistry()
        self.lock = threading.Lock()
        self.api_calls, self.client_calls = [], []
        self.network_dials = {"api": 0, "media": 0, "image": 0}

    def client(self, source_id, purpose, *, header_policy=None):
        if purpose not in {"api", "media", "image"}:
            raise ValueError("unexpected fixture network purpose")
        state = load_online_network_state(source_id)
        source = state["source_config"]
        if source["api_base_url"] != f"{self.origin.base_url}/provide/vod":
            raise ValueError("fixture clients may only use the exact isolated MacCMS source")
        if not state["online_enabled"] or not source["enabled"]:
            raise NetworkPolicyError("online_source_disabled")
        snapshot = resolve_policy_state(state, purpose)
        with self.lock:
            self.client_calls.append({"source_id": source_id, "purpose": purpose, "mode": snapshot.mode,
                                      "fingerprint": snapshot.fingerprint})
            del self.client_calls[:-2000]
        client = create_client(snapshot, targets=FixtureTargetPolicy(source_id, self.origin.port, source["allowed_hosts"]),
                               header_policy=header_policy)
        from app.online.health import bind_client
        bind_client(client, state)
        return client

    def metrics(self):
        from app.online import api_pool, artwork, image_pool
        active = {session.id for session in self.registry.sessions()}
        created = self.registry.recorded_ids()
        with self.origin.lock:
            origin_calls = [dict(call) for call in self.origin.calls]
            pending = self.origin.pending_requests
            images = {"active": self.origin.image_active, "peak": self.origin.image_peak}
        with self.lock:
            api_calls, clients = list(self.api_calls), list(self.client_calls)
            network_dials = dict(self.network_dials)
        with closing(_base._conn()) as connection:
            local = {table: connection.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
                     for table in ("movies", "tv_episodes", "playback_progress")}
            online_state = {table: connection.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
                            for table in ("online_favorites", "online_progress")}
            catalogue = {table: connection.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
                         for table in ("online_sources", "online_items", "online_episodes")}
        with catalog._lock:
            catalogue_active, catalogue_owners = catalog._active, len(catalog._owners)
        return {"registry": self.registry.stats(), "catalogue_active": catalogue_active,
                "catalogue_owners": catalogue_owners, "origin_calls": origin_calls, "api_calls": api_calls,
                "client_calls": clients, "pending_requests": pending,
                "created_sessions": list(created), "released_sessions": [sid for sid in created if sid not in active],
                "images": images,
                "admission": catalog.admission_stats(),
                "api_pool": api_pool.pool.stats(), "network_dials": network_dials,
                "image_pool": image_pool.pool.stats(),
                "artwork_cache": artwork.cache.stats(),
                "artwork_disk_cache": artwork.disk_cache.stats(),
                "local_rows": local, "catalog_rows": catalogue, "online_state_rows": online_state}


@contextmanager
def isolated_fixture(value, *, static_dir=None, throttle_bytes_per_second=0):
    with _isolated_fixture(value, root_guard=fixture_root, static_dir=static_dir,
                           throttle_bytes_per_second=throttle_bytes_per_second) as app:
        yield app


@contextmanager
def _isolated_fixture(value, *, root_guard, static_dir=None, throttle_bytes_per_second=0):
    """Compose shared routes with a caller's explicit, fixture-specific path guard."""
    root = root_guard(value, require_media=True)
    static = Path(static_dir).resolve() if static_dir is not None else None
    if static is not None and (not static.is_dir() or not static.is_relative_to(root)):
        raise ValueError("static-dir must be an existing build inside the fixture root")
    # Import the production adapter here, after repository modules exist. No
    # provider result is monkeypatched: all identities pass through real JSON.
    maccms = importlib.import_module("app.online.maccms")
    catalogue_router = importlib.import_module("app.routers.online_catalog")
    state_router = importlib.import_module("app.routers.online_state")
    health_router = importlib.import_module("app.routers.online_health")
    health_module = importlib.import_module("app.online.health")
    artwork_module = importlib.import_module("app.online.artwork")
    related_module = importlib.import_module("app.online.related")
    picks_module = importlib.import_module("app.online.picks")
    taxonomy_module = importlib.import_module("app.online.taxonomy_cache")
    api_pool_module = importlib.import_module("app.online.api_pool")
    image_pool_module = importlib.import_module("app.online.image_pool")
    health_module.registry.clear()
    taxonomy_module.cache.clear()
    api_pool_module.clear()
    image_pool_module.pool.clear()
    with ExitStack() as stack:
        state_dir = Path(stack.enter_context(tempfile.TemporaryDirectory(prefix="state-", dir=root)))
        stack.enter_context(patch.object(_base, "DB_PATH", str(state_dir / "fixture.db")))
        stack.enter_context(patch.object(_base, "ensure_dirs", lambda: None))
        stack.enter_context(patch.object(config.settings, "data_dir", str(state_dir)))
        stack.enter_context(patch.object(config.settings, "media_root", str(state_dir / "unused-library")))
        stack.enter_context(patch.object(config.settings, "jzmedia_token", FIXTURE_TOKEN))
        stack.enter_context(patch.object(config.settings, "tmdb_read_token", ""))
        stack.enter_context(patch.object(config.settings, "tmdb_api_key", ""))
        stack.enter_context(patch.object(secrets, "_key_cache", None))
        library_paths.invalidate_cache()
        store.init_db()
        origin = stack.enter_context(FixtureOrigin(root / "media", throttle_bytes_per_second=throttle_bytes_per_second))
        state = FixtureState(origin)
        connect_tcp = PinnedBackend.connect_tcp

        def counted_connect(backend, *args, **kwargs):
            with state.lock:
                purpose = backend._snapshot.purpose
                state.network_dials[purpose] = min(1000000, state.network_dials[purpose] + 1)
            return connect_tcp(backend, *args, **kwargs)

        stack.enter_context(patch.object(PinnedBackend, "connect_tcp", counted_connect))
        store.set_setting("jzmedia_token", FIXTURE_TOKEN)
        stack.enter_context(patch.object(service, "registry", state.registry))
        stack.enter_context(patch.object(service, "create_online_client", state.client))
        stack.enter_context(patch.object(maccms, "create_online_client", state.client))
        from app.online import liangzi
        supports_liangzi_source = liangzi.supports_source
        supports_liangzi_page = liangzi.supports_page

        def fixture_supports_liangzi_source(source):
            if (source.get("provider") == "maccms"
                    and source.get("api_base_url") == f"{origin.base_url}/provide/vod"):
                with origin.lock:
                    return origin.page_resolver
            return supports_liangzi_source(source)

        def fixture_supports_liangzi_page(source, line_name, url):
            if (source.get("api_base_url") == f"{origin.base_url}/provide/vod"
                    and line_name == "liangzi" and url in {
                        f"{origin.base_url}/share/ep-1", f"{origin.base_url}/share/ep-2"}):
                return fixture_supports_liangzi_source(source)
            return supports_liangzi_page(source, line_name, url)

        stack.enter_context(patch.object(liangzi, "supports_source", fixture_supports_liangzi_source))
        stack.enter_context(patch.object(liangzi, "supports_page", fixture_supports_liangzi_page))
        stack.enter_context(patch.object(liangzi, "create_online_client", state.client))
        supports_year_filter = maccms.supports_year_filter

        def fixture_supports_year_filter(source):
            # A capability declaration only for this fixed isolated endpoint.
            # The production helper and target policies retain their limits.
            if source.get("api_base_url") == f"{origin.base_url}/provide/vod" and source.get("provider") == "maccms":
                with origin.lock:
                    return origin.taxonomy or origin.related or origin.detail_mode
            return supports_year_filter(source)

        stack.enter_context(patch.object(maccms, "supports_year_filter", fixture_supports_year_filter))
        supports_related = related_module.supports_related

        def fixture_supports_related(source):
            if source.get("api_base_url") == f"{origin.base_url}/provide/vod" and source.get("provider") == "maccms":
                with origin.lock:
                    return origin.related
            return supports_related(source)

        stack.enter_context(patch.object(related_module, "supports_related", fixture_supports_related))
        # Enable the additional background requests only in the dedicated
        # scenario. Other cases measure exact request counts and preemption.
        stack.enter_context(patch.object(picks_module, "supports_recommendations",
                                         lambda source: source["provider"] == "maccms" and origin.recommendations))
        stack.enter_context(patch.object(picks_module, "cache", related_module.RelatedCache()))
        related_module.cache.clear()
        stack.enter_context(patch.object(artwork_module, "create_online_client", state.client))
        stack.enter_context(patch.object(artwork_module, "registry", artwork_module.ArtworkRegistry()))
        stack.enter_context(patch.object(artwork_module, "cache", artwork_module.ArtworkCache()))
        stack.enter_context(patch.object(artwork_module, "disk_cache", type(artwork_module.disk_cache)()))

        @asynccontextmanager
        async def lifespan(_app):
            await runtime.start()
            try:
                yield
            finally:
                await runtime.shutdown()

        from app.main import _auth_write, _security_headers

        app = FastAPI(title="jzmedia isolated online catalogue fixture", lifespan=lifespan)
        app.state.fixture = state

        @app.exception_handler(HTTPException)
        async def protection_exception(request, exc):
            if isinstance(exc.detail, dict) and "code" in exc.detail:
                return _error_response(exc)
            return await http_exception_handler(request, exc)

        async def fixture_viewing(request, call_next):
            if request.url.path.startswith("/api/fixture/"):
                return await call_next(request)
            return await viewing_middleware(request, call_next)

        app.middleware("http")(fixture_viewing)
        app.middleware("http")(_auth_write)
        app.middleware("http")(_security_headers)

        @app.middleware("http")
        async def record_api(request, call_next):
            response = await call_next(request)
            if request.url.path.startswith("/api/"):
                with state.lock:
                    state.api_calls.append({"method": request.method, "path": request.url.path,
                                            "status": response.status_code})
                    del state.api_calls[:-2000]
            return response

        app.include_router(online_playback.router)
        app.include_router(catalogue_router.router)
        app.include_router(state_router.router)
        app.include_router(health_router.router)
        app.include_router(online.router)
        app.include_router(online_network.router)
        app.include_router(viewing.router)
        # Opening an uncached title checks its source-scoped cache entry before
        # resolving the catalogue. This fixture only serves that read operation.
        app.router.routes.extend(route for route in online_cache.router.routes
                                 if route.path == "/api/online/cache/lookup")

        # App.vue's read-only navigation context uses these empty isolated
        # responses; no scanner, filesystem library or production API runs.
        @app.get("/api/libraries")
        def empty_libraries():
            return {"items": [], "default_id": None}

        @app.get("/api/media-libraries")
        def empty_media_libraries():
            return {"items": []}

        @app.get("/api/data-usage")
        def empty_data_usage():
            return {"over_limit": False, "total_bytes": 0, "warning_bytes": 0}

        @app.get("/favicon.svg")
        def favicon():
            return FileResponse(Path(__file__).resolve().parents[2] / "frontend/public/favicon.svg",
                                media_type="image/svg+xml")

        @app.get("/api/fixture/health")
        def health():
            return {"ok": True, "synthetic": True, "phase": "online-catalog", "duration_seconds": DURATION}

        @app.get("/api/fixture/bootstrap")
        def bootstrap():
            return {"api_token": FIXTURE_TOKEN, "api_base_url": f"{origin.base_url}/provide/vod",
                    "allowed_hosts": ["fixture.invalid"]}

        @app.get("/api/fixture/range-info")
        def range_info():
            marker = root / RANGE_MARKER
            if not marker.is_file() or marker.is_symlink():
                raise HTTPException(404, "long range fixture not generated")
            return {**json.loads(marker.read_text()), "throttle_bytes_per_second": origin.throttle_bytes_per_second}

        @app.get("/api/fixture/metrics")
        def metrics():
            return state.metrics()

        @app.post("/api/fixture/scenario")
        def scenario(body: Scenario):
            if body.next_mode not in MODES:
                raise HTTPException(422, "unknown isolated scenario")
            with origin.lock:
                origin.next_plan = (body.delay_ms, body.next_mode)
                if body.revision is not None:
                    origin.revision = body.revision
                if body.reverse_lines is not None:
                    origin.reverse_lines = body.reverse_lines
                if body.media_alias is not None:
                    origin.media_alias = body.media_alias
                if body.gallery is not None:
                    origin.gallery = body.gallery
                if body.recommendations is not None:
                    origin.recommendations = body.recommendations
                    picks_module.cache.clear()
                if body.taxonomy is not None:
                    origin.taxonomy = body.taxonomy
                if body.taxonomy_unavailable is not None:
                    origin.taxonomy_unavailable = body.taxonomy_unavailable
                if body.catalogue_version is not None:
                    origin.catalogue_version = body.catalogue_version
                if body.related is not None:
                    origin.related = body.related
                if body.detail_mode is not None:
                    origin.detail_mode = body.detail_mode
                if body.page_resolver is not None:
                    origin.page_resolver = body.page_resolver
                if body.page_mode is not None:
                    origin.page_mode = body.page_mode
                if body.related_delay_ms is not None:
                    origin.related_delay_ms = body.related_delay_ms
                if body.related_failure is not None:
                    origin.related_failure = body.related_failure
                if body.related_category_failure is not None:
                    origin.related_category_failure = body.related_category_failure
                if body.detail_failures_remaining is not None:
                    origin.detail_failures_remaining = body.detail_failures_remaining
                if body.detail_failure_status is not None:
                    origin.detail_failure_status = body.detail_failure_status
                if body.detail_failure_delay_ms is not None:
                    origin.detail_failure_delay_ms = body.detail_failure_delay_ms
                if body.detail_success_delay_ms is not None:
                    origin.detail_success_delay_ms = body.detail_success_delay_ms
                if body.metadata_failures_remaining is not None:
                    origin.metadata_failures_remaining = body.metadata_failures_remaining
                if body.metadata_failure_status is not None:
                    origin.metadata_failure_status = body.metadata_failure_status
                if body.metadata_failure_delay_ms is not None:
                    origin.metadata_failure_delay_ms = body.metadata_failure_delay_ms
                if body.metadata_success_delay_ms is not None:
                    origin.metadata_success_delay_ms = body.metadata_success_delay_ms
                if body.image_delay_ms is not None:
                    origin.image_delay_ms = body.image_delay_ms
                if body.poster_failure_id is not None:
                    origin.poster_failure_id = body.poster_failure_id
                if body.poster_failures_remaining is not None:
                    origin.poster_failures_remaining = body.poster_failures_remaining
            if body.expire_sessions:
                state.registry.close_all()
            if body.clear_artwork_cache:
                artwork_module.cache.clear()
                artwork_module.disk_cache.clear()
            elif body.clear_artwork_memory:
                artwork_module.cache.clear()
            if body.clear_taxonomy_cache:
                from app.online.taxonomy_cache import cache
                cache.clear()
            if body.clear_related_cache:
                related_module.cache.clear()
            elif body.clear_related_results:
                # Keep the already-authorized foreground detail snapshot while
                # forcing a real retry of the optional recommendation branches.
                related_module.cache.clear_results()
            return {"ok": True}

        if static is not None:
            app.mount("/", StaticFiles(directory=static, html=True))
        try:
            yield app
        finally:
            state.registry.close_all()
            health_module.registry.clear()
            related_module.cache.clear()
            taxonomy_module.cache.clear()
            api_pool_module.clear()
            image_pool_module.pool.clear()
            library_paths.invalidate_cache()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--port", type=int, default=18192)
    parser.add_argument("--static-dir", type=Path)
    parser.add_argument("--generate-media", action="store_true",
                        help="generate synthetic video on the development machine, then exit")
    parser.add_argument("--generate-range-media", action="store_true",
                        help="generate a 90-second MP4 larger than 8 MiB before serving, then exit")
    parser.add_argument("--throttle-bytes-per-second", type=int, default=0,
                        help="isolated origin aggregate throughput limit; 0 leaves existing cases unchanged")
    parser.add_argument("--cleanup", action="store_true", help="remove only the marked temporary fixture root on exit")
    args = parser.parse_args()
    try:
        root = fixture_root(args.root)
        if args.generate_media or args.generate_range_media:
            (prepare_range_media if args.generate_range_media else prepare_media)(root)
            print(f"Catalog synthetic media prepared: {root}", flush=True)
            return
        if not 1024 <= args.port <= 65535:
            parser.error("port must be between 1024 and 65535")
        import uvicorn
        try:
            with isolated_fixture(root, static_dir=args.static_dir,
                                  throttle_bytes_per_second=args.throttle_bytes_per_second) as app:
                print(f"Catalog isolated fixture: http://127.0.0.1:{args.port}; root={root}", flush=True)
                uvicorn.run(app, host="127.0.0.1", port=args.port, log_level="warning")
        finally:
            if args.cleanup and (root / MARKER).is_file():
                shutil.rmtree(fixture_root(root, require_media=True))
    except ValueError as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()
