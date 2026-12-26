"""Production catalogue/provider flow with isolated SQLite and synthetic JSON."""

from contextlib import ExitStack
import json
from types import SimpleNamespace

from fastapi.testclient import TestClient
import pytest

from app import library_paths, store
from app.config import settings
from app.main import app
from app.online import catalog, maccms, open_catalog, providers
from app.online.models import OnlinePlaybackIdentity
from app.store import online, online_network


MP4 = "https://cdn.example/movie.mp4?sig=server-only-old"
HLS = "https://cdn.example/movie.m3u8?sig=server-only-old"


@pytest.fixture
def environment(tmp_path, monkeypatch):
    monkeypatch.setattr(store._base, "DB_PATH", str(tmp_path / "catalog.db"))
    monkeypatch.setattr(store._base, "ensure_dirs", lambda: None)
    monkeypatch.setattr(settings, "data_dir", str(tmp_path / "data"))
    library_paths.invalidate_cache()
    store.init_db()
    source = online.create_online_source({"name": "合成免费来源", "provider": "maccms",
        "api_base_url": "https://api.example/provide/vod/", "allowed_hosts": ["cdn.example"], "enabled": True})
    online.update_online_settings(True)
    movie = {"vod_id": "movie-1", "vod_name": "合成电影", "type_name": "电影", "vod_year": "2026",
             "vod_content": "<p>合成描述</p>", "vod_play_from": "mp4$$$hls", "vod_play_url": f"正片${MP4}$$$正片${HLS}"}
    show = {**movie, "vod_id": "show-1", "vod_name": "合成剧集", "type_name": "国产剧",
            "vod_play_from": "main$$$backup", "vod_play_url": f"第1集${MP4}#第2集${HLS}$$$第1集${HLS}#第2集${MP4}"}
    state = SimpleNamespace(source=source, movie=movie, show=show, requests=[], version=0)

    def fetch(selected_source, params):
        assert selected_source["id"] == source["id"]
        state.requests.append(params)
        if "ids" in params:
            rows = [row for row in (state.movie, state.show) if row["vod_id"] == params["ids"]]
            return {"code": 1, "list": rows}
        return {"code": 1, "list": [state.movie, state.show], "page": int(params.get("pg", 1)),
                "pagecount": 1, "total": 2}

    monkeypatch.setattr(maccms, "fetch", fetch)
    def no_network(*_args, **_kwargs):
        pytest.fail("catalogue unit tests may not construct an external reader")
    monkeypatch.setattr(maccms, "create_online_client", no_network)
    candidate = TestClient(app)
    state.client = candidate
    try:
        assert candidate.get("/api/viewing/session").status_code == 200
        yield state
    finally:
        candidate.close()
        library_paths.invalidate_cache()


def get_detail(environment, selected_id="movie-1"):
    return environment.client.get("/api/online/catalog/detail", params={"source_id": environment.source["id"], "external_id": selected_id})


def test_public_source_list_omits_configuration_and_is_opt_in(environment):
    response = environment.client.get("/api/online/catalog/sources")
    assert response.status_code == 200
    assert response.headers["cache-control"] == "no-store"
    assert response.headers["x-content-type-options"] == "nosniff"
    item = response.json()["items"][0]
    assert item["id"] == environment.source["id"]
    assert not {"api_base_url", "allowed_hosts", "provider_options"} & item.keys()
    online.update_online_settings(False)
    disabled = environment.client.get("/api/online/catalog/sources").json()
    assert disabled["enabled"] is False and disabled["items"] == []
    assert len(disabled["scope_token"]) == 64
    assert environment.requests == []


def test_source_cache_tags_track_network_configuration_and_device_identity(environment):
    def read(client=environment.client):
        response = client.get("/api/online/catalog/sources")
        assert response.status_code == 200
        return response.json()

    initial = read()
    assert read() == initial
    assert len(initial["scope_token"]) == 64
    assert len(initial["items"][0]["configuration_token"]) == 64
    online_network.update_online_network_default({"mode": "direct"})
    changed = read()
    assert changed["scope_token"] == initial["scope_token"]
    assert changed["items"][0]["configuration_token"] != initial["items"][0]["configuration_token"]
    online.update_online_source(environment.source["id"], {"name": "Updated name"})
    renamed = read()
    assert renamed["items"][0]["configuration_token"] != changed["items"][0]["configuration_token"]
    other = TestClient(app)
    try:
        other.get("/api/viewing/session")
        second_device = read(other)
    finally:
        other.close()
    assert second_device["scope_token"] != renamed["scope_token"]
    assert second_device["items"][0]["configuration_token"] == renamed["items"][0]["configuration_token"]
    online.update_online_source(environment.source["id"], {"enabled": False})
    assert read()["items"] == []
    assert environment.requests == []


def test_search_returns_plain_metadata_and_detail_assigns_independent_playable_lines(environment):
    search = environment.client.get("/api/online/catalog/search", params={"source_id": environment.source["id"], "q": "合成"})
    assert search.status_code == 200, search.text
    assert [item["external_id"] for item in search.json()["items"]] == ["movie-1", "show-1"]
    with store._base._conn() as connection:
        assert connection.execute("SELECT count(*) FROM online_items").fetchone()[0] == 0
    response = get_detail(environment)
    assert response.status_code == 200, response.text
    detail = response.json()
    assert detail["description"] == "合成描述"
    assert len(detail["lines"]) == 2
    assert [line["entries"][0]["transport"] for line in detail["lines"]] == ["mp4", "hls"]
    first, second = (line["entries"][0]["identity"] for line in detail["lines"])
    assert first["item_id"] == second["item_id"]
    assert first["line_id"] != second["line_id"]
    assert "cdn.example" not in response.text and "server-only" not in response.text
    assert "api.example" not in response.text


def test_episode_and_line_identity_survive_refresh_sort_and_signature_changes(environment):
    before = get_detail(environment, "show-1").json()
    environment.show.update(vod_play_from="backup$$$main", vod_play_url=
        f"第2集${MP4}&new=1#第1集${HLS}&new=1$$$第2集${HLS}&new=1#第1集${MP4}&new=1")
    after = get_detail(environment, "show-1").json()
    def identities(detail):
        return {(line["label"], entry["label"]): entry["identity"] for line in detail["lines"] for entry in line["entries"]}
    assert before["item"]["id"] == after["item"]["id"]
    assert identities(before) == identities(after)
    identity = identities(after)[("main", "第1集")]
    resolved = providers.resolve(OnlinePlaybackIdentity.model_validate(identity))
    assert resolved.url == MP4 + "&new=1" and resolved.transport == "mp4"
    assert resolved.source_fingerprint
    # Resolving refreshes only the chosen source/detail, not media or the other
    # line; its URL is absent from persistent identity tables.
    with store._base._conn() as connection:
        for table in ("online_items", "online_episodes"):
            assert "server-only" not in json.dumps([tuple(row) for row in connection.execute(f"SELECT * FROM {table}")])
        for table in ("movies", "tv_episodes", "playback_progress"):
            assert connection.execute(f"SELECT count(*) FROM {table}").fetchone()[0] == 0


def test_liangzi_long_detail_never_reads_pages_and_resolve_keeps_the_selected_identity(environment, monkeypatch):
    from app.online import liangzi
    environment.source = online.update_online_source(environment.source["id"], {
        "api_base_url": "https://lzzyapi.com/api.php/provide/vod/"})
    count = 1278
    page = "https://cdn.example/share/opaque"
    environment.show.update(vod_play_from="liangzi$$$lzm3u8", type_name="动漫",
        vod_play_url="#".join(f"第{i}集${page}?episode={i}" for i in range(1, count + 1))
                     + "$$$" + "#".join(f"第{i}集${HLS}&episode={i}" for i in range(1, count + 1)))
    pages = []
    fingerprint = "a" * 64
    def resolve(source, url):
        assert source["id"] == environment.source["id"]
        pages.append(url)
        return SimpleNamespace(url="https://cdn.example/selected.m3u8?signature=server-only-private",
                               media_policy_fingerprint=fingerprint)
    monkeypatch.setattr(liangzi, "resolve", resolve)
    first = get_detail(environment, "show-1")
    assert first.status_code == 200, first.text
    assert pages == []
    detail = first.json()
    assert [len(line["entries"]) for line in detail["lines"]] == [count, count]
    chosen = detail["lines"][0]["entries"][-1]["identity"]
    assert chosen["line_id"] != detail["lines"][1]["entries"][-1]["identity"]["line_id"]
    assert detail["lines"][0]["entries"][-1]["transport"] == "hls"
    assert "resolver" not in first.text and "fingerprint" not in first.text and "cdn.example" not in first.text
    resolved = providers.resolve(OnlinePlaybackIdentity.model_validate(chosen))
    assert pages == [page + f"?episode={count}"]
    assert resolved.transport == "hls" and resolved.media_policy_fingerprint == fingerprint
    assert resolved.url.endswith("?signature=server-only-private")
    assert "server-only-private" not in repr(resolved)
    second = get_detail(environment, "show-1")
    assert second.status_code == 200
    assert second.json()["lines"][0]["entries"][-1]["identity"] == chosen
    assert len(pages) == 1
    with store._base._conn() as connection:
        for table in ("online_items", "online_episodes"):
            assert "server-only-private" not in json.dumps([tuple(row) for row in connection.execute(f"SELECT * FROM {table}")])


def test_source_change_during_page_resolution_does_not_publish_stale_result(environment, monkeypatch):
    from app.online import liangzi
    environment.source = online.update_online_source(environment.source["id"], {
        "api_base_url": "https://cj.lziapi.com/api.php/provide/vod/"})
    environment.movie.update(vod_play_from="liangzi", vod_play_url="正片$https://cdn.example/share/opaque")
    response = get_detail(environment)
    assert response.status_code == 200
    identity = OnlinePlaybackIdentity.model_validate(response.json()["lines"][0]["entries"][0]["identity"])
    def resolve(source, _url):
        online.update_online_source(source["id"], {"enabled": False})
        return SimpleNamespace(url=HLS, media_policy_fingerprint="a" * 64)
    monkeypatch.setattr(liangzi, "resolve", resolve)
    with pytest.raises(catalog.CatalogError) as caught:
        providers.resolve(identity)
    assert caught.value.category == "online_source_disabled"
    assert catalog.admission_stats()["active"] == 0


def test_long_series_refresh_preserves_identity_and_resolves_the_last_episode(environment):
    environment.show.update(vod_play_from="main", type_name="综艺",
        vod_play_url="#".join(f"第{i}期${HLS}&episode={i}" for i in range(1, 784)))
    response = get_detail(environment, "show-1")
    assert response.status_code == 200, response.text
    before = response.json()
    entries = before["lines"][0]["entries"]
    assert len(entries) == 783 and all(entry["supported"] for entry in entries)
    assert entries[-1]["label"] == "第783期"
    last_identity = entries[-1]["identity"]

    environment.show.update(vod_play_url="#".join(
        f"第{i}期${HLS}&episode={i}&new=1" for i in range(783, 0, -1)))
    refreshed = get_detail(environment, "show-1")
    assert refreshed.status_code == 200, refreshed.text
    after = refreshed.json()
    assert before["item"]["id"] == after["item"]["id"]
    assert {entry["label"]: entry["identity"] for entry in entries} == {
        entry["label"]: entry["identity"] for entry in after["lines"][0]["entries"]}
    resolved = providers.resolve(OnlinePlaybackIdentity.model_validate(last_identity))
    assert resolved.url == HLS + "&episode=783&new=1" and resolved.transport == "hls"
    assert "cdn.example" not in response.text and "server-only" not in refreshed.text

    with store._base._conn() as connection:
        assert connection.execute("SELECT count(*) FROM online_items").fetchone()[0] == 1
        assert connection.execute("SELECT count(*) FROM online_episodes").fetchone()[0] == 783
        for table in ("online_items", "online_episodes"):
            assert "server-only" not in json.dumps([tuple(row) for row in connection.execute(f"SELECT * FROM {table}")])
        for table in ("movies", "tv_episodes", "playback_progress"):
            assert connection.execute(f"SELECT count(*) FROM {table}").fetchone()[0] == 0


@pytest.mark.parametrize("line_count,episode_count", [(2, 1300), (4, 2000)])
def test_multi_line_long_series_persists_and_resolves_both_lines(environment, line_count, episode_count):
    entries = "#".join(f"第{i}集${HLS}&episode={i}" for i in range(1, episode_count + 1))
    names = [f"line-{i}" for i in range(line_count)]
    environment.show.update(vod_play_from="$$$".join(names), type_name="动漫",
                            vod_play_url="$$$".join([entries] * line_count))
    response = get_detail(environment, "show-1")
    assert response.status_code == 200, response.text
    detail = response.json()
    assert [len(line["entries"]) for line in detail["lines"]] == [episode_count] * line_count
    last = [line["entries"][-1]["identity"] for line in detail["lines"]]
    assert all(last) and last[0]["episode_id"] != last[1]["episode_id"]
    assert last[0]["line_id"] != last[1]["line_id"]
    assert providers.resolve(OnlinePlaybackIdentity.model_validate(last[-1])).url == HLS + f"&episode={episode_count}"
    refreshed = get_detail(environment, "show-1")
    assert refreshed.status_code == 200, refreshed.text
    assert [line["entries"][-1]["identity"] for line in refreshed.json()["lines"]] == last
    with store._base._conn() as connection:
        assert connection.execute("SELECT count(*) FROM online_episodes").fetchone()[0] == line_count * episode_count


def test_duplicate_insertion_and_removal_preserve_episode_identity_and_resolution(environment):
    environment.show.update(vod_play_from="main",
        vod_play_url=f"第1期${MP4}#第2期${HLS}")
    original = get_detail(environment, "show-1")
    assert original.status_code == 200, original.text
    original_entries = original.json()["lines"][0]["entries"]
    second_identity = original_entries[1]["identity"]

    environment.show.update(vod_play_url=f"第1期${MP4}#第1期${MP4}#第2期${HLS}#第1期${MP4}#第2期${HLS}")
    duplicated = get_detail(environment, "show-1")
    assert duplicated.status_code == 200, duplicated.text
    assert duplicated.json()["lines"][0]["entries"] == original_entries
    resolved = providers.resolve(OnlinePlaybackIdentity.model_validate(second_identity))
    assert resolved.url == HLS and resolved.transport == "hls"

    environment.show.update(vod_play_url=f"第1期${MP4}&new=1#第2期${HLS}&new=1")
    deduplicated = get_detail(environment, "show-1")
    assert deduplicated.status_code == 200, deduplicated.text
    assert deduplicated.json()["lines"][0]["entries"] == original_entries
    assert providers.resolve(OnlinePlaybackIdentity.model_validate(second_identity)).url == HLS + "&new=1"
    with store._base._conn() as connection:
        assert connection.execute("SELECT count(*) FROM online_episodes").fetchone()[0] == 2


def test_fresh_detail_never_silently_substitutes_removed_line_or_episode(environment):
    movie = get_detail(environment).json()
    identity = movie["lines"][1]["entries"][0]["identity"]
    environment.movie.update(vod_play_from="mp4", vod_play_url="正片$" + MP4)
    with pytest.raises(providers.ProviderError) as caught:
        providers.resolve(OnlinePlaybackIdentity.model_validate(identity))
    assert caught.value.category == "provider_line_not_found"
    show = get_detail(environment, "show-1").json()
    identity = show["lines"][0]["entries"][0]["identity"]
    environment.show.update(vod_play_from="main", vod_play_url="第2集$" + HLS)
    with pytest.raises(providers.ProviderError) as caught:
        providers.resolve(OnlinePlaybackIdentity.model_validate(identity))
    assert caught.value.category == "provider_episode_not_found"


def test_multiple_movie_lines_require_explicit_stable_selection(environment):
    selected = get_detail(environment).json()["lines"][0]["entries"][0]["identity"]
    del selected["line_id"]
    with pytest.raises(providers.ProviderError) as caught:
        providers.resolve(OnlinePlaybackIdentity.model_validate(selected))
    assert caught.value.category == "provider_line_required"


def test_unsupported_web_player_remains_metadata_with_disabled_entry(environment):
    environment.movie.update(vod_play_from="web", vod_play_url="正片$https://cdn.example/watch.html")
    response = get_detail(environment)
    assert response.status_code == 200
    entry = response.json()["lines"][0]["entries"][0]
    assert entry == {"label": "正片", "identity": None, "transport": None, "supported": False, "reason": "unsupported_media"}


@pytest.mark.parametrize("path", ["sources", "search?source_id=src_" + "1" * 32 + "&q=test", "detail?source_id=src_" + "1" * 32 + "&external_id=1"])
def test_all_catalogue_reads_require_device_session_even_without_protection(environment, path):
    stranger = TestClient(app)
    try:
        response = stranger.get("/api/online/catalog/" + path)
        assert response.status_code == 401
        assert response.json()["code"] == "viewing_session_required"
        assert environment.requests == []
    finally:
        stranger.close()


def test_children_cannot_search_or_read_even_if_management_is_unlocked(environment):
    client = environment.client
    assert client.post("/api/viewing/password", json={"new_password": "123456"}).status_code == 200
    assert client.post("/api/viewing/mode", json={"mode": "children"}).status_code == 200
    assert client.get("/api/online/catalog/sources").status_code == 403
    assert get_detail(environment).status_code == 403
    assert environment.requests == []


def test_browsing_is_not_administration_but_configuration_remains_protected(environment):
    client = environment.client
    assert client.post("/api/viewing/password", json={"new_password": "123456"}).status_code == 200
    assert client.get("/api/online/catalog/sources").status_code == 200
    assert get_detail(environment).status_code == 200
    assert client.get("/api/online/sources").status_code == 403


@pytest.mark.parametrize("query", [{"q": ""}, {"q": "a", "page": 0}, {"q": "a", "page": 1001},
    {"q": "a", "url": "https://private-token.invalid/"}, {"q": "\nprivate-token"}])
def test_invalid_search_is_fixed_422_without_network_or_input_reflection(environment, query):
    response = environment.client.get("/api/online/catalog/search", params={"source_id": environment.source["id"], **query})
    assert response.status_code == 422
    assert "private-token" not in response.text
    assert environment.requests == []


@pytest.mark.parametrize("gate", ["feature", "source", "changed"])
def test_source_or_feature_change_during_fetch_does_not_publish_results(environment, monkeypatch, gate):
    original = maccms.fetch
    def changed(source, params):
        result = original(source, params)
        if gate == "feature":
            online.update_online_settings(False)
        elif gate == "source":
            online.update_online_source(source["id"], {"enabled": False})
        else:
            online.update_online_source(source["id"], {"api_base_url": "https://api.example/replaced/"})
        return result
    monkeypatch.setattr(maccms, "fetch", changed)
    response = get_detail(environment)
    assert response.status_code == (409 if gate == "changed" else 503)
    with store._base._conn() as connection:
        assert connection.execute("SELECT count(*) FROM online_items").fetchone()[0] == 0


def test_atomic_identity_save_rejects_duplicate_episode_input_before_writes(environment):
    rows = [{"external_id": "same", "title": "one"}, {"external_id": "same", "title": "two"}]
    with pytest.raises(ValueError):
        online.save_online_catalog(environment.source["id"], "new", "tv", "new", rows)
    with store._base._conn() as connection:
        assert connection.execute("SELECT count(*) FROM online_items").fetchone()[0] == 0


def test_atomic_identity_save_rejects_over_budget_before_writes(environment):
    rows = [{"external_id": f"episode-{i}", "title": "episode"}
            for i in range(maccms.MAX_ENTRIES + 1)]
    with pytest.raises(ValueError, match="invalid online catalogue"):
        online.save_online_catalog(environment.source["id"], "new", "tv", "new", rows)
    with store._base._conn() as connection:
        assert connection.execute("SELECT count(*) FROM online_items").fetchone()[0] == 0
        assert connection.execute("SELECT count(*) FROM online_episodes").fetchone()[0] == 0


def test_admission_is_global_and_per_owner_with_no_waiting_queue():
    with ExitStack() as stack:
        for index in range(4):
            stack.enter_context(catalog._admit(f"owner-{index}"))
        with pytest.raises(providers.ProviderError) as caught:
            with catalog._admit("fifth"):
                pytest.fail("over-budget caller must not run")
        assert caught.value.category == "provider_catalog_busy"
    with catalog._admit("same"):
        with pytest.raises(providers.ProviderError):
            with catalog._admit("same"):
                pytest.fail("same-owner caller must not run concurrently")
    with catalog._admit("same"):
        pass


def test_open_catalog_is_constant_opt_in_and_has_attribution_without_metadata_network(environment):
    source = online.create_online_source({"name": "开放样例", "provider": "open_catalog",
        "api_base_url": open_catalog.API_BASE_URL, "allowed_hosts": [open_catalog.MEDIA_HOST], "enabled": True})
    response = environment.client.get("/api/online/catalog/search", params={"source_id": source["id"]})
    assert response.status_code == 200 and response.json()["items"][0]["external_id"] == open_catalog.EXTERNAL_ID
    detail = environment.client.get("/api/online/catalog/detail", params={"source_id": source["id"], "external_id": open_catalog.EXTERNAL_ID})
    assert detail.status_code == 200, detail.text
    assert len(detail.json()["attribution"]) == 4
    assert "原项目" in detail.json()["description"]
    assert "web_videos" not in detail.text
    identity = detail.json()["lines"][0]["entries"][0]["identity"]
    resolved = providers.resolve(OnlinePlaybackIdentity.model_validate(identity))
    assert resolved.url == open_catalog.MEDIA_URL and resolved.duration_seconds == 596
    assert providers.resolve({**identity, "line_id": None}).url == open_catalog.MEDIA_URL
    assert environment.requests == []


def test_open_catalog_high_frame_rate_is_an_independent_edition_with_comparable_lines(environment, monkeypatch):
    source = online.create_online_source({"name": "开放样例", "provider": "open_catalog",
        "api_base_url": open_catalog.API_BASE_URL, "allowed_hosts": [open_catalog.MEDIA_HOST], "enabled": True})
    client = environment.client
    params = {"source_id": source["id"]}
    browse = client.get("/api/online/catalog/browse", params=params).json()
    assert [item["external_id"] for item in browse["items"]] == [open_catalog.EXTERNAL_ID, open_catalog.SUNFLOWER_ID]
    assert browse["total"] == 2 and browse["page_count"] == 1
    search = client.get("/api/online/catalog/search", params={**params, "q": "60 帧"}).json()
    assert search["items"] == browse["items"][1:]
    assert not client.get("/api/online/catalog/browse", params={**params, "page": 2}).json()["items"]
    response = client.get("/api/online/catalog/detail", params={**params, "external_id": open_catalog.SUNFLOWER_ID})
    assert response.is_success and "web_videos" not in response.text
    assert "Janus B. Kristensen" in response.text and "Creative Commons Attribution 3.0" in response.text
    detail = response.json()
    high, low = [line["entries"][0]["identity"] for line in detail["lines"]]
    assert high["line_id"] != low["line_id"] and high["item_id"] == low["item_id"]
    for height, identity in ((1080, high), (720, low)):
        playback = providers.resolve(identity)
        assert playback.duration_seconds == 634 and playback.url.endswith(f"-{height}.mp4")
        assert playback.url.startswith(f"https://{open_catalog.MEDIA_HOST}/")
    with pytest.raises(providers.ProviderError, match="provider_line_required"):
        providers.resolve({**high, "line_id": None})

    def sample(selected, entry, policy, *, compare_quality=False):
        assert selected["id"] == source["id"] and entry.url.endswith("-1080.mp4")
        metrics = {"media_ms": 50, "sample_bytes": 65536, "sample_kbps": 8000}
        if compare_quality:
            metrics.update(width=1920, height=1080, fps=60, media_kbps=4000, quality_basis="file")
        return metrics

    monkeypatch.setattr("app.online.discovery_media.sample_media", sample)
    response = client.post("/api/online/playback/alternatives", json=low)
    assert response.is_success and "web_videos" not in response.text
    result, = response.json()["items"]
    assert result["identity"] == high and result["entry_label"] == "完整影片"
    path = "/api/online/playback/alternative-tasks"
    task = client.post(path + "?priority=quality", json=low).json()
    task_path = f"{path}/{task['task_id']}"
    try:
        result, = client.post(task_path + "/advance", json={}).json()["items"]
        assert result["identity"] == high and result["height"] == 1080 and result["fps"] == 60
        assert result["media_kbps"] == 4000 and result["throughput_kbps"] == 8000
    finally:
        client.delete(task_path)


def test_open_catalog_requires_consent_before_retesting_and_saving_media_host(environment, monkeypatch):
    source = online.create_online_source({"name": "受限样例", "provider": "open_catalog",
        "api_base_url": open_catalog.API_BASE_URL, "enabled": True})
    client = environment.client
    for film in (open_catalog.EXTERNAL_ID, open_catalog.SUNFLOWER_ID):
        detail = client.get("/api/online/catalog/detail", params={
            "source_id": source["id"], "external_id": film}).json()
        assert not detail["poster_path"]
        assert all(entry["identity"] is None and entry["reason"] == "target_host_not_allowed"
                   for line in detail["lines"] for entry in line["entries"])
    path = f"/api/online/discovery/{source['id']}"
    samples = []

    def sample(_client, kind, url, *_args, **_kwargs):
        samples.append((kind, url))
        return {"sample_bytes": 65536, "sample_kbps": 8000, "realtime_ratio": None}

    monkeypatch.setattr("app.online.discovery_media._timed_prefix", sample)
    first = client.post(path + "/probe", json={}).json()
    assert first["missing_hosts"] == [open_catalog.MEDIA_HOST] and not samples
    second = client.post(path + "/probe", json={
        "probe_token": first["probe_token"], "hosts": first["missing_hosts"]}).json()
    assert second["status"] == "measured" and samples == [("mp4", open_catalog.MEDIA_URL)]
    assert open_catalog.MEDIA_HOST not in online.get_online_source(source["id"])["allowed_hosts"]
    saved = client.post(path + "/enable", json={"probe_token": second["probe_token"]}).json()
    assert set(saved["allowed_hosts"]) == set(source["allowed_hosts"]) | {open_catalog.MEDIA_HOST}
    detail = client.get("/api/online/catalog/detail", params={
        "source_id": source["id"], "external_id": open_catalog.SUNFLOWER_ID}).json()
    assert all(line["entries"][0]["supported"] for line in detail["lines"])
    assert environment.requests == []


def test_open_catalog_never_fetches_noncanonical_admin_endpoint(environment):
    source = online.create_online_source({"name": "旧元数据配置", "provider": "open_catalog",
        "api_base_url": "https://untrusted.example/", "enabled": True})
    response = environment.client.get("/api/online/catalog/search", params={"source_id": source["id"]})
    assert response.status_code == 503 and response.json()["code"] == "provider_not_ready"
    assert environment.requests == []


def test_public_fingerprint_change_detection_never_contains_config_in_error(environment):
    selected = get_detail(environment).json()["lines"][0]["entries"][0]["identity"]
    resolved = providers.resolve(OnlinePlaybackIdentity.model_validate(selected))
    catalog.assert_source_version(environment.source["id"], resolved.source_fingerprint)
    online.update_online_source(environment.source["id"], {"provider_options": {"detail_action": "videolist"}})
    with pytest.raises(catalog.CatalogError) as caught:
        catalog.assert_source_version(environment.source["id"], resolved.source_fingerprint)
    assert str(caught.value) == "online_source_changed"
