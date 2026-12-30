"""On-demand discovery rows, separate from catalogue pagination and playback."""

from ..store import online_state
from . import catalog, maccms, picks_ranking, related, trends
from .providers import ProviderError


# Only public catalogue candidates and private poster pointers are cached.
# Histories, finished rankings, playback URLs and artwork leases are never cached here.
cache = related.RelatedCache(ttl=300)
MAX_PAGES = 3


def supports_recommendations(source):
    return source["provider"] == "maccms"


def _page(source, number, request_size):
    action = source.get("provider_options", {}).get("detail_action", "detail")
    params = {"ac": action, "pg": str(number)}
    if request_size:
        params["pagesize"] = "50"
    payload = maccms.fetch(source, params)
    parsed = maccms._search_result(payload, number)
    # A failed or inconsistent page must not become a cached empty shelf.
    if not parsed["items"] and (number > 1 or parsed["total"] or parsed["page_count"] > 1):
        raise ProviderError("invalid_provider_response")
    for item in parsed["items"]:
        # Cards open regular detail. Avoid caching descriptions of hundreds of titles.
        item.pop("description", None)
    return parsed["items"], parsed["page_count"]


def _sample(access, source, configuration, operation):
    items = {}
    page, request_size = 1, True
    for _ in range(MAX_PAGES):
        # Reserve enough of the shared deadline to actually publish earlier
        # pages even if the next read consumes its entire time allowance.
        if items and operation.remaining() <= related.STEP_SECONDS + 0.5:
            return items, True
        result, error = related._optional_step(operation, access, source["id"], configuration,
                                                lambda: _page(source, page, request_size))
        if error:
            # Long episode lists can exceed the 2 MiB response budget. Start
            # again at page one using the source default, within the same cap.
            if page == 1 and request_size and error.category == "provider_response_limit":
                request_size = False
                continue
            if not items:
                raise error
            return items, True
        candidates, count = result
        before = len(items)
        for item in candidates:
            items.setdefault(item["external_id"], item)
        if page >= count:
            break
        if len(items) == before:
            return items, bool(items)
        page += 1
    return items, False


def _collect(access, source_id, source, configuration, *, operation, background):
    key = related._cache_key(access, source_id, "recommendations", configuration)
    with catalog._admit(access.owner, operation, background=background):
        related._confirm(access, source_id, configuration)
        trends.warm()
        items = cache.get_target(key)
        partial = False
        if items is None:
            items, partial = _sample(access, source, configuration, operation)
            operation.check()
            related._confirm(access, source_id, configuration)
            if not partial:
                cache.put_target(key, items)
        try:
            history = online_state.recommendation_history(access, source_id)
        except online_state.OnlineStateError as error:
            raise catalog.CatalogError(error.category, error.status) from None
        groups = picks_ranking.select(items, trends.matches(list(items.values())), history)
        cards = [card for group in groups.values() for card in group]
        catalog._artwork(source, {"items": cards})
        return {"sampled": len(items), "partial": partial, **groups}


def read(access, source_id, *, operation=None):
    source, configuration = related._snapshot(access, source_id)
    response = {"source": catalog._public_source(source), "configuration_token": configuration}
    if not supports_recommendations(source):
        return {**response, "status": "unsupported"}
    result = catalog._background_refresh(access, source_id, _collect, source, configuration, operation=operation)
    related._confirm(access, source_id, configuration)
    return {**response, **result}
