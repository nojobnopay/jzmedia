"""Small, additive APIs for remote-operated television clients."""
from typing import Annotated, Literal

from fastapi import APIRouter, Header, HTTPException, Path, Query, Request, Response

from .. import viewing
from ..store import tv_watchlist
from ..store.tv_actors import search_tv_actors, tv_actor_works
from ..store.tv_search import search_tv_titles

router = APIRouter(prefix="/api/tv-client")


@router.get("/search")
def search(q: str = Query(default="", max_length=80),
           kind: Literal["all", "movie", "show", "collection"] = "all",
           media_library: int | None = Query(default=None, ge=1, le=2 ** 63 - 1),
           limit: int = Query(default=24, ge=1, le=60),
           offset: int = Query(default=0, ge=0, le=2 ** 31 - 1)):
    """Title suggestions/results from the complete selected library, including pinyin."""
    return search_tv_titles(q, kind, media_library, limit, offset)


@router.get("/actors")
def actors(q: str = Query(default="", max_length=80),
           media_library: int | None = Query(default=None, ge=1, le=2 ** 63 - 1),
           limit: int = Query(default=24, ge=1, le=60),
           offset: int = Query(default=0, ge=0, le=2 ** 31 - 1)):
    return search_tv_actors(q, media_library, limit, offset)


@router.get("/actor-works")
def actor_works(actor: str = Query(min_length=1, max_length=512),
                kind: Literal["all", "movie", "show"] = "all",
                media_library: int | None = Query(default=None, ge=1, le=2 ** 63 - 1),
                limit: int = Query(default=24, ge=1, le=60),
                offset: int = Query(default=0, ge=0, le=2 ** 31 - 1)):
    result = tv_actor_works(actor, kind, media_library, limit, offset)
    if result is None:
        raise HTTPException(404, "actor not found in this library")
    return result


WatchlistLibrary = Annotated[int, Query(ge=1, le=2 ** 63 - 1)]
WatchlistItem = Annotated[int, Path(ge=1, le=2 ** 63 - 1)]
WatchlistKind = Literal["movie", "show"]
ViewingMode = Literal["normal", "children", "private"]
WatchlistMode = Annotated[ViewingMode | None, Header(alias="X-Watchlist-Mode")]
WatchlistGeneration = Annotated[int | None, Header(alias="X-Watchlist-Generation", ge=0, le=2 ** 63 - 1)]


def _viewing_session_hash(request):
    credential = request.headers.get(viewing.HEADER) or request.cookies.get(viewing.COOKIE, "")
    return viewing.token_hash(credential) if credential else ""


@router.get("/watchlist")
def watchlist(request: Request, response: Response, media_library: WatchlistLibrary,
              limit: int = Query(default=24, ge=1, le=60), offset: int = Query(default=0, ge=0, le=2 ** 31 - 1),
              mode: WatchlistMode = None, generation: WatchlistGeneration = None):
    response.headers["Cache-Control"] = "no-store"
    return tv_watchlist.list_items(media_library, limit, offset, mode, generation, _viewing_session_hash(request))


def _watchlist_item(request, response, media_library, kind, item_id, saved, mode, generation):
    response.headers["Cache-Control"] = "no-store"
    try:
        return tv_watchlist.item_state(media_library, kind, item_id, saved, mode, generation,
                                       _viewing_session_hash(request))
    except LookupError:
        raise HTTPException(404, "内容不存在") from None


@router.get("/watchlist/{kind}/{item_id}")
def watchlist_item(request: Request, response: Response, media_library: WatchlistLibrary,
                   kind: WatchlistKind, item_id: WatchlistItem,
                   mode: WatchlistMode = None, generation: WatchlistGeneration = None):
    return _watchlist_item(request, response, media_library, kind, item_id, None, mode, generation)


@router.put("/watchlist/{kind}/{item_id}")
@router.delete("/watchlist/{kind}/{item_id}")
def update_watchlist_item(request: Request, response: Response, media_library: WatchlistLibrary,
                          kind: WatchlistKind, item_id: WatchlistItem,
                          mode: Annotated[ViewingMode, Header(alias="X-Watchlist-Mode")],
                          generation: Annotated[int, Header(alias="X-Watchlist-Generation", ge=0, le=2 ** 63 - 1)]):
    return _watchlist_item(request, response, media_library, kind, item_id, request.method == "PUT", mode, generation)
