"""Cache HTTP contracts keep shared management and viewing permissions separate."""

from collections import Counter
from types import SimpleNamespace
from unittest.mock import Mock

from fastapi.testclient import TestClient
import pytest

from app import library_paths, store
from app.config import settings
from app.main import app
from app.online import cache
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
    response = api.client.get("/api/online/cache/items", params=query)
    response.raise_for_status()
    assert response.headers["cache-control"] == "no-store"
    expected = {**full, "state_counts": Counter(states)}
    if selected is not None:
        expected["active_entry"] = entries[selected]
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


def test_cache_writes_require_management_and_write_token_while_reads_do_not(api):
    api.client.get("/api/viewing/session").raise_for_status()
    api.client.post("/api/viewing/password", json={"new_password": "123456"}).raise_for_status()
    store.set_setting("jzmedia_token", "cache-write-token")
    headers = {"x-api-token": "cache-write-token"}
    assert api.client.get("/api/online/cache/items").status_code == 200
    assert api.client.get("/api/online/cache/storage").status_code == 200
    assert api.client.post("/api/online/cache/tasks", json=api.body, headers=headers).status_code == 403
    api.client.post("/api/viewing/unlock", json={"password": "123456"}).raise_for_status()
    assert api.client.post("/api/online/cache/tasks", json=api.body).status_code == 401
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


def test_cache_errors_are_fixed_and_do_not_expose_paths(api, monkeypatch):
    api.client.get("/api/viewing/session").raise_for_status()

    def unavailable(_item_id):
        raise cache.CacheError("online_cache_corrupt", 409)

    monkeypatch.setattr(cache, "item_detail", unavailable)
    response = api.client.get(f'/api/online/cache/items/{api.item["id"]}')
    assert response.status_code == 409 and response.json()["code"] == "online_cache_corrupt"
    assert "tmp" not in response.text and "catalog.example" not in response.text
