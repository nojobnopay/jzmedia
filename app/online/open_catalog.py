"""Explicitly enabled Blender open movie example; no remote catalogue import."""

from .maccms import Detail, Entry, Line
from .providers import ProviderError


API_BASE_URL = "https://www.bigbuckbunny.org/"
# Only these reviewed files on Blender's host can be returned by the adapter.
MEDIA_URL = "https://video.blender.org/object-storage/web_videos/bf1f3fb5-b119-4f9f-9930-8e20e892b898-360.mp4"
MEDIA_HOST = "video.blender.org"
POSTER_URL = "https://video.blender.org/lazy-static/thumbnails/bf1f3fb5-b119-4f9f-9930-8e20e892b898.jpg"
EXTERNAL_ID = "big-buck-bunny"
TITLE = "Big Buck Bunny"
DESCRIPTION = "Blender Foundation 开放电影（2008），官方发布的原版影片。保留原片尾署名；原项目使用 CC BY 3.0 许可。"
ATTRIBUTION = (("Blender Foundation · Big Buck Bunny 原项目", "https://peach.blender.org/"),
               ("原项目许可说明", "https://peach.blender.org/about/"),
               ("Creative Commons Attribution 3.0", "https://creativecommons.org/licenses/by/3.0/"),
               ("Blender 官方影片发布页", "https://video.blender.org/videos/watch/bf1f3fb5-b119-4f9f-9930-8e20e892b898"))
SUNFLOWER_ID = "big-buck-bunny-sunflower"
_SUNFLOWER_VIDEO = "6402b77c-b61f-4a06-96ca-c8420a2becf4"
_SUNFLOWER_CREDITS = (
    ("Blender Foundation · Big Buck Bunny（2008）", "https://peach.blender.org/"),
    ("Janus B. Kristensen · Sunflower 高帧率版（2013）", "https://bbb3d.renderfarming.net/download.html"),
    ("Creative Commons Attribution 3.0", "https://creativecommons.org/licenses/by/3.0/"),
    ("Blender 官方影片发布页", f"https://video.blender.org/videos/watch/{_SUNFLOWER_VIDEO}"),
)


def _editions(source):
    supported = MEDIA_HOST in source.get("allowed_hosts", ())

    def line(label, url):
        entry = Entry("完整影片", url if supported else "", "mp4" if supported else None,
                      "" if supported else "target_host_not_allowed")
        return Line(label, (entry,))

    # The re-render has a different runtime. Keep the old single-line identity
    # and its progress/cache separate from both equivalent 60 fps encodes.
    yield Detail(EXTERNAL_ID, TITLE, "movie", DESCRIPTION, "2008",
                 (line("Blender 官方原片", MEDIA_URL),), ATTRIBUTION, 596.0, POSTER_URL)
    yield Detail(
        SUNFLOWER_ID, TITLE + " · 60 帧版", "movie",
        "Blender Foundation 原作，Janus B. Kristensen 重新渲染的 Sunflower 版。"
        "可对比 1080p 与 720p 两条 60 帧线路。请保留片尾署名。", "2013",
        tuple(line(f"Blender {height}p · 60 fps",
                   f"https://video.blender.org/object-storage/web_videos/{_SUNFLOWER_VIDEO}-{height}.mp4")
              for height in (1080, 720)),
        _SUNFLOWER_CREDITS, 634.0, f"https://video.blender.org/lazy-static/thumbnails/{_SUNFLOWER_VIDEO}.jpg",
    )


def _ready(source):
    # Old metadata-only configurations may use another URL. They cannot turn
    # this constant catalogue into a general HTTP or remote JSON reader.
    if source.get("api_base_url") != API_BASE_URL:
        raise ProviderError("provider_not_ready")


def search(source, query, page):
    _ready(source)
    needle = (query or "").casefold()
    items = [{"external_id": film.external_id, "title": film.title, "year": film.year, "kind": film.kind,
              "description": film.description, "_poster_url": film.poster_url}
             for film in _editions(source)
             if needle in (film.title + " 大雄兔 兔子 Blender 开放样例 " + film.description).casefold()]
    return {"items": items if page == 1 else [], "page": page, "page_count": int(bool(items)), "total": len(items)}


def detail(source, selected_id):
    _ready(source)
    for film in _editions(source):
        if film.external_id == selected_id:
            return film
    raise ProviderError("provider_not_found")
