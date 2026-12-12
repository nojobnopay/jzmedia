"""Administrator-managed public links. These never enter the HLS client."""
import hashlib
import json
import re
import time
import unicodedata
from urllib.parse import parse_qsl, unquote, urlsplit

from . import LiveError, catalog, domestic

MAX_PAGES = 64
_KEY = "live_official_pages"
_LOCAL = (".local", ".localhost", ".internal", ".home", ".lan", ".arpa",
          ".localdomain", ".invalid", ".onion", ".test", ".example")
_MEDIA = re.compile(r"\.(?:m3u8?|ts|mp4|mpd|flv|mkv|aac|mp3|mov)/?$", re.I)
_PRIVATE = re.compile(r"auth|token|password|secret|session|cookie|ticket|signature|^(?:sig|pass|key|apikey)$", re.I)


def validated(name, url):
    """Validate syntax without contacting a website, even during backup preview."""
    if not isinstance(name, str) or not isinstance(url, str):
        raise LiveError("live_page", "请填写台名和官网地址")
    name = unicodedata.normalize("NFKC", name.strip())
    if not 1 <= len(name) <= 60 or catalog._UNSAFE.search(name) or any(unicodedata.category(c) == "Cf" for c in name):
        raise LiveError("live_page_name", "请填写不含网址和控制字符的台名，最多 60 个字符")
    try:
        parts = urlsplit(url)
        canonical, host = catalog.public_url(url)
        decoded = unquote(parts.path + "?" + parts.query, errors="strict")
        if (any(unicodedata.category(c) == "Cc" for c in decoded)
                or parts.scheme != "https" or not parts.netloc.isascii() or parts.port not in (None, 443)
                or len(canonical) > 4096 or len(url) > 4096 or host.endswith(_LOCAL)
                or not re.search(r"\.(?:[a-z]{2,63}|xn--[a-z0-9-]+)$", host)
                or _MEDIA.search(unquote(parts.path)) or re.search(r"%(?![0-9a-fA-F]{2})", url)
                or any(_PRIVATE.search(re.sub(r"[^a-z0-9]", "", key.lower()))
                       for key, _ in parse_qsl(parts.query, keep_blank_values=True))):
            raise ValueError
    except ValueError:
        raise LiveError("live_page_url", "请填写使用公网域名的 HTTPS 官网网页，不含账号、令牌或直播流地址") from None
    return name, canonical


def _page(name, url):
    # Content-derived IDs prevent stale edits/deletes after another admin's change.
    key = hashlib.sha256((name + "\n" + url).encode()).hexdigest()[:32]
    default = next((p for p in domestic.OFFICIAL_PAGES if p["url"] == url and p["name"] == name), None)
    return {"id": key, "name": name, "url": url, "custom": default is None,
            "aliases": default["aliases"] if default else []}


def modified(db):
    return db.execute("SELECT 1 FROM app_settings WHERE key=?", (_KEY,)).fetchone() is not None


def listing(db):
    row = db.execute("SELECT value FROM app_settings WHERE key=?", (_KEY,)).fetchone()
    items = json.loads(row[0]) if row else domestic.OFFICIAL_PAGES
    return [_page(item["name"], item["url"]) for item in items]


def replace(db, items):
    if len(items) > MAX_PAGES:
        raise LiveError("live_page_limit", "官网直播最多保留 64 个入口")
    entries = []
    names, urls = set(), set()
    for item in items:
        name, url = validated(item["name"], item["url"])
        if name.casefold() in names or url in urls:
            raise LiveError("live_page_duplicate", "台名或官网地址已存在", 409)
        names.add(name.casefold())
        urls.add(url)
        entries.append({"name": name, "url": url})
    if entries == [{"name": p["name"], "url": p["url"]} for p in domestic.OFFICIAL_PAGES]:
        reset(db)
        return
    db.execute("""INSERT INTO app_settings(key,value,updated_at) VALUES(?,?,?)
        ON CONFLICT(key) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at""",
               (_KEY, json.dumps(entries, ensure_ascii=False), int(time.time())))


def add(db, name, url):
    replace(db, [*listing(db), {"name": name, "url": url}])


def change(db, page_id, item):
    items = listing(db)
    for i, current in enumerate(items):
        if current["id"] == page_id:
            if item is None:
                del items[i]
            else:
                items[i] = item
            replace(db, items)
            return
    raise LiveError("live_page_changed", "官网入口已变化，请刷新后重试", 409)


def reset(db):
    db.execute("DELETE FROM app_settings WHERE key=?", (_KEY,))
