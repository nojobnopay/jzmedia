"""Persistent, service-wide online downloads; separate from disposable caches."""

# Keep the small display/progress fields in the index. Completed HLS packages
# can hold thousands of integrity records per episode in the original payload.
# SQLite can read the indexed TEXT values directly; bare JSON expressions
# may be re-evaluated against the table to preserve SQLite's JSON subtype.
CACHE_SUMMARY = "CAST(json_remove(payload,'$.package','$.detail') AS TEXT)"
INLINE_TITLE = "CAST(json_extract(payload,'$.detail.item.title') AS TEXT)"
SNAPSHOT_TITLE = "CAST(json_extract(payload,'$.item.title') AS TEXT)"

ONLINE_CACHE_SCHEMA_STATEMENTS = (
    """CREATE TABLE IF NOT EXISTS online_cache_snapshots (
      id TEXT PRIMARY KEY,
      payload TEXT NOT NULL CHECK(json_valid(payload))
    )""",
    """CREATE TABLE IF NOT EXISTS online_cache_tasks (
      id TEXT PRIMARY KEY,
      identity_key TEXT NOT NULL UNIQUE,
      item_id TEXT NOT NULL,
      source_id TEXT NOT NULL,
      state TEXT NOT NULL CHECK(state IN ('queued','downloading','paused','failed','ready','deleting')),
      payload TEXT NOT NULL CHECK(json_valid(payload)),
      created_at INTEGER NOT NULL,
      updated_at INTEGER NOT NULL
    )""",
    "CREATE INDEX IF NOT EXISTS idx_online_cache_queue ON online_cache_tasks(state,created_at,id)",
    "CREATE INDEX IF NOT EXISTS idx_online_cache_item ON online_cache_tasks(item_id)",
    f"CREATE INDEX IF NOT EXISTS idx_online_cache_summary ON online_cache_tasks"
    f"(item_id,created_at,id,state,{CACHE_SUMMARY},{INLINE_TITLE})",
    f"CREATE INDEX IF NOT EXISTS idx_online_cache_titles ON online_cache_snapshots(id,{SNAPSHOT_TITLE})",
)
