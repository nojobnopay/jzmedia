"""Read-only troubleshooting based on symptoms the user describes in chat."""
import re
from typing import NamedTuple

from .assistant_common import contains_private_text


class Advice(NamedTuple):
    topic_id: str
    text: str


# These are clues for text replies, never authorization to launch an action.
_PROBLEM = re.compile(
    r"排[查障]|诊断|分析|故障|报错|出错|错误|异常|失败|原因|有问题|出问题|不正常|出毛病|不对劲|"
    r"没反应|没用|不行|无效|超时|连不上|加载不出|打不开|无法|(?<!能)不能|用不了|"
    r"白屏|求助|遇到.{0,5}问题|"
    r"不显示|不出现|不见了|消失|找不到|搜不到|扫不到|扫不出来|不匹配|匹配错|错配|不同步|不保存|丢失|离线了"
)
_VIDEO = re.compile(r"卡顿|转圈|掉帧|(?:反复|一直|不停|总是|频繁|老是)(?:缓冲|加载)|卡住|卡死|卡[得的]厉害|一卡一卡|"
                    r"(?:很|真|好|太|有点|一直|老是|总是|经常|特别|播放|视频|还是|会|老|都|时不时)卡|cpu.{0,5}(?:高|满|100)", re.I)
_PICTURE = re.compile(r"黑屏|画面是?黑|没(?:有)?画面|有声无画|播(?:放)?不[了动出开]|放不了|看不了|播放(?:出错|失败)|无法(?:播放|解码)|不能播放|格式不支持|组件加载失败")
_AUDIO = re.compile(r"没(?:有)?声音|没声|无声|听不到|声音出不来|没有音频")
_MISSING = re.compile(r"不见|消失|找不到|没找到|[搜扫]不[出到]|没(?:有)?(?:扫|看到|显示)|没入库|为空|空的|漏扫|没有结果")
_FOLLOWUP = re.compile(
    r"^(?:那|然后|还是|仍然|依然|试了|试过|只有|只是|就这|所有|每[部个集]|全部|都|换了|改成|降到|显示|"
    r"播放方式|手机|电脑|电视|片墙|海报墙|能看到|看不到|没用|不行|下一步|现在呢|怎么办|卡得|整批|"
    r"direct (?:play|stream)|视频转码|直放|直接播放|720p|1080p|4k)", re.I,
)


def problem_report(question):
    return any(pattern.search(question) for pattern in (_PROBLEM, _VIDEO, _PICTURE, _AUDIO))


def _context(body):
    """Only carry a subject through adjacent observations, never an old request or a private turn."""
    text = body.question
    if re.search(r"字幕|扫描|匹配|投屏|进度|智能辅助|直播|新问题|换个话题", text):
        return text
    for turn in reversed(body.history):
        if not _FOLLOWUP.search(text) or len(text) > 80:
            break
        if contains_private_text(turn.question) or contains_private_text(turn.answer):
            break
        text = turn.question + " " + text
    return text


def _playback(text):
    if "投屏" in text or "dlna" in text:
        if _PICTURE.search(text) or _AUDIO.search(text) or "字幕" in text:
            return Advice("casting-app", "内置投屏由电视解码，手机能播也可能在电视上黑屏或无声。先用同一部片在电视 App 里试播。"
                          "若 App 正常，可改选“jzmedia-tv App”接收。你现在用的是电视内置投屏还是 App？")
        return Advice("casting", "先确认手机、服务器和电视在可互通的局域网。内置投屏由服务器搜索，电视要开启 DLNA 视频接收。"
                      "用 jzmedia-tv App 时，让它连接同一服务器并保持前台。投屏面板里选的是哪种接收方式？")
    if "字幕" in text:
        if "黑屏" in text:
            return Advice("subtitle-issues", "先关字幕，再进全屏。画面恢复的话，若用的是内嵌或外挂 ASS/SSA，可在“字幕调整”试试“兼容模式（使用简化字幕）”。"
                          "临时加载的 ASS 可以换成 SRT 或 VTT。关字幕后还有黑屏吗？")
        if re.search(r"不同步|对不上|快|慢|提前|早了|晚了|延迟|滞后|偏移", text):
            return Advice("subtitle-timing", "打开播放器齿轮里的“字幕调整”。字幕慢了就往负值调，让它提前，快了就往正值调，让它晚出现，"
                          "每次调 0.5 秒。再跳到较靠后的一段对白核对。始终差同样的时间，还是越往后偏差越大？")
        if re.search(r"不显|不出|没显示|无法显示|没有字幕|没字幕|没了|找不到|不见|加载失败|没识别|不识别", text):
            return Advice("subtitles", "先看底栏“字幕与音轨”里有没有这条字幕。有的话选中试播，没有的话用“加载字幕文件”临时试一下。"
                          "能临时加载却找不到外挂时，检查是否与正片同名并放在旁边。长期外挂文本支持 SRT、ASS、SSA，VTT 只能临时加载。你能在列表里看到它吗？")
    if _AUDIO.search(text):
        return Advice("audio", "先确认设备和播放器都没静音。若有多条音轨，在“字幕与音轨”换一条。"
                      "换轨后有声，问题可能在原音轨或解码兼容性。用另一个播放器放同一个文件有声音吗？")
    if _PICTURE.search(text):
        if "电视" in text and "app" in text:
            return Advice("picture", "电视 App 播放本地影片失败，可以试“兼容播放”或换一个版本。再用网页播放同一版本，"
                          "如果网页能播，优先排查电视端的解码兼容性。电视上有具体的错误提示吗？")
        return Advice("picture", "先用同一设备播放另一部本地影片。只有这部失败时，可能与格式或解码有关，网页端可在齿轮里试 720p 或换个浏览器对比。"
                      "如果每部都失败，先确认媒体库连接是否正常。换一部片能正常播吗？")
    if _VIDEO.search(text):
        if re.search(r"720p.{0,6}(?:不卡|流畅|好了|正常)", text):
            return Advice("quality", "降到 720p 后流畅，说明问题可能跟原画所需的带宽或解码能力有关。切档也可能改变播放方式，"
                          "还不能单凭这一点判断是网络问题。两档的“播放信息”里，播放方式一样吗？")
        if re.search(r"720p.{0,6}(?:还是卡|也卡|仍然卡|没用)", text):
            return Advice("buffering", "降画质后仍然卡，下一步对比同一时间点在另一台设备上的表现。"
                          "如果两个设备都卡在同一处，优先检查文件或服务器读取。若只有这一台卡，可以换浏览器试试。")
        if re.search(r"direct stream|仅音频转码|仅换容器", text):
            return Advice("quality", "Direct Stream 保留原视频，只换封装或转换音频。先用 1 倍速试播，再对比同一设备播放较低码率的版本。"
                          "如果只有高码率的版本卡，优先看网络吞吐和设备解码。换个版本也会卡吗？")
        if re.search(r"direct play|直放|直接播放|原文件直发", text):
            return Advice("buffering", "直放时服务器没有重编视频。先在同一网络用另一台设备播同一版本。"
                          "若只有原设备卡，优先检查它的解码能力。若两台都卡，再对比低码率影片，排查网络或存储读取。另一台设备也卡吗？")
        if re.search(r"视频转码|软件转码|硬件转码|视频重编", text):
            return Advice("quality", "视频转码需要服务器实时处理画面。先恢复 1 倍速，在齿轮里选 720p，播放同一段。"
                          "如果顺畅了，可能是原先的转码负载或传输压力较高。切到 720p 后还会卡吗？")
        if re.search(r"所有|每部|全部|都卡", text):
            return Advice("buffering", "多部影片都卡，可以先排查共用的网络和存储。用另一台设备在同一网络播放同一段，"
                          "再对比本地硬盘和远程库里的影片。如果只有远程库卡，优先检查远程读取。换设备也会卡吗？")
        if re.search(r"只有这|就这|仅这|只有一部", text):
            return Advice("details", "其他影片正常，先比较这部片和正常影片的编码与分辨率。打开详情的“影片资料 → 影片信息”查看当前版本。"
                          "如果有多个版本，试播同一段。是每次卡在同一个时间点，还是随机卡顿？")
        return Advice("buffering", "先用 1 倍速播放同一段，再打开网页播放器齿轮里的“更多选项 → 播放信息”。"
                      "直放时主要看网络和设备解码，视频转码时还要看服务器能否及时处理画面。这里显示的是 Direct Play、Direct Stream 还是视频转码？")
    if re.search(r"播放信息|播放方式|怎么看.{0,6}转码", text):
        return Advice("quality", "在网页播放器右上角点齿轮，展开“更多选项 → 播放信息”。可以看到实际输出分辨率、播放方式和原因。"
                      "Direct Play 是原文件直放，Direct Stream 保留视频画面，显示“视频转码中”时服务器正在重编画面。")
    if re.search(r"转码|direct play|direct stream|直放", text):
        return Advice("quality", "直放（Direct Play）把原文件交给设备播放。Direct Stream 保留视频画面，可能换封装或转换音频。"
                      "视频转码则由服务器重新编码画面，能适配设备或降低码率，也更消耗算力。选“原画”只保留分辨率，仍可能需要转码。")
    if re.search(r"4k|1080p|码率|分辨率", text) and re.search(r"区别|清晰|什么是|一样|越高|更好|模糊", text):
        return Advice("quality", "分辨率表示画面有多少像素，码率表示每秒传输多少数据。4K 的像素比 1080p 多，但片源质量、压缩方式和码率也影响细节。"
                      "比较时用同一段运动画面，看细节和卡顿情况。网页播放器里可打开“更多选项 → 播放信息”核对实际输出。")
    return None


def _library(text):
    if re.search(r"同一部|同一电影|同一个电影", text) and re.search(r"重复|两[次个条]|多个|两个版本", text):
        return Advice("versions", "电影要在同一个视频库里，并且绑定同一个非空的 TMDB ID，才会合并显示为多个版本。"
                      "先看两条记录所属的视频库，再对照匹配资料。文件同名并不足以合并。")
    if re.search(r"没(?:有)?海报|海报.{0,4}(?:空白|没有|不[显出]|加载不出|加载失败)", text):
        return Advice("rematch", "先核对片名和简介。若资料正确，先刷新页面，让服务尝试补回海报缓存，一分钟后再试。"
                      "如果大量影片都缺图，再检查图片来源和网络。只有海报缺失时无需重新匹配。")
    if re.search(r"分错季|季号.{0,5}(?:错|不对)|归错季", text):
        return Advice("season", "整季分错时，在剧详情打开“更多操作 → 归属与季号”，选中对应目录，核对目标剧集和季号后先预览。"
                      "保存归属不会移动视频。如果只错了一集，到集详情用“修正集号匹配”。")
    if re.search(r"匹配(?:不[上到]|失败)|未匹配|(?:无法|不能)刮削|刮削(?:不[上到出]|失败)", text):
        if re.search(r"整批|全部|很多部|所有", text):
            return Advice("matching", "整批匹配失败，先核对“设置 → 匹配规则”里选中的视频库和来源。展开“测试当前视频库匹配”，"
                          "用片名点“测试已保存规则”。留意实际返回的来源和错误，空结果本身不能证明连接正常。")
        return Advice("unmatched", "如果已经能看到条目，说明扫描找到了文件。先核对文件名里的片名和年份，再看待匹配清单。"
                      "只有一部没匹配时可在详情点“匹配资料”。很多部一起失败时先检查匹配来源的连接。是单部还是整批？")
    if re.search(r"错配|(?:匹配|片名|海报|刮削|资料).{0,4}(?:错了?|不对)", text):
        return Advice("rematch", "先核对详情里的片名、年份和简介。若整部作品认错了，在“更多操作”里重新匹配，按年份和来源核对候选。"
                      "如果只有海报不对，先刷新并检查图片来源。简介和实际内容对得上吗？")
    if re.search(r"扫[描不]|入库|媒体库|视频库|片库|电影|影片|剧集|片墙|海报墙", text) and _MISSING.search(text):
        if re.search(r"(?:片墙|海报墙|列表).{0,5}(?:看不到|没有|找不到)| 看不到", text):
            return Advice("scan", "片墙也没有，先从文件发现这一步查。确认服务器能看到文件、视频库类型和子目录正确，再核对“扫描与整理”的任务摘要。"
                          "如果文件已发现但没有资料，去“核对匹配”看待处理条目。")
        if re.search(r"(?:片墙|海报墙|列表).{0,5}(?:能看|有|能找)|能看到.{0,5}搜不到| 能看到", text):
            return Advice("search-index", "片墙有这部片，说明文件已经入库。先清空筛选，用详情中的片名搜索。"
                          "仍搜不到时再请管理员检查“资料维护”里的搜索索引。重建会影响全库。")
        return Advice("missing", "先核对顶栏的媒体库，清空搜索词和筛选。若片墙也没有，检查对应视频库是否启用、目录是否可读，"
                      "再到“设置 → 扫描与整理”查看扫描结果。清空筛选后，片墙能看到这部片吗？")
    return None


def _online_followup(summary):
    # Treat the previous turn like any other user-supplied clue. Never restore
    # a proposal or start a check based on chat history.
    if "已停用" in summary:
        return Advice("online", "上次提示来源或功能已停用。先在“设置 → 在线视频源”核对在线点播总开关和对应来源是否启用。")
    if "设备解码失败" in summary:
        return Advice("online-source-diagnosis", "上次服务器读到了媒体样本，但设备解码失败。先用另一台设备试同一集、同一线路。"
                      "如果能播，原设备可以换一个编码不同的版本。在线点播不会自动切到服务器转码。")
    if "候选接口" in summary or "临时直连" in summary:
        return Advice("online-source-diagnosis", "上次检测找到了一种可用的替代方案。单次测试成功还不能证明能持续播放。"
                      "如果想采用，先从原节目重新诊断，核对新方案的作用范围，确认保存后再播放同一集。")
    if "目录可读" in summary and "尚未确认" in summary:
        return Advice("online-source-diagnosis", "上次只验证了目录。能搜到节目，还不能确定视频线路能用。"
                      "请从出问题的分集详情或播放器点“问小映”，问“为什么这集播不了？”，这样才能检查对应线路。")
    return Advice("online-source-diagnosis", "先在原设备重新打开这集，换一条线路对比。如果只有这条线路失败，"
                  "从该分集打开小映重新诊断，核对目录、节目详情和媒体样本分别在哪一步出错。")


def advise(body, *, online=False):
    text = _context(body).casefold()
    if re.search(r"智能辅助|智能搜索|模型|(?<![a-z])ai(?![a-z])|本地回答", text) and re.search(r"本地回答|超时|失败|连不上|不可用|用不了|限额|额度|没反应|429|401", text):
        return Advice("ai-check", "先确认在普通模式下使用。到“设置 → 智能辅助”检查是否已启用并保存，再点“测试已保存连接”。"
                      "认证失败时核对模型权限和密钥，超时先检查服务器能否连到模型服务。测试也会计入每日限额。页面上显示哪类提示？请不要贴密钥。")
    if re.search(r"tmdb|在线资料", text) and re.search(r"连不上|超时|连接失败|无法连接", text):
        return Advice("tmdb", "先到“设置 → 在线资料服务”测试 TMDB 连接。连接失败时核对凭据和服务器网络。"
                      "连接通过但图片不显示时，单独检查海报下载。是连接测试报错，还是只有海报加载失败？")
    if "直播" in text or (getattr(body, "section", "") == "sec-live" and not re.search(r"本地|在线|投屏", text)):
        if _VIDEO.search(text) or _PICTURE.search(text) or _AUDIO.search(text):
            return Advice("live-playback", "先在“画质与线路”里换同一频道的另一条线路。只有一条出问题时，可能是该线路不稳定。"
                          "多个频道都异常时，再检查直播订阅和网络。换到其他频道也会这样吗？")
        return None
    if re.search(r"挂载|共享|smb|nfs|媒体目录|存储|媒体库", text) and re.search(r"不可用|断开|离线|连不上|核对媒体目录|失败|中断", text):
        return Advice("storage", "先确认媒体盘和原挂载仍可访问，再核对服务器能看到的目录和视频库子目录。"
                      "连接中断时先恢复原连接，暂时别删库或确认换目录。是整库都打不开，还是只有一个子目录异常？")
    streaming = re.search(r"在线(?!资料)|点播源|视频源", text) or (online and not re.search(r"本地|片库|投屏|直放|转码", text))
    if re.search(r"进度|续播|断点|继续观看", text) and re.search(r"不[见对准]|没|不同步|不保存|丢|消失|从头|重头|找不到", text):
        if streaming:
            return Advice("online-progress", "在线进度按设备、观看模式和线路区分，换浏览器也可能看不到原来的记录。"
                          "先在原设备打开“我的记录 → 继续观看”，再核对当时的线路和分集。上次和这次用的是同一设备吗？")
        return Advice("version-progress", "文件管理中的预览不保存进度。正常观看时先确认打开的是同一版本，各文件的断点独立。"
                      "接近片尾被标为已看完后，也不会再出现在“继续观看”。上次从详情播放，还是从文件管理预览的？")
    if streaming:
        if body.history and body.history[-1].question == "在线播放遇到问题。" and text != body.question.casefold():
            return _online_followup(body.history[-1].answer)
        if _VIDEO.search(text) or _PICTURE.search(text) or _AUDIO.search(text):
            return Advice("online-source-diagnosis", "目录可读也可能有个别线路无法播放。先在详情换同一集的另一条线路，再换设备对比。"
                          "如果只有一台设备失败，可能是解码兼容性。要核对具体线路，可从出问题的分集重新问小映。换线路后能播放吗？")
        return None
    return _playback(text) or _library(text)
