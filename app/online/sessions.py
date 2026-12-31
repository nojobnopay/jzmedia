"""In-memory online sessions, opaque resources and pre-reserved read budgets.

Only server-owned resolvers create sessions. This module never accepts a URL
from an HTTP request, opens an upstream response, or starts a background thread.
The application calls sweep() and rechecks its source/access gates periodically.
"""

from collections import Counter, deque
from dataclasses import dataclass, field, fields
import hmac
import math
import re
import secrets
import threading
import time

from ..network.targets import TargetPolicyError
from . import hls
from .media_quality import Mp4Sample
from .models import OnlinePlaybackDescriptor, OnlinePlaybackIdentity
from .providers import PlaybackMatch


CHUNK_BYTES = 64 * 1024
_IDENTIFIER = re.compile(r"[A-Za-z0-9_-]{32,128}\Z")
_RESOURCE_KINDS = {"mp4", "manifest", "segment", "map", "subtitle"}


class SessionError(RuntimeError):
    """A fixed category, never containing a target URL or credentials."""

    def __init__(self, category):
        self.category = category
        super().__init__(category)


@dataclass(frozen=True)
class SessionLimits:
    ttl_seconds: float = 7200.0
    idle_seconds: float = 300.0
    request_seconds: float = 45.0
    max_sessions: int = 16
    max_owner_sessions: int = 2
    max_source_sessions: int = 8
    max_active: int = 8
    max_source_active: int = 4
    max_session_active: int = 2
    max_session_bytes: int = 8 * 1024**3
    session_byte_window_seconds: float = 600.0
    max_reserved_bytes: int = 256 * 1024**2
    max_mp4_response_bytes: int = 8 * 1024**2
    max_segment_response_bytes: int = 32 * 1024**2
    max_manifest_bytes: int = hls.MANIFEST_BYTES
    max_subtitle_bytes: int = 2 * 1024**2
    # The session also holds parent manifests, renditions and initialization data.
    max_resources: int = 6144
    max_global_resources: int = 16384
    max_resource_url_bytes: int = 16 * 1024**2
    prefetch_seconds: float = 600.0
    prefetch_max_segments: int = 600
    prefetch_session_bytes: int = 256 * 1024**2
    prefetch_global_bytes: int = 512 * 1024**2
    prefetch_max_entries: int = 1280

    def __post_init__(self):
        for definition in fields(self):
            value = getattr(self, definition.name)
            if definition.name == "prefetch_seconds" and type(value) in {int, float} and value == 0:
                continue
            valid = (type(value) in {int, float} and math.isfinite(value) and value > 0
                     if definition.name.endswith("seconds") else type(value) is int and value > 0)
            if not valid:
                raise SessionError("invalid_session_limits")

    def response_limit(self, kind):
        if not isinstance(kind, str):
            raise SessionError("invalid_resource_kind")
        if kind == "mp4":
            return self.max_mp4_response_bytes
        if kind in {"segment", "map"}:
            return self.max_segment_response_bytes
        if kind == "manifest":
            return self.max_manifest_bytes
        if kind == "subtitle":
            return self.max_subtitle_bytes
        raise SessionError("invalid_resource_kind")


@dataclass(frozen=True)
class Resource:
    id: str
    kind: str
    url: str = field(repr=False)
    byte_range: tuple[int, int] | None = None

    def path(self, session_id):
        if not isinstance(session_id, str) or not _IDENTIFIER.fullmatch(session_id):
            raise SessionError("session_not_found")
        return f"/api/online/sessions/{session_id}/resources/{self.id}"


@dataclass(eq=False)
class OnlineSession:
    id: str
    identity: OnlinePlaybackIdentity
    transport: str
    owner: str = field(repr=False)
    client: object = field(repr=False)
    entry: Resource = field(repr=False)
    created_monotonic: float
    expires_monotonic: float
    expires_at: int
    last_activity: float
    idle_seconds: float = field(repr=False)
    seekable: bool = True
    duration_seconds: float | None = None
    context: object = field(default=None, repr=False)
    cancelled: threading.Event = field(default_factory=threading.Event, repr=False)
    bytes_consumed: int = 0
    bytes_reserved: int = 0
    _window_bytes: int = field(default=0, repr=False)
    _byte_buckets: deque = field(default_factory=deque, repr=False)
    _resources: dict = field(default_factory=dict, repr=False)
    _resource_keys: dict = field(default_factory=dict, repr=False)
    _leases: dict = field(default_factory=dict, repr=False)
    cache_id: str | None = field(default=None, repr=False)
    playback_match: PlaybackMatch | None = field(default=None, repr=False)
    playback_configuration: str | None = field(default=None, repr=False)
    _local_files: dict = field(default_factory=dict, repr=False)
    _local_readers: dict = field(default_factory=dict, repr=False)
    mp4_sample: Mp4Sample = field(default_factory=Mp4Sample, repr=False)

    @property
    def source_id(self):
        return self.identity.source_id

    @property
    def idle_deadline(self):
        return self.last_activity + self.idle_seconds

    @property
    def descriptor(self):
        return OnlinePlaybackDescriptor(identity=self.identity, session_id=self.id,
                                        transport=self.transport, seekable=self.seekable,
                                        cached=self.cache_id is not None,
                                        duration_seconds=self.duration_seconds, expires_at=self.expires_at)


class Lease:
    """A worker owns this slot until its finally block calls close().

    Abort only cancels and interrupts attached I/O. It deliberately retains the
    slot and unused reservation until that worker actually exits. Normal close
    forgets interruption hooks without invoking them, preserving keepalive.
    """

    def __init__(self, registry, session, reserved, deadline, *, background=False):
        self._registry, self.session = registry, session
        self.reserved_bytes, self.consumed_bytes = reserved, 0
        self.deadline = deadline
        self.background = background
        self.cancelled = threading.Event()
        self._callbacks = {}
        self._closed = False
        self._reason = "request_cancelled"

    def __repr__(self):
        return f"Lease(reserved_bytes={self.reserved_bytes}, consumed_bytes={self.consumed_bytes}, closed={self._closed})"

    @property
    def remaining_bytes(self):
        return self.reserved_bytes - self.consumed_bytes

    def consume(self, count):
        self._registry._consume(self, count)

    def check(self):
        self._registry.check_lease(self)

    def attach(self, callback):
        return self._registry._attach(self, callback)

    def abort(self, category="request_cancelled"):
        self._registry._abort(self, category)

    def close(self):
        self._registry._release(self)

    def __enter__(self):
        self.check()
        return self

    def __exit__(self, *_args):
        self.close()


def _owner(value):
    return isinstance(value, str) and 0 < len(value) <= 256 and value.isascii() and all(32 <= ord(c) < 127 for c in value)


def _same_owner(first, second):
    return _owner(second) and hmac.compare_digest(first, second)


def _run_callbacks(callbacks):
    for callback in callbacks:
        try:
            callback()
        except Exception:
            # Cleanup must continue for all sockets. Never log an exception
            # whose third-party message may contain a signed URL or headers.
            pass


class SessionRegistry:
    def __init__(self, limits=None, *, clock=time.monotonic, wall_clock=time.time):
        self.limits = limits or SessionLimits()
        if not isinstance(self.limits, SessionLimits) or not callable(clock) or not callable(wall_clock):
            raise SessionError("invalid_session_limits")
        self._clock, self._wall_clock = clock, wall_clock
        self._lock = threading.Lock()
        self._sessions, self._pending, self._leases = {}, {}, {}
        self._clients = set()
        self._cancelled_pending = set()
        self._source_active = Counter()
        self._reserved = self._resource_count = self._resource_bytes = self._consumed = 0
        self._media_cache = None

    def cached_media(self, factory):
        """Lazily attach one bounded cache, without starting I/O under the lock."""
        with self._lock:
            if self._media_cache is None:
                self._media_cache = factory()
            return self._media_cache

    def maintain_prefetch(self):
        """Pump only an existing cache, outside the registry/cache lock order."""
        with self._lock:
            cache = self._media_cache
        if cache is not None:
            cache.maintain()

    def response_limit(self, kind):
        return self.limits.response_limit(kind)

    @staticmethod
    def _close_client(client):
        if callable(getattr(client, "close", None)):
            _run_callbacks([client.close])

    def create(self, identity, owner, client, entry_url, transport, *, seekable=True,
               duration_seconds=None, context=None, playback_match=None, playback_configuration=None):
        """Take ownership of a newly created server-side client, even on failure."""
        def build(session_id, now, expires_at):
            checked = OnlinePlaybackIdentity.model_validate(identity)
            if transport not in {"mp4", "hls"} or type(seekable) is not bool:
                raise SessionError("invalid_session_configuration")
            OnlinePlaybackDescriptor(identity=checked, session_id=session_id, transport=transport,
                                     seekable=seekable, duration_seconds=duration_seconds, expires_at=expires_at)
            return OnlineSession(session_id, checked, transport, owner, client, None, now,
                                 now + self.limits.ttl_seconds, expires_at, now, self.limits.idle_seconds,
                                 seekable, duration_seconds, context, playback_match=playback_match,
                                 playback_configuration=playback_configuration)

        return self._create_remote(client, entry_url, build)

    def _create_remote(self, client, entry_url, build):
        """Share admission, target checks and client ownership across remote gateways.

        The builder validates the caller's identity contract before DNS. Only
        a complete session with a checked entry can reach the registry.
        """
        pending_id = None
        published = False
        duplicate_client = False
        try:
            expires_at = max(1, math.ceil(self._wall_clock() + self.limits.ttl_seconds))
            session = build(secrets.token_urlsafe(32), self._clock(), expires_at)
            if (not _owner(session.owner)
                    or getattr(getattr(client, "snapshot", None), "source_id", None) != session.source_id
                    or getattr(getattr(client, "targets", None), "source_id", None) != session.source_id
                    or not callable(getattr(client.targets, "resolve", None))
                    or not callable(getattr(client, "close", None))):
                raise SessionError("invalid_session_configuration")
            self.sweep()
            with self._lock:
                if id(client) in self._clients:
                    duplicate_client = True
                    raise SessionError("session_client_already_bound")
                records = [(s.owner, s.source_id) for s in self._sessions.values()] + list(self._pending.values())
                if (len(records) >= self.limits.max_sessions
                        or sum(o == session.owner for o, _s in records) >= self.limits.max_owner_sessions
                        or sum(s == session.source_id for _o, s in records) >= self.limits.max_source_sessions):
                    raise SessionError("session_limit")
                pending_id = object()
                self._pending[pending_id] = (session.owner, session.source_id)
                self._clients.add(id(client))
            # DNS may block for its bounded timeout. The pending reservation
            # already occupies session/owner/source slots, outside this lock.
            try:
                target = client.targets.resolve(entry_url)
            except TargetPolicyError as error:
                raise SessionError(str(error)) from None
            session.entry = Resource(secrets.token_urlsafe(24),
                                     "mp4" if session.transport == "mp4" else "manifest", target.url)
            current = self._clock()
            session.last_activity = current
            with self._lock:
                if pending_id in self._cancelled_pending:
                    raise SessionError("session_closed")
                if current >= session.expires_monotonic:
                    raise SessionError("session_expired")
                self._add_resource_locked(session, session.entry)
                self._sessions[session.id] = session
                self._pending.pop(pending_id)
                self._cancelled_pending.discard(pending_id)
                pending_id = None
                published = True
                return session
        except (ValueError, TypeError):
            raise SessionError("invalid_session_configuration") from None
        finally:
            if not published and not duplicate_client:
                with self._lock:
                    if pending_id is not None:
                        self._pending.pop(pending_id, None)
                        self._cancelled_pending.discard(pending_id)
                        self._clients.discard(id(client))
                self._close_client(client)

    def create_local(self, identity, owner, cache_id, package, *, duration_seconds=None, context=None):
        """Publish an owned disk session without constructing a network client."""
        try:
            identity = OnlinePlaybackIdentity.model_validate(identity)
            transport = package["transport"]
            names = package["files"]
            if (not _owner(owner) or transport not in {"mp4", "hls"}
                    or not isinstance(cache_id, str) or not isinstance(names, list)
                    or package["entry_name"] not in names or len(names) != len(set(names))
                    or any(not isinstance(name, str) or not name or len(name) > 512 for name in names)):
                raise SessionError("invalid_session_configuration")
            session_id = secrets.token_urlsafe(32)
            now = self._clock()
            expires_at = max(1, math.ceil(self._wall_clock() + self.limits.ttl_seconds))
            OnlinePlaybackDescriptor(identity=identity, session_id=session_id, transport=transport,
                                     seekable=True, duration_seconds=duration_seconds, expires_at=expires_at)
            resources = {}
            for name in names:
                kind = ("manifest" if name.endswith(".m3u8") else
                        "mp4" if transport == "mp4" and name == package["entry_name"] else
                        "subtitle" if name.endswith(".vtt") else "segment")
                resources[name] = Resource(secrets.token_urlsafe(24), kind, name)
            session = OnlineSession(session_id, identity, transport, owner, None,
                                    resources[package["entry_name"]], now, now + self.limits.ttl_seconds,
                                    expires_at, now, self.limits.idle_seconds,
                                    duration_seconds=duration_seconds, context=context, cache_id=cache_id,
                                    _local_files=resources)
            self.sweep()
            with self._lock:
                records = [(s.owner, s.source_id) for s in self._sessions.values()] + list(self._pending.values())
                if (len(records) >= self.limits.max_sessions
                        or sum(o == owner for o, _s in records) >= self.limits.max_owner_sessions
                        or sum(s == identity.source_id for _o, s in records) >= self.limits.max_source_sessions):
                    raise SessionError("session_limit")
                size = sum(len(name.encode("utf-8")) for name in names)
                if (len(names) > self.limits.max_resources
                        or self._resource_count + len(names) > self.limits.max_global_resources
                        or self._resource_bytes + size > self.limits.max_resource_url_bytes):
                    raise SessionError("resource_limit")
                for resource in resources.values():
                    self._add_resource_locked(session, resource)
                self._sessions[session_id] = session
            return session
        except (ValueError, TypeError, KeyError):
            raise SessionError("invalid_session_configuration") from None

    def attach_local_reader(self, session, close):
        """Closing a disk session also closes every admitted file descriptor."""
        key = object()
        with self._lock:
            if not self._live_locked(session):
                close()
                raise SessionError("session_closed")
            if (len(session._local_readers) >= self.limits.max_source_active
                    or sum(len(candidate._local_readers) for candidate in self._sessions.values()) >= self.limits.max_active):
                close()
                raise SessionError("request_limit")
            session._local_readers[key] = close

        def detach():
            with self._lock:
                session._local_readers.pop(key, None)
            close()

        return detach

    def _live_locked(self, session):
        now = self._clock()
        return (self._sessions.get(session.id) is session and not session.cancelled.is_set()
                and now < session.expires_monotonic and now < session.idle_deadline)

    def get(self, session_id, owner):
        self.sweep()
        with self._lock:
            session = self._sessions.get(session_id) if isinstance(session_id, str) else None
            if session is None or not _same_owner(session.owner, owner) or not self._live_locked(session):
                raise SessionError("session_not_found")
            session.last_activity = self._clock()
            return session

    def check(self, session):
        self.sweep()
        with self._lock:
            if not self._live_locked(session):
                raise SessionError("session_closed")

    def touch(self, session):
        """Keep an admitted cached read alive without taking an upstream slot."""
        self.check(session)
        with self._lock:
            if not self._live_locked(session):
                raise SessionError("session_closed")
            session.last_activity = self._clock()

    def sessions(self):
        """Return a bounded snapshot for application access/source rechecks."""
        self.sweep()
        with self._lock:
            return tuple(self._sessions.values())

    def active_cache_sessions(self):
        """Snapshot live disk sessions without touching idle timers or closing readers."""
        with self._lock:
            return tuple(session for session in self._sessions.values()
                         if session.cache_id is not None and self._live_locked(session))

    def _add_resource_locked(self, session, resource):
        size = len(resource.url.encode("utf-8"))
        if (len(session._resources) >= self.limits.max_resources
                or self._resource_count >= self.limits.max_global_resources
                or self._resource_bytes + size > self.limits.max_resource_url_bytes):
            raise SessionError("resource_limit")
        key = (resource.url, resource.kind, resource.byte_range)
        session._resources[resource.id] = resource
        session._resource_keys[key] = resource
        self._resource_count += 1
        self._resource_bytes += size

    def register(self, session, url, kind, *, base_url=None, byte_range=None):
        if not isinstance(kind, str) or kind not in _RESOURCE_KINDS or (byte_range is not None and (
                kind not in {"segment", "map"} or not isinstance(byte_range, tuple) or len(byte_range) != 2
                or any(type(value) is not int for value in byte_range)
                or not 0 <= byte_range[0] <= byte_range[1] <= 2**63 - 1)):
            raise SessionError("invalid_resource_configuration")
        self.check(session)
        try:
            target = session.client.targets.resolve(url, base_url=base_url)
        except TargetPolicyError as error:
            raise SessionError(str(error)) from None
        resource = Resource(secrets.token_urlsafe(24), kind, target.url, byte_range)
        with self._lock:
            if not self._live_locked(session):
                raise SessionError("session_closed")
            previous = session._resource_keys.get((resource.url, kind, byte_range))
            if previous is not None:
                return previous
            self._add_resource_locked(session, resource)
            return resource

    def resource(self, session, resource_id):
        self.check(session)
        with self._lock:
            resource = session._resources.get(resource_id) if isinstance(resource_id, str) else None
            if resource is None:
                raise SessionError("resource_not_found")
            return resource

    def _prune_byte_window_locked(self, session, now):
        # Aggregate by whole monotonic second and expire only after the entire
        # bucket is outside the window. This conservatively accounts for up to
        # one extra second while bounding metadata independently of chunk count.
        cutoff = now - self.limits.session_byte_window_seconds
        while session._byte_buckets and session._byte_buckets[0][0] + 1 <= cutoff:
            _, count = session._byte_buckets.popleft()
            session._window_bytes -= count

    def acquire(self, session, reserve_bytes, *, kind=None, background=False):
        maximum = self.response_limit(kind) if kind is not None else max(
            self.limits.max_mp4_response_bytes, self.limits.max_segment_response_bytes,
            self.limits.max_manifest_bytes, self.limits.max_subtitle_bytes)
        if kind == "manifest":
            # An unknown-length body needs one bounded look-ahead chunk to
            # distinguish an exactly-full manifest from an oversized one.
            # Those actual bytes must be reserved and charged even on reject.
            maximum += CHUNK_BYTES
        if type(reserve_bytes) is not int or not 0 <= reserve_bytes <= maximum:
            raise SessionError("response_byte_limit")
        self.check(session)
        callbacks = []
        failure = None
        with self._lock:
            if not self._live_locked(session):
                raise SessionError("session_closed")
            session_full = len(session._leases) >= self.limits.max_session_active
            source_full = self._source_active[session.source_id] >= self.limits.max_source_active
            global_full = len(self._leases) >= self.limits.max_active
            self._prune_byte_window_locked(session, self._clock())
            used = session._window_bytes + session.bytes_reserved + reserve_bytes
            session_budget = used > self.limits.max_session_bytes
            global_budget = self._reserved + reserve_bytes > self.limits.max_reserved_bytes
            # Speculation cannot spend the entire time-window budget: keep up
            # to one maximum segment, capped at 1/16 of small test/configured
            # budgets, for an immediately needed foreground request.
            headroom = min(self.limits.max_segment_response_bytes, self.limits.max_session_bytes // 16)
            background_budget = background and used > self.limits.max_session_bytes - headroom
            if session_full or source_full or global_full or session_budget or global_budget or background_budget:
                # Reservations from other live workers are temporary; only
                # actual consumption plus this request's own reserve makes the
                # session window exhausted until an old bucket expires.
                exhausted = session._window_bytes + reserve_bytes > self.limits.max_session_bytes
                failure = "byte_budget_exhausted" if exhausted or background_budget else "request_limit"
                if not background:
                    # Preemption interrupts I/O but never releases its slot early.
                    # The asynchronous caller retries only this transient case.
                    for active in self._leases.values():
                        relevant = ((session_full or session_budget) and active.session is session
                                    or source_full and active.session.source_id == session.source_id
                                    or global_full or global_budget)
                        if active.background and relevant:
                            callbacks.extend(self._abort_locked(active, "request_cancelled"))
                            failure = "prefetch_busy"
            elif background and (
                    len(self._leases) >= max(0, self.limits.max_active - 1)
                    or self._source_active[session.source_id] >= max(0, self.limits.max_source_active - 1)
                    or any(active.background and active.cancelled.is_set() for active in self._leases.values())):
                # Keep capacity for demand on another session/source. While a
                # preemption drains, speculative jobs cannot reclaim the slot.
                failure = "request_limit"
            if failure is not None:
                lease = None
            else:
                now = self._clock()
                lease = Lease(self, session, reserve_bytes, min(now + self.limits.request_seconds,
                                                               session.expires_monotonic), background=background)
                self._leases[id(lease)] = session._leases[id(lease)] = lease
                self._source_active[session.source_id] += 1
                self._reserved += reserve_bytes
                session.bytes_reserved += reserve_bytes
                session.last_activity = now
        _run_callbacks(callbacks)
        if failure is not None:
            raise SessionError(failure)
        return lease

    def promote(self, lease):
        self.check_lease(lease)
        with self._lock:
            if lease._closed or lease.cancelled.is_set():
                raise SessionError(lease._reason)
            lease.background = False

    def check_lease(self, lease):
        self.sweep()
        with self._lock:
            if lease._closed or lease.cancelled.is_set():
                raise SessionError(lease._reason)
            if not self._live_locked(lease.session):
                raise SessionError("session_closed")

    def _consume(self, lease, count):
        if type(count) is not int or count < 0:
            raise SessionError("invalid_byte_count")
        with self._lock:
            if lease._closed:
                raise SessionError(lease._reason)
            if count > lease.remaining_bytes:
                raise SessionError("response_byte_limit")
            lease.consumed_bytes += count
            lease.session.bytes_consumed += count
            now = self._clock()
            self._prune_byte_window_locked(lease.session, now)
            if count:
                bucket = int(now)
                if lease.session._byte_buckets and lease.session._byte_buckets[-1][0] == bucket:
                    previous_bucket, previous_count = lease.session._byte_buckets.pop()
                    lease.session._byte_buckets.append((previous_bucket, previous_count + count))
                else:
                    lease.session._byte_buckets.append((bucket, count))
                lease.session._window_bytes += count
            lease.session.bytes_reserved -= count
            self._reserved -= count
            self._consumed += count
            lease.session.last_activity = now
        # Actual bytes already read remain charged if cancellation races with
        # delivery of a chunk. A cancelled request may not refund those bytes.
        self.check_lease(lease)

    @staticmethod
    def _abort_locked(lease, category):
        if lease._closed or lease.cancelled.is_set():
            return []
        lease._reason = category
        lease.cancelled.set()
        callbacks = list(lease._callbacks.values())
        lease._callbacks.clear()
        return callbacks

    def _abort(self, lease, category):
        if category not in {"request_cancelled", "request_timeout", "session_closed", "session_expired"}:
            category = "request_cancelled"
        with self._lock:
            callbacks = self._abort_locked(lease, category)
        _run_callbacks(callbacks)

    def _attach(self, lease, callback):
        if not callable(callback):
            raise SessionError("invalid_interrupt_callback")
        key = object()
        with self._lock:
            immediate = lease._closed or lease.cancelled.is_set() or not self._live_locked(lease.session)
            if not immediate:
                lease._callbacks[key] = callback
        if immediate:
            _run_callbacks([callback])

        def detach():
            with self._lock:
                lease._callbacks.pop(key, None)

        return detach

    def _release(self, lease):
        with self._lock:
            if lease._closed:
                return
            lease._closed = True
            lease._callbacks.clear()
            self._leases.pop(id(lease), None)
            lease.session._leases.pop(id(lease), None)
            self._source_active[lease.session.source_id] -= 1
            if not self._source_active[lease.session.source_id]:
                del self._source_active[lease.session.source_id]
            remaining = lease.remaining_bytes
            self._reserved -= remaining
            lease.session.bytes_reserved -= remaining

    def _drop_locked(self, session, category="session_closed"):
        if self._sessions.pop(session.id, None) is None:
            return []
        session.cancelled.set()
        session.mp4_sample.close()
        callbacks = []
        for lease in session._leases.values():
            callbacks.extend(self._abort_locked(lease, category))
        self._resource_count -= len(session._resources)
        self._resource_bytes -= sum(len(r.url.encode("utf-8")) for r in session._resources.values())
        session._resources.clear()
        session._resource_keys.clear()
        if self._media_cache is not None:
            callbacks.append(lambda: self._media_cache.close_session(session))
        self._clients.discard(id(session.client))
        if session.client is not None:
            callbacks.append(session.client.close)
        callbacks.extend(session._local_readers.values())
        session._local_readers.clear()
        return callbacks

    def close(self, session_id, owner):
        self.sweep()
        with self._lock:
            session = self._sessions.get(session_id) if isinstance(session_id, str) else None
            if session is None or not _same_owner(session.owner, owner):
                raise SessionError("session_not_found")
            callbacks = self._drop_locked(session)
        _run_callbacks(callbacks)

    def _revoke(self, predicate, pending_predicate):
        with self._lock:
            self._cancelled_pending.update(key for key, value in self._pending.items() if pending_predicate(value))
            selected = [s for s in self._sessions.values() if predicate(s)]
            callbacks = []
            for session in selected:
                callbacks.extend(self._drop_locked(session))
        _run_callbacks(callbacks)

    def revoke_source(self, source_id):
        self._revoke(lambda session: session.source_id == source_id and session.cache_id is None,
                     lambda pending: pending[1] == source_id)

    def close_cache(self, cache_id):
        self._revoke(lambda session: session.cache_id == cache_id, lambda _pending: False)

    def close_owner(self, owner):
        self._revoke(lambda session: _same_owner(session.owner, owner), lambda pending: _same_owner(pending[0], owner))

    def close_all(self):
        self._revoke(lambda _session: True, lambda _pending: True)

    def sweep(self):
        now = self._clock()
        with self._lock:
            callbacks = []
            for session in list(self._sessions.values()):
                if now >= min(session.expires_monotonic, session.idle_deadline):
                    callbacks.extend(self._drop_locked(session, "session_expired"))
            for lease in self._leases.values():
                if now >= lease.deadline:
                    callbacks.extend(self._abort_locked(lease, "request_timeout"))
        _run_callbacks(callbacks)

    def stats(self):
        with self._lock:
            return {"sessions": len(self._sessions), "pending_sessions": len(self._pending),
                    "active_requests": len(self._leases), "reserved_bytes": self._reserved,
                    "consumed_bytes": self._consumed, "resources": self._resource_count,
                    "resource_url_bytes": self._resource_bytes}
