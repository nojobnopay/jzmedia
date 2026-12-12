"""Only administrators may export or merge live TV configuration."""

from fastapi import APIRouter, Depends, Request
from pydantic import Field, SecretStr

from ..live import backup
from ..online import service
from .live import Body, Confirm, LiveRoute
from .online import _management_access


router = APIRouter(prefix="/api/live/backup", tags=["live"], route_class=LiveRoute,
                   dependencies=[Depends(_management_access)])


class Export(Body):
    password: SecretStr = Field(min_length=8, max_length=128)


class Preview(Export):
    content: str = Field(min_length=1, max_length=backup.MAX_BYTES, repr=False)


@router.post("/export")
def export(body: Export, request: Request):
    return {"content": backup.export(service.capture_access(request), body.password.get_secret_value())}


@router.post("/preview")
def preview(body: Preview, request: Request):
    return backup.preview(service.capture_access(request), body.password.get_secret_value(), body.content)


@router.post("/confirm")
def confirm(body: Confirm, request: Request):
    return backup.confirm(service.capture_access(request), body.ticket)
