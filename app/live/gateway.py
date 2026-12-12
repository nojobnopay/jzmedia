"""Device-owned, revocable live HLS sessions with sliding resource windows.

Only configured server-side lines enter this module. Clients receive opaque
same-origin paths. One live registry shares the online gateway's bounded I/O
implementation, never its VOD sessions, prefetch queue or media cache.
"""

from concurrent.futures import ThreadPoolExecutor
from contextvars import copy_context
from dataclasses import dataclass, field
import re
import secrets
from typing import Callable

from ..network.targets import TargetPolicyError
from ..online import gateway as relay, hls
from ..online.service import PlaybackAccess
from ..online.sessions import OnlineSession, Resource, SessionError, SessionLimits, SessionRegistry


LIMITS = SessionLimits(ttl_seconds=24 * 3600, idle_seconds=90, request_seconds=8,
                       max_session_active=4, max_source_active=6, max_resources=1024,
                       max_global_resources=8192, prefetch_seconds=0)
_SEQUENCE = re.compile(rb"^#EXT-X-MEDIA-SEQUENCE:([0-9]{1,20})\r?$", re.MULTILINE)
_DURATION = re.compile(rb"^#EXT-X-TARGETDURATION:([0-9]{1,20})\r?$", re.MULTILINE)


class LiveGatewayError(relay.GatewayError):
    """An upstream-safe error for live session and permission failures."""


@dataclass(frozen=True)
class _Channel:
    source_id: str
    channel_id: str
    line_id: str


@dataclass(frozen=True)
class _Window:
    revision: int
    current: dict = field(repr=False)
    previous: dict = field(repr=False)
    cursor: int | str | None
    advanced_at: float


@dataclass(eq=False)
class LiveSession(OnlineSession):
    identity: _Channel
    validate: Callable = field(repr=False, kw_only=True)
    windows: dict = field(default_factory=dict, repr=False)
    revision: int = 0
    checked_at: float = 0

    @property
    def access(self):
        return self.context

    @property
    def channel_id(self):
        return self.identity.channel_id

    @property
    def line_id(self):
        return self.identity.line_id

    @property
    def descriptor(self):
        return {"session_id": self.id, "channel_id": self.channel_id, "line_id": self.line_id,
                "transport": "hls", "media_url": f"/api/live/sessions/{self.id}/media"}


class LiveRegistry(SessionRegistry):
    _executor = None

    def submit(self, session, worker):
        # An occupied VOD prefetch queue must not delay a live playlist past
        # its deadline. Admission by the registry precedes every submission.
        with self._lock:
            if not self._live_locked(session):
                raise SessionError("session_closed")
            if self._executor is None:
                self._executor = ThreadPoolExecutor(max_workers=self.limits.max_active, thread_name_prefix="live-bytes")
            self._executor.submit(copy_context().run, worker)

    def shutdown(self):
        self.close_all()
        with self._lock:
            pool, self._executor = self._executor, None
        if pool is not None:
            # Even interrupted transfers must reach their lease-release path.
            pool.shutdown(wait=False)

    def open(self, access, channel, url, client, validate):
        def build(session_id, now, expires_at):
            if not isinstance(access, PlaybackAccess) or not callable(validate):
                raise SessionError("invalid_session_configuration")
            return LiveSession(session_id, channel, "hls", access.owner, client, None, now,
                               now + self.limits.ttl_seconds, expires_at, now, self.limits.idle_seconds,
                               seekable=False, context=access, validate=validate)

        return self._create_remote(client, url, build)

    def _drop_locked(self, session, category="session_closed"):
        session.windows.clear()
        return super()._drop_locked(session, category)

    def checked(self, session):
        try:
            allowed = session.validate(session)
        except Exception:
            allowed = False
        if not allowed:
            try:
                self.close(session.id, session.owner)
            except SessionError:
                pass
            raise LiveGatewayError("live_access_revoked", 403)
        self.check(session)
        session.checked_at = self._clock()
        return session

    def _consume(self, lease, count):
        super()._consume(lease, count)
        # Only the transfer worker runs this check. Do not block the ASGI
        # event loop with SQLite or read permission state on every chunk.
        if self._clock() - lease.session.checked_at >= 1:
            self.checked(lease.session)

    def publisher(self, session, parent):
        """Order playlist requests before starting I/O. No DNS under the lock."""
        with self._lock:
            if not self._live_locked(session):
                raise SessionError("session_closed")
            session.revision += 1
            revision = session.revision
            old = session.windows.get(parent.id)
            known = old.current if old else {}

        def rewrite(content, url, lease):
            staged = {}
            # A CDN can recycle a segment name at a different sequence number.
            # Only the strict HLS parser below can accept and publish this list.
            match = _SEQUENCE.search(content)
            sequence = int(match[1]) if match else 0
            cursor = None
            size = 0

            def register(address, *, kind, byte_range=None):
                nonlocal sequence, cursor, size
                lease.check()
                if kind == "manifest" and parent is not session.entry:
                    raise hls.ManifestError("live_manifest_depth")
                try:
                    target = session.client.targets.resolve(address)
                except TargetPolicyError as error:
                    raise SessionError(str(error)) from None
                key = (kind, target.url, byte_range, sequence if kind == "segment" else None)
                if key not in staged:
                    size += len(target.url.encode("utf-8"))
                    if len(staged) >= self.limits.max_resources or size > self.limits.max_resource_url_bytes:
                        raise SessionError("resource_limit")
                    staged[key] = known.get(key) or Resource(secrets.token_urlsafe(24), kind, target.url, byte_range)
                if kind == "segment":
                    cursor = sequence if match else staged[key].id
                    sequence += 1
                return f"/api/live/sessions/{session.id}/resources/{staged[key].id}"

            body = hls.rewrite_manifest(content, url, register, live=True)
            lease.check()
            duration = _DURATION.search(content)
            self._publish(session, parent, revision, staged, cursor, int(duration[1]) if duration else 0)
            return body

        return rewrite

    def _publish(self, session, parent, revision, staged, cursor, duration):
        """Atomically replace one rendition and retain the last distinct window.

        Each in-flight transfer already owns its immutable resource. Expired
        URLs can be removed from the lookup table without cancelling those
        reads. No partial update can escape after a late invalid URI.
        """
        with self._lock:
            if not self._live_locked(session):
                raise SessionError("session_closed")
            old = session.windows.get(parent.id)
            if parent.id not in session._resources or old and old.revision >= revision:
                raise LiveGatewayError("live_playlist_superseded", 503)
            advanced_at = self._clock()
            previous = {}
            if old:
                if isinstance(cursor, int) and isinstance(old.cursor, int) and cursor < old.cursor:
                    raise LiveGatewayError("live_playlist_superseded", 503)
                if cursor is not None and old.cursor == cursor:
                    # Frequent reloads are normal. A non-advancing live edge
                    # for three complete target periods is not, even when the
                    # CDN rotates URL signatures on every reload.
                    if advanced_at - old.advanced_at >= max(12, 3 * duration):
                        raise LiveGatewayError("live_playlist_stalled", 503)
                    advanced_at = old.advanced_at
                previous = old.previous if staged == old.current else old.current
            windows = dict(session.windows)
            windows[parent.id] = _Window(revision, staged, previous, cursor, advanced_at)
            if parent is session.entry:
                # A retired master variant must also release its child windows.
                keep = {parent.id}
                for refs in (staged, previous):
                    keep.update(r.id for r in refs.values() if r.kind == "manifest")
                windows = {key: value for key, value in windows.items() if key in keep}
            resources = {session.entry.id: session.entry}
            for window in windows.values():
                for refs in (window.current, window.previous):
                    resources.update((resource.id, resource) for resource in refs.values())
            count = self._resource_count + len(resources) - len(session._resources)
            size = self._resource_bytes + sum(len(r.url.encode("utf-8")) for r in resources.values())
            size -= sum(len(r.url.encode("utf-8")) for r in session._resources.values())
            if (len(resources) > self.limits.max_resources or count > self.limits.max_global_resources
                    or size > self.limits.max_resource_url_bytes):
                raise SessionError("resource_limit")
            session.windows, session._resources = windows, resources
            self._resource_count, self._resource_bytes = count, size


registry = LiveRegistry(LIMITS)


def _failure(error):
    failure = relay._failure(error)
    return LiveGatewayError(failure.category, failure.status)


def create(*, access, source_id, channel_id, line_id, url, client, validate):
    """Take ownership of the dedicated network client, including failed opens."""
    try:
        session = registry.open(access, _Channel(source_id, channel_id, line_id), url, client, validate)
        return registry.checked(session)
    except SessionError as error:
        raise _failure(error) from None


def get(session_id, access):
    if not isinstance(access, PlaybackAccess):
        raise LiveGatewayError("viewing_session_required", 401)
    try:
        session = registry.get(session_id, access.owner)
        if session.access != access:
            raise LiveGatewayError("session_not_found", 404)
        return registry.checked(session)
    except SessionError as error:
        raise _failure(error) from None


def close(session_id, access):
    session = get(session_id, access)
    try:
        registry.close(session.id, access.owner)
    except SessionError as error:
        raise _failure(error) from None


def revoke(source_id=None):
    if source_id is None:
        registry.close_all()
    else:
        registry.revoke_source(source_id)


def maintain():
    # sessions() sweeps absolute and idle timeouts. Validation must not touch
    # last_activity or a disconnected device would stay alive indefinitely.
    for session in registry.sessions():
        try:
            registry.checked(session)
        except (LiveGatewayError, SessionError):
            continue


def shutdown():
    registry.shutdown()


async def stream_response(request, session, resource_id=None):
    try:
        resource = session.entry if resource_id is None else registry.resource(session, resource_id)
        publish = registry.publisher(session, resource)
        return await relay.stream_response(request, registry, session, resource, rewrite_live=publish,
                                           submit=lambda worker: registry.submit(session, worker))
    except SessionError as error:
        raise _failure(error) from None
