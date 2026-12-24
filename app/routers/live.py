"""Live TV. All playback calls use channel/line IDs and a device viewing session."""

import sqlite3
from typing import Annotated, Literal

from fastapi import APIRouter, Request, Response
from fastapi.concurrency import run_in_threadpool
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from fastapi.routing import APIRoute
from pydantic import BaseModel, ConfigDict, Field, StringConstraints

from .. import secrets
from ..live import LiveError, catalog, checks, gateway, pages, playback, sources, storage
from ..online import gateway as relay, service
from ..store.online_state import OnlineStateError


class LiveRoute(APIRoute):
    def get_route_handler(self):
        handler = super().get_route_handler()

        async def checked(request):
            def error(code, message, status):
                return JSONResponse({"detail": message, "code": code}, status_code=status)

            try:
                response = await handler(request)
            except (RequestValidationError, UnicodeError):
                response = error("invalid_live_request", "直播参数无效，请检查后重试", 422)
            except LiveError as exc:
                response = error(exc.code, exc.message, exc.status)
            except (service.PlaybackError, OnlineStateError) as exc:
                message = "儿童模式无法观看直播" if "children" in exc.category else "观看身份已变化，请重新连接"
                response = error(exc.category, message, exc.status)
            except (gateway.LiveGatewayError, relay.GatewayError) as exc:
                response = error(exc.category, "无法读取直播，请重试或更换线路", exc.status)
            except (sqlite3.Error, secrets.SecretError):
                response = error("live_storage", "暂时无法读取直播配置，请检查数据库和凭据密钥", 503)
            response.headers.update({"Cache-Control": "no-store", "X-Content-Type-Options": "nosniff"})
            return response
        return checked


router = APIRouter(prefix="/api/live", tags=["live"], route_class=LiveRoute)
Identifier = Annotated[str, StringConstraints(pattern=r"^[A-Za-z0-9_-]{1,128}$")]


class Body(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)


class Toggle(Body):
    enabled: bool


class Preview(Body):
    name: str = Field(min_length=1, max_length=60)
    content: str | None = Field(default=None, max_length=catalog.MAX_BYTES)
    url: str | None = Field(default=None, min_length=1, max_length=4096)
    stream_url: str | None = Field(default=None, min_length=1, max_length=4096)


class Page(Body):
    name: str = Field(min_length=1, max_length=60)
    url: str = Field(min_length=1, max_length=4096)


class Confirm(Body):
    ticket: Identifier


class Patch(Body):
    enabled: bool | None = None
    allow_hosts: list[str] = Field(default_factory=list, max_length=catalog.MAX_HOSTS)


class Selection(Body):
    channel_id: Identifier
    quality: Literal["auto", "hd", "smooth"] = "auto"
    line_id: Identifier | None = None
    exclude_line_ids: list[Identifier] = Field(default_factory=list, max_length=16)


class Feedback(Body):
    event: Literal["playing", "stall", "failed"]
    height: int | None = Field(default=None, ge=1, le=16384)
    startup_ms: int | None = Field(default=None, ge=0, le=3600000)


@router.get("/sources")
def list_sources():
    return storage.sources(include_pages=True)


@router.post("/pages")
def add_page(body: Page):
    with storage.connection(True) as db:
        pages.add(db, body.name, body.url)
    return list_sources()


@router.put("/pages/{page_id}")
def edit_page(page_id: Identifier, body: Page):
    with storage.connection(True) as db:
        pages.change(db, page_id, body.model_dump())
    return list_sources()


@router.delete("/pages/{page_id}")
def delete_page(page_id: Identifier):
    with storage.connection(True) as db:
        pages.change(db, page_id, None)
    return list_sources()


@router.post("/pages/reset")
def reset_pages():
    with storage.connection(True) as db:
        pages.reset(db)
    return list_sources()


@router.patch("/settings")
def settings(body: Toggle):
    with storage.connection(True) as db:
        storage.set_enabled(db, body.enabled)
    if body.enabled:
        sources.sync_bundled()
    else:
        gateway.revoke()
    return list_sources()


@router.post("/sources/builtin")
def builtin():
    sources.refresh(catalog.BUILTIN_ID, builtin=True)
    return list_sources()


@router.post("/sources/domestic")
def domestic():
    sources.refresh(catalog.DOMESTIC_ID, builtin=True)
    return list_sources()


@router.post("/sources/regional")
def regional():
    sources.refresh(catalog.REGIONAL_ID, builtin=True)
    return list_sources()


@router.post("/sources/preview")
def preview(body: Preview, request: Request):
    return sources.preview(service.capture_access(request), body.name, body.url, body.content, body.stream_url)


@router.post("/sources")
def confirm(body: Confirm, request: Request):
    sources.confirm(service.capture_access(request), body.ticket)
    return list_sources()


@router.patch("/sources/{source_id}")
def patch_source(source_id: Identifier, body: Patch):
    storage.patch_source(source_id, body.enabled, body.allow_hosts)
    if body.enabled is False:
        gateway.revoke(source_id)
    elif body.enabled:
        sources.sync_bundled()
    return list_sources()


@router.post("/sources/{source_id}/refresh")
def refresh(source_id: Identifier):
    sources.refresh(source_id)
    return list_sources()


@router.post("/sources/{source_id}/probe")
def probe_source(source_id: Identifier):
    return {"started": checks.request(source=source_id)}


@router.delete("/sources/{source_id}")
def delete_source(source_id: Identifier):
    storage.delete_source(source_id)
    gateway.revoke(source_id)
    return list_sources()


@router.get("/channels")
def channels(request: Request, include_unavailable: bool = False):
    return storage.channels(service.capture_access(request), include_unavailable)


@router.put("/channels/{channel_id}/favorite")
def favorite(channel_id: Identifier, body: Toggle, request: Request):
    return storage.favorite(service.capture_access(request), channel_id, body.enabled)


@router.post("/channels/{channel_id}/probe")
def probe(channel_id: Identifier, request: Request):
    access = service.capture_access(request)
    if not storage.lines(access, channel_id):
        raise LiveError("live_channel_missing", "频道已下线", 404)
    return {"started": checks.request(channel=channel_id)}


@router.post("/sessions", status_code=201)
async def open_session(body: Selection, request: Request):
    access = await run_in_threadpool(service.capture_access, request)
    result = await run_in_threadpool(playback.create_session, access, body.channel_id, body.line_id,
                                     body.quality, body.exclude_line_ids)
    if await request.is_disconnected():
        await run_in_threadpool(gateway.close, result["session_id"], access)
        raise LiveError("live_cancelled", "直播请求已取消", 410)
    return result


@router.delete("/sessions/{session_id}")
def close_session(session_id: Identifier, request: Request):
    gateway.close(session_id, service.capture_access(request))
    return {"ok": True}


@router.post("/sessions/{session_id}/feedback")
def feedback(session_id: Identifier, body: Feedback, request: Request):
    session = gateway.get(session_id, service.capture_access(request))
    storage.feedback(session, body.event, body.height, body.startup_ms)
    return {"ok": True}


async def _stream(request, session_id, resource_id=None):
    access = await run_in_threadpool(service.capture_access, request)
    session = await run_in_threadpool(gateway.get, session_id, access)
    return await gateway.stream_response(request, session, resource_id)


@router.get("/sessions/{session_id}/media", response_class=Response)
@router.head("/sessions/{session_id}/media", response_class=Response)
async def media(session_id: Identifier, request: Request):
    return await _stream(request, session_id)


@router.get("/sessions/{session_id}/resources/{resource_id}", response_class=Response)
@router.head("/sessions/{session_id}/resources/{resource_id}", response_class=Response)
async def resource(session_id: Identifier, resource_id: Identifier, request: Request):
    return await _stream(request, session_id, resource_id)
