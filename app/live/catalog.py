"""M3U metadata only. No network, scripts, playlist-supplied headers or artwork."""

from dataclasses import dataclass, field
import hashlib
import ipaddress
import re
import unicodedata
from urllib.parse import urlsplit

from ..network.targets import TargetPolicy, canonical_host, public_address
from . import LiveError


BUILTIN_URL = "https://iptv-org.github.io/iptv/countries/cn.m3u"
BUILTIN_ID = "src_" + hashlib.sha256(BUILTIN_URL.encode()).hexdigest()[:32]
DOMESTIC_ID = "src_" + hashlib.sha256(b"jzmedia/selected-cn/v1").hexdigest()[:32]
REGIONAL_ID = "src_" + hashlib.sha256(b"jzmedia/selected-regional/v1").hexdigest()[:32]
DIRECTORIES = {BUILTIN_ID: "iptv-org", DOMESTIC_ID: "domestic", REGIONAL_ID: "regional"}
MAX_BYTES = 2 * 1024 * 1024
MAX_LINES = 5000
MAX_HOSTS = 128
MAX_SOURCES = 16

# Only the broadcaster hosts reviewed for this directory are enabled initially.
# A change in the community list never silently authorizes a new host.
BUILTIN_HOSTS = frozenset({
    "hlsal-ldvt.qing.mgtv.com", "livepull-tcms.sztv.com.cn", "ali-m-l.cztv.com",
    "splay-qukan.cztv.com", "lsfb.avap.jilintv.cn", "livealone302.iqilu.com", "live.cztv.cc",
})

_CCTV = {
    "1": "综合", "2": "财经", "3": "综艺", "4": "中文国际", "5": "体育",
    "5+": "体育赛事", "6": "电影", "7": "国防军事", "8": "电视剧", "9": "纪录",
    "10": "科教", "11": "戏曲", "12": "社会与法", "13": "新闻", "14": "少儿",
    "15": "音乐", "16": "奥林匹克", "17": "农业农村", "4K": "超高清", "8K": "超高清",
}
_CCTV_NAMES = {name: number for number, name in _CCTV.items() if not number.endswith("K")}
_CCTV_NAMES.update({"一套": "1", "十三套": "13", "纪录片": "9"})
_PROVINCES = (
    ("湖南", "Hunan"), ("浙江", "Zhejiang"), ("江苏", "Jiangsu"), ("东方", "Dragon"),
    ("北京", "Beijing"), ("广东", "Guangdong"), ("深圳", "Shenzhen"), ("山东", "Shandong"),
    ("安徽", "Anhui"), ("天津", "Tianjin"), ("湖北", "Hubei"), ("河南", "Henan"),
    ("重庆", "Chongqing"), ("四川", "Sichuan"), ("江西", "Jiangxi"), ("辽宁", "Liaoning"),
    ("吉林", "Jilin"), ("黑龙江", "Heilongjiang"), ("福建东南", "Southeast"),
    ("河北", "Hebei"), ("山西", "Shanxi"), ("陕西", "Shaanxi"), ("云南", "Yunnan"),
    ("贵州", "Guizhou"), ("广西", "Guangxi"), ("内蒙古", "InnerMongolia"),
    ("宁夏", "Ningxia"), ("甘肃", "Gansu"), ("新疆", "Xinjiang"), ("西藏", "Tibet"),
    ("海南", "Hainan"), ("青海", "Qinghai"), ("兵团", "Bingtuan"), ("延边", "Yanbian"),
)
_LOCAL = {
    "zhejianginternationalchannel": "浙江国际", "qianjiangchannel": "浙江钱江都市",
    "zhejiangchildrenschannel": "浙江少儿", "zhejiangeconomicchannel": "浙江经济生活",
    "zhejiangeducationtechnologychannel": "浙江教科影视", "zhejiangminshengleisure": "浙江民生休闲",
    "jilincitychannel": "吉林都市", "jilinlifestylechannel": "吉林生活", "jilinmoviechannel": "吉林影视",
    "jilinruralchannel": "吉林乡村", "tonghuatv": "通化电视台", "chuzhounewschannel": "滁州新闻",
    "chuzhoupublicchannel": "滁州公共", "chuzhouscienceeducationchannel": "滁州科教",
    "shandongtvagriculturalsciencechannel": "山东农科", "shandongtvchildrenschannel": "山东少儿",
    "shandongtvlifechannel": "山东生活", "shandongtvqiluchannel": "山东齐鲁",
    "shandongtvsportschannel": "山东体育", "shandongtvvarietychannel": "山东综艺",
}
_CLEAN = re.compile(r"[\s_\-·]+")
_ATTR = re.compile(r'([\w-]+)\s*=\s*"([^"]*)"')
_UNSAFE = re.compile(r"[\x00-\x1f\x7f-\x9f\ud800-\udfff<>]|://")
_BAD_FILE = re.compile(r"\.(?:mp4|mkv|flv|avi|ts|mpd|html?|mov|aac|mp3)$", re.I)


@dataclass(frozen=True)
class Entry:
    channel_id: str
    name: str
    group: str
    aliases: tuple[str, ...]
    order: int
    host: str
    height: int | None
    url: str = field(repr=False)


@dataclass(frozen=True)
class Catalogue:
    entries: list[Entry]
    skipped: int

    @property
    def hosts(self):
        return {entry.host for entry in self.entries}


def public_url(url):
    """Check syntax here. The transport validates and pins all DNS answers at use."""
    host = canonical_host(urlsplit(url).hostname)
    try:
        ipaddress.ip_address(host)
    except ValueError:
        pass
    else:
        public_address(host)
    return TargetPolicy(BUILTIN_ID, [host])._canonical_url(url)[0], host


def _identity(title, attributes):
    raw_id = attributes.get("tvg-id", "").partition("@")[0].lower()
    station = raw_id.removesuffix(".cn")
    base = re.sub(r"\s*(?:\[(?:geo-blocked|not 24/7)\]|\(\d{3,4}[pi]\))", "", title, flags=re.I)
    base = re.sub(r"\s*(?:超高清|高清|标清|[FU]?HD|SD|\d{3,4}[pi])$", "", base, flags=re.I).strip()
    compact = _CLEAN.sub("", base).lower()
    if not compact or len(compact) > 96:
        raise ValueError
    aliases = {base}
    for label in (station, compact):
        prefix = re.fullmatch(r"(?:cctv|央视|中央(?:电视台)?)(.+?)(?:频道)?", label)
        if prefix and prefix[1] in _CCTV_NAMES:
            label = "cctv" + _CCTV_NAMES[prefix[1]]
        label = re.sub(r"^((?:cctv|央视|中央)5(?:plus|\+))体育赛事(?:频道)?$", r"\1", label)
        label = re.sub(r"^((?:cctv|央视|中央)[48]k)超高清$", r"\1", label)
        match = re.fullmatch(r"(?:cctv|央视|中央)(\d{1,2})(plus|\+|k|[\u4e00-\u9fff]*)", label)
        if match:
            number, suffix = match.groups()
            number = str(int(number)) + {"plus": "+", "+": "+", "k": "K"}.get(suffix, "")
            if number not in _CCTV:
                continue
            if suffix and suffix[0] >= "\u4e00":
                named = _CCTV_NAMES.get(suffix.removesuffix("频道"))
                if number == "5" and named == "5+":
                    number = "5+"
                elif number != named:
                    continue
            name = f"CCTV-{number} {_CCTV[number]}"
            aliases.update((f"央视{number}", f"中央{number}", f"CCTV{number}", f"CCTV-{number}"))
            if not number.endswith("K"):
                aliases.update((f"央视{_CCTV[number]}", f"中央{_CCTV[number]}"))
            return "cctv_" + number.lower().replace("+", "plus"), name, "央视", aliases, list(_CCTV).index(number)
    for i, (cn, en) in enumerate(_PROVINCES):
        variants = {cn + "卫视", en.lower() + "satellitetv"}
        if cn == "湖南":
            variants.add("hunantv")
        if cn == "东方":
            variants.update(("上海东方卫视", "上海卫视", "dragontv"))
        if cn == "福建东南":
            variants.add("东南卫视")
        if compact in variants or station in variants:
            aliases.update(variants)
            return "sat_" + en.lower(), cn + "卫视", "卫视", aliases, 100 + i
    name = _LOCAL.get(station, base)
    group = "卫视" if "卫视" in name or "卫视" in attributes.get("group-title", "") else "地方台"
    # Respect region variants and independent local stations with similar names.
    key = raw_id if raw_id and not raw_id.isnumeric() else compact + "|" + attributes.get("group-title", "")
    return "ch_" + hashlib.sha256(key.encode()).hexdigest()[:24], name, group, aliases, 500 if group == "卫视" else 900


def _entry(info, url, builtin):
    meta, comma, title = info.partition(",")
    attrs = {k.lower(): v for k, v in _ATTR.findall(meta)}
    title = unicodedata.normalize("NFKC", (title.strip() if comma else "") or attrs.get("tvg-name", "").strip())
    if not title or len(title) > 128 or _UNSAFE.search(title) or len(url) > 8192:
        raise ValueError
    canonical, host = public_url(url)
    if _BAD_FILE.search(urlsplit(canonical).path):
        raise ValueError
    channel_id, name, group, aliases, order = _identity(title, attrs)
    if builtin and group == "地方台" and host not in BUILTIN_HOSTS:
        raise ValueError
    size = re.search(r"\b(\d{3,4})[pi]\b", title, flags=re.I)
    return Entry(channel_id, name, group, tuple(sorted(aliases)), order, host,
                 int(size[1]) if size else None, canonical)


def single(name, url):
    """One media URL, not an M3U document or a remote subscription to fetch."""
    try:
        if not name.strip() or _UNSAFE.search(name) or not url or not isinstance(url, str):
            raise ValueError
        entry = _entry("#EXTINF:-1," + name.strip(), url, False)
        if urlsplit(entry.url).path.lower().endswith(".m3u"):
            raise ValueError
    except ValueError:
        raise LiveError("live_single", "请填写频道名称和公网 HLS 直播地址") from None
    return Catalogue([entry], 0)


def parse(content, *, builtin=False):
    if len(content) > MAX_BYTES:
        raise LiveError("live_size", "频道表不能超过 2 MiB")
    try:
        lines = content.decode("utf-8-sig").splitlines()
    except UnicodeError:
        raise LiveError("live_encoding", "请使用 UTF-8 编码的 M3U 频道表") from None
    if not lines or not re.fullmatch(r"#EXTM3U(?:\s.*)?", lines[0].strip(), re.I):
        raise LiveError("live_format", "请选择带 #EXTM3U 标头的频道表")
    entries, seen, skipped, info = [], set(), 0, None
    for raw in lines[1:]:
        line = raw.strip()
        if line.startswith("#EXT-X-"):
            raise LiveError("live_playlist", "请导入频道列表，单个节目的 HLS 清单无法作为订阅")
        if line.startswith("#EXTINF:"):
            if info is not None:
                skipped += 1
            info = line if len(line) <= 4096 else ""
        elif line and not line.startswith("#"):
            try:
                entry = _entry(info or "", line, builtin)
                if entry.url in seen:
                    raise ValueError
                seen.add(entry.url)
                entries.append(entry)
            except ValueError:
                skipped += 1
            info = None
        if len(entries) + skipped > MAX_LINES:
            raise LiveError("live_capacity", "每个来源最多支持 5000 条线路")
    if not entries:
        raise LiveError("live_empty", "没有可导入的公网 HTTP(S) 直播线路")
    result = Catalogue(entries, skipped + int(info is not None))
    if len(result.hosts) > MAX_HOSTS:
        raise LiveError("live_hosts", "单个来源的媒体主机超过 128 个，请精简后再试")
    return result
