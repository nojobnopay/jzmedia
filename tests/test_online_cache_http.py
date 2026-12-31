"""Cache HTTP contracts keep shared management and viewing permissions separate."""

from collections import Counter
from types import SimpleNamespace
from unittest.mock import Mock

from fastapi.testclient import TestClient
import pytest

from app import library_paths, store, viewing
from app.config import settings
from app.main import app
from app.online import cache, service
from app.store import online, online_cache as ledger


STORAGE = {"ok": True, "used_bytes": 4096, "available_bytes": 20480, "total_bytes": 24576,
           "min_free_bytes": 1024, "error_code": ""}


@pytest.fixture
def api(tmp_path, monkeypatch):
    monkeypatch.setattr(store._base, "DB_PATH", str(tmp_path / "cache-http.db"))
    monkeypatch.setattr(store._base, "ensure_dirs", lambda: None)
    monkeypatch.setattr(settings, "data_dir", str(tmp_path / "data"))
    monkeypatch.setattr(settings, "media_root", str(tmp_path / "media"))
    library_paths.invalidate_cache()
    store.init_db()
    online.update_online_settings(True)
    source = online.create_online_source({"name": "Saved source", "provider": "maccms",
        "api_base_url": "https://catalog.example/api", "enabled": False})
    item = online.upsert_online_item(source["id"], "show1", "tv", "Shared show")
    entry = online.upsert_online_episode(item["id"], "ep1", "Episode 1")
    calls = []
    monkeypatch.setattr(cache, "storage_info", lambda: STORAGE)
    monkeypatch.setattr(cache, "item_detail", lambda item_id: {"external_id": "show1", "detail": {"item": {"id": item_id}},
                                                            "entries": []})

    def enqueue(*args, **kwargs):
        calls.append((args, kwargs))
        return {"tasks": []}

    def delete(ids, *, before_delete):
        calls.append((ids, before_delete))
        return {"results": [{"id": selected, "deleted": True, "error_code": ""} for selected in ids]}

    monkeypatch.setattr(cache, "enqueue", enqueue)
    monkeypatch.setattr(cache, "delete", delete)
    client = TestClient(app)
    try:
        yield SimpleNamespace(client=client, calls=calls, source=source, item=item,
            body={"source_id": source["id"], "item_id": item["id"], "line_id": "ln_" + "a" * 32,
                  "episode_ids": [entry["id"]]})
    finally:
        client.close()
        library_paths.invalidate_cache()


def test_cache_read_requires_device_session_but_not_source_enable(api):
    assert api.client.get("/api/online/cache/items").status_code == 401
    assert api.client.get("/api/online/cache/storage").status_code == 401
    api.client.get("/api/viewing/session").raise_for_status()
    response = api.client.get("/api/online/cache/items")
    assert response.status_code == 200 and response.json()["enabled"] is True
    assert response.headers["cache-control"] == "no-store"
    response = api.client.get("/api/online/cache/lookup", params={"source_id": api.source["id"], "external_id": "show1"})
    assert response.status_code == 200 and response.json()["external_id"] == "show1"
    assert response.json()["supports_batch_retry"] is True
    assert api.client.get(f"/api/online/cache/items/{api.item['id']}").json()["supports_batch_retry"] is True
    online.update_online_settings(False)
    response = api.client.get("/api/online/cache/items")
    assert response.status_code == 200 and response.json()["enabled"] is False
    assert api.client.get("/api/online/cache/storage").json() == STORAGE
    assert api.client.post("/api/online/cache/tasks", json=api.body).status_code == 503
    cache_id = "oc_" + "b" * 32
    response = api.client.post("/api/online/cache/entries/delete", json={"ids": [cache_id]})
    assert response.status_code == 200 and response.json()["results"][0]["deleted"]


def test_cache_list_can_skip_storage_and_preserves_legacy_response(api, monkeypatch):
    api.client.get("/api/viewing/session").raise_for_status()
    storage_calls = []

    def storage_info():
        storage_calls.append(True)
        return STORAGE

    monkeypatch.setattr(cache, "storage_info", storage_info)
    response = api.client.get("/api/online/cache/items", params={"include_storage": "false"})
    assert response.status_code == 200
    assert response.json() == {"items": [], "enabled": True}
    assert response.headers["cache-control"] == "no-store"
    assert not storage_calls

    response = api.client.get("/api/online/cache/storage")
    assert response.status_code == 200
    assert response.json() == STORAGE
    assert response.headers["cache-control"] == "no-store"
    assert len(storage_calls) == 1

    response = api.client.get("/api/online/cache/items")
    assert response.status_code == 200
    assert response.json() == {"items": [], "enabled": True, "storage": STORAGE}
    assert len(storage_calls) == 2


@pytest.fixture
def playback(api, monkeypatch):
    clock = SimpleNamespace(now=10)
    registry = service.SessionRegistry(clock=lambda: clock.now)
    monkeypatch.setattr(service, "registry", registry)
    identities = []
    for number in range(3):
        identity = {"source_id": api.source["id"], "item_id": api.item["id"], "kind": "episode",
                    "line_id": api.body["line_id"], "episode_id": f"ep_{number:032x}"}
        identities.append(identity)
        ledger.insert({"id": f"oc_{number:032x}", "state": "ready", "identity": identity,
                       "external_id": "show1", "source_name": api.source["name"],
                       "detail": {"item": {"title": "Shared show"}}}, cache._key(identity))

    def play(number):
        _, token, _ = viewing.resolve(create=True)
        access = service.capture_access(SimpleNamespace(headers={viewing.HEADER: token}))
        return registry.create_local(identities[number], access.owner, f"oc_{number:032x}",
                                     {"transport": "mp4", "entry_name": "entry.mp4", "files": ["entry.mp4"]},
                                     context=access)

    def entries(headers=None):
        response = api.client.get("/api/online/cache/items?include_storage=false", headers=headers)
        response.raise_for_status()
        assert response.headers["cache-control"] == "no-store"
        return response.json()["items"][0]["entries"]

    api.client.get("/api/viewing/session").raise_for_status()
    yield SimpleNamespace(play=play, entries=entries, clock=clock, registry=registry)
    registry.close_all()


def test_cache_usage_is_a_single_anonymous_live_snapshot_without_extending_sessions(playback, monkeypatch):
    first, second, duplicate = playback.play(0), playback.play(1), playback.play(1)
    read = Mock(wraps=service._state)
    monkeypatch.setattr(service, "_state", read)
    playback.clock.now += playback.registry.limits.idle_seconds - 1
    expected = [dict(cache.public_entry(row), in_use=row["id"] in {first.cache_id, second.cache_id})
                for row in ledger.list_rows()]
    assert playback.entries() == expected
    owners = {first.owner, second.owner, duplicate.owner}
    batches = [set(call.kwargs.get("owners", ())) & owners for call in read.call_args_list]
    assert [batch for batch in batches if batch] == [owners]
    playback.registry.close(second.id, second.owner)
    assert playback.entries() == expected
    playback.registry.close_cache(first.cache_id)
    assert [entry["in_use"] for entry in playback.entries()] == [False, True, False]
    playback.clock.now += 2
    assert not any(entry["in_use"] for entry in playback.entries())
    assert not duplicate.cancelled.is_set()
    playback.play(2)
    online.update_online_settings(False)
    assert not any(entry["in_use"] for entry in playback.entries())


def test_cache_usage_requires_both_management_and_write_token_and_rechecks_live_grants(api, playback, monkeypatch):
    api.client.post("/api/viewing/password", json={"new_password": "123456"}).raise_for_status()
    store.set_setting("jzmedia_token", "cache-write-token")
    valid = {"x-api-token": "cache-write-token"}
    first, second, third = (playback.play(index) for index in range(3))
    ordinary = [cache.public_entry(row) for row in ledger.list_rows()]
    assert playback.entries(valid) == ordinary
    api.client.post("/api/viewing/unlock", json={"password": "123456"}).raise_for_status()
    assert playback.entries() == playback.entries({"x-api-token": "incorrect"}) == ordinary
    active = [dict(row, in_use=True) for row in ordinary]
    assert playback.entries(valid) == playback.entries({"authorization": "Bearer cache-write-token"}) == active
    with viewing._connection() as connection:
        connection.execute("UPDATE viewing_sessions SET generation=generation+1 WHERE token_hash=?", (first.owner,))
        connection.execute("UPDATE viewing_sessions SET mode='private',last_activity=0 WHERE token_hash=?", (second.owner,))
        connection.execute("UPDATE viewing_sessions SET mode='children' WHERE token_hash=?", (third.owner,))
    assert playback.entries(valid) == [dict(row, in_use=False) for row in ordinary]

    original = cache.list_items

    def expire_during_list(**kwargs):
        result = original(**kwargs)
        with viewing._connection() as connection:
            connection.execute("UPDATE viewing_sessions SET management_until=0")
        return result

    monkeypatch.setattr(cache, "list_items", expire_during_list)
    assert playback.entries(valid) == ordinary


def test_progress_reads_only_current_item_tasks_and_tracks_download_updates(api, monkeypatch):
    item_id = api.item["id"]
    path = f"/api/online/cache/items/{item_id}/progress"
    assert api.client.get(path).status_code == 401
    api.client.get("/api/viewing/session").raise_for_status()
    assert api.client.get("/api/online/cache/items/bad-id/progress").status_code == 422
    response = api.client.get(path)
    assert response.status_code == 404 and response.json()["code"] == "online_cache_item_not_found"

    other = online.upsert_online_item(api.source["id"], "show2", "tv", "Another show")
    for number, selected in enumerate((item_id, other["id"], item_id)):
        identity = {"source_id": api.source["id"], "item_id": selected, "kind": "episode",
                    "line_id": api.body["line_id"], "episode_id": f"ep_{number:032x}"}
        ledger.insert({"id": f"oc_{number:032x}", "state": "queued" if number else "downloading",
                       "identity": identity, "detail": {"item": {"title": "Saved detail"}},
                       "package": {"records": {"private": "opaque"}}, "poster_name": "poster.jpg"},
                      cache._key(identity))

    def unexpected(*args, **kwargs):
        pytest.fail("Progress polling must only load task summaries for the requested item")

    monkeypatch.setattr(ledger, "list_rows", unexpected)
    monkeypatch.setattr(ledger, "item_rows", unexpected)
    monkeypatch.setattr(cache, "storage_info", unexpected)
    monkeypatch.setattr(cache, "artwork_path", unexpected)
    api.client.post("/api/viewing/password", json={"new_password": "123456"}).raise_for_status()
    tasks = [f"oc_{i:032x}" for i in (0, 2)]
    for completed, enabled in [(4, True), (7, False)]:
        online.update_online_settings(enabled)
        ledger.update_progress(tasks[0], downloaded=completed * 1024, total=None, completed=completed,
                               resources=10, speed=512)
        response = api.client.get(path)
        response.raise_for_status()
        assert response.headers["cache-control"] == "no-store"
        data = response.json()
        assert data == {"enabled": enabled, "item_id": item_id,
                        "entries": [cache.public_entry(row) for row in ledger.summary_rows(item_id)]}
        assert [row["id"] for row in data["entries"]] == tasks
        active = data["entries"][0]
        assert active["completed_resources"] == completed and active["total_resources"] == 10
        assert active["downloaded_bytes"] == completed * 1024 and active["total_bytes"] is None
        assert active["speed_bytes_per_second"] == 512
        assert not ({"detail", "package", "poster_name"} & active.keys())


def test_cache_lookup_does_not_substitute_a_movie_for_a_series_with_the_same_external_id(api):
    api.client.get("/api/viewing/session").raise_for_status()
    online.upsert_online_item(api.source["id"], "show1", "movie", "Movie")
    lookup = api.client.get("/api/online/cache/lookup", params={"source_id": api.source["id"], "external_id": "show1"})
    assert lookup.status_code == 404


@pytest.mark.parametrize(("states", "selected"), [
    (["ready", "paused", "queued", "downloading", "failed", "downloading"], 3),
    (["ready", "paused", "paused", "failed"], 1),
    (["ready", "failed", "queued"], None),
])
def test_tv_cache_summary_sends_at_most_one_active_entry_without_loading_storage(api, monkeypatch, states, selected):
    query = {"include_storage": "false", "include_entries": "false"}
    assert api.client.get("/api/online/cache/items", params=query).status_code == 401
    api.client.get("/api/viewing/session").raise_for_status()
    for number, state in enumerate(states):
        identity = {"source_id": api.source["id"], "item_id": api.item["id"], "kind": "episode",
                    "line_id": api.body["line_id"], "episode_id": f"ep_{number:032x}"}
        ledger.insert({"id": f"oc_{number:032x}", "state": state, "identity": identity,
                       "detail": {"item": {"title": "Shared show"}}, "source_name": api.source["name"],
                       "label": f"Episode {number}", "downloaded_bytes": 3_000_000_000, "total_bytes": 6_000_000_000,
                       "external_id": "show1"}, cache._key(identity))
    full = api.client.get("/api/online/cache/items").json()["items"][0]
    entries = full.pop("entries")
    assert "active_entry" not in full
    serialize = Mock(wraps=cache.public_entry)
    monkeypatch.setattr(cache, "public_entry", serialize)
    monkeypatch.setattr(cache, "storage_info", lambda: pytest.fail("unexpected storage scan"))
    monkeypatch.setattr(ledger, "item_rows", lambda *_: pytest.fail("unexpected per-item query"))
    monkeypatch.setattr(service.registry, "active_cache_sessions", lambda: pytest.fail("unexpected session scan"))
    response = api.client.get("/api/online/cache/items", params=query)
    response.raise_for_status()
    assert response.headers["cache-control"] == "no-store"
    expected = {**full, "state_counts": Counter(states)}
    if selected is not None:
        expected["active_entry"] = {key: value for key, value in entries[selected].items() if key != "in_use"}
    assert response.json() == {"enabled": True, "items": [expected]}
    assert serialize.call_count == int(selected is not None)
    assert full["total_count"] == len(entries) == len(states) and full["ready_count"] == 1


def test_enqueue_stable_identity_contract_and_device_access(api):
    api.client.get("/api/viewing/session").raise_for_status()
    response = api.client.post("/api/online/cache/tasks", json=api.body)
    assert response.status_code == 202
    assert len(api.calls) == 1 and api.calls[0][1]["access"].owner
    for changes in ({"url": "https://secret.example/media?token=private-secret"}, {"episode_ids": ["../secret"]},
                    {"episode_ids": []}, {"kind": "movie"}, {"line_id": "file:///tmp/secret"}):
        response = api.client.post("/api/online/cache/tasks", json={**api.body, **changes})
        assert response.status_code == 422 and response.json()["code"] == "invalid_online_cache_request"
        assert "private-secret" not in response.text
    assert len(api.calls) == 1


def test_retry_failed_tasks_deduplicates_and_skips_other_states(api, monkeypatch):
    path = "/api/online/cache/tasks/retry"
    states = ["failed", "ready", "paused", "queued", "downloading", "deleting", "failed", "failed"]
    ids = [f"oc_{number:032x}" for number in range(len(states))]
    for number, state in enumerate(states):
        identity = {"source_id": api.source["id"], "item_id": api.item["id"], "kind": "episode",
                    "line_id": api.body["line_id"], "episode_id": f"ep_{number:032x}"}
        ledger.insert({"id": ids[number], "state": state, "identity": identity, "error_code": "online_cache_network_failed",
                       "downloaded_bytes": 120, "package": {"records": {"segment": "checkpoint"}},
                       "detail": {"item": {"title": "Shared show"}}}, cache._key(identity))
    missing = "oc_" + "e" * 32
    selected = [ids[6], missing, *ids[:7]]
    body = {"ids": selected}
    assert api.client.post(path, json=body).status_code == 401
    api.client.get("/api/viewing/session").raise_for_status()
    online.update_online_settings(False)
    assert api.client.post(path, json=body).status_code == 503
    online.update_online_settings(True)
    for invalid in ([], [ids[0], "../secret"], [ids[0], "a" * 32], [ids[0]] * 20001):
        response = api.client.post(path, json={"ids": invalid})
        assert response.status_code == 422 and response.json()["code"] == "invalid_online_cache_request"
        assert "secret" not in response.text
    assert [ledger.get(key)["state"] for key in ids] == states

    wake = Mock()
    monkeypatch.setattr(cache, "_wake", wake)
    with monkeypatch.context() as scoped:
        scoped.setattr(ledger, "_row", lambda *_: pytest.fail("retry must not load whole series snapshots"))
        response = api.client.post(path, json=body)
    response.raise_for_status()
    assert response.headers["cache-control"] == "no-store"
    assert response.json()["results"] == [
        {"id": ids[6], "retried": True, "error_code": ""},
        {"id": missing, "retried": False, "error_code": "online_cache_not_found"},
        {"id": ids[0], "retried": True, "error_code": ""},
        *[{"id": key, "retried": False, "error_code": "online_cache_action_unavailable"} for key in ids[1:6]],
    ]
    for number, key in enumerate(ids):
        row = ledger.get(key)
        if number in (0, 6):
            assert row["state"] == "queued" and not row["error_code"]
            assert row["downloaded_bytes"] == 120 and row["package"] == {"records": {"segment": "checkpoint"}}
        else:
            assert row["state"] == states[number]
    assert not any(result["retried"] for result in api.client.post(path, json=body).json()["results"])
    wake.assert_called_once_with()


def test_cache_writes_require_management_and_write_token_while_reads_do_not(api):
    api.client.get("/api/viewing/session").raise_for_status()
    api.client.post("/api/viewing/password", json={"new_password": "123456"}).raise_for_status()
    store.set_setting("jzmedia_token", "cache-write-token")
    headers = {"x-api-token": "cache-write-token"}
    assert api.client.get("/api/online/cache/items").status_code == 200
    assert api.client.get("/api/online/cache/storage").status_code == 200
    assert api.client.post("/api/online/cache/tasks", json=api.body, headers=headers).status_code == 403
    retry = "/api/online/cache/tasks/retry"
    body = {"ids": ["oc_" + "b" * 32]}
    assert api.client.post(retry, json=body, headers=headers).status_code == 403
    api.client.post("/api/viewing/unlock", json={"password": "123456"}).raise_for_status()
    assert api.client.post("/api/online/cache/tasks", json=api.body).status_code == 401
    assert api.client.post(retry, json=body).status_code == 401
    assert api.client.post(retry, json=body, headers=headers).status_code == 200
    assert api.client.post("/api/online/cache/tasks", json=api.body, headers=headers).status_code == 202
    cache_id = "oc_" + "b" * 32
    response = api.client.post("/api/online/cache/entries/delete", json={"ids": [cache_id]}, headers=headers)
    assert response.status_code == 200 and response.json()["results"][0]["deleted"]


def test_children_cannot_read_or_mutate_shared_cache(api):
    api.client.get("/api/viewing/session").raise_for_status()
    api.client.post("/api/viewing/password", json={"new_password": "123456"}).raise_for_status()
    api.client.post("/api/viewing/mode", json={"mode": "children"}).raise_for_status()
    assert api.client.get("/api/online/cache/items").status_code == 403
    assert api.client.get("/api/online/cache/items?include_storage=false").status_code == 403
    assert api.client.get("/api/online/cache/storage").status_code == 403
    assert api.client.get(f'/api/online/cache/items/{api.item["id"]}').status_code == 403
    assert api.client.get(f'/api/online/cache/items/{api.item["id"]}/progress').status_code == 403
    assert api.client.post("/api/online/cache/tasks", json=api.body).status_code == 403
    assert api.client.post("/api/online/cache/tasks/retry", json={"ids": ["oc_" + "b" * 32]}).status_code == 403


def test_cache_errors_are_fixed_and_do_not_expose_paths(api, monkeypatch):
    api.client.get("/api/viewing/session").raise_for_status()

    def unavailable(_item_id):
        raise cache.CacheError("online_cache_corrupt", 409)

    monkeypatch.setattr(cache, "item_detail", unavailable)
    response = api.client.get(f'/api/online/cache/items/{api.item["id"]}')
    assert response.status_code == 409 and response.json()["code"] == "online_cache_corrupt"
    assert "tmp" not in response.text and "catalog.example" not in response.text
