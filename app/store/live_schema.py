"""Live channel identities and device state survive a subscription refresh."""

CHECK_SCHEMA = """CREATE TABLE IF NOT EXISTS live_checks (
    line_id TEXT PRIMARY KEY REFERENCES live_lines(id) ON DELETE CASCADE,
    state TEXT NOT NULL CHECK(state IN ('pending','ready','failed')),
    reason TEXT NOT NULL DEFAULT '', checked_at INTEGER NOT NULL DEFAULT 0,
    next_at INTEGER NOT NULL DEFAULT 0, requested_at INTEGER NOT NULL DEFAULT 0,
    failures INTEGER NOT NULL DEFAULT 0,
    media_kbps REAL, fps REAL, codec TEXT, sample_width INTEGER, sample_height INTEGER
)"""

LIVE_SCHEMA = (
    """CREATE TABLE IF NOT EXISTS live_sources (
        id TEXT PRIMARY KEY, kind TEXT NOT NULL CHECK(kind IN ('builtin','url','file')),
        name TEXT NOT NULL, address TEXT NOT NULL, enabled INTEGER NOT NULL DEFAULT 1,
        hosts TEXT NOT NULL, pending TEXT NOT NULL DEFAULT '[]', revision INTEGER NOT NULL DEFAULT 1,
        updated_at INTEGER NOT NULL, attempted_at INTEGER NOT NULL, error TEXT NOT NULL DEFAULT ''
    )""",
    """CREATE TABLE IF NOT EXISTS live_channels (
        id TEXT PRIMARY KEY, name TEXT NOT NULL, category TEXT NOT NULL,
        aliases TEXT NOT NULL, sort_order INTEGER NOT NULL
    )""",
    """CREATE TABLE IF NOT EXISTS live_lines (
        id TEXT PRIMARY KEY, channel_id TEXT NOT NULL REFERENCES live_channels(id) ON DELETE CASCADE,
        source_id TEXT NOT NULL REFERENCES live_sources(id) ON DELETE CASCADE,
        address TEXT NOT NULL, host TEXT NOT NULL, height INTEGER, ordinal INTEGER NOT NULL
    )""",
    "CREATE INDEX IF NOT EXISTS live_lines_source ON live_lines(source_id)",
    "CREATE INDEX IF NOT EXISTS live_lines_channel ON live_lines(channel_id)",
    CHECK_SCHEMA,
    """CREATE TABLE IF NOT EXISTS live_health (
        line_id TEXT PRIMARY KEY REFERENCES live_lines(id) ON DELETE CASCADE,
        checked_at INTEGER NOT NULL DEFAULT 0, cooldown_until INTEGER NOT NULL DEFAULT 0,
        failures INTEGER NOT NULL DEFAULT 0, speed REAL, startup_ms INTEGER,
        measured_height INTEGER
    )""",
    """CREATE TABLE IF NOT EXISTS live_watch (
        owner TEXT NOT NULL REFERENCES viewing_sessions(token_hash) ON DELETE CASCADE,
        mode TEXT NOT NULL, channel_id TEXT NOT NULL REFERENCES live_channels(id) ON DELETE CASCADE,
        favorite INTEGER NOT NULL DEFAULT 0, last_played INTEGER NOT NULL DEFAULT 0,
        PRIMARY KEY(owner,mode,channel_id)
    )""",
)
