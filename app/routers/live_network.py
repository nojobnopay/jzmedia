"""Administrator-only live network preferences and explicit route comparison."""

from typing import Literal

from fastapi import APIRouter, Depends, Request
from pydantic import model_validator

from ..live import network
from ..network.models import NetworkRule, ProfileId
from ..online import service
from .live import Body, Identifier, LiveRoute
from .online import _management_access


router = APIRouter(prefix="/api/live/network", tags=["live"], route_class=LiveRoute,
                   dependencies=[Depends(_management_access)])


class Preference(Body):
    mode: Literal["inherit", "direct", "profile"]
    profile_id: ProfileId | None = None

    @model_validator(mode="after")
    def valid_route(self):
        if (self.mode == "profile") != (self.profile_id is not None):
            raise ValueError("选择代理时必须指定一个已保存的代理档案")
        return self


class Comparison(Body):
    channel_id: Identifier
    line_id: Identifier
    profile_id: ProfileId


@router.get("")
def get_network():
    return network.read()


@router.patch("")
def set_network(body: Preference):
    return network.update(NetworkRule(mode="proxy" if body.mode == "profile" else body.mode,
                                      profile_id=body.profile_id))


@router.post("/compare")
def compare_network(body: Comparison, request: Request):
    return network.compare(service.capture_access(request), body.channel_id, body.line_id, body.profile_id)
