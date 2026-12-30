"""TMDB weekly chart tests use synthetic credentials and a local mock transport."""

import asyncio
import json
from threading import Event

import httpx
import pytest

from app import config, tmdb
from app.online import trends


MOVIE = {"media_type": "movie", "title": "星海", "original_title": "A Sea of Stars", "release_date": "2026-10-01"}
TV = {"media_type": "tv", "name": "星海", "original_name": "星海", "first_air_date": "2026-11-03"}
ROWS = [{"media_type": "person", "name": "星海"}, MOVIE, TV]
ITEM = {"external_id": "private-source-id", "title": "星海", "kind": "movie", "year": "2026"}


@pytest.fixture
def settings(monkeypatch):
    values = {"read_token": "synthetic-token", "api_key": "synthetic-key",
              "proxy": "http://proxy.invalid:8080", "language": "zh-CN"}
    for name in values:
        monkeypatch.setattr(config, "effective_tmdb_" + name, lambda key=name: values[key])
    return values


@pytest.fixture
def chart(settings, monkeypatch):
    now = [0]
    cache = trends._WeeklyChart(clock=lambda: now[0])
    monkeypatch.setattr(trends, "_chart", cache)
    yield now
    wait_for_refresh()


def wait_for_refresh():
    worker = trends._chart._worker
    if worker:
        worker.join(timeout=3)
        assert not worker.is_alive()


def mock_chart(monkeypatch, handler):
    client = httpx.AsyncClient
    proxies = []

    def create(**kwargs):
        proxies.append(kwargs.pop("proxy"))
        return client(transport=httpx.MockTransport(handler), **kwargs)

    monkeypatch.setattr(tmdb.httpx, "AsyncClient", create)
    return proxies


@pytest.mark.parametrize("bearer", [True, False])
def test_only_sends_fixed_chart_request_and_does_not_wait(monkeypatch, settings, chart, bearer):
    if not bearer:
        settings["read_token"] = ""
    requests = []
    started, release = Event(), Event()

    def respond(request):
        requests.append(request)
        started.set()
        assert release.wait(timeout=3)
        return httpx.Response(200, json={"results": ROWS})

    proxies = mock_chart(monkeypatch, respond)
    try:
        trends.warm()
        assert started.wait(timeout=2)
        assert trends.matches([ITEM]) == {}
        trends.warm()
    finally:
        release.set()
        wait_for_refresh()
    assert trends.matches([ITEM]) == {"private-source-id": 2}
    request, = requests
    assert proxies == [settings["proxy"]]
    assert request.url.copy_with(query=None) == tmdb.API_BASE + "/trending/all/week"
    assert request.headers.get("authorization") == ("Bearer synthetic-token" if bearer else None)
    assert dict(request.url.params) == ({"language": "zh-CN"} if bearer else
                                        {"language": "zh-CN", "api_key": "synthetic-key"})
    assert not request.content
    chart[0] += trends.TTL_SECONDS
    assert trends.matches([ITEM]) == {}
    wait_for_refresh()
    assert len(requests) == 2


def test_unique_full_title_and_year_and_type(monkeypatch, chart):
    rows = ROWS + [{**MOVIE, "title": "歧义"}, {**MOVIE, "title": "歧义", "original_title": "Another"},
                   {**TV, "name": "缺失年份", "first_air_date": None}, None]
    monkeypatch.setattr(trends._chart, "read", lambda: trends._index(rows))
    candidates = [ITEM, {**ITEM, "external_id": "tv", "kind": "tv"}]
    for i, extra in enumerate([{"kind": "unknown"}, {"year": ""}, {"year": "2024"}, {"title": "歧义"},
                               {"title": "星海第二季"}, {"category": "电影解说"}, {"category": "预告片"},
                               {"title": "缺失年份", "kind": "tv"}]):
        candidates.append({**ITEM, "external_id": str(i), **extra})
    assert trends.matches(candidates) == {"private-source-id": 2, "tv": 3}
    original = {**ITEM, "title": "  A SEA of Stars  ", "external_id": "other"}
    assert trends.matches([original]) == {}  # two chart rows share the original title
    monkeypatch.setattr(trends._chart, "read", lambda: trends._index(ROWS))
    assert trends.matches([original]) == {"other": 2}
    assert trends.matches([original, ITEM]) == {}  # two source rows match one rank


@pytest.mark.parametrize("remark", ["预告片", "花絮", "电影解说"])
def test_extras_do_not_match_or_disqualify_a_full_release(monkeypatch, chart, remark):
    monkeypatch.setattr(trends._chart, "read", lambda: trends._index(ROWS))
    clip = {**ITEM, "external_id": "clip", "category": "动作片", "remarks": remark}
    assert not trends.matches([clip])
    assert trends.matches([clip, {**ITEM, "remarks": "正片+花絮"}]) == {"private-source-id": 2}


@pytest.mark.parametrize("failure", [httpx.Response(429), httpx.Response(200, json={"results": "bad"}),
                                      httpx.Response(200, content=b"x" * (trends.MAX_BYTES + 1))],
                         ids=["rate-limit", "invalid", "oversize"])
def test_failed_reads_back_off_then_recover(monkeypatch, chart, failure, caplog):
    replies = [failure, httpx.Response(200, json={"results": ROWS})]
    proxies = mock_chart(monkeypatch, lambda _: replies.pop(0))
    trends.warm()
    wait_for_refresh()
    chart[0] += trends.RETRY_SECONDS - 1
    assert trends.matches([ITEM]) == {}
    assert len(proxies) == 1
    assert "synthetic-" not in caplog.text
    chart[0] += 1
    trends.warm()
    wait_for_refresh()
    assert trends.matches([ITEM]) == {"private-source-id": 2}
    assert len(proxies) == 2


def test_deadline_cancels_a_stalled_response_after_the_last_chunk(monkeypatch, chart):
    closed = Event()

    class StalledStream(httpx.AsyncByteStream):
        async def __aiter__(self):
            yield json.dumps({"results": ROWS}).encode()
            await asyncio.Event().wait()

        async def aclose(self):
            closed.set()

    monkeypatch.setattr(trends, "FETCH_SECONDS", .2)
    replies = [httpx.Response(200, stream=StalledStream()), httpx.Response(200, json={"results": ROWS})]
    proxies = mock_chart(monkeypatch, lambda _: replies.pop(0))
    trends.warm()
    wait_for_refresh()
    assert closed.is_set() and not trends.matches([ITEM])
    assert len(proxies) == 1
    chart[0] += trends.RETRY_SECONDS
    trends.warm()
    wait_for_refresh()
    assert trends.matches([ITEM]) == {"private-source-id": 2}


def test_configuration_change_discards_inflight_or_cached_ranks(monkeypatch, settings, chart):
    started, release = Event(), Event()

    def respond(_):
        started.set()
        assert release.wait(timeout=3)
        return httpx.Response(200, json={"results": ROWS})

    proxies = mock_chart(monkeypatch, respond)
    try:
        trends.warm()
        assert started.wait(timeout=2)
        settings["language"] = "en-US"
        assert trends.matches([ITEM]) == {}
    finally:
        release.set()
        wait_for_refresh()
    assert trends.matches([ITEM]) == {}
    wait_for_refresh()
    assert trends.matches([ITEM]) == {"private-source-id": 2}
    settings["proxy"] = ""
    assert trends.matches([ITEM]) == {}
    wait_for_refresh()
    assert proxies == ["http://proxy.invalid:8080", "http://proxy.invalid:8080", None]
    settings.update(api_key="", read_token="")
    assert trends.matches([ITEM]) == {}
    trends.warm()
    wait_for_refresh()
    assert len(proxies) == 3
