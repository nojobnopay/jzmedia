"""Shared persistent online downloads, admitted through current viewing access."""

import mimetypes
import os
import sqlite3
import time
from contextlib import closing
from typing import Annotated, Literal

from fastapi import APIRouter, HTTPException, Query, Request, Response
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from fastapi.routing import APIRoute
from pydantic import BaseModel, ConfigDict, Field, StringConstraints

from ..network.client import NetworkRequestError
from ..network.guard import NetworkOperation, NetworkOperationError, operation_context
from ..network.policy import NetworkPolicyError
from ..online import cache, catalog, providers, service
from ..online.models import EpisodeId, ItemId, LineId, SourceId
from .online import _management_access


HEADERS = {"Cache-Control": "no-store", "X-Content-Type-Options": "nosniff"}
CacheId = Annotated[str, StringConstraints(min_length=16, max_length=80, pattern=r"^[A-Za-z0-9_-]+$")]


class _Body(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)


class _LineBody(_Body):
    source_id: SourceId
    item_id: ItemId
    line_id: LineId


class TasksBody(_LineBody):
    episode_ids: list[EpisodeId] = Field(min_length=1, max_length=20000)


class MovieTaskBody(_LineBody):
    kind: Literal["movie"]


class ActionBody(_Body):
    action: Literal["pause", "resume", "retry"]


class CacheIdsBody(_Body):
    ids: list[CacheId] = Field(min_length=1, max_length=20000)


def _error(category, status):
    return JSONResponse({"detail": category, "code": category}, status_code=status, headers=HEADERS)


class CacheRoute(APIRoute):
    def get_route_handler(self):
        handler = super().get_route_handler()

        async def validated(request):
            try:
                response = await handler(request)
                response.headers.update(HEADERS)
                return response
            except RequestValidationError:
                return _error("invalid_online_cache_request", 422)
            except (cache.CacheError, service.PlaybackError, catalog.CatalogError) as error:
                return _error(error.category, error.status)
            except providers.ProviderError as error:
                return _error(error.category, catalog.provider_error_status(error))
            except NetworkRequestError as error:
                return _error(error.category, 502)
            except NetworkOperationError:
                return _error("online_cache_request_timeout", 504)
            except (sqlite3.Error, NetworkPolicyError):
                return _error("online_cache_unavailable", 503)

        return validated


router = APIRouter(prefix="/api/online/cache", tags=["online-cache"], route_class=CacheRoute)


def _access(request, *, require_enabled=True):
    access = service.capture_access(request)
    service._current_access(access)
    if require_enabled and not service._state()["enabled"]:
        raise service.PlaybackError("online_source_disabled", 503)
    return access


def _can_check_usage(request, response):
    # Unlike deletion the list is also available without management access.
    # Do not challenge ordinary readers or reveal other devices' activity.
    context = getattr(request.state, "viewing_context", None)
    if context is not None and not context.management:
        return False
    try:
        _management_access(request, response)
    except HTTPException as error:
        if error.status_code == 401:
            return False
        raise
    return True


@router.get("/items")
def items(request: Request, response: Response, include_storage: bool = True, include_entries: bool = True):
    access = _access(request, require_enabled=False)
    listing = cache.list_items(include_storage=include_storage, include_entries=include_entries)
    check_usage = include_entries and bool(listing["items"]) and _can_check_usage(request, response)
    sessions = service.registry.active_cache_sessions() if check_usage else ()
    # Recheck the caller and all playback grants in one snapshot after the
    # potentially slow storage scan. Cached playback survives disabling a source.
    state = service._state(owners=(access.owner, *(session.owner for session in sessions)))
    now = time.time()
    if not service._access_valid(access, state, now):
        raise service.PlaybackError("online_access_revoked", 401)
    if check_usage and (not state["protected"] or state["sessions"][access.owner]["management_until"] > now):
        active = {session.cache_id for session in sessions
                  if state["enabled"] and service._access_valid(session.context, state, now)
                  and session.owner == session.context.owner and not session.cancelled.is_set()}
        for item in listing["items"]:
            for entry in item["entries"]:
                entry["in_use"] = entry["id"] in active
    return JSONResponse({**listing, "enabled": state["enabled"]})


@router.get("/storage")
def storage(request: Request):
    _access(request, require_enabled=False)
    return cache.storage_info()


@router.get("/items/{item_id}")
def item(item_id: ItemId, request: Request):
    _access(request, require_enabled=False)
    return _item_detail(item_id)


def _item_detail(item_id):
    # Route availability only. The POST still requires management access.
    return {**cache.item_detail(item_id), "enabled": service._state()["enabled"], "supports_batch_retry": True}


@router.get("/items/{item_id}/progress")
def progress(item_id: ItemId, request: Request):
    _access(request, require_enabled=False)
    return JSONResponse({**cache.item_progress(item_id), "enabled": service._state()["enabled"]})


@router.get("/lookup")
def lookup(request: Request, source_id: SourceId,
           external_id: str = Query(min_length=1, max_length=128, pattern=r"^[A-Za-z0-9_-]+$")):
    _access(request, require_enabled=False)
    # A catalogue external ID is source-scoped; title and episode number are
    # deliberately never used to substitute a different source or edition.
    from .. import viewing
    from ..store import _base
    with viewing.unrestricted(), closing(_base._conn()) as connection:
        rows = connection.execute("SELECT id FROM online_items WHERE source_id=? AND external_id=? LIMIT 2",
                                  (source_id, external_id)).fetchall()
    # A provider can reclassify an external ID. Do not choose between a movie
    # and a series when the caller has only supplied the external ID.
    if len(rows) != 1:
        raise cache.CacheError("online_cache_not_found", 404)
    return _item_detail(rows[0]["id"])


@router.post("/tasks", status_code=202)
def tasks(body: TasksBody | MovieTaskBody, request: Request):
    access = _access(request)
    operation = NetworkOperation(time.monotonic() + 30)
    try:
        with operation_context(operation), catalog.resolution_owner(access.owner):
            return cache.enqueue(body.source_id, body.item_id, body.line_id,
                                 body.episode_ids if isinstance(body, TasksBody) else None, access=access)
    finally:
        operation.close()


@router.post("/tasks/{task_id}/actions")
def action(task_id: CacheId, body: ActionBody, request: Request):
    _access(request, require_enabled=body.action != "pause")
    return cache.action(task_id, body.action)


@router.post("/tasks/retry")
def retry(body: CacheIdsBody, request: Request):
    _access(request)
    return cache.retry_failed(body.ids)


@router.post("/entries/delete")
def delete(body: CacheIdsBody, request: Request):
    _access(request, require_enabled=False)
    return cache.delete(body.ids, before_delete=service.registry.close_cache)


@router.get("/artwork/{item_id}", response_class=Response)
def artwork(item_id: ItemId, request: Request):
    _access(request, require_enabled=False)
    path = cache.artwork_path(item_id)
    if path is None:
        raise cache.CacheError("online_cache_artwork_not_found", 404)
    try:
        descriptor = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_BINARY", 0))
        with os.fdopen(descriptor, "rb") as source:
            body = source.read(2 * 1024**2 + 1)
        if len(body) > 2 * 1024**2:
            raise OSError()
    except OSError:
        raise cache.CacheError("online_cache_artwork_not_found", 404) from None
    return Response(body, media_type=mimetypes.guess_type(str(path))[0] or "image/jpeg", headers=HEADERS)
