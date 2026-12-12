"""Portable, password-protected live configuration. No playback state or device keys."""

import base64
from contextlib import contextmanager
import hashlib
import json
import re
import secrets
import threading
import time
from typing import Annotated, Literal
import uuid

from pydantic import BaseModel, ConfigDict, Field, ValidationError

from .. import secrets as credentials
from ..store.online_state import _scope
from . import LiveError, catalog, domestic, pages, storage


MAX_BYTES = 64 * 1024 * 1024
_PREFIX = "JZMEDIA-LIVE-1."
_slots = threading.BoundedSemaphore(1)
_lock = threading.Lock()
_tickets = {}
_Hosts = Annotated[list[Annotated[str, Field(min_length=1, max_length=253)]],
                   Field(max_length=catalog.MAX_HOSTS, fail_fast=True)]


class _Model(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, hide_input_in_errors=True)


class _Line(_Model):
    channel_id: str = Field(max_length=32)
    name: str = Field(min_length=1, max_length=128)
    group: Literal["央视", "卫视", "地方台"]
    aliases: list[Annotated[str, Field(max_length=128)]] = Field(max_length=16, fail_fast=True)
    order: int = Field(ge=0, le=900)
    height: int | None = Field(ge=0, le=9999)
    url: str = Field(max_length=8192, repr=False)

    def entry(self, community):
        # Hashes for local stations contain original M3U attributes which aren't
        # stored. Preserve these IDs while reapplying URL and content restrictions.
        checked = catalog._entry("#EXTINF:-1," + self.name, self.url, community)
        if re.fullmatch("ch_[a-f0-9]{24}", self.channel_id):
            if (self.group, self.order) not in {("卫视", 500), ("地方台", 900)}:
                raise ValueError
        elif (self.channel_id, self.name, self.group, self.order) != (
                checked.channel_id, checked.name, checked.group, checked.order):
            raise ValueError
        if community and self.group == "地方台" and checked.host not in catalog.BUILTIN_HOSTS:
            raise ValueError
        if any(catalog._UNSAFE.search(alias) for alias in self.aliases):
            raise ValueError
        return catalog.Entry(self.channel_id, self.name, self.group, tuple(self.aliases),
                             self.order, checked.host, self.height, checked.url)


class _Source(_Model):
    id: str = Field(pattern="^src_[a-f0-9]{32}$")
    name: str = Field(min_length=1, max_length=60)
    kind: Literal["builtin", "file", "url"]
    enabled: bool
    address: str = Field(max_length=4096, repr=False)
    hosts: _Hosts
    pending: _Hosts
    lines: list[_Line] = Field(max_length=catalog.MAX_LINES, fail_fast=True, repr=False)

    def playlist(self):
        community = self.id == catalog.BUILTIN_ID
        bundled = self.id in {catalog.DOMESTIC_ID, catalog.REGIONAL_ID}
        if ((self.id in catalog.DIRECTORIES) != (self.kind == "builtin") or self.name.strip() != self.name
                or "://" in self.name or bool(self.address) != (self.kind == "url" or community)
                or community and self.address != catalog.BUILTIN_URL):
            raise ValueError
        if self.address:
            catalog.public_url(self.address)
        for host in self.hosts + self.pending:
            authority = f"[{host}]" if ":" in host else host
            if catalog.public_url(f"https://{authority}/")[1] != host:
                raise ValueError
        if set(self.hosts).intersection(self.pending):
            raise ValueError
        if bundled:
            if self.lines:
                raise ValueError
            # Never substitute archived media URLs for the receiving release's
            # bundled stations. Newly added domains still need separate consent.
            return domestic.playlist() if self.id == catalog.DOMESTIC_ID else domestic.regional_playlist()
        entries = [line.entry(community) for line in self.lines]
        result = catalog.Catalogue(entries, 0)
        if (not entries or len({e.url for e in entries}) != len(entries)
                or len(result.hosts) > catalog.MAX_HOSTS):
            raise ValueError
        return result


class _Page(_Model):
    name: str = Field(min_length=1, max_length=60)
    url: str = Field(min_length=1, max_length=4096)


class _Archive(_Model):
    enabled: bool
    sources: list[_Source] = Field(max_length=catalog.MAX_SOURCES, fail_fast=True)
    pages: Annotated[list[_Page], Field(max_length=pages.MAX_PAGES, fail_fast=True)] | None


def _access(db, access):
    # Recheck the management lease in the transaction, after any KDF delay.
    owner, _, _ = _scope(db, access)
    row = db.execute("SELECT password_hash<>'' AND management_until<=? FROM protection_settings "
                     "JOIN viewing_sessions ON token_hash=? WHERE protection_settings.id=1",
                     (time.time(), owner)).fetchone()
    if not row or row[0]:
        raise LiveError("viewing_locked", "请先解锁管理权限", 403)


@contextmanager
def _exclusive():
    if not _slots.acquire(blocking=False):
        raise LiveError("live_backup_busy", "正在处理另一份直播备份，请稍后重试", 429)
    try:
        yield
    finally:
        _slots.release()


def _cipher(password, salt):
    from cryptography.fernet import Fernet

    if not 8 <= len(password) <= 128 or not password.strip():
        raise LiveError("live_backup_password", "请设置 8 到 128 位备份密码")
    key = hashlib.pbkdf2_hmac("sha256", password.encode(), _PREFIX.encode() + salt, 600_000, dklen=32)
    return Fernet(base64.urlsafe_b64encode(key))


def _encode(password, archive):
    salt = secrets.token_bytes(16)
    payload = archive.model_dump_json().encode()
    if len(payload) > MAX_BYTES * 3 // 4 - 128:
        raise LiveError("live_backup_size", "加密后的直播备份超过 64 MiB，请精简来源")
    encrypted = _cipher(password, salt).encrypt(payload)
    return _PREFIX + salt.hex() + "." + encrypted.decode("ascii")


def _decode(password, content):
    from cryptography.fernet import InvalidToken

    try:
        if len(content) > MAX_BYTES or not content.startswith(_PREFIX):
            raise ValueError
        salt, token = content[len(_PREFIX):].split(".", 1)
        if not re.fullmatch("[0-9a-f]{32}", salt):
            raise ValueError
        raw = base64.b64decode(token, altchars=b"-_", validate=True)
        if base64.urlsafe_b64encode(raw).decode("ascii") != token:
            raise ValueError
        del raw
        payload = _cipher(password, bytes.fromhex(salt)).decrypt(token)
        return _Archive.model_validate_json(payload)
    except (InvalidToken, ValueError):
        raise LiveError("live_backup_invalid", "备份密码错误、文件损坏或版本不受支持") from None


def _snapshot(db):
    sources = []
    for row in db.execute("SELECT * FROM live_sources ORDER BY rowid"):
        lines = []
        if row["id"] not in {catalog.DOMESTIC_ID, catalog.REGIONAL_ID}:
            for item in db.execute("""SELECT l.channel_id,l.address,l.height,c.name,c.category,c.aliases,c.sort_order
                    FROM live_lines l JOIN live_channels c ON c.id=l.channel_id
                    WHERE l.source_id=? ORDER BY l.ordinal""", (row["id"],)):
                lines.append(_Line(channel_id=item["channel_id"], name=item["name"], group=item["category"],
                                   aliases=json.loads(item["aliases"]), order=item["sort_order"], height=item["height"],
                                   url=credentials.decrypt_str(item["address"])))
        sources.append(_Source(id=row["id"], kind=row["kind"], name=row["name"], enabled=bool(row["enabled"]),
                               address=credentials.decrypt_str(row["address"]), hosts=json.loads(row["hosts"]),
                               pending=json.loads(row["pending"]), lines=lines))
    custom = ([_Page(name=p["name"], url=p["url"]) for p in pages.listing(db)] if pages.modified(db) else None)
    return _Archive(enabled=storage.enabled(db), sources=sources, pages=custom)


def export(access, password):
    with _exclusive():
        try:
            with storage.connection() as db:
                _access(db, access)
                archive = _snapshot(db)
            return _encode(password, archive)
        except ValidationError:
            raise LiveError("live_backup_export", "直播配置不完整，请先检查来源") from None


def _source_plan(db, incoming, existing):
    ids = {row["id"] for row in existing}
    # Separate direct streams often share a name so that HD and 4K appear
    # under one station. A name conflicts only with the receiving installation.
    existing_names = {row["name"].casefold() for row in existing}
    subscriptions = {catalog.public_url(credentials.decrypt_str(row["address"]))[0]
                     for row in existing if row["address"]}
    files = set()
    if any(source.kind == "file" for source in incoming):
        for row in existing:
            if row["kind"] == "file":
                files.add(frozenset(credentials.decrypt_str(line[0]) for line in db.execute(
                    "SELECT address FROM live_lines WHERE source_id=?", (row["id"],))))
    results, inserts = [], []
    for source in incoming:
        playlist = source.playlist()
        pending = (set(source.pending) | playlist.hosts) - set(source.hosts)
        if len(pending) > catalog.MAX_HOSTS:
            raise ValueError
        hosts = set(source.hosts)
        if source.address:
            address, subscription_host = catalog.public_url(source.address)
            hosts.add(subscription_host)
        urls = frozenset(line.url for line in playlist.entries)
        reason = ""
        if source.id in ids or source.name.casefold() in existing_names:
            reason = "同名来源或目录已存在"
        elif source.address and address in subscriptions:
            reason = "订阅地址已存在"
        elif source.kind == "file" and urls in files:
            reason = "相同线路已导入"
        elif len(ids) >= catalog.MAX_SOURCES:
            reason = f"已达到 {catalog.MAX_SOURCES} 个来源上限"
        else:
            ids.add(source.id)
            if source.kind == "file":
                files.add(urls)
            if source.address:
                subscriptions.add(address)
            inserts.append((source, playlist, sorted(pending)))
        results.append(dict(name=source.name, kind=source.kind, enabled=source.enabled,
                            count=len({entry.channel_id for entry in playlist.entries}),
                            hosts=sorted(hosts), pending_hosts=sorted(pending), skipped=bool(reason), reason=reason))
    return results, inserts


def _plan(db, archive):
    existing = db.execute("SELECT id,name,address,kind FROM live_sources").fetchall()
    fresh = (not existing and not pages.modified(db)
             and not db.execute("SELECT 1 FROM app_settings WHERE key='live_enabled'").fetchone())
    replace_pages = fresh and archive.pages is not None
    current = [] if replace_pages else pages.listing(db)
    shown = []
    for item in archive.pages or []:
        name, url = pages.validated(item.name, item.url)
        reason = ""
        if any(p["name"].casefold() == name.casefold() or p["url"] == url for p in current):
            reason = "同名入口或官网地址已存在"
        elif len(current) >= pages.MAX_PAGES:
            reason = "已达到官网入口上限"
        else:
            current.append({"name": name, "url": url})
        shown.append(dict(name=name, url=url, skipped=bool(reason), reason=reason))
    sources, inserts = _source_plan(db, archive.sources, existing)
    active = archive.enabled if fresh else storage.enabled(db)
    return dict(enabled=active, enable_changed=active != storage.enabled(db),
                sources=sources, pages=shown, replace_pages=replace_pages), inserts


def clear_tickets(*, expired_only=False):
    with _lock:
        for ticket, record in list(_tickets.items()):
            if not expired_only or record[0] <= time.monotonic():
                del _tickets[ticket]


def preview(access, password, content):
    with _exclusive():
        archive = _decode(password, content)
        try:
            with storage.connection() as db:
                _access(db, access)
                result, _ = _plan(db, archive)
        except ValueError:
            raise LiveError("live_backup_invalid", "备份中有无效的直播来源、频道或主机") from None
        # Retain only validated settings, never the password or portable key.
        ticket = secrets.token_urlsafe(32)
        clear_tickets(expired_only=True)
        with _lock:
            while len(_tickets) >= 4 or sum(r[2] for r in _tickets.values()) + len(content) > MAX_BYTES:
                del _tickets[next(iter(_tickets))]
            _tickets[ticket] = (time.monotonic() + 300, access, len(content), archive, result)
        return dict(result, ticket=ticket)


def confirm(access, ticket):
    with _exclusive(), storage.connection(True) as db:
        _access(db, access)
        with _lock:
            record = _tickets.get(ticket)
            if not record or access != record[1] or record[0] <= time.monotonic():
                raise LiveError("live_preview_expired", "恢复预览已失效，请重新预览", 409)
            del _tickets[ticket]
        # Recalculate under the write lock. Never silently apply entries the
        # user saw as skipped or change the proposed master switch.
        result, inserts = _plan(db, record[3])
        if result != record[4]:
            raise LiveError("live_backup_changed", "直播配置已变化，请重新预览", 409)
        for source, playlist, pending in inserts:
            sid = source.id if source.kind == "builtin" else "src_" + uuid.uuid4().hex
            storage.publish(sid, source.name, source.kind, source.address, playlist, db=db, preserve_channels=True)
            db.execute("UPDATE live_sources SET enabled=?,hosts=?,pending=? WHERE id=?",
                       (source.enabled, json.dumps(source.hosts), json.dumps(pending), sid))
        adding = [item for item in result["pages"] if not item["skipped"]]
        if result["replace_pages"]:
            pages.replace(db, adding)
        else:
            for page in adding:
                pages.add(db, page["name"], page["url"])
        if result["enable_changed"]:
            storage.set_enabled(db, result["enabled"])
        return dict(added_sources=len(inserts), added_pages=len(adding),
                    skipped=len(result["sources"]) + len(result["pages"]) - len(inserts) - len(adding))
