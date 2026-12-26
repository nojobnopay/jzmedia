"""Owned online sessions and opaque resource delivery; no URL input endpoint."""

import asyncio
import sqlite3
import threading
import time
from typing import Literal

from fastapi import APIRouter, Request, Response
from fastapi.concurrency import run_in_threadpool
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from fastapi.routing import APIRoute
from pydantic import BaseModel, ConfigDict

from ..network.client import NetworkRequestError
from ..network.guard import NetworkOperation, NetworkOperationError, operation_context
from ..network.policy import NetworkPolicyError
from ..online import alternative_tasks, alternatives, cache, catalog, gateway, providers, service
from ..online.models import OnlinePlaybackDescriptor, OnlinePlaybackIdentity
from ..online.sessions import SessionError
from ..store.online import OnlineNotFound
from .online_catalog import _read


HEADERS = {"Cache-Control": "no-store", "X-Content-Type-Options": "nosniff"}


def _error(category, status):
    return JSONResponse({"detail": category, "code": category}, status_code=status, headers=HEADERS)


def _session_error(error):
    if error.category in {"session_not_found", "resource_not_found"}:
        status = 404
    elif error.category in {"session_closed", "session_expired"}:
        status = 410
    elif error.category in {"session_limit", "request_limit", "byte_budget_exhausted", "resource_limit"}:
        status = 429
    else:
        status = 502
    return _error(error.category, status)


class _CreateAttempt:
    """Retain ownership until a descriptor is serialized for a live request.

    Cancelling an HTTP request must not lose the result of its synchronous
    provider worker. The worker checks cancellation after creation, and the
    request can reclaim a result already published by that worker.
    """

    def __init__(self, identity, access, *, cache_only=False, recommendation=None):
        self._identity, self._access = identity, access
        self._cache_only = cache_only
        self._recommendation = recommendation
        self._registry = service.registry
        self._lock = threading.Lock()
        self.cancelled = threading.Event()
        self.operation = NetworkOperation(time.monotonic() + 30, cancelled=self.cancelled)
        self._session = None
        self._committed = False
        self.watcher = None

    def _close(self, session):
        try:
            self._registry.close(session.id, session.owner)
        except SessionError:
            pass

    def run(self):
        try:
            with operation_context(self.operation):
                return self._run()
        finally:
            self.operation.close()

    def _run(self):
        if self.cancelled.is_set():
            raise service.PlaybackError("online_create_cancelled", 410)
        options = {}
        if self._cache_only:
            options["cache_only"] = True
        if self._recommendation is not None:
            options["recommendation"] = self._recommendation
        session = service.create(self._identity, self._access, **options)
        with self._lock:
            cancelled = self.cancelled.is_set()
            if not cancelled:
                self._session = session
        if cancelled:
            self._close(session)
            raise service.PlaybackError("online_create_cancelled", 410)
        return session

    def cancel(self):
        with self._lock:
            self.cancelled.set()
            session = None if self._committed else self._session
            self._session = None
        self.operation.abort()
        if session is not None:
            # This new session has not been handed to a client, so it has no
            # active media reads. Cleanup cannot depend on another await after
            # the ASGI request's cancellation scope has already been cancelled.
            self._close(session)

    def commit(self):
        with self._lock:
            if self.cancelled.is_set():
                return False
            self._committed = True
            self._session = None
            return True

    def watch(self, request):
        self.watcher = asyncio.create_task(self._watch_disconnect(request), name="online-create-disconnect")
        self.watcher.add_done_callback(_observe_creation)

    async def _watch_disconnect(self, request):
        try:
            # FastAPI has already consumed and parsed the JSON body. A normal
            # await is essential here: is_disconnected() first cancels its
            # receive scope, which can prevent BaseHTTPMiddleware's receive
            # task group from ever forwarding a queued disconnect.
            while True:
                message = await request.receive()
                if message["type"] == "http.disconnect":
                    self.cancel()
                    return
                if message["type"] != "http.request" or message.get("body") or message.get("more_body"):
                    self.cancel()
                    return
                await asyncio.sleep(0)
        except asyncio.CancelledError:
            raise
        except Exception:
            self.cancel()

    def stop_watching(self):
        watcher, self.watcher = self.watcher, None
        if watcher is not None and not watcher.done():
            # Do not await a cancelled watcher and accidentally swallow the
            # request task's own cancellation. Its done callback observes it.
            watcher.cancel()


def _observe_creation(task):
    # A disconnected request intentionally does not await its provider result.
    # Observe both that worker and the short-lived receive watcher.
    if not task.cancelled():
        task.exception()


class OnlinePlaybackRoute(APIRoute):
    def get_route_handler(self):
        handler = super().get_route_handler()

        async def validated(request):
            delivered = False
            try:
                response = await handler(request)
                attempt = getattr(request.state, "online_creation", None)
                if attempt is not None:
                    # FastAPI has serialized and validated the descriptor by
                    # now. Let the receive watcher finish a queued notification
                    # before releasing pending-create ownership.
                    await asyncio.sleep(0)
                    attempt.stop_watching()
                    if not attempt.commit():
                        return _error("online_create_cancelled", 410)
                    delivered = True
                response.headers.update(HEADERS)
                return response
            except RequestValidationError:
                return _error("invalid_online_playback_request", 422)
            except service.PlaybackError as error:
                return _error(error.category, error.status)
            except catalog.CatalogError as error:
                return _error(error.category, error.status)
            except cache.CacheError as error:
                return _error(error.category, error.status)
            except providers.ProviderError as error:
                from ..online.catalog import provider_error_status
                return _error(error.category, provider_error_status(error))
            except SessionError as error:
                return _session_error(error)
            except (NetworkPolicyError, OnlineNotFound):
                return _error("online_source_unavailable", 503)
            except sqlite3.Error:
                return _error("online_access_unavailable", 503)
            except NetworkRequestError as error:
                return _error(error.category, 502)
            except NetworkOperationError as error:
                timeout = str(error) == "operation_timeout"
                return _error("online_create_timeout" if timeout else "online_create_cancelled", 504 if timeout else 410)
            except gateway.GatewayError as error:
                return gateway.error_response(error)
            finally:
                attempt = getattr(request.state, "online_creation", None)
                if attempt is not None:
                    if not delivered:
                        attempt.cancel()
                    attempt.stop_watching()

        return validated


router = APIRouter(prefix="/api/online", tags=["online-playback"], route_class=OnlinePlaybackRoute)


@router.post("/playback/alternatives", response_model=alternatives.Alternatives)
async def playback_alternatives(body: OnlinePlaybackIdentity, request: Request):
    return await _read(request, alternatives.read, body, deadline_seconds=alternatives.DEADLINE_SECONDS)


@router.post("/playback/alternative-tasks", response_model=alternative_tasks.Progress)
def create_alternative_task(body: OnlinePlaybackIdentity, request: Request,
                            priority: Literal["speed", "quality"] = "speed"):
    return alternative_tasks.start(service.capture_access(request), body, compare_quality=priority == "quality")


class _AdvanceBody(BaseModel):
    model_config = ConfigDict(extra="forbid")


@router.post("/playback/alternative-tasks/{task_id}/advance", response_model=alternative_tasks.Progress)
async def advance_alternative_task(task_id: str, request: Request, body: _AdvanceBody | None = None):
    return await _read(request, alternative_tasks.advance, task_id, deadline_seconds=8)


@router.delete("/playback/alternative-tasks/{task_id}", status_code=204, response_class=Response)
def cancel_alternative_task(task_id: str, request: Request):
    alternative_tasks.cancel(service.capture_access(request), task_id)
    return Response(status_code=204, headers=HEADERS)


@router.post("/sessions", response_model=OnlinePlaybackDescriptor, status_code=201)
async def create_session(body: OnlinePlaybackIdentity, request: Request):
    access = await run_in_threadpool(service.capture_access, request)
    cache_only = request.headers.get("x-online-cache-only")
    if cache_only not in {None, "true"}:
        raise service.PlaybackError("invalid_online_playback_request", 422)
    recommendation = request.headers.get("x-online-recommendation")
    if recommendation is not None and (len(recommendation) != 32 or not recommendation.isascii()):
        raise service.PlaybackError("invalid_online_playback_request", 422)
    attempt = _CreateAttempt(body, access, cache_only=cache_only == "true", recommendation=recommendation)
    request.state.online_creation = attempt
    attempt.watch(request)
    task = asyncio.create_task(run_in_threadpool(attempt.run), name="online-session-create")
    task.add_done_callback(_observe_creation)
    returned = False
    try:
        # Neither wait() nor cancellation of the request discards the provider
        # result. The worker still receives and reclaims any late session.
        await asyncio.wait({task, attempt.watcher}, return_when=asyncio.FIRST_COMPLETED)
        if attempt.cancelled.is_set():
            raise service.PlaybackError("online_create_cancelled", 410)
        session = task.result()
        if attempt.cancelled.is_set():
            raise service.PlaybackError("online_create_cancelled", 410)
        descriptor = session.descriptor
        if isinstance(descriptor, OnlinePlaybackDescriptor) and request.headers.get("x-online-playback-context") != "cache":
            descriptor = descriptor.model_copy(update={"cached": None})
        returned = True
        return descriptor
    finally:
        if not returned:
            attempt.cancel()


@router.delete("/sessions/{session_id}", status_code=204, response_class=Response)
def delete_session(session_id: str, request: Request):
    service.delete(session_id, service.capture_access(request))
    return Response(status_code=204, headers=HEADERS)


@router.get("/sessions/{session_id}/quality")
def mp4_quality(session_id: str, request: Request):
    """An optional, session-bound snapshot. Never starts a download."""
    access = service.capture_access(request)
    session = service.authorize(session_id, access)
    if session.transport != "mp4":
        return {}
    result = session.mp4_sample.read()
    service.authorize(session_id, access)
    return result


async def _stream(request, session_id, resource_id=None):
    access = await run_in_threadpool(service.capture_access, request)
    session = await run_in_threadpool(service.authorize, session_id, access)
    resource = (await run_in_threadpool(service.registry.resource, session, resource_id)
                if resource_id is not None else session.entry)
    if session.cache_id is not None:
        from ..online.cache_playback import stream_response
        return await stream_response(request, service.registry, session, resource)
    return await gateway.stream_response(request, service.registry, session, resource)


@router.get("/sessions/{session_id}/media", response_class=Response, operation_id="online_media_get")
@router.head("/sessions/{session_id}/media", response_class=Response, operation_id="online_media_head")
async def media(session_id: str, request: Request):
    return await _stream(request, session_id)


@router.get("/sessions/{session_id}/resources/{resource_id}", response_class=Response, operation_id="online_resource_get")
@router.head("/sessions/{session_id}/resources/{resource_id}", response_class=Response, operation_id="online_resource_head")
async def resource(session_id: str, resource_id: str, request: Request):
    return await _stream(request, session_id, resource_id)
