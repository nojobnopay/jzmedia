"""The browsing companion is available without management and respects the viewing session."""
import json

import pytest
from fastapi.testclient import TestClient

from app import store, viewing
from app.ai import browse_assistant, client as ai_client, settings
from app.main import app


@pytest.fixture
def client(tmp_path, monkeypatch):
    monkeypatch.setattr(store._base, "DB_PATH", str(tmp_path / "browse.db"))
    for name in settings.DEFAULTS:
        monkeypatch.delenv("AI_" + name.upper(), raising=False)
    monkeypatch.delenv("JZMEDIA_TOKEN", raising=False)
    store.init_db()
    client = TestClient(app)
    yield client
    client.close()
    ai_client.clear_cache()


def ask(client, question, channel="movie", **extra):
    return client.post("/api/ai/assistant", json={"channel": channel, "question": question, **extra})


def protect(client):
    assert client.get("/api/viewing/session").status_code == 200
    assert client.post("/api/viewing/password", json={"new_password": "123456"}).status_code == 200


@pytest.mark.parametrize("channel, question, expected", [
    ("movie", "电影怎么筛选？", "应用筛选"),
    ("movie", "怎么打开字幕？", "字幕与音轨"),
    ("tv", "怎么选集？", "已入库"),
    ("collections", "如何新建合集？", "加入合集"),
    ("online", "怎么续播？", "我的记录"),
    ("online", "怎么切字幕？", "片源和设备"),
    ("online", "这部电影为什么没有缓存的选项？", "查看本地缓存"),
    ("online", "在线功能是不是只能缓存电视剧？", "确认缓存"),
    ("online", "电视上播放缓存的电视剧怎么切到下一集？", "遥控器"),
    ("online", "帮我找这部电影的缓存入口", "缓存电影"),
    ("online", "小映怎么开启新对话？", "面板顶部"),
    ("search", "这个页面怎么用？", "当前媒体库"),
    ("search", "怎么同时搜索本地和在线结果？", "分别翻页"),
    ("settings", "第一次入库怎么做？", "新手配置"),
])
def test_channel_help_before_model_setup(client, channel, question, expected):
    response = ask(client, question, channel)
    assert response.status_code == 200 and response.headers["cache-control"] == "no-store"
    assert response.json() == {"answer": response.json()["answer"], "reaction": None, "mode": "local"}
    assert expected in response.json()["answer"] and settings.usage()["requests"] == 0


@pytest.mark.parametrize("question", ["本地缓存失败了，怎么一起重试？", "本地缓存失败了怎么办？"])
def test_cache_retry_help_explains_web_and_tv_actions(client, question):
    result = ask(client, question, "online").json()
    assert result["mode"] == "local" and result["topics"][0]["id"] == "online-cache-retry"
    assert "重试全部失败项" in result["answer"] and "重试本剧失败项" in result["answer"]
    assert settings.usage()["requests"] == 0


def test_tv_episode_controls_take_precedence_over_the_generic_cache_tip(client):
    result = ask(client, "电视上本地缓存怎么切到下一集？", "online").json()
    assert result["mode"] == "local" and "遥控器" in result["answer"]
    assert "下一集" in result["answer"] and "按确定" in result["answer"]


def test_offline_conversation_can_follow_a_channel_switch(client):
    first = ask(client, "怎么新建合集？", "collections").json()
    history = [{"question": "怎么新建合集？", "answer": first["answer"]}]
    assert "加入合集" in ask(client, "然后呢？", "movie", history=history).json()["answer"]
    dance = ask(client, "跳个舞", "movie", history=history).json()
    assert dance["mode"] == "social" and dance["reaction"] == "dance"
    history.append({"question": "跳个舞", "answer": dance["answer"]})
    again = ask(client, "再来一次", "tv", history=history).json()
    assert again["reaction"] == "dance" and again["answer"] != dance["answer"]


@pytest.mark.parametrize("channel, question", [
    ("movie", "我想要找一下周星驰踢足球的电影"),
    ("online", "我想要找一下周星驰踢足球的电影"),
    ("search", "我想要找一下周星驰踢足球的电影"),
    ("movie", "周星驰踢足球的是哪部电影？"),
    ("online", "小映，请帮我搜一下《少林足球》"),
    ("movie", "给我推荐几部我没看过的文艺片"),
    ("movie", "最近有什么适合下班后看的喜剧片？"),
    ("online", "我想看一部关于太空救援的电视剧"),
    ("movie", "今年评分最高的10部电影"),
])
def test_explicit_find_media_hands_off_directly(client, monkeypatch, channel, question):
    monkeypatch.setattr(browse_assistant, "call_json", lambda *args: pytest.fail("unexpected model request"))
    response = ask(client, question, channel).json()
    assert response == {"mode": "local", "answer": "我来用智能搜索找片。", "reaction": None, "search_media": True}
    assert settings.usage()["requests"] == 0


@pytest.mark.parametrize("channel, question", [
    ("movie", "怎么用智能搜索找电影？"),
    ("movie", "小映，先别给我推荐电影。"),
    ("movie", "你最喜欢哪部电影？"),
    ("movie", "帮我找一下《少林足球》的字幕"),
    ("movie", "帮我找一下这部电影的播放进度"),
    ("movie", "如果我说帮我找周星驰踢足球的电影，你会怎么做？"),
    ("online", "请帮我找一下《少林足球》在哪个平台能看？"),
    ("online", "我想继续播放刚才的电影"),
    ("collections", "我想要找一下周星驰踢足球的电影"),
    ("settings", "我想要找一下周星驰踢足球的电影"),
])
def test_find_media_does_not_interrupt_other_conversations(client, channel, question):
    assert "search_media" not in ask(client, question, channel).json()


def test_find_media_does_not_override_diagnosis_or_share_private_text(client, monkeypatch):
    monkeypatch.setattr(browse_assistant, "call_json", lambda *args: pytest.fail("unexpected model request"))
    diagnosis = ask(client, "量子在线的《少林足球》无法播放", "online").json()
    assert diagnosis["diagnose_online"] and "search_media" not in diagnosis
    private = ask(client, "帮我找 https://local/private 里面的电影").json()
    assert "省略具体值" in private["answer"] and "search_media" not in private
    history = [{"question": "请看 smb://local/private", "answer": "请省略文件地址"}]
    private_history = ask(client, "帮我找周星驰的电影", history=history).json()
    assert private_history["search_media"] and "smb:" not in str(private_history)


def test_source_update_from_browsing_hands_off_without_model_or_source_access(client, monkeypatch):
    monkeypatch.setattr(browse_assistant, "call_json", lambda *args: pytest.fail("unexpected model request"))
    question = "帮我更新量子资源接口"
    response = ask(client, question, "online").json()
    assert response["mode"] == "local" and response["open_settings"] == "online_source"
    assert "suggestion" not in response and settings.usage()["requests"] == 0
    protect(client)
    for mode in ("private", "children"):
        client.post("/api/viewing/mode", json={"mode": mode, "password": "123456"}).raise_for_status()
        assert "open_settings" not in ask(client, question, "movie").json()


def test_offline_followup_applies_the_subject_to_the_new_channel(client):
    question = "怎么找没看过的电影？"
    movie = ask(client, question).json()
    assert "未看影片" in movie["answer"]
    tv = ask(client, "那剧集呢？", "tv", history=[{"question": question, "answer": movie["answer"]}]).json()
    assert tv["mode"] == "local" and "整剧已看完或未看完" in tv["answer"]


def test_configured_model_gets_only_public_guide_channel_and_bounded_conversation(client, monkeypatch, tmp_path):
    protect(client)
    settings.update({"enabled": True, "api_key": "test-provider-credential", "daily_limit": 1})
    store.set_setting("tmdb_read_token", "private-setting")
    directory = tmp_path / "private-library"
    directory.mkdir()
    store.create_library(name="Unshared film library", kind="movie", path=str(directory))
    sent = []

    async def respond(config, body):
        sent.append(json.loads(body["messages"][1]["content"]))
        content = json.dumps({"mode": "social", "answer": "当然可以，想聊点什么？", "reaction": "smile"})
        return {"choices": [{"message": {"content": content}}]}

    monkeypatch.setattr(ai_client, "_post", respond)
    assert client.post("/api/ai/settings-assistant", json={"question": "你好"}).status_code == 403
    history = [{"question": "提" * 500, "answer": "答" * 1600}] * 3 + [{"question": "在吗", "answer": "我在呀"}]
    result = ask(client, "可以陪我聊聊天吗？", "collections", history=history).json()
    assert result == {"mode": "social", "answer": "当然可以，想聊点什么？", "reaction": "smile"}
    payload, = sent
    assert set(payload) == {"guide", "question", "history", "channel"}
    assert payload["history"][-1] == history[-1] and len(payload["history"]) <= 4
    assert payload["channel"] == "collections" and payload["question"] == "可以陪我聊聊天吗？"
    assert any("加入合集" in entry for entry in payload["guide"])
    assert all(term not in str(payload) for term in (
        "private-setting", "private-library", "Unshared film library", "test-provider-credential"))
    limited = ask(client, "在线怎么搜？", "online").json()
    assert limited["mode"] == "local" and "当前来源" in limited["answer"] and "额度" in limited["answer"]
    assert settings.usage()["requests"] == len(sent) == 1


@pytest.mark.parametrize("mode", ["children", "private"])
def test_restricted_modes_do_not_contact_a_provider(client, monkeypatch, mode):
    protect(client)
    assert client.post("/api/viewing/mode", json={"mode": mode, "password": "123456"}).status_code == 200
    monkeypatch.setattr(browse_assistant, "call_json", lambda *args: pytest.fail("unexpected model request"))
    assert ask(client, "小映，招招手！", "collections").json()["reaction"] == "wave"
    assert "search_media" not in ask(client, "我想要找一下周星驰踢足球的电影").json()
    answer = ask(client, "怎么选集？", "tv").json()
    assert answer["mode"] == "local" and "已入库" in answer["answer"]
    online = ask(client, "怎么在线看？", "online").json()
    if mode == "children":
        assert "儿童模式" in online["answer"] and "视频源" not in online["answer"]
        collections = ask(client, "如何新建合集？", "collections").json()
        assert "儿童模式" in collections["answer"] and "加入合集" not in collections["answer"]
    else:
        assert "视频源" in online["answer"]


@pytest.mark.parametrize("question", [
    "smb://local/private/", "https://example.invalid/a", "home.local:8080/private", "demo.invalid/path",
    "密码是 fake-password", "请看 /private/path",
])
def test_current_private_text_stays_local(client, monkeypatch, question):
    monkeypatch.setattr(browse_assistant, "call_json", lambda *args: pytest.fail("unexpected model request"))
    body = ask(client, question).json()
    assert body["mode"] == "local" and "省略具体值" in body["answer"] and body["reaction"] is None
    assert question not in str(body)


@pytest.mark.parametrize("url", [
    "media-box.local:8080/online?source=src_abcd&item=314159",
    "https://example.invalid/online?item=314159&source=src_abcd&token=test-secret",
    "/online?source=src_abcd&item=314159",
])
def test_online_detail_link_keeps_cache_context_without_blocking_followups(client, monkeypatch, url):
    sent = []

    def respond(task, payload, instruction):
        sent.append(payload)
        return {"mode": "ai", "answer": "请先打开节目详情，选择线路。"}

    monkeypatch.setattr(browse_assistant, "call_json", respond)
    first = {"question": "这部电影为什么没有缓存的选项？", "answer": "你在哪个页面？"}
    link = ask(client, url, "online", history=[first]).json()
    assert not sent and link["mode"] == "local" and "详情链接" in link["answer"]
    assert "缓存电影" in link["answer"] and "查看本地缓存" in link["answer"]
    history = [first, {"question": url, "answer": link["answer"]}]
    for question in ("就是这个链接中的电影没有缓存选项", "在线功能是不是只能缓存电视剧？"):
        result = ask(client, question, "online", history=history).json()
        assert result["mode"] == "ai"
        history.append({"question": question, "answer": result["answer"]})
    assert sent[0]["history"] == [first] and sent[1]["history"] == [first, history[2]]
    assert any("缓存电影" in tip and "缓存剧集" in tip for tip in sent[0]["guide"])
    for question, reaction in (("笑一个", "smile"), ("hello", "wave")):
        result = ask(client, question, "online", history=history[-4:]).json()
        assert result["mode"] == "social" and result["reaction"] == reaction
        history.append({"question": question, "answer": result["answer"]})
    assert len(sent) == 2
    for value in ("media-box", "example.invalid", "src_abcd", "314159", "test-secret"):
        assert value not in str((link, sent))


def test_exclude_entire_turn_when_either_history_field_is_sensitive(client, monkeypatch):
    sent = []

    def respond(task, payload, instruction):
        sent.append(payload)
        return {"mode": "ai", "answer": "可以在剧集页选季。"}

    monkeypatch.setattr(browse_assistant, "call_json", respond)
    history = [{"question": "密码是 fake-password", "answer": "不要分享这个值"},
               {"question": "怎么找这一集？", "answer": "/private/path"}]
    assert ask(client, "你好", history=history).json()["reaction"] == "wave"
    assert ask(client, "剧集怎么选季？", history=history).json()["mode"] == "ai"
    assert len(sent) == 1 and sent[0]["history"] == []


def test_write_token_and_viewing_lease(client, monkeypatch):
    protect(client)
    store.set_setting("jzmedia_token", "test-token")

    def invalidate(*args):
        with viewing._connection() as connection:
            connection.execute("UPDATE viewing_sessions SET generation=generation+1")
        return {"mode": "ai", "answer": "过期的答复"}

    monkeypatch.setattr(browse_assistant, "call_json", invalidate)
    assert ask(client, "怎么续播？").status_code == 401
    client.headers["X-Api-Token"] = "test-token"
    assert ask(client, "你好").json()["reaction"] == "wave"
    expired = ask(client, "怎么续播？")
    assert expired.status_code == 403 and expired.json()["code"] == "viewing_locked"
    assert "过期的答复" not in expired.text


def test_stale_browser_mode_cannot_send_private_turns_after_server_unlock(client, monkeypatch):
    monkeypatch.setattr(browse_assistant, "call_json", lambda *args: pytest.fail("stale mode reached provider"))
    client.headers["X-Viewing-Mode"] = "private"
    response = ask(client, "那后来呢？", history=[{"question": "上一轮私密问题", "answer": "上一轮私密回答"}])
    assert response.status_code == 403 and response.json()["code"] == "viewing_locked"


@pytest.mark.parametrize("raw", [
    {"mode": "ai", "answer": "点 https://example.invalid/ 看看吧"},
    {"mode": "ai", "answer": "好了", "suggestion": {"kind": "display"}},
    {"mode": "ai", "answer": "好了", "search_media": True},
    {"mode": "social", "answer": "我来了", "reaction": "delete"},
])
def test_model_reply_cannot_introduce_links_or_actions(client, monkeypatch, raw):
    monkeypatch.setattr(browse_assistant, "call_json", lambda *args: raw)
    result = ask(client, "如何调整字幕？").json()
    assert result["mode"] == "local" and "字幕与音轨" in result["answer"]
    assert result["reaction"] is None and set(result) == {"answer", "mode", "reaction"}


@pytest.mark.parametrize("data", [
    {"channel": "admin"}, {"watch_history": ["title"]}, {"history": [{"question": "q", "answer": "a"}] * 5},
    {"question": "提" * 501}, {"question": "  "},
])
def test_reject_unknown_or_unbounded_client_state(client, data):
    response = client.post("/api/ai/assistant", json={"channel": "movie", "question": "问", **data})
    assert response.status_code == 422
