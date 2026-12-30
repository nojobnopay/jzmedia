"""Device-owned catalogue browsing; upstream addresses remain server-only."""

import asyncio
import sqlite3
import time
from typing import Literal

from fastapi import APIRouter, Query, Request
from fastapi.concurrency import run_in_threadpool
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, Response
from fastapi.routing import APIRoute

from ..network.policy import NetworkPolicyError
from ..online import catalog, catalog_models, providers, search_sessions, service
from ..online.models import SourceId
from ..network.guard import NetworkOperation, NetworkOperationError
from ..store.online import OnlineNotFound


HEADERS = {"Cache-Control": "no-store", "X-Content-Type-Options": "nosniff"}


def _error(category, status):
    return JSONResponse({"detail": category, "code": category}, status_code=status, headers=HEADERS)


class OnlineCatalogRoute(APIRoute):
    def get_route_handler(self):
        handler = super().get_route_handler()

        async def validated(request):
            try:
                response = await handler(request)
                response.headers.update(HEADERS)
                return response
            except RequestValidationError:
                return _error("invalid_online_catalog_request", 422)
            except catalog.CatalogError as error:
                return _error(error.category, error.status)
            except service.PlaybackError as error:
                return _error(error.category, error.status)
            except providers.ProviderError as error:
                return _error(error.category, catalog.provider_error_status(error))
            except (NetworkPolicyError, OnlineNotFound):
                return _error("online_source_unavailable", 503)
            except sqlite3.Error:
                return _error("online_catalog_unavailable", 503)

        return validated


router = APIRouter(prefix="/api/online/catalog", tags=["online-catalog"], route_class=OnlineCatalogRoute)


def _query(request, allowed):
    if any(key not in allowed or len(request.query_params.getlist(key)) != 1 for key in request.query_params):
        raise catalog.CatalogError("invalid_online_catalog_request", 422)


def _observe(task):
    if not task.cancelled():
        task.exception()


async def _watch(request, operation):
    try:
        while True:
            message = await request.receive()
            if message["type"] == "http.disconnect":
                operation.abort()
                return
            if message["type"] != "http.request" or message.get("body") or message.get("more_body"):
                operation.abort()
                return
            await asyncio.sleep(0)
    except asyncio.CancelledError:
        raise
    except Exception:
        operation.abort()


async def _read(request, function, *args, deadline_seconds=30):
    access = await run_in_threadpool(service.capture_access, request)
    operation = NetworkOperation(time.monotonic() + deadline_seconds)
    watcher = asyncio.create_task(_watch(request, operation), name="online-catalog-disconnect")
    task = asyncio.create_task(run_in_threadpool(function, access, *args, operation=operation),
                               name="online-catalog-read")
    watcher.add_done_callback(_observe)
    task.add_done_callback(_observe)
    completed = False
    try:
        await asyncio.wait({task, watcher}, return_when=asyncio.FIRST_COMPLETED)
        if operation.cancelled.is_set():
            # Deadline expiry also aborts sockets and sets the cancellation
            # event. Inspect only aborted operations: a successful worker may
            # already have closed its operation before handing back a result.
            try:
                operation.check()
            except NetworkOperationError as error:
                raise providers.ProviderError(
                    "provider_timeout" if str(error) == "operation_timeout" else "provider_cancelled"
                ) from None
            raise providers.ProviderError("provider_cancelled")
        result = task.result()
        completed = True
        return result
    finally:
        # A cancelled HTTP waiter never releases its worker's slot early. Its
        # bounded I/O aborts, then _admit's worker finally releases ownership.
        if not completed:
            operation.abort()
        if not watcher.done():
            watcher.cancel()


@router.get("/sources", response_model=catalog_models.CatalogSources)
def sources(request: Request):
    _query(request, set())
    return catalog.sources(service.capture_access(request))


@router.get("/search", response_model=catalog_models.CatalogSearchResponse)
async def search(request: Request, source_id: SourceId,
                 q: str = Query(default="", max_length=100), page: int = Query(default=1, ge=1, le=1000),
                 priority: Literal["background"] | None = Query(default=None)):
    _query(request, {"source_id", "q", "page", "priority"})
    reader = catalog.background_search if priority == "background" else catalog.search
    return await _read(request, reader, source_id, q, page,
                       deadline_seconds=catalog.BACKGROUND_REFRESH_SECONDS if priority else 30)


@router.get("/detail", response_model=catalog_models.CatalogDetail)
async def detail(request: Request, source_id: SourceId,
                 external_id: str = Query(min_length=1, max_length=128, pattern=r"^[A-Za-z0-9_-]+$")):
    _query(request, {"source_id", "external_id"})
    return await _read(request, catalog.detail, source_id, external_id)


@router.post("/search-sessions", response_model=catalog_models.CatalogSearchSession)
async def create_search_session(request: Request, body: catalog_models.CatalogSearchSessionCreate):
    _query(request, set())
    selection = body.model_dump(exclude={"source_id", "q", "refresh"})
    return await _read(request, search_sessions.create, body.source_id, body.q, body.refresh, selection,
                       deadline_seconds=search_sessions.BATCH_SECONDS)


@router.get("/search-sessions/{session_id}", response_model=catalog_models.CatalogSearchSession)
async def read_search_session(request: Request, session_id: str,
                              category_id: str = Query(default="", max_length=128, pattern=r"^[A-Za-z0-9_-]*$"),
                              category_scope: Literal["exact", "descendants"] = "exact",
                              year: str = Query(default="", max_length=4, pattern=r"^(?:[1-9][0-9]{3})?$"),
                              offset: int = Query(default=0, ge=0, le=5000),
                              limit: int = Query(default=20, ge=1, le=100)):
    _query(request, {"category_id", "category_scope", "year", "offset", "limit"})
    return await _read(request, search_sessions.read, session_id,
                       {"category_id": category_id, "category_scope": category_scope, "year": year,
                        "offset": offset, "limit": limit})


@router.post("/search-sessions/{session_id}/more", response_model=catalog_models.CatalogSearchSession)
async def advance_search_session(request: Request, session_id: str, body: catalog_models.CatalogSearchSelection):
    _query(request, set())
    return await _read(request, search_sessions.more, session_id, body.model_dump(),
                       deadline_seconds=search_sessions.BATCH_SECONDS)


@router.get("/browse", response_model=catalog_models.CatalogSearchResponse)
async def browse(request: Request, source_id: SourceId,
                 page: int = Query(default=1, ge=1, le=1000),
                 category_id: str = Query(default="", max_length=128, pattern=r"^[A-Za-z0-9_-]*$"),
                 year: str = Query(default="", max_length=4, pattern=r"^(?:[1-9][0-9]{3})?$"),
                 priority: Literal["background"] | None = Query(default=None)):
    _query(request, {"source_id", "page", "category_id", "year", "priority"})
    reader = catalog.background_browse if priority == "background" else catalog.browse
    return await _read(request, reader, source_id, page, category_id, year,
                       deadline_seconds=catalog.BACKGROUND_REFRESH_SECONDS if priority else 30)


@router.get("/recommendations", response_model=catalog_models.CatalogRecommendations)
async def recommendations(request: Request, source_id: SourceId):
    from ..online import picks
    _query(request, {"source_id"})
    return await _read(request, picks.read, source_id, deadline_seconds=catalog.BACKGROUND_REFRESH_SECONDS)


@router.get("/related", response_model=catalog_models.CatalogRelated)
async def related(request: Request, source_id: SourceId,
                  external_id: str = Query(min_length=1, max_length=128, pattern=r"^[A-Za-z0-9_-]+$")):
    from ..online import related as recommendations
    _query(request, {"source_id", "external_id"})
    return await _read(request, recommendations.read, source_id, external_id)


@router.get("/artwork/{source_id}/{token}")
async def artwork(request: Request, source_id: SourceId, token: str):
    from ..online import artwork as images
    _query(request, set())
    body, mime = await _read(request, images.fetch, source_id, token)
    return Response(body, media_type=mime, headers=HEADERS)
