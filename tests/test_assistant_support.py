"""Small conversations with no external provider, actual library, or diagnostic requests."""
import json

import pytest

from app.ai import browse_assistant as browse, settings_assistant as settings
from app.ai.client import MAX_INPUT_BYTES, AiUnavailable


@pytest.fixture(autouse=True)
def no_model(monkeypatch):
    def disabled(*args):
        raise AiUnavailable("disabled", "")

    for assistant in (browse, settings):
        monkeypatch.setattr(assistant, "call_json", disabled)


def ask(question, *, channel="movie", history=(), mode="normal"):
    return browse.reply(browse.BrowseQuestion(question=question, channel=channel, history=list(history)), mode)


def configure(question, **kwargs):
    return settings.reply(settings.SettingsQuestion(question=question, **kwargs))


@pytest.mark.parametrize("question, topic, clue", [
    ("帮我找一下电影播放不了的原因", "picture", "解码"),
    ("手机有声音没画面", "picture", "720p"),
    ("我想看一部电影，点开老是卡", "buffering", "播放信息"),
    ("NAS 播放 4K 总是缓冲怎么办？", "buffering", "转码"),
    ("为什么原画还要转码？", "quality", "Direct Stream"),
    ("4K 一定比 1080p 更清晰吗？", "quality", "码率"),
    ("播放的时候没声音", "audio", "音轨"),
    ("字幕比声音慢两秒", "subtitle-timing", "负值"),
    ("外挂字幕无法显示", "subtitles", "VTT"),
    ("全屏黑屏只剩字幕", "subtitle-issues", "兼容模式"),
    ("投屏找不到电视", "casting", "DLNA"),
    ("电视直播卡顿怎么办", "live-playback", "同一频道"),
    ("为什么电影播放进度丢失了？", "version-progress", "预览"),
    ("在线进度怎么不同步？", "online-progress", "设备"),
    ("扫描后找不到新电影", "missing", "清空"),
    ("海报匹配错了", "rematch", "年份"),
    ("这部动漫无法刮削", "unmatched", "待匹配"),
    ("我的剧分错季了", "season", "归属与季号"),
    ("单集集号有问题", "episode", "修正集号匹配"),
    ("媒体库和视频库有什么区别？", "library-layout", "子目录"),
    ("SMB 共享连不上", "storage", "原挂载"),
    ("小映怎么只能本地回答？", "ai-check", "测试已保存连接"),
])
def test_both_chats_offer_specific_local_help_and_real_references(question, topic, clue):
    for reply in (ask(question), configure(question)):
        assert reply["mode"] == "local" and not reply.get("suggestion")
        assert clue in reply["answer"]
        first = reply["topics"][0]
        assert first["id"] == topic and first["page"].startswith("user-guide/") and first["anchor"]
        assert set(first) == {"id", "title", "page", "anchor", "section"}
        assert not {"search_media", "diagnose_online", "open_settings"} & reply.keys()


@pytest.mark.parametrize("question, topic", [
    ("本地电影卡顿", "buffering"), ("电视直播没声音", "live-playback"),
    ("在线资料服务超时", "tmdb"), ("模型连接失败", "ai-check"),
])
def test_online_page_is_only_a_hint(question, topic):
    for reply in (ask(question, channel="online"), configure(question, section="sec-online")):
        assert "diagnose_online" not in reply and reply["topics"][0]["id"] == topic


@pytest.mark.parametrize("summary, clue", [
    ("目录可读，尚未确认设备能否播放。", "只验证了目录"),
    ("服务器已读到媒体样本，播放器报告设备解码失败。", "另一台设备"),
    ("原目录检查失败，找到了可用的候选接口。", "重新诊断"),
    ("在线资源功能或当前来源已停用。", "总开关"),
])
def test_online_followup_explains_only_the_previous_result(summary, clue):
    history = [{"question": "在线播放遇到问题。", "answer": summary}]
    for reply in (ask("那接下来呢？", channel="online", history=history),
                  configure("那怎么办？", section="sec-online", history=history)):
        assert clue in reply["answer"]
        assert not reply.get("suggestion") and "diagnose_online" not in reply


def test_vague_report_asks_for_an_observation_not_logs_or_a_player_tutorial():
    result = ask("我的电影播放出问题了，帮我分析一下")
    assert "哪一步" in result["answer"] and "暂停" not in result["answer"]


@pytest.mark.parametrize("question", ["我想看《消失的她》", "推荐一部无声电影", "能不能帮我找一部经典喜剧片"])
def test_movie_requests_survive_words_that_look_like_symptoms(question):
    assert ask(question)["search_media"]


def test_followups_narrow_causes_and_respect_topic_changes():
    def follow(history, question, expected):
        answer = ask(question, history=history)["answer"]
        assert expected in answer
        return [*history, {"question": question, "answer": answer}]

    first = follow([], "网页播放电影很卡", "播放信息")
    follow(first, "显示 Direct Play", "没有重编")
    follow(first, "Direct Stream", "音频")
    transcode = follow(first, "显示视频转码中", "720p")
    follow(transcode, "降到 720p 后不卡了", "两档")
    follow(transcode, "720p 还是卡", "另一台设备")
    follow(transcode, "那字幕为什么不同步", "0.5 秒")
    scan = follow([], "新电影扫描后找不到", "片墙")
    follow(scan, "片墙能看到", "搜索索引")
    follow(scan, "片墙也没有", "任务摘要")
    match = follow([], "影片匹配失败", "整批")
    follow(match, "整批", "测试已保存规则")


def test_model_gets_relevant_release_text_and_safe_conversation_only(monkeypatch):
    calls = []

    def respond(task, payload, instruction):
        calls.append((task, payload, instruction))
        return {"mode": "ai", "answer": "先对比另一台设备。", "topics": ["buffering"]}

    monkeypatch.setattr(browse, "call_json", respond)
    safe = {"question": "本地电影一直卡顿", "answer": "请查看播放方式。"}
    history = [{"question": "提" * 500, "answer": "答" * 1600}] * 2 + [
        {"question": "路径 /private/test", "answer": "隐私内容"}, safe]
    answer = ask("显示 Direct Play", history=history)
    assert answer["mode"] == "ai" and answer["topics"][0]["section"] is None
    task, payload, instruction = calls.pop()
    assert task == "browse_assistant" and "一般知识" in instruction and "已验证" in instruction
    assert payload["history"][-1] == safe and "隐私内容" not in str(payload)
    assert any("[buffering]" in entry and "转码" in entry for entry in payload["guide"])
    assert len(instruction.encode()) + len(json.dumps(payload, ensure_ascii=False).encode()) <= MAX_INPUT_BYTES
    assert not calls


def test_ungrounded_model_references_and_dancing_instead_of_diagnosis_fall_back(monkeypatch):
    for raw in ({"mode": "ai", "answer": "用这个入口", "topics": ["display"]},
                {"mode": "social", "answer": "来跳舞", "reaction": "dance"}):
        monkeypatch.setattr(browse, "call_json", lambda *args: raw)
        answer = ask("本地电影一直卡顿")
        assert answer["mode"] == "local" and "播放信息" in answer["answer"]
        assert answer["topics"][0]["id"] == "buffering" and answer["reaction"] is None


def test_restricted_and_sensitive_questions_cannot_start_actions_or_consult_model(monkeypatch):
    monkeypatch.setattr(browse, "call_json", lambda *args: pytest.fail("sent private text to model"))
    assert "播放信息" in ask("本地播放卡顿", mode="private")["answer"]
    child = ask("怎么设置在线视频源？", mode="children")
    assert "视频源" not in child["answer"] and "topics" not in child
    assert "省略具体值" in ask("字幕不显示，路径 /private/test")["answer"]
    history = [{"question": "电影播放卡顿 /private/test", "answer": "请省略路径"}]
    assert "另一台设备" not in ask("Direct Play", mode="private", history=history)["answer"]


def test_general_explanation_does_not_need_an_unrelated_settings_topic(monkeypatch):
    response = {"mode": "general", "answer": "蒙太奇可以用镜头组合表达时间的流逝。", "topics": [], "suggestion": None}
    monkeypatch.setattr(settings, "call_json", lambda *args: response)
    result = configure("能用例子讲讲什么是蒙太奇吗？")
    assert result == {**response, "mode": "ai"}
    response["suggestion"] = {"kind": "display", "field": "fontSize", "delta": 1}
    assert configure("什么是蒙太奇？")["mode"] == "local"


def test_analysis_is_read_only_even_if_model_offers_a_valid_change(monkeypatch):
    def respond(task, payload, instruction):
        assert "待匹配" in payload["guide"] and "排障" in instruction
        return {"mode": "settings", "answer": "先核对来源。", "topics": ["matching"],
                "suggestion": {"kind": "matching", "operation": "prioritize", "providers": ["tmdb"]}}

    monkeypatch.setattr(settings, "call_json", respond)
    result = configure("帮我分析一下 TMDB 匹配失败")
    assert result["mode"] == "ai" and result["suggestion"] is None
