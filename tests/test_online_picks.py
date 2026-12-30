"""Discovery uses bounded, protected source reads and fresh viewer-local signals."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from threading import Event
import time

from fastapi.testclient import TestClient
import pytest

from app import store
from app.main import app
from app.network.guard import NetworkOperation, current_operation
from app.online import artwork, catalog, maccms, picks, picks_ranking, related, trends
from app.online.providers import ProviderError
from app.store import online, online_network, online_state
from test_online_catalog import environment as environment, get_detail
from test_online_detail_retry import access


PATH = "/api/online/catalog/recommendations"


@pytest.fixture
def sample(environment, monkeypatch):
    state = environment
    monkeypatch.setattr(picks, "cache", related.RelatedCache(ttl=300))
    monkeypatch.setattr(artwork, "registry", artwork.ArtworkRegistry())
    state.movie.update(vod_class="悬疑", vod_actor="演员甲", vod_director="导演甲")
    state.pages = [
        [{"vod_id": "A", "vod_name": "星河", "type_name": "电影", "vod_class": "悬疑", "vod_year": "2026",
          "vod_pic": "https://cdn.example/poster.jpg?secret=abc", "vod_douban_score": "7.2",
          "vod_hits": "1200", "vod_hits_day": 10, "vod_hits_week": 80},
         {"vod_id": "B", "vod_name": "花海", "vod_actor": "演员甲", "vod_hits": 670, "vod_hits_week": 120}],
        [{"vod_id": "A", "vod_name": "重复", "vod_hits": 1100},
         {"vod_id": "C", "vod_name": "夜航", "vod_hits": 5000, "vod_hits_day": 900, "vod_hits_week": 850,
          "vod_douban_score": 8.7, "vod_class": "悬疑", "vod_director": "导演甲"}],
        [{"vod_id": "D", "vod_name": "清风", "vod_hits": "100", "vod_score": 10, "vod_score_num": 4000}],
        [{"vod_id": "E", "vod_name": "遥远", "vod_hits": 50000}],
    ]
    state.error_page = 0
    original = maccms.fetch

    def fetch(source, params):
        if "ids" in params:
            return original(source, params)
        state.requests.append(params)
        page = int(params["pg"])
        if page == state.error_page:
            raise ProviderError("provider_rate_limited")
        return {"code": 1, "list": state.pages[page-1], "page": page, "pagecount": len(state.pages), "total": 6}

    monkeypatch.setattr(maccms, "fetch", fetch)
    return state


def read(state, client=None, **extra):
    return (client or state.client).get(PATH, params={"source_id": state.source["id"], **extra})


def ids(result, group):
    return [entry["external_id"] for entry in result[group]]


def test_multiple_pages_deduplicate_and_rank_without_exposing_provider_or_reordering_browse(sample, monkeypatch):
    source = sample.client.get("/api/online/catalog/sources").json()["items"][0]
    assert source["capabilities"]["recommendations"]
    response = read(sample)
    assert response.status_code == 200, response.text
    assert response.headers["cache-control"] == "no-store"
    result = response.json()
    assert result["configuration_token"] == source["configuration_token"]
    assert result["status"] == "ready" and not result["partial"] and result["sampled"] == 4
    assert result["personalized"] == []
    assert ids(result, "trending") == ["B", "A", "C", "D"]
    assert ids(result, "top_rated") == ["C", "A"]
    assert result["trending"][2]["reason_label"] == "片源总点击靠前"
    assert result["top_rated"][0]["reason_label"] == "片源标注豆瓣 8.7"
    assert result["trending"][2]["weekly_clicks"] is None
    assert result["trending"][2]["total_clicks"] == 5000
    assert result["trending"][3]["source_score"] == 10 and result["trending"][3]["douban_score"] is None
    assert result["top_rated"][0]["douban_score"] == 8.7
    assert "secret" not in response.text and "https:" not in response.text and "vod_hits" not in response.text
    assert sample.requests == [{"ac": "detail", "pg": str(page), "pagesize": "50"} for page in (1, 2, 3)]
    poster = result["trending"][1]["poster_path"]
    assert poster.startswith("/api/online/catalog/artwork/")
    artwork.registry.clear()
    monkeypatch.setattr(trends, "matches", lambda rows: {"D": 2})
    again = read(sample).json()
    assert ids(again, "trending") == ["D", "B", "A", "C"]
    assert again["trending"][0]["reason_label"] == "TMDB 周榜第 2 名"
    assert again["trending"][2]["poster_path"] != poster and len(sample.requests) == 3
    with closing(store._base._conn()) as db:
        assert db.execute("SELECT count(*) FROM online_items").fetchone()[0] == 0
    page = sample.client.get("/api/online/catalog/browse", params={"source_id": source["id"]}).json()
    assert ids(page, "items") == ["A", "B"] and "reason_label" not in page["items"][0]
    for key, expected in (("douban_score", 7.2), ("weekly_clicks", 80), ("total_clicks", 1200)):
        assert page["items"][0][key] == again["trending"][2][key] == result["top_rated"][1][key] == expected


def test_zero_constant_or_invalid_fields_do_not_make_a_chart(sample):
    sample.pages = [[{"vod_id": str(i), "vod_name": "合成", "vod_hits": "100", "vod_douban_score": invalid,
                      "vod_hits_week": invalid, "vod_score": 9.8}
                     for i, invalid in enumerate((True, "9.7分", 0, -2, "NaN", {}, [], 10.1, "1234567890123456"))]]
    result = read(sample).json()
    assert result["sampled"] == 9
    assert not result["trending"] and not result["top_rated"] and not result["personalized"]


def test_score_labels_round_like_the_card_but_order_and_cutoff_use_exact_scores():
    items = {key: {"external_id": key, "douban_score": score}
             for key, score in [("low", 6.99), ("tie", 8.25), ("higher", 8.26)]}
    result = picks_ranking.select(items, {}, (set(), []))
    assert ids(result, "top_rated") == ["higher", "tie"]
    assert [card["reason_label"] for card in result["top_rated"]] == ["片源标注豆瓣 8.3"] * 2


def test_no_more_than_ten_cards_per_group_and_stable_ties(sample):
    sample.pages = [[{"vod_id": str(i), "vod_name": "合成", "vod_hits": i, "vod_douban_score": "8.0"}
                     for i in range(1, 31)]]
    result = read(sample).json()
    assert ids(result, "top_rated") == list(map(str, range(1, 11)))
    assert ids(result, "trending") == list(map(str, range(30, 20, -1)))


def test_personalization_uses_saved_detail_without_requery_and_follows_current_device_and_mode(sample):
    viewer = access(sample)
    item_id = get_detail(sample).json()["item"]["id"]
    token = online_state.item_state(viewer, item_id)["scope_token"]
    assert read(sample).json()["personalized"] == []
    online_state.favorite(viewer, token, item_id, True)
    result = read(sample).json()
    assert ids(result, "personalized") == ["C", "A", "B"]
    assert "悬疑" in result["personalized"][1]["reason_label"]
    assert "演员甲" in result["personalized"][2]["reason_label"]
    assert len(sample.requests) == 4
    online_state.favorite(viewer, token, item_id, False)
    assert not read(sample).json()["personalized"]
    online_state.favorite(viewer, token, item_id, True)
    with closing(store._base._conn()) as db:
        traits = db.execute("SELECT traits FROM online_item_traits WHERE item_id=?", (item_id,)).fetchone()[0]
        assert "悬疑" in traits and "https" not in traits
    other = TestClient(app)
    try:
        other.get("/api/viewing/session")
        assert read(sample, other).json()["personalized"] == []
    finally:
        other.close()
    assert sample.client.post("/api/viewing/password", json={"new_password": "123456"}).status_code == 200
    assert sample.client.post("/api/viewing/mode", json={"mode": "private", "password": "123456"}).status_code == 200
    assert not read(sample).json()["personalized"]


def test_misplaced_provider_links_do_not_become_recommendation_traits(sample):
    url = "https://cdn.example/file?secret=abc"
    sample.movie.update(type_name=url, vod_class="悬疑/剧情," + url, vod_actor="演员甲," + url,
                        vod_director=["//cdn.example?secret=abc", "导演甲"])
    detail = get_detail(sample).json()
    assert not detail["category"] and detail["genres"] == ["悬疑", "剧情"]
    assert detail["actors"] == ["演员甲"] and detail["directors"] == ["导演甲"]
    with closing(store._base._conn()) as db:
        traits = db.execute("SELECT traits FROM online_item_traits WHERE item_id=?", (detail["item"]["id"],)).fetchone()[0]
        assert "悬疑" in traits and "cdn.example" not in traits and "secret" not in traits


def test_schema_upgrade_and_legacy_history_can_use_matching_sample(sample):
    viewer = access(sample)
    item_id = online.upsert_online_item(sample.source["id"], "A", "movie", "星河")["id"]
    token = online_state.item_state(viewer, item_id)["scope_token"]
    online_state.favorite(viewer, token, item_id, True)
    with closing(store._base._conn()) as db, db:
        db.execute("DROP TABLE online_item_traits")
        db.execute("PRAGMA user_version=44")
        assert not store._base._migrate(db)
        assert not store._base._migrate(db)
        assert db.execute("PRAGMA user_version").fetchone()[0] == store._base.SCHEMA_VERSION
    assert ids(read(sample).json(), "personalized") == ["C"]


def test_partial_results_are_not_cached_and_first_page_failure_is_retryable(sample):
    sample.error_page = 2
    result = read(sample).json()
    assert result["partial"] and result["sampled"] == 2
    assert ids(result, "trending") == ["B", "A"]
    sample.error_page = 1
    assert read(sample).json()["code"] == "provider_rate_limited"
    sample.error_page = 0
    assert not read(sample).json()["partial"]
    assert len(sample.requests) == 6


@pytest.mark.parametrize(("total", "pages"), [(34, 1), (0, 2)])
def test_inconsistent_empty_first_page_allows_immediate_retry(sample, monkeypatch, total, pages):
    original = maccms.fetch
    monkeypatch.setattr(maccms, "fetch", lambda *_: {"page": 1, "pagecount": pages, "total": total, "list": []})
    assert read(sample).json()["code"] == "invalid_provider_response"
    assert picks.cache.stats()["entries"] == 0
    monkeypatch.setattr(maccms, "fetch", original)
    assert read(sample).json()["sampled"] == 4


def test_unexpected_empty_last_page_does_not_hide_previous_pages_or_prevent_retry(sample):
    sample.pages = [sample.pages[0], []]
    result = read(sample).json()
    assert result["partial"] and result["sampled"] == 2
    assert picks.cache.stats()["entries"] == 0


def test_empty_catalogue_is_a_cacheable_success(sample, monkeypatch):
    monkeypatch.setattr(maccms, "fetch", lambda *_: {"page": 1, "pagecount": 1, "total": 0, "list": []})
    result = read(sample).json()
    assert result["status"] == "ready" and not result["partial"] and result["sampled"] == 0
    assert picks.cache.stats()["entries"] == 1


def test_large_payload_falls_back_to_provider_page_size_within_original_budget(sample, monkeypatch):
    original = maccms.fetch

    def smaller(source, params):
        if "pagesize" in params:
            sample.requests.append(params)
            raise ProviderError("provider_response_limit")
        return original(source, params)

    monkeypatch.setattr(maccms, "fetch", smaller)
    assert read(sample).json()["sampled"] == 3
    assert sample.requests == [{"ac": "detail", "pg": "1", "pagesize": "50"},
                               {"ac": "detail", "pg": "1"}, {"ac": "detail", "pg": "2"}]


def test_stop_before_the_next_page_would_consume_the_remaining_budget(sample, monkeypatch):
    # Reproduce a slow first page without sleeping or altering the network clock.
    monkeypatch.setattr(related, "STEP_SECONDS", 8)
    first = read(sample).json()
    assert first["sampled"] == 2 and first["partial"] and len(sample.requests) == 1


def test_defer_when_busy_and_recheck_access_and_network_even_on_cache_hit(sample, monkeypatch):
    with catalog._admit("busy-viewer", background=True):
        assert read(sample).json()["status"] == "deferred"
        assert not sample.requests
    assert read(sample).json()["status"] == "ready"
    original = picks_ranking.select

    def change(*args):
        result = original(*args)
        online_network.update_online_network_default({"mode": "direct"})
        return result

    monkeypatch.setattr(picks_ranking, "select", change)
    assert read(sample).status_code == 409
    assert len(sample.requests) == 3
    monkeypatch.setattr(picks_ranking, "select", original)
    assert read(sample).status_code == 200 and len(sample.requests) == 6
    online.update_online_source(sample.source["id"], {"enabled": False})
    assert read(sample).status_code == 503


def test_real_foreground_admission_preempts_an_active_page_read(sample, monkeypatch):
    started = Event()
    viewer = access(sample)
    source = sample.source["id"]
    original = maccms.fetch

    def fetch(selected, params):
        if "ids" not in params:
            operation = current_operation()
            started.set()
            assert operation.cancelled.wait(3)
            operation.check()
        return original(selected, params)

    monkeypatch.setattr(maccms, "fetch", fetch)
    with ThreadPoolExecutor(max_workers=1) as pool:
        waiting = pool.submit(picks.read, viewer, source)
        assert started.wait(3)
        assert catalog.detail(viewer, source, "movie-1")["item"]["title"] == "合成电影"
        assert waiting.result(timeout=3)["status"] == "deferred"
    assert picks.cache.stats()["entries"] == catalog.admission_stats()["active"] == 0


def test_cancel_never_publishes_a_partial_snapshot(sample, monkeypatch):
    parent = NetworkOperation(time.monotonic() + 20)
    original = maccms.fetch

    def fetch(source, params):
        if params["pg"] == "2":
            parent.abort()
        return original(source, params)

    monkeypatch.setattr(maccms, "fetch", fetch)
    with pytest.raises(ProviderError, match="provider_cancelled"):
        picks.read(access(sample), sample.source["id"], operation=parent)
    assert picks.cache.stats()["entries"] == catalog.admission_stats()["active"] == 0


def test_only_source_id_allowed_and_children_denied(sample, monkeypatch):
    assert read(sample, owner="someone").status_code == 422
    monkeypatch.setattr(picks, "supports_recommendations", lambda _source: False)
    assert read(sample).json()["status"] == "unsupported"
    assert not sample.requests
    assert sample.client.post("/api/viewing/password", json={"new_password": "123456"}).status_code == 200
    assert sample.client.post("/api/viewing/mode", json={"mode": "children"}).status_code == 200
    assert read(sample).status_code == 403
