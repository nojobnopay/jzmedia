"""帮助站挂载、同源 CSP 与独立静态资源的回归测试。"""

import base64
import hashlib
import json

import pytest
from fastapi.testclient import TestClient

from app.main import _CSP, app, help_site
from scripts import build_docs
from scripts.build_docs import source_digest


@pytest.fixture
def help_dist(tmp_path, monkeypatch):
    directory = tmp_path / "help"
    directory.mkdir()
    monkeypatch.setattr(help_site, "directory", str(directory))
    monkeypatch.setattr(help_site, "all_directories", [str(directory)])
    monkeypatch.setattr(help_site, "config_checked", False)
    monkeypatch.delenv("JZMEDIA_CSP", raising=False)
    (directory / "index.html").write_text('<h1>使用帮助</h1>', encoding="utf-8")
    (directory / "404.html").write_text('<h1>没有这篇教程</h1>', encoding="utf-8")
    (directory / "user-guide").mkdir()
    (directory / "user-guide/subtitles.html").write_text('<h1>字幕延迟</h1>', encoding="utf-8")
    (directory / "demo.mp4").write_bytes(b"0123456789")
    return directory


def test_help_redirect_and_deep_page_refresh(help_dist):
    client = TestClient(app)
    redirect = client.get("/help", follow_redirects=False)
    assert redirect.status_code == 308 and redirect.headers["location"] == "/help/"
    for url, text in [("/help/", "使用帮助"), ("/help/user-guide/subtitles.html", "字幕延迟")]:
        response = client.get(url)
        assert response.status_code == 200 and text in response.text
        assert response.headers["cache-control"] == "no-cache"
    assert client.head("/help/user-guide/subtitles.html").status_code == 200
    assert client.get("/docs").status_code == 200


def test_help_missing_page_never_falls_back_to_spa(help_dist):
    response = TestClient(app).get("/help/no-such-page.html")
    assert response.status_code == 404 and "没有这篇教程" in response.text


def test_help_missing_build_explains_recovery(help_dist):
    (help_dist / "index.html").unlink()
    client = TestClient(app)
    response = client.get("/help/")
    assert response.status_code == 503
    assert "帮助文档尚未构建" in response.text and "npm run build" in response.text
    assert response.headers["cache-control"] == "no-store"
    assert client.get("/docs").status_code == 200


def test_help_cannot_read_source_or_follow_escape_symlink(help_dist):
    private = help_dist.parent / "private.md"
    private.write_text("private-doc-marker")
    (help_dist / "leak.md").symlink_to(private)
    client = TestClient(app)
    for url in ("/help/%2e%2e/private.md", "/help/leak.md", "/help/private/report.md"):
        response = client.get(url)
        assert response.status_code == 404
        assert "private-doc-marker" not in response.text


def test_help_video_supports_range_requests(help_dist):
    response = TestClient(app).get("/help/demo.mp4", headers={"Range": "bytes=2-5"})
    assert response.status_code == 206
    assert response.content == b"2345"
    assert response.headers["content-type"].startswith("video/mp4")


def test_only_help_html_receives_generated_script_hashes(help_dist):
    script_hash = "sha256-" + base64.b64encode(hashlib.sha256(b"window.demo=1").digest()).decode()
    manifest = help_dist / "csp-hashes.json"
    manifest.write_text(json.dumps({"scriptHashes": [script_hash]}))
    client = TestClient(app)
    assert script_hash in client.get("/help/").headers["content-security-policy"]
    assert client.get("/help/demo.mp4").headers["content-security-policy"] == _CSP
    assert client.get("/api/health").headers["content-security-policy"] == _CSP
    manifest.write_text(json.dumps({"scriptHashes": ["'unsafe-inline'"]}))
    assert client.get("/help/").headers["content-security-policy"] == _CSP


def test_docs_build_detects_changed_and_deleted_inputs_but_not_private_files(tmp_path):
    docs = tmp_path / "docs"
    docs.mkdir()
    source = docs / "index.md"
    source.write_text("first")
    first = source_digest(tmp_path)
    source.write_text("second")
    second = source_digest(tmp_path)
    assert first != second
    (docs / "private").mkdir()
    (docs / "private/data.md").write_text("not-published")
    (docs / "node_modules").mkdir()
    (docs / "node_modules/package.json").write_text("{}")
    assert source_digest(tmp_path) == second
    source.unlink()
    assert source_digest(tmp_path) != second


def test_docs_build_detects_root_version_changes(tmp_path):
    docs = tmp_path / "docs"
    docs.mkdir()
    (docs / "index.md").write_text("使用帮助")
    version = tmp_path / "version.properties"
    version.write_text("versionName=1.0.0\nversionCode=1\n")
    first = source_digest(tmp_path)
    version.write_text("versionName=1.0.1\nversionCode=2\n")
    assert source_digest(tmp_path) != first


@pytest.mark.parametrize("name", ["design/icons/tv.svg", "frontend/src/assets/assistant/projector-talk.webp"])
def test_docs_build_tracks_help_home_artwork(tmp_path, name):
    asset = tmp_path / name
    asset.parent.mkdir(parents=True)
    before = source_digest(tmp_path)
    asset.write_bytes(b"first")
    first = source_digest(tmp_path)
    assert before != first
    asset.write_bytes(b"updated")
    assert source_digest(tmp_path) != first
    asset.unlink()
    assert source_digest(tmp_path) == before


def test_docs_build_ignores_pages_artifacts(tmp_path):
    docs = tmp_path / "docs"
    docs.mkdir()
    (docs / "index.md").write_text("使用帮助")
    before = source_digest(tmp_path)
    pages = docs / ".artifacts/pages"
    pages.mkdir(parents=True)
    output = pages / "index.html"
    output.write_text("<h1>在线帮助</h1>")
    assert source_digest(tmp_path) == before
    output.write_text("<h1>新版在线帮助</h1>")
    assert source_digest(tmp_path) == before
    output.unlink()
    assert source_digest(tmp_path) == before


def test_host_docs_build_forces_app_target_and_reuses_stamp(tmp_path, monkeypatch):
    docs = tmp_path / "docs"
    dependency = docs / "node_modules/vitepress/package.json"
    dependency.parent.mkdir(parents=True)
    dependency.write_text("{}")
    lock = docs / "package-lock.json"
    lock.write_text("{}")
    (docs / "node_modules/.jzmedia-lock.sha256").write_text(
        hashlib.sha256(lock.read_bytes()).hexdigest())
    (docs / "index.md").write_text("使用帮助")
    monkeypatch.setattr(build_docs, "ROOT", tmp_path)
    monkeypatch.setenv("JZMEDIA_DOCS_TARGET", "pages")
    monkeypatch.setenv("JZMEDIA_DOCS_BASE", "/online-help/")
    monkeypatch.setenv("JZMEDIA_TEST_BUILD_ENV", "inherited")
    calls = []

    def run(command, **kwargs):
        calls.append((command, kwargs))
        dist = docs / ".vitepress/dist"
        dist.mkdir(parents=True)
        (dist / "index.html").write_text("<h1>应用内帮助</h1>")

    monkeypatch.setattr(build_docs.subprocess, "run", run)
    build_docs.main()
    assert len(calls) == 1
    command, options = calls[0]
    assert command == ["npm", "run", "build"]
    assert options["cwd"] == docs and options["check"] is True
    assert options["env"]["JZMEDIA_DOCS_TARGET"] == "app"
    assert options["env"]["JZMEDIA_TEST_BUILD_ENV"] == "inherited"
    assert (docs / ".vitepress/dist/.build-inputs.sha256").read_text() == source_digest(tmp_path)
    build_docs.main()
    assert len(calls) == 1
