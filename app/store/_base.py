"""store._base：连接/锁/Schema/初始化/公共行转换（自 app/store.py 拆分）。

多库（MULTI_LIBRARY_PLAN v12/v13）：
- `libraries` 为库注册表；movies/extras/scan_state 以 `library_id` 分区，
  一库一根（D1），相对路径只在库内唯一。
- 旧单根库迁移时全部行归入默认库 `DEFAULT_LIBRARY_ID`（=1，由 media_root 播种），
  因此 v12 之前的调用点（默认参数）行为不变。
- media_info/playback_progress 改 `(kind, item_id)` 复合键（movie|episode）。
"""
import json
import os
import sqlite3
import threading
import time

from ..config import settings
from ..db import DB_PATH, ensure_dirs, mount_point
from ..log import get_logger
from .live_schema import CHECK_SCHEMA, LIVE_SCHEMA
from .online_schema import ITEM_TRAITS_DDL, ONLINE_SCHEMA_STATEMENTS
from .network_schema import NETWORK_SCHEMA_STATEMENTS
from .online_state_schema import ONLINE_STATE_SCHEMA_STATEMENTS
from .online_artwork_schema import ONLINE_ARTWORK_SCHEMA_STATEMENTS
from .online_cache_schema import ONLINE_CACHE_SCHEMA_STATEMENTS

logger = get_logger("store")

_lock = threading.RLock()

# 默认库 id：v12 迁移把存量行全部归入该库；单根 API 默认参数也指向它。
DEFAULT_LIBRARY_ID = 1


# 媒体库（v17）：存储连接/根目录（凭据、挂载、身份、健康）；视频库（libraries）挂在它下面。
_MEDIA_LIBRARIES_DDL = """
CREATE TABLE IF NOT EXISTS media_libraries (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT UNIQUE NOT NULL,
  source TEXT NOT NULL DEFAULT 'local' CHECK(source IN ('local','smb','nfs')),
  path TEXT NOT NULL,
  read_only INTEGER NOT NULL DEFAULT 0,
  auto_mount INTEGER NOT NULL DEFAULT 1,
  enabled INTEGER NOT NULL DEFAULT 1,
  sort_order INTEGER NOT NULL DEFAULT 0,
  smb_host TEXT DEFAULT '', smb_share TEXT DEFAULT '', smb_subpath TEXT DEFAULT '',
  smb_domain TEXT DEFAULT '', smb_username TEXT DEFAULT '', smb_password TEXT DEFAULT '',
  smb_options TEXT DEFAULT '', smb_connect_host TEXT DEFAULT '',
  nfs_export TEXT DEFAULT '', nfs_password TEXT DEFAULT '', nfs_options TEXT DEFAULT '',
  storage_identity TEXT DEFAULT '',
  last_status TEXT DEFAULT '', last_error TEXT DEFAULT '', last_check_at INTEGER DEFAULT 0,
  created_at INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_media_libraries_identity
  ON media_libraries(storage_identity);
"""

# 视频库（v17）：媒体库根下的一个子树 + 类型（movie|tv）；path 为派生生效根。
_LIBRARIES_DDL = """
CREATE TABLE IF NOT EXISTS libraries (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  media_library_id INTEGER NOT NULL DEFAULT 1,
  name TEXT NOT NULL,
  kind TEXT NOT NULL DEFAULT 'movie' CHECK(kind IN ('movie','tv')),
  subpath TEXT NOT NULL DEFAULT '',
  path TEXT NOT NULL,
  enabled INTEGER NOT NULL DEFAULT 1,
  sort_order INTEGER NOT NULL DEFAULT 0,
  naming_profile TEXT NOT NULL DEFAULT 'kodi' CHECK(naming_profile IN ('plex','kodi','off')),
  artwork_mode TEXT NOT NULL DEFAULT 'nfo' CHECK(artwork_mode IN ('none','nfo','nfo_art')),
  organize_target TEXT NOT NULL DEFAULT '电影',
  inbox_dir TEXT NOT NULL DEFAULT '待整理',
  metadata_providers TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL DEFAULT 0,
  UNIQUE(media_library_id, name)
);
"""

_MOVIES_DDL = """
CREATE TABLE IF NOT EXISTS movies (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  file_path TEXT NOT NULL,
  library_id INTEGER NOT NULL DEFAULT 1,
  title TEXT DEFAULT '',
  original_title TEXT DEFAULT '',
  year INTEGER,
  overview TEXT DEFAULT '',
  overview_override TEXT DEFAULT '',
  tmdb_id INTEGER,
  imdb_id TEXT DEFAULT '',
  tmdb_rating REAL,
  douban_rating REAL,
  custom_rating REAL,
  poster_path TEXT DEFAULT '',
  genres TEXT DEFAULT '[]',
  genre_ids TEXT DEFAULT '[]',
  tags TEXT DEFAULT '[]',
  person_names TEXT DEFAULT '',
  origin_country TEXT DEFAULT '',
  origin_countries TEXT DEFAULT '[]',
  original_language TEXT DEFAULT '',
  region TEXT DEFAULT '',
  media_type TEXT DEFAULT 'movie',
  edition TEXT DEFAULT '',
  spec TEXT DEFAULT '',
  original_file_path TEXT DEFAULT '',
  needs_review INTEGER DEFAULT 0,
  title_auto INTEGER DEFAULT 0,   -- 1=标题为扫描按文件名自动写入（可被 TMDB 覆盖），0=TMDB/手工
  watched INTEGER DEFAULT 0,
  watched_at INTEGER DEFAULT 0,
  match_source TEXT DEFAULT '',   -- tmdb|local|nfo|tvmaze|…（离线/降级匹配来源）
  nfo_hash TEXT DEFAULT '',       -- 上次写 NFO 的内容哈希（外部改动保护）
  added_at INTEGER DEFAULT 0,     -- 首次入库时间（不可变；重扫/刷新/backfill 不碰）
  updated_at INTEGER DEFAULT 0,
  UNIQUE(library_id, file_path)
);
"""

_MOVIE_COLUMNS = ["id", "file_path", "library_id", "title", "original_title", "year",
                  "overview", "overview_override", "tmdb_id", "imdb_id", "tmdb_rating",
                  "douban_rating", "custom_rating", "poster_path", "genres", "genre_ids",
                  "tags", "person_names", "origin_country", "origin_countries",
                  "original_language", "region", "media_type", "edition", "spec",
                  "original_file_path", "needs_review", "title_auto", "watched",
                  "watched_at", "match_source", "nfo_hash", "added_at", "updated_at"]

_EXTRAS_DDL = """
CREATE TABLE IF NOT EXISTS extras (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  file_path TEXT NOT NULL,
  library_id INTEGER NOT NULL DEFAULT 1,
  movie_id INTEGER,
  show_id INTEGER,           -- v23：剧集花絮归属（movie_id 为空、show_id 有值）
  kind TEXT DEFAULT 'extra',
  updated_at INTEGER DEFAULT 0,
  UNIQUE(library_id, file_path)
);
"""

_EXTRAS_COLUMNS = ["id", "file_path", "library_id", "movie_id", "show_id", "kind",
                   "updated_at"]

_SCAN_STATE_DDL = """
CREATE TABLE IF NOT EXISTS scan_state (
  file_path TEXT NOT NULL,
  library_id INTEGER NOT NULL DEFAULT 1,
  mtime INTEGER DEFAULT 0,
  size INTEGER DEFAULT 0,
  status TEXT DEFAULT '',
  source_revision TEXT NOT NULL DEFAULT '',
  updated_at INTEGER DEFAULT 0,
  PRIMARY KEY (library_id, file_path)
);
"""

# v24：目录整理审计（每次 execute_tv_organize 留痕，支撑撤销/还原；2026-09 事故）
_ORGANIZE_MOVES_DDL = """
CREATE TABLE IF NOT EXISTS organize_moves (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  library_id INTEGER NOT NULL DEFAULT 1,
  show_id INTEGER DEFAULT 0,
  batch_id TEXT NOT NULL DEFAULT '',
  kind TEXT NOT NULL DEFAULT 'file',
  obj TEXT NOT NULL DEFAULT 'file',   -- dir|file：目录移动还原走前缀重写
  action TEXT NOT NULL DEFAULT '',
  from_path TEXT NOT NULL,
  to_path TEXT NOT NULL,
  object_identity TEXT NOT NULL DEFAULT '',
  created_at INTEGER DEFAULT 0,
  undone_at INTEGER DEFAULT 0
);
"""

_ORGANIZE_MOVES_INDEX_DDL = [
    "CREATE INDEX IF NOT EXISTS idx_organize_moves_batch"
    " ON organize_moves(batch_id)",
    "CREATE INDEX IF NOT EXISTS idx_organize_moves_library"
    " ON organize_moves(library_id)",
    "CREATE INDEX IF NOT EXISTS idx_organize_moves_show"
    " ON organize_moves(show_id)",
]

_MEDIA_INFO_DDL = """
CREATE TABLE IF NOT EXISTS media_info (
  kind TEXT NOT NULL DEFAULT 'movie',
  item_id INTEGER NOT NULL,
  container TEXT DEFAULT '',
  duration REAL DEFAULT 0,
  width INTEGER DEFAULT 0,
  height INTEGER DEFAULT 0,
  fps REAL DEFAULT 0,
  vcodec TEXT DEFAULT '',
  acodec TEXT DEFAULT '',
  vbitrate INTEGER DEFAULT 0,
  abitrate INTEGER DEFAULT 0,
  audio_json TEXT DEFAULT '[]',
  sub_json TEXT DEFAULT '[]',
  dv_profile INTEGER DEFAULT 0,
  probe_ver INTEGER DEFAULT 0,
  video_profile TEXT DEFAULT '',
  video_level INTEGER DEFAULT 0,
  bit_depth INTEGER DEFAULT 0,
  pix_fmt TEXT DEFAULT '',
  color_transfer TEXT DEFAULT '',
  color_primaries TEXT DEFAULT '',
  hdr TEXT DEFAULT '',
  dv_bl_compat INTEGER DEFAULT 0,
  hdr10plus INTEGER DEFAULT 0,
  attachments_json TEXT DEFAULT '[]',
  playable INTEGER DEFAULT 0,
  probe_error TEXT DEFAULT '',
  probed_at INTEGER DEFAULT 0,
  source_revision TEXT NOT NULL DEFAULT '',
  PRIMARY KEY (kind, item_id)
);
"""

_MEDIA_INFO_COLUMNS = ["kind", "item_id", "container", "duration", "width", "height", "fps",
                       "vcodec", "acodec", "vbitrate", "abitrate", "audio_json",
                       "sub_json", "dv_profile", "probe_ver", "video_profile",
                       "video_level", "bit_depth", "pix_fmt", "color_transfer",
                       "color_primaries", "hdr", "dv_bl_compat", "hdr10plus",
                       "attachments_json", "playable", "probe_error", "probed_at", "source_revision"]

_PROGRESS_DDL = """
CREATE TABLE IF NOT EXISTS playback_progress (
  kind TEXT NOT NULL DEFAULT 'movie',
  item_id INTEGER NOT NULL,
  position REAL DEFAULT 0,
  duration REAL DEFAULT 0,
  updated_at INTEGER DEFAULT 0,
  PRIMARY KEY (kind, item_id)
);
"""

# TV（v21）：剧/季/集三层元数据镜像（T2 起由 TMDB 刮削回填；T1 只写解析结果）。
_TV_SHOWS_DDL = """
CREATE TABLE IF NOT EXISTS tv_shows (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  library_id INTEGER NOT NULL DEFAULT 1,
  title TEXT DEFAULT '',
  sort_title TEXT DEFAULT '',
  original_title TEXT DEFAULT '',
  year INTEGER,
  overview TEXT DEFAULT '',
  overview_override TEXT DEFAULT '',
  tmdb_id INTEGER,
  imdb_id TEXT DEFAULT '',
  tvdb_id INTEGER,
  tmdb_rating REAL,
  custom_rating REAL,
  poster_path TEXT DEFAULT '',
  backdrop_path TEXT DEFAULT '',
  genres TEXT DEFAULT '[]',
  genre_ids TEXT DEFAULT '[]',
  tags TEXT DEFAULT '[]',
  person_names TEXT DEFAULT '',
  origin_country TEXT DEFAULT '',
  origin_countries TEXT DEFAULT '[]',
  original_language TEXT DEFAULT '',
  region TEXT DEFAULT '',
  status TEXT DEFAULT '',
  first_air_date TEXT DEFAULT '',
  last_air_date TEXT DEFAULT '',
  number_of_seasons INTEGER DEFAULT 0,
  number_of_episodes INTEGER DEFAULT 0,
  episode_run_time INTEGER DEFAULT 0,
  networks TEXT DEFAULT '[]',
  created_by TEXT DEFAULT '[]',
  title_auto INTEGER DEFAULT 0,
  watched INTEGER DEFAULT 0,
  watched_at INTEGER DEFAULT 0,
  needs_review INTEGER DEFAULT 0,
  match_source TEXT DEFAULT '',
  nfo_hash TEXT DEFAULT '',        -- 上次写 tvshow.nfo 的内容哈希（外部改动保护，v22）
  added_at INTEGER DEFAULT 0,
  fetched_at INTEGER DEFAULT 0,
  updated_at INTEGER DEFAULT 0,
  UNIQUE(library_id, title, year)
);
"""

_TV_SEASONS_DDL = """
CREATE TABLE IF NOT EXISTS tv_seasons (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  show_id INTEGER NOT NULL,
  library_id INTEGER NOT NULL DEFAULT 1,
  season INTEGER NOT NULL DEFAULT 0,
  name TEXT DEFAULT '',
  overview TEXT DEFAULT '',
  air_date TEXT DEFAULT '',
  poster_path TEXT DEFAULT '',
  episode_count INTEGER DEFAULT 0,
  tmdb_season_id INTEGER,
  cast TEXT DEFAULT '[]',       -- 本季常驻阵容（tv_season credits 最小集，v26）
  updated_at INTEGER DEFAULT 0,
  UNIQUE(show_id, season)
);
"""

_TV_EPISODES_DDL = """
CREATE TABLE IF NOT EXISTS tv_episodes (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  show_id INTEGER NOT NULL,
  library_id INTEGER NOT NULL DEFAULT 1,
  file_path TEXT NOT NULL,
  season INTEGER DEFAULT 0,
  episode INTEGER DEFAULT 0,
  episode_end INTEGER DEFAULT 0,     -- 一文件多集：覆盖到该集（0=单集，Plex 语义）
  absolute_number INTEGER,           -- 绝对集号（动画/长篇，T2 用于映射季集）
  tmdb_episode_id INTEGER,
  title TEXT DEFAULT '',
  overview TEXT DEFAULT '',
  still_path TEXT DEFAULT '',
  air_date TEXT DEFAULT '',
  runtime INTEGER DEFAULT 0,
  tmdb_rating REAL,
  watched INTEGER DEFAULT 0,
  watched_at INTEGER DEFAULT 0,
  missing INTEGER DEFAULT 0,
  needs_review INTEGER DEFAULT 0,  -- v23：刮削后 TMDB 无对应集（手动指定集号）
  local_only INTEGER DEFAULT 0,    -- v25：确认「TMDB 无对应集」的本地集（重刮不覆盖）
  episode_credits TEXT DEFAULT '{}', -- v26：单集客串+导演（季详情 episodes[] 条目）
  nfo_hash TEXT DEFAULT '',        -- 上次写该集 NFO 的内容哈希（外部改动保护，v22）
  added_at INTEGER DEFAULT 0,
  updated_at INTEGER DEFAULT 0,
  UNIQUE(library_id, file_path)
);
"""

# 手工合集跟随媒体库隔离（v18）：成员可跨同一媒体库内的视频库，唯一键 (media_library_id, name)。
_COLLECTIONS_DDL = """
CREATE TABLE IF NOT EXISTS collections (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL,
  overview TEXT DEFAULT '',
  poster_path TEXT DEFAULT '',
  tmdb_collection_id INTEGER,
  media_library_id INTEGER NOT NULL DEFAULT 1,
  created_at INTEGER DEFAULT 0,
  updated_at INTEGER DEFAULT 0,
  UNIQUE(media_library_id, name)
);
"""

# v16 形态（视频库级）：仅供 _m16 迁移步骤使用，勿改。
_COLLECTIONS_V16_DDL = """
CREATE TABLE IF NOT EXISTS collections (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL,
  overview TEXT DEFAULT '',
  poster_path TEXT DEFAULT '',
  tmdb_collection_id INTEGER,
  library_id INTEGER NOT NULL DEFAULT 1,
  created_at INTEGER DEFAULT 0,
  updated_at INTEGER DEFAULT 0,
  UNIQUE(library_id, name)
);
"""

_COLLECTIONS_V16_COLUMNS = ["id", "name", "overview", "poster_path", "tmdb_collection_id",
                            "library_id", "created_at", "updated_at"]

_COLLECTIONS_COLUMNS = ["id", "name", "overview", "poster_path", "tmdb_collection_id",
                        "media_library_id", "created_at", "updated_at"]

# 成员以海报粒度存放（有 tmdb_id 存 movie_tmdb_id，无则存 movie_id），与海报墙分组键一致。
_COLLECTION_MEMBERS_DDL = """
CREATE TABLE IF NOT EXISTS collection_members (
  collection_id INTEGER NOT NULL,
  movie_tmdb_id INTEGER,
  movie_id INTEGER,
  sort_order INTEGER DEFAULT 0,
  added_at INTEGER DEFAULT 0,
  PRIMARY KEY (collection_id, movie_tmdb_id, movie_id)
);
CREATE INDEX IF NOT EXISTS idx_members_collection ON collection_members(collection_id);
CREATE INDEX IF NOT EXISTS idx_members_tmdb ON collection_members(movie_tmdb_id);
CREATE INDEX IF NOT EXISTS idx_members_movie ON collection_members(movie_id);
"""

# TMDB远端镜像（v21 起复合主键 `(media_type, tmdb_id)`）：电影与剧集共用一张缓存，
# 数值 id 空间独立（movie 550 与 tv 550 是不同条目），必须带 media_type 区分。
# movies 表的 TMDB 列只是它的物化副本：对外只经 copy_tmdb_to_movie() 复制。
_TMDB_CACHE_DDL = """
CREATE TABLE IF NOT EXISTS tmdb_cache (
  tmdb_id INTEGER NOT NULL,
  media_type TEXT NOT NULL DEFAULT 'movie',
  title TEXT DEFAULT '',
  original_title TEXT DEFAULT '',
  year INTEGER,
  overview TEXT DEFAULT '',
  imdb_id TEXT DEFAULT '',
  tmdb_rating REAL,
  genres TEXT DEFAULT '[]',
  genre_ids TEXT DEFAULT '[]',
  origin_country TEXT DEFAULT '',
  origin_countries TEXT DEFAULT '[]',
  original_language TEXT DEFAULT '',
  region TEXT DEFAULT '',
  poster_tmdb_path TEXT DEFAULT '',
  credits TEXT DEFAULT '{"cast":[],"crew":[]}',
  collection_tmdb_id INTEGER,
  collection_name TEXT DEFAULT '',
  collection_poster_path TEXT DEFAULT '',
  collection_checked_at INTEGER DEFAULT 0,
  fetched_at INTEGER DEFAULT 0,
  source TEXT DEFAULT 'tmdb',
  payload_json TEXT DEFAULT '{}',
  premiered TEXT DEFAULT '',
  tagline TEXT DEFAULT '',
  runtime INTEGER DEFAULT 0,
  studios TEXT DEFAULT '[]',
  backdrop_tmdb_path TEXT DEFAULT '',
  logo_tmdb_path TEXT DEFAULT '',
  poster_override TEXT DEFAULT '',  -- v19：用户在候选海报里的手工选择（刷新不覆盖）
  seasons_json TEXT DEFAULT '{}',   -- v27：TV 各季详情压缩缓存（离线重放集名/简介/剧照，
                                    -- 不触网；`{season: detail}`，仅 detail 精简形态）
  PRIMARY KEY (media_type, tmdb_id)
);
"""
# 注：索引单独一条语句（`_rebuild_table` 要求 DDL 单语句，不能内联 CREATE INDEX）。
_TMDB_CACHE_INDEX_DDL = "CREATE INDEX IF NOT EXISTS idx_tmdb_cache_tmdb ON tmdb_cache(tmdb_id);"

# 外部元数据源（v27，Phase 2）：无 token / 离线降级来源的完整元数据落库。
# 与 tmdb_cache 平行：身份是 (source, source_id)，tmdb_id 可空（不伪造 TMDB 身份）。
# payload_json 存标准化 detail（overview/genres/people/episodes…），供 apply/再次绑定回放。
_EXTERNAL_META_DDL = """
CREATE TABLE IF NOT EXISTS external_meta (
  source TEXT NOT NULL,
  source_id TEXT NOT NULL DEFAULT '',
  kind TEXT NOT NULL DEFAULT 'movie',
  title TEXT DEFAULT '',
  original_title TEXT DEFAULT '',
  year INTEGER,
  tmdb_id INTEGER,
  imdb_id TEXT DEFAULT '',
  tvdb_id INTEGER,
  poster_url TEXT DEFAULT '',
  backdrop_url TEXT DEFAULT '',
  payload_json TEXT DEFAULT '{}',
  fetched_at INTEGER DEFAULT 0,
  PRIMARY KEY (source, source_id)
);
CREATE INDEX IF NOT EXISTS idx_external_meta_tmdb ON external_meta(tmdb_id);
CREATE INDEX IF NOT EXISTS idx_external_meta_imdb ON external_meta(imdb_id);
"""

# 迁移用：重建前的列清单（与 _TMDB_CACHE_DDL 字段一致，media_type 单独搬运）。
_TMDB_CACHE_COLUMNS = ["tmdb_id", "media_type", "title", "original_title", "year",
                       "overview", "imdb_id", "tmdb_rating", "genres", "genre_ids",
                       "origin_country", "origin_countries", "original_language", "region",
                       "poster_tmdb_path", "credits", "collection_tmdb_id",
                       "collection_name", "collection_poster_path", "collection_checked_at",
                       "fetched_at", "source", "payload_json", "premiered", "tagline",
                       "runtime", "studios", "backdrop_tmdb_path", "logo_tmdb_path",
                       "poster_override"]

_REST_DDL = """
CREATE TABLE IF NOT EXISTS persons (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  tmdb_id INTEGER UNIQUE,
  name TEXT DEFAULT '',
  avatar TEXT DEFAULT '',
  biography TEXT DEFAULT '',
  birthday TEXT DEFAULT '',
  place_of_birth TEXT DEFAULT ''
);
CREATE TABLE IF NOT EXISTS movie_person (
  movie_id INTEGER NOT NULL,
  person_id INTEGER NOT NULL,
  role TEXT NOT NULL,
  character_name TEXT DEFAULT '',
  cast_order INTEGER DEFAULT 99,
  PRIMARY KEY (movie_id, person_id, role)
);
-- 花絮归属：file_path 唯一；movie_id 为 NULL 表示未归属（orphan）；kind 见 scanner.extra_kind
CREATE INDEX IF NOT EXISTS idx_movie_person_person ON movie_person(person_id);

-- 应用配置 KV（设置页可写）：TMDB 密钥/代理/语言等。DB 非空值优先于环境变量，
-- 缺 key/空串一律回落 env（.env 只做首次启动兜底）。
CREATE TABLE IF NOT EXISTS app_settings (
  key TEXT PRIMARY KEY,
  value TEXT DEFAULT '',
  updated_at INTEGER DEFAULT 0
);
-- 离线/降级匹配候选索引（D7）：tmdb_cache、NFO、外部 provider 结果的统一检索面。
CREATE TABLE IF NOT EXISTS match_index (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  source TEXT NOT NULL,
  source_id TEXT NOT NULL DEFAULT '',
  kind TEXT NOT NULL DEFAULT 'movie',
  title TEXT DEFAULT '',
  original_title TEXT DEFAULT '',
  alt_titles TEXT DEFAULT '',    -- v27：别名表（TMDB alternative_titles / 外部源别名，
                                 -- 换行拼接；LIKE 部分词召回，提升离线匹配命中）
  year INTEGER,
  tmdb_id INTEGER,
  imdb_id TEXT DEFAULT '',
  payload TEXT DEFAULT '{}',
  fetched_at INTEGER DEFAULT 0,
  UNIQUE(source, source_id)
);
CREATE INDEX IF NOT EXISTS idx_match_index_tmdb ON match_index(tmdb_id);
CREATE VIRTUAL TABLE IF NOT EXISTS match_index_fts USING fts5(
  title, original_title, tokenize='unicode61'
);
CREATE VIRTUAL TABLE IF NOT EXISTS movies_fts USING fts5(
  title, original_title, overview, person_names, tags, genres,
  tokenize='unicode61'
);
DROP TRIGGER IF EXISTS movies_ai;
DROP TRIGGER IF EXISTS movies_ad;
DROP TRIGGER IF EXISTS movies_au;
"""

_SCAN_ROOTS_DDL = """
CREATE TABLE IF NOT EXISTS library_scan_roots (
  library_id INTEGER PRIMARY KEY, accepted TEXT NOT NULL DEFAULT '',
  candidate TEXT NOT NULL DEFAULT '', token TEXT NOT NULL DEFAULT ''
);
"""

_TV_WATCHLIST_STATEMENTS = (
    """CREATE TABLE IF NOT EXISTS tv_local_watchlist (
      media_library_id INTEGER NOT NULL,
      viewing_mode TEXT NOT NULL CHECK(viewing_mode IN ('normal','children','private')),
      library_id INTEGER NOT NULL,
      kind TEXT NOT NULL CHECK(kind IN ('movie','show')),
      target_id INTEGER NOT NULL CHECK(target_id!=0),
      added_at REAL NOT NULL,
      PRIMARY KEY(media_library_id,viewing_mode,library_id,kind,target_id)
    )""",
    "CREATE INDEX IF NOT EXISTS idx_tv_watchlist_library ON tv_local_watchlist(library_id)",
    "CREATE INDEX IF NOT EXISTS idx_tv_watchlist_target ON tv_local_watchlist(kind,target_id)",
)

SCHEMA = "".join([_MEDIA_LIBRARIES_DDL, _LIBRARIES_DDL, _SCAN_ROOTS_DDL, _MOVIES_DDL, _EXTRAS_DDL,
                  _SCAN_STATE_DDL, _ORGANIZE_MOVES_DDL, _MEDIA_INFO_DDL, _PROGRESS_DDL,
                  _TV_SHOWS_DDL,
                  _TV_SEASONS_DDL, _TV_EPISODES_DDL, _COLLECTIONS_DDL,
                  _COLLECTION_MEMBERS_DDL, _TMDB_CACHE_DDL, _TMDB_CACHE_INDEX_DDL,
                  _EXTERNAL_META_DDL, _REST_DDL,
                  ";\n".join(ONLINE_SCHEMA_STATEMENTS) + ";\n",
                  ITEM_TRAITS_DDL + ";\n",
                  ";\n".join(NETWORK_SCHEMA_STATEMENTS) + ";\n",
                  ";\n".join(ONLINE_STATE_SCHEMA_STATEMENTS) + ";\n",
                  ";\n".join(ONLINE_ARTWORK_SCHEMA_STATEMENTS) + ";\n",
                  ";\n".join(ONLINE_CACHE_SCHEMA_STATEMENTS) + ";\n",
                  ";\n".join(LIVE_SCHEMA) + ";\n",
                  ";\n".join(_TV_WATCHLIST_STATEMENTS) + ";\n"])

_MOVIE_INDEX_DDL = [
    "CREATE INDEX IF NOT EXISTS idx_movies_year ON movies(year)",
    "CREATE INDEX IF NOT EXISTS idx_movies_region ON movies(region)",
    "CREATE INDEX IF NOT EXISTS idx_movies_origin ON movies(origin_country)",
    "CREATE INDEX IF NOT EXISTS idx_movies_tmdb ON movies(tmdb_id)",
    "CREATE INDEX IF NOT EXISTS idx_movies_watched ON movies(watched)",
]

_MOVIE_LIBRARY_INDEX_DDL = "CREATE INDEX IF NOT EXISTS idx_movies_library ON movies(library_id)"

_EXTRAS_INDEX_DDL = [
    "CREATE INDEX IF NOT EXISTS idx_extras_movie ON extras(movie_id)",
    "CREATE INDEX IF NOT EXISTS idx_extras_show ON extras(show_id)",
    "CREATE INDEX IF NOT EXISTS idx_extras_library ON extras(library_id)",
]


def _conn() -> sqlite3.Connection:
    ensure_dirs()
    # R02-D2：一调用一连接；5s busy_timeout 防并发写瞬时 SQLITE_BUSY，
    # synchronous=NORMAL 配合 WAL（WAL 在 init_db 里设置，持久于库文件）
    from .viewing_scope import ScopedConnection, install
    c = sqlite3.connect(DB_PATH, check_same_thread=False, timeout=5.0, factory=ScopedConnection)
    c.row_factory = sqlite3.Row
    c.execute("PRAGMA busy_timeout=5000")
    c.execute("PRAGMA synchronous=NORMAL")
    install(c)
    return c


# TMDB镜像列（movies 中的物化副本，只能经 copy_tmdb_to_movie() 从 tmdb_cache 复制）
TMDB_FIELDS = {"title", "original_title", "year", "overview",
               "tmdb_id", "imdb_id", "tmdb_rating",
               "genres", "genre_ids",
               "origin_country", "origin_countries", "original_language",
               "region", "media_type"}
# 本地自有列（PATCH/rename/tags/评分等，只能经本地写路径修改，不碰 cache）
LOCAL_FIELDS = {"file_path", "title", "title_auto", "overview_override",
                "douban_rating", "custom_rating", "tags", "needs_review",
                "edition", "spec", "original_file_path",
                "watched", "watched_at"}


# 设置页可写的配置键白名单（与 config.effective_* 对应）
APP_SETTING_KEYS = {"tmdb_read_token", "tmdb_api_key", "tmdb_proxy",
                    "tmdb_language", "tmdb_image_base", "jzmedia_token",
                    "cache_limits",
                    "ai_enabled", "ai_provider", "ai_base_url", "ai_model", "ai_api_key",
                    "ai_timeout_seconds", "ai_daily_limit",
                    # 内部状态（不经 /api/settings 暴露，由各业务服务读写）
                    "metadata_provider_state", "onboarding_state", "server_id", "online_enabled",
                    "online_network_default"}


SCHEMA_VERSION = 45


def _columns(c, table: str) -> set:
    return {r["name"] for r in c.execute(f"PRAGMA table_info({table})")}


def _has_column(c, table: str, col: str) -> bool:
    return col in _columns(c, table)


def _ensure_columns(c, table: str, cols) -> None:
    have = _columns(c, table)
    for name, ddl in cols:
        if name not in have:
            c.execute(ddl)


def _rebuild_table(c, table: str, ddl: str, columns: list[str],
                   copy_extra: str = "", extra_values: str = "") -> None:
    """按新 DDL 重建表并搬运交集列（SQLite 无法改内联 UNIQUE/PK）。
    copy_extra/extra_values 用于给新列填常量，如 library_id。"""
    old_cols = _columns(c, table)
    new_ddl = ddl.replace(f"CREATE TABLE IF NOT EXISTS {table}",
                          f"CREATE TABLE {table}_new", 1)
    c.execute(new_ddl)
    shared = [col for col in columns if col in old_cols]
    cols_sql = ", ".join(shared)
    extra_sql = f", {copy_extra}" if copy_extra else ""
    extra_sel = f", {extra_values}" if extra_values else ""
    c.execute(f"INSERT INTO {table}_new ({cols_sql}{extra_sql}) "
              f"SELECT {cols_sql}{extra_sel} FROM {table}")
    c.execute(f"DROP TABLE {table}")
    c.execute(f"ALTER TABLE {table}_new RENAME TO {table}")


def _seed_default_library(c) -> None:
    """libraries 为空时按 MEDIA_ROOT 播种默认媒体库+视频库（v12 自举/v17 两层；幂等）。"""
    row = c.execute("SELECT COUNT(*) AS n FROM libraries").fetchone()
    if int(row["n"] or 0) > 0:
        return
    root = settings.media_root or "./media"
    try:
        name = os.path.basename(os.path.normpath(root)) or "默认库"
    except (OSError, ValueError):
        name = "默认库"
    now = int(time.time())
    have = c.execute("SELECT COUNT(*) AS n FROM media_libraries").fetchone()
    if int(have["n"] or 0) == 0:
        c.execute(
            "INSERT INTO media_libraries(id, name, source, path, read_only, auto_mount,"
            " enabled, sort_order, created_at, updated_at)"
            " VALUES(?, ?, 'local', ?, 0, 1, 1, 0, ?, ?)",
            (DEFAULT_LIBRARY_ID, name, root, now, now))
    c.execute(
        "INSERT INTO libraries(id, media_library_id, name, kind, subpath, path, enabled,"
        " sort_order, naming_profile, artwork_mode, created_at, updated_at)"
        " VALUES(?, ?, ?, 'movie', '', ?, 1, 0, 'kodi', 'nfo', ?, ?)",
        (DEFAULT_LIBRARY_ID, DEFAULT_LIBRARY_ID, name, root, now, now))
    logger.info("多库迁移：默认媒体库 id=%s name=%s path=%s", DEFAULT_LIBRARY_ID, name, root)


def _migrate(c) -> bool:
    """按 user_version 顺序应用迁移（评审 B9/R02-D1：替代启动时 ad-hoc ALTER 探测）。
    每一步都必须幂等；老库无需人工干预，新库由 SCHEMA 建全量后直接把版本推到最新。"""
    try:
        version = int(c.execute("PRAGMA user_version").fetchone()[0] or 0)
    except (TypeError, ValueError):
        version = 0
    refresh_movie_fts = False
    for v, fn in _MIGRATION_STEPS:
        if version < v:
            fn(c)
            version = v
            if v not in (40, 41, 42, 43, 44, 45):  # No changes to searchable movie data.
                refresh_movie_fts = True
    try:
        c.execute(f"PRAGMA user_version = {int(version)}")
    except sqlite3.OperationalError as e:
        logger.warning("set user_version failed: %s", e)
    return refresh_movie_fts


# v1：movies 基础补充列 + persons.avatar
def _m1(c) -> None:
    _ensure_columns(c, "movies", [
        ("person_names", "ALTER TABLE movies ADD COLUMN person_names TEXT DEFAULT ''"),
        ("needs_review", "ALTER TABLE movies ADD COLUMN needs_review INTEGER DEFAULT 0"),
    ])
    if "avatar" not in _columns(c, "persons"):
        c.execute("ALTER TABLE persons ADD COLUMN avatar TEXT DEFAULT ''")


# v2：产地/语言/大区/媒体类型
def _m2(c) -> None:
    _ensure_columns(c, "movies", [
        ("origin_country", "ALTER TABLE movies ADD COLUMN origin_country TEXT DEFAULT ''"),
        ("origin_countries", "ALTER TABLE movies ADD COLUMN origin_countries TEXT DEFAULT '[]'"),
        ("original_language", "ALTER TABLE movies ADD COLUMN original_language TEXT DEFAULT ''"),
        ("region", "ALTER TABLE movies ADD COLUMN region TEXT DEFAULT ''"),
        ("genre_ids", "ALTER TABLE movies ADD COLUMN genre_ids TEXT DEFAULT '[]'"),
        ("media_type", "ALTER TABLE movies ADD COLUMN media_type TEXT DEFAULT 'movie'"),
    ])


# v3：版本/规格/原始路径/观看
def _m3(c) -> None:
    _ensure_columns(c, "movies", [
        ("edition", "ALTER TABLE movies ADD COLUMN edition TEXT DEFAULT ''"),
        ("spec", "ALTER TABLE movies ADD COLUMN spec TEXT DEFAULT ''"),
        ("original_file_path", "ALTER TABLE movies ADD COLUMN original_file_path TEXT DEFAULT ''"),
        ("watched", "ALTER TABLE movies ADD COLUMN watched INTEGER DEFAULT 0"),
        ("watched_at", "ALTER TABLE movies ADD COLUMN watched_at INTEGER DEFAULT 0"),
    ])


# v4：人物扩展（渐进 bio 等）
def _m4(c) -> None:
    _ensure_columns(c, "persons", [
        ("biography", "ALTER TABLE persons ADD COLUMN biography TEXT DEFAULT ''"),
        ("birthday", "ALTER TABLE persons ADD COLUMN birthday TEXT DEFAULT ''"),
        ("place_of_birth", "ALTER TABLE persons ADD COLUMN place_of_birth TEXT DEFAULT ''"),
        ("profile_tmdb_path", "ALTER TABLE persons ADD COLUMN profile_tmdb_path TEXT DEFAULT ''"),
        ("fetched_at", "ALTER TABLE persons ADD COLUMN fetched_at INTEGER DEFAULT 0"),
        ("bio_fetched_at", "ALTER TABLE persons ADD COLUMN bio_fetched_at INTEGER DEFAULT 0"),
        ("bio_lang", "ALTER TABLE persons ADD COLUMN bio_lang TEXT DEFAULT ''"),
    ])


# v5：tmdb_cache 系列信息列
def _m5(c) -> None:
    _ensure_columns(c, "tmdb_cache", [
        ("collection_tmdb_id", "ALTER TABLE tmdb_cache ADD COLUMN collection_tmdb_id INTEGER"),
        ("collection_name", "ALTER TABLE tmdb_cache ADD COLUMN collection_name TEXT DEFAULT ''"),
        ("collection_poster_path", "ALTER TABLE tmdb_cache ADD COLUMN collection_poster_path TEXT DEFAULT ''"),
        ("collection_checked_at", "ALTER TABLE tmdb_cache ADD COLUMN collection_checked_at INTEGER DEFAULT 0"),
    ])


# v6：media_info 探测结构扩展（probe_ver 低会触发重探）
def _m6(c) -> None:
    _ensure_columns(c, "media_info", [
        ("dv_profile", "ALTER TABLE media_info ADD COLUMN dv_profile INTEGER DEFAULT 0"),
        ("probe_ver", "ALTER TABLE media_info ADD COLUMN probe_ver INTEGER DEFAULT 0"),
        ("video_profile", "ALTER TABLE media_info ADD COLUMN video_profile TEXT DEFAULT ''"),
        ("video_level", "ALTER TABLE media_info ADD COLUMN video_level INTEGER DEFAULT 0"),
        ("bit_depth", "ALTER TABLE media_info ADD COLUMN bit_depth INTEGER DEFAULT 0"),
        ("pix_fmt", "ALTER TABLE media_info ADD COLUMN pix_fmt TEXT DEFAULT ''"),
        ("color_transfer", "ALTER TABLE media_info ADD COLUMN color_transfer TEXT DEFAULT ''"),
        ("color_primaries", "ALTER TABLE media_info ADD COLUMN color_primaries TEXT DEFAULT ''"),
        ("hdr", "ALTER TABLE media_info ADD COLUMN hdr TEXT DEFAULT ''"),
        ("dv_bl_compat", "ALTER TABLE media_info ADD COLUMN dv_bl_compat INTEGER DEFAULT 0"),
        ("hdr10plus", "ALTER TABLE media_info ADD COLUMN hdr10plus INTEGER DEFAULT 0"),
        ("attachments_json", "ALTER TABLE media_info ADD COLUMN attachments_json TEXT DEFAULT '[]'"),
    ])


# v7：过滤/缓存索引
def _m7(c) -> None:
    for ddl in _MOVIE_INDEX_DDL + [
        "CREATE INDEX IF NOT EXISTS idx_cache_fetched ON tmdb_cache(fetched_at)",
        "CREATE INDEX IF NOT EXISTS idx_scan_state_updated ON scan_state(updated_at)",
    ]:
        c.execute(ddl)


# v8：原始路径种子（老行=最早已知路径；新行由 upsert 写真实原始路径）
def _m8(c) -> None:
    c.execute("UPDATE movies SET original_file_path=file_path "
              "WHERE original_file_path IS NULL OR original_file_path=''")


# v9：扫描增量状态表
def _m9(c) -> None:
    c.execute(_SCAN_STATE_DDL)


# v10：补 person 侧回查与 extras 归属索引（评审 R02-B7）
def _m10(c) -> None:
    c.execute("CREATE INDEX IF NOT EXISTS idx_movie_person_person ON movie_person(person_id)")
    c.execute("CREATE INDEX IF NOT EXISTS idx_extras_movie ON extras(movie_id)")


# v11：标题来源标记 + 存量自动愈合（修复「文件名标题挡住 TMDB 标题」回归）
def _m11(c) -> None:
    _ensure_columns(c, "movies", [
        ("title_auto", "ALTER TABLE movies ADD COLUMN title_auto INTEGER DEFAULT 0"),
    ])
    try:
        from ..scanner.parse import parse_filename, normalize_title
    except Exception as e:   # 解析器不可用时跳过回填（只加列）
        logger.warning("title_auto backfill skipped: %s", e)
        return
    rows = c.execute("SELECT id, file_path, title, tmdb_id FROM movies "
                     "WHERE title IS NOT NULL AND title != ''").fetchall()
    healed = 0
    for r in rows:
        try:
            base = os.path.basename(str(r["file_path"] or "").replace("\\", "/"))
            parsed = normalize_title(parse_filename(base).get("title") or "")
        except Exception:
            continue
        if not parsed or parsed != r["title"]:
            continue
        # 标题与「按路径反解」一致 → 视为扫描自动写入，允许 TMDB 覆盖
        c.execute("UPDATE movies SET title_auto=1 WHERE id=?", (r["id"],))
        tid = r["tmdb_id"]
        if not tid:
            continue
        crow = c.execute("SELECT title FROM tmdb_cache WHERE tmdb_id=?", (tid,)).fetchone()
        cache_title = (crow["title"] if crow else "") or ""
        if cache_title and cache_title != r["title"]:
            c.execute("UPDATE movies SET title=?, title_auto=0 WHERE id=?",
                      (cache_title, r["id"]))
            healed += 1
    if healed:
        logger.info("title_auto migration healed %s titles from tmdb_cache", healed)


# v12：多库（libraries + library_id 分区）+ 离线匹配索引 + TMDB 快照字段
def _m12(c) -> None:
    _seed_default_library(c)
    if _has_column(c, "movies", "library_id"):
        _ensure_columns(c, "movies", [
            ("match_source", "ALTER TABLE movies ADD COLUMN match_source TEXT DEFAULT ''"),
            ("nfo_hash", "ALTER TABLE movies ADD COLUMN nfo_hash TEXT DEFAULT ''"),
        ])
    else:
        _rebuild_table(c, "movies", _MOVIES_DDL, _MOVIE_COLUMNS,
                       copy_extra="library_id",
                       extra_values=str(DEFAULT_LIBRARY_ID))
    for ddl in _MOVIE_INDEX_DDL:
        c.execute(ddl)
    c.execute(_MOVIE_LIBRARY_INDEX_DDL)
    if _has_column(c, "extras", "library_id"):
        pass
    else:
        _rebuild_table(c, "extras", _EXTRAS_DDL, _EXTRAS_COLUMNS,
                       copy_extra="library_id",
                       extra_values=str(DEFAULT_LIBRARY_ID))
    for ddl in _EXTRAS_INDEX_DDL:
        c.execute(ddl)
    if not _has_column(c, "scan_state", "library_id"):
        _rebuild_table(c, "scan_state", _SCAN_STATE_DDL,
                       ["file_path", "library_id", "mtime", "size", "status", "updated_at", "source_revision"],
                       copy_extra="library_id",
                       extra_values=str(DEFAULT_LIBRARY_ID))
    _ensure_columns(c, "collections", [
        ("library_id", "ALTER TABLE collections ADD COLUMN library_id INTEGER NOT NULL DEFAULT 1"),
    ])
    _ensure_columns(c, "tmdb_cache", [
        ("source", "ALTER TABLE tmdb_cache ADD COLUMN source TEXT DEFAULT 'tmdb'"),
        ("payload_json", "ALTER TABLE tmdb_cache ADD COLUMN payload_json TEXT DEFAULT '{}'"),
        ("premiered", "ALTER TABLE tmdb_cache ADD COLUMN premiered TEXT DEFAULT ''"),
        ("tagline", "ALTER TABLE tmdb_cache ADD COLUMN tagline TEXT DEFAULT ''"),
        ("runtime", "ALTER TABLE tmdb_cache ADD COLUMN runtime INTEGER DEFAULT 0"),
        ("studios", "ALTER TABLE tmdb_cache ADD COLUMN studios TEXT DEFAULT '[]'"),
        ("backdrop_tmdb_path", "ALTER TABLE tmdb_cache ADD COLUMN backdrop_tmdb_path TEXT DEFAULT ''"),
        ("logo_tmdb_path", "ALTER TABLE tmdb_cache ADD COLUMN logo_tmdb_path TEXT DEFAULT ''"),
    ])


def _m13_rebuild_media_info(c) -> None:
    """旧 media_info(movie_id PK) → (kind, item_id) 复合键；movie_id → item_id。"""
    old_cols = _columns(c, "media_info")
    c.execute(_MEDIA_INFO_DDL.replace(
        "CREATE TABLE IF NOT EXISTS media_info", "CREATE TABLE media_info_new", 1))
    shared = [col for col in _MEDIA_INFO_COLUMNS
              if col in old_cols and col not in ("kind", "item_id")]
    cols_sql = ", ".join(shared)
    if "movie_id" in old_cols and shared:
        c.execute(f"INSERT INTO media_info_new (kind, item_id, {cols_sql})"
                  f" SELECT 'movie', movie_id, {cols_sql} FROM media_info")
    c.execute("DROP TABLE media_info")
    c.execute("ALTER TABLE media_info_new RENAME TO media_info")


def _m13_rebuild_progress(c) -> None:
    """旧 playback_progress(version_id PK) → (kind, item_id) 复合键。"""
    old_cols = _columns(c, "playback_progress")
    c.execute(_PROGRESS_DDL.replace(
        "CREATE TABLE IF NOT EXISTS playback_progress",
        "CREATE TABLE playback_progress_new", 1))
    shared = [col for col in ("position", "duration", "updated_at") if col in old_cols]
    cols_sql = ", ".join(shared)
    if "version_id" in old_cols and shared:
        c.execute(f"INSERT INTO playback_progress_new (kind, item_id, {cols_sql})"
                  f" SELECT 'movie', version_id, {cols_sql} FROM playback_progress")
    c.execute("DROP TABLE playback_progress")
    c.execute("ALTER TABLE playback_progress_new RENAME TO playback_progress")


def _m13(c) -> None:
    """TV 只读清单表 + media_info/playback_progress 复合键。"""
    if not _has_column(c, "media_info", "kind"):
        _m13_rebuild_media_info(c)
    if not _has_column(c, "playback_progress", "kind"):
        _m13_rebuild_progress(c)
    c.execute(_TV_SHOWS_DDL)
    c.execute(_TV_EPISODES_DDL)
    c.execute("CREATE INDEX IF NOT EXISTS idx_tv_shows_library ON tv_shows(library_id)")
    c.execute("CREATE INDEX IF NOT EXISTS idx_tv_episodes_show ON tv_episodes(show_id)")
    c.execute("CREATE INDEX IF NOT EXISTS idx_tv_episodes_library ON tv_episodes(library_id)")


def _m14(c) -> None:
    """远程库 path 归一为固定挂载点（app.mounts 按 data_dir/mounts/lib_<id> 挂载，
    path 必须同源，否则扫描用错目录；本地库不动）。"""
    try:
        rows = c.execute("SELECT id, path FROM libraries"
                         " WHERE source IN ('smb','nfs')").fetchall()
    except sqlite3.OperationalError:
        return
    for r in rows:
        want = mount_point(int(r["id"]))
        if (r["path"] or "") != want:
            c.execute("UPDATE libraries SET path=? WHERE id=?",
                      (want, int(r["id"])))
            logger.info("远程库 path 归一 lib=%s -> %s", r["id"], want)


def _m15(c) -> None:
    """存储身份（防重复入库）+ SMB 连接地址分离（display_host vs connect_host）。

    - `storage_identity`：本地=realpath；SMB=host/share/subpath；NFS=export。
      存量行回填；不设 UNIQUE（历史重复行保留，新建时守卫）。
    - `smb_connect_host`：Tailscale/内网可达地址（空=与 smb_host 相同）。
    """
    if not _has_column(c, "libraries", "source"):
        return   # v17 新 schema：连接字段在 media_libraries，无需回填
    _ensure_columns(c, "libraries", [
        ("smb_connect_host", "ALTER TABLE libraries ADD COLUMN smb_connect_host TEXT DEFAULT ''"),
        ("storage_identity", "ALTER TABLE libraries ADD COLUMN storage_identity TEXT DEFAULT ''"),
    ])
    try:
        rows = c.execute("SELECT * FROM libraries").fetchall()
    except sqlite3.OperationalError:
        return
    for r in rows:
        ident = _identity_of(dict(r))
        if ident and (r["storage_identity"] or "") != ident:
            c.execute("UPDATE libraries SET storage_identity=? WHERE id=?",
                      (ident, int(r["id"])))
    c.execute("CREATE INDEX IF NOT EXISTS idx_libraries_identity"
              " ON libraries(storage_identity)")


def _identity_of(lib: dict) -> str:
    """存储身份哈希源串（模块级：迁移与 store.libraries 共用，避免双实现）。"""
    source = str(lib.get("source") or "local")
    if source == "local":
        try:
            return "local:" + os.path.realpath(str(lib.get("path") or ""))
        except (OSError, ValueError):
            return ""
    if source == "smb":
        # 身份用展示主机名（connect_host 只是访问方式，不应改变存储身份）
        host = str(lib.get("smb_host") or "").strip().lower()
        share = str(lib.get("smb_share") or "").strip().strip("/").lower()
        sub = str(lib.get("smb_subpath") or "").strip().strip("/").lower()
        return f"smb:{host}/{share}/{sub}" if host and share else ""
    if source == "nfs":
        return "nfs:" + str(lib.get("nfs_export") or "").strip().lower()
    return ""


def _m16(c) -> None:
    """合集按库隔离：去掉全局 UNIQUE(name)，改 UNIQUE(library_id, name)（用户反馈：同名合集
    应在不同库各自存在，此前跨库建同名合集被全局唯一挡下）。旧约束更严，重建不会冲突。
    v18 起合集改媒体库级，本步保留 v16 冻结形态（勿改用新 DDL）。"""
    _rebuild_table(c, "collections", _COLLECTIONS_V16_DDL, _COLLECTIONS_V16_COLUMNS)
    c.execute("CREATE INDEX IF NOT EXISTS idx_collections_library ON collections(library_id)")


# v17：媒体库（连接/根）→ 视频库（子目录 + 类型）两层。
# - 每个旧库行原 id 建同名媒体库（挂载点 lib_<id>、影片归属 id 全部保持）；
# - 远程库把旧 smb_subpath 最后一段下沉为视频库 subpath，其余归媒体库（Movies → "" + Movies）；
# - 本地库若全部记录都在同一顶层子目录，自动拆出该视频库并去掉路径前缀（保留已匹配数据）；
# - libraries.path 改为「媒体根 + subpath」派生生效根（读写两端唯一入口）。
_VIDEO_PATH_COLS = (("movies", "file_path"), ("extras", "file_path"),
                    ("scan_state", "file_path"), ("tv_episodes", "file_path"))


def _m17_guess_subdir(c, library_id: int) -> str:
    """本地库：全部记录共享唯一顶层子目录时返回该目录名，否则 ''（含根级文件即不拆）。"""
    tops: set[str] = set()
    found = False
    for table, col in _VIDEO_PATH_COLS:
        try:
            rows = c.execute(f"SELECT {col} AS p FROM {table} WHERE library_id=?",
                             (library_id,)).fetchall()
        except sqlite3.OperationalError:
            continue
        for r in rows:
            p = str(r["p"] or "").replace("\\", "/").strip("/")
            if not p:
                continue
            if "/" not in p:
                return ""
            tops.add(p.split("/", 1)[0])
            found = True
    if not found or len(tops) != 1:
        return ""
    return tops.pop()


def _m17_rebase(c, library_id: int, prefix: str) -> None:
    """拆分本地库：把记录相对路径去掉 `prefix/` 前缀（含 original_file_path 审计路径）。"""
    pref = prefix.strip("/") + "/"
    start = len(pref) + 1   # SQLite substr 1-based
    for table, col in _VIDEO_PATH_COLS:
        try:
            c.execute(f"UPDATE {table} SET {col}=substr({col}, ?)"
                      f" WHERE library_id=? AND {col} LIKE ?",
                      (start, library_id, pref + "%"))
        except sqlite3.OperationalError as e:
            logger.debug("v17 rebase skip %s: %s", table, e)
    try:
        c.execute("UPDATE movies SET original_file_path=substr(original_file_path, ?)"
                  " WHERE library_id=? AND original_file_path LIKE ?",
                  (start, library_id, pref + "%"))
    except sqlite3.OperationalError as e:
        logger.debug("v17 rebase original_file_path skip: %s", e)


def _m17(c) -> None:
    """媒体库/视频库两层迁移（libraries 重建为视频库，存储连接上移 media_libraries）。"""
    if _has_column(c, "libraries", "media_library_id"):
        return   # 新 schema（fresh DB）或已迁移
    c.executescript(_MEDIA_LIBRARIES_DDL)
    try:
        old_rows = [dict(r) for r in c.execute("SELECT * FROM libraries").fetchall()]
    except sqlite3.OperationalError:
        old_rows = []
    c.execute("ALTER TABLE libraries RENAME TO libraries_v16")
    c.execute(_LIBRARIES_DDL)
    c.execute("CREATE INDEX IF NOT EXISTS idx_libraries_media ON libraries(media_library_id)")
    now = int(time.time())

    def _i(v, d: int = 0) -> int:
        try:
            return int(v) if v is not None else d
        except (TypeError, ValueError):
            return d

    for r in old_rows:
        lid = _i(r.get("id"))
        source = str(r.get("source") or "local")
        media_path = str(r.get("path") or "") or (mount_point(lid) if source != "local" else "")
        subpath = ""
        if source == "smb":
            raw = str(r.get("smb_subpath") or "").strip().strip("/")
            if raw:
                parent, _, base = raw.rpartition("/")
                subpath = base
                r["smb_subpath"] = parent
        elif source == "local":
            guess = _m17_guess_subdir(c, lid)
            if guess:
                subpath = guess
                _m17_rebase(c, lid, guess)
        lib_path = os.path.join(media_path, subpath) if subpath else media_path
        video_name = subpath.rsplit("/", 1)[-1] if subpath else str(r.get("name") or f"库{lid}")
        mident = _identity_of({"source": source, "path": media_path,
                               "smb_host": r.get("smb_host"),
                               "smb_share": r.get("smb_share"),
                               "smb_subpath": r.get("smb_subpath"),
                               "nfs_export": r.get("nfs_export")})
        c.execute(
            "INSERT INTO media_libraries(id, name, source, path, read_only, auto_mount,"
            " enabled, sort_order, smb_host, smb_share, smb_subpath, smb_domain, smb_username,"
            " smb_password, smb_options, smb_connect_host, nfs_export, nfs_password,"
            " nfs_options, storage_identity, last_status, last_error, last_check_at,"
            " created_at, updated_at)"
            " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (lid, str(r.get("name") or f"媒体库{lid}"), source, media_path,
             _i(r.get("read_only")), _i(r.get("auto_mount"), 1), _i(r.get("enabled"), 1),
             _i(r.get("sort_order")), str(r.get("smb_host") or ""),
             str(r.get("smb_share") or ""), str(r.get("smb_subpath") or ""),
             str(r.get("smb_domain") or ""), str(r.get("smb_username") or ""),
             str(r.get("smb_password") or ""), str(r.get("smb_options") or ""),
             str(r.get("smb_connect_host") or ""), str(r.get("nfs_export") or ""),
             str(r.get("nfs_password") or ""), str(r.get("nfs_options") or ""),
             mident, str(r.get("last_status") or ""),
             str(r.get("last_error") or ""), _i(r.get("last_check_at")),
             _i(r.get("created_at"), now), _i(r.get("updated_at"), now)))
        c.execute(
            "INSERT INTO libraries(id, media_library_id, name, kind, subpath, path, enabled,"
            " sort_order, naming_profile, artwork_mode, organize_target, inbox_dir,"
            " metadata_providers, created_at, updated_at)"
            " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (lid, lid, video_name, str(r.get("kind") or "movie"), subpath, lib_path,
             _i(r.get("enabled"), 1), _i(r.get("sort_order")),
             str(r.get("naming_profile") or "kodi"), str(r.get("artwork_mode") or "nfo"),
             str(r.get("organize_target") or "电影"), str(r.get("inbox_dir") or "待整理"),
             str(r.get("metadata_providers") or ""),
             _i(r.get("created_at"), now), _i(r.get("updated_at"), now)))
    c.execute("DROP TABLE libraries_v16")
    logger.info("v17 媒体库/视频库迁移完成：媒体库 %s 个", len(old_rows))


# v18：合集改媒体库级（成员可跨同一媒体库内的视频库；同名合集按媒体库唯一）。
# - collections.library_id（视频库）→ media_library_id（由所属媒体库映射）；
# - 同一媒体库内同名合集合并（保留最早创建的，成员去重并入后删除重复行）。
def _m18(c) -> None:
    if _has_column(c, "collections", "media_library_id"):
        return   # 新 schema（fresh DB）或已迁移
    _ensure_columns(c, "collections", [
        ("media_library_id", "ALTER TABLE collections"
         " ADD COLUMN media_library_id INTEGER NOT NULL DEFAULT 1"),
    ])
    c.execute("UPDATE collections SET media_library_id=COALESCE("
              "(SELECT l.media_library_id FROM libraries l"
              " WHERE l.id=collections.library_id), 1)")
    try:
        dup_groups = c.execute(
            "SELECT media_library_id, name, MIN(id) AS keep FROM collections"
            " GROUP BY media_library_id, name HAVING COUNT(*)>1").fetchall()
    except sqlite3.OperationalError:
        dup_groups = []
    merged = 0
    for g in dup_groups:
        keep = int(g["keep"])
        dups = [int(r["id"]) for r in c.execute(
            "SELECT id FROM collections WHERE media_library_id=? AND name=? AND id<>?",
            (int(g["media_library_id"]), g["name"], keep))]
        for d in dups:
            c.execute("INSERT OR IGNORE INTO collection_members"
                      "(collection_id, movie_tmdb_id, movie_id, sort_order, added_at)"
                      " SELECT ?, movie_tmdb_id, movie_id, sort_order, added_at"
                      " FROM collection_members WHERE collection_id=?", (keep, d))
            c.execute("DELETE FROM collection_members WHERE collection_id=?", (d,))
            c.execute("DELETE FROM collections WHERE id=?", (d,))
            merged += 1
    _rebuild_table(c, "collections", _COLLECTIONS_DDL, _COLLECTIONS_COLUMNS)
    c.execute("CREATE INDEX IF NOT EXISTS idx_collections_media"
              " ON collections(media_library_id)")
    logger.info("v18 合集媒体库级迁移完成：合并同名合集 %s 个", merged)


def _m19(c) -> None:
    """v19：tmdb_cache 加 poster_override（候选海报手工选择；刷新不覆盖）。"""
    _ensure_columns(c, "tmdb_cache", [
        ("poster_override", "ALTER TABLE tmdb_cache"
         " ADD COLUMN poster_override TEXT DEFAULT ''"),
    ])


def _m20(c) -> None:
    """v20：movies 加 added_at（首次入库时间，排序用；不可变）。
    存量行没有历史入库记录，用 updated_at 近似（=当前墙默认顺序），为 0 的用 now 兜底。
    迁移后 added_at 只在首次入库写入，元数据刷新/重扫/标已看/搬迁都不再改它。"""
    _ensure_columns(c, "movies", [
        ("added_at", "ALTER TABLE movies ADD COLUMN added_at INTEGER DEFAULT 0"),
    ])
    now = int(time.time())
    c.execute("UPDATE movies SET added_at = CASE WHEN COALESCE(updated_at, 0) > 0"
              " THEN updated_at ELSE ? END WHERE COALESCE(added_at, 0) = 0", (now,))


# v21：TV 完整支持地基（T1）——tv_shows/tv_episodes 元数据列 + tv_seasons 表 +
# tmdb_cache 复合主键 `(media_type, tmdb_id)`（电影/剧集数值 id 空间独立）。
def _m21(c) -> None:
    _ensure_columns(c, "tv_shows", [
        ("original_title", "ALTER TABLE tv_shows ADD COLUMN original_title TEXT DEFAULT ''"),
        ("overview", "ALTER TABLE tv_shows ADD COLUMN overview TEXT DEFAULT ''"),
        ("overview_override", "ALTER TABLE tv_shows ADD COLUMN overview_override TEXT DEFAULT ''"),
        ("imdb_id", "ALTER TABLE tv_shows ADD COLUMN imdb_id TEXT DEFAULT ''"),
        ("tvdb_id", "ALTER TABLE tv_shows ADD COLUMN tvdb_id INTEGER"),
        ("tmdb_rating", "ALTER TABLE tv_shows ADD COLUMN tmdb_rating REAL"),
        ("custom_rating", "ALTER TABLE tv_shows ADD COLUMN custom_rating REAL"),
        ("poster_path", "ALTER TABLE tv_shows ADD COLUMN poster_path TEXT DEFAULT ''"),
        ("backdrop_path", "ALTER TABLE tv_shows ADD COLUMN backdrop_path TEXT DEFAULT ''"),
        ("genres", "ALTER TABLE tv_shows ADD COLUMN genres TEXT DEFAULT '[]'"),
        ("genre_ids", "ALTER TABLE tv_shows ADD COLUMN genre_ids TEXT DEFAULT '[]'"),
        ("tags", "ALTER TABLE tv_shows ADD COLUMN tags TEXT DEFAULT '[]'"),
        ("person_names", "ALTER TABLE tv_shows ADD COLUMN person_names TEXT DEFAULT ''"),
        ("origin_country", "ALTER TABLE tv_shows ADD COLUMN origin_country TEXT DEFAULT ''"),
        ("origin_countries", "ALTER TABLE tv_shows ADD COLUMN origin_countries TEXT DEFAULT '[]'"),
        ("original_language", "ALTER TABLE tv_shows ADD COLUMN original_language TEXT DEFAULT ''"),
        ("region", "ALTER TABLE tv_shows ADD COLUMN region TEXT DEFAULT ''"),
        ("status", "ALTER TABLE tv_shows ADD COLUMN status TEXT DEFAULT ''"),
        ("first_air_date", "ALTER TABLE tv_shows ADD COLUMN first_air_date TEXT DEFAULT ''"),
        ("last_air_date", "ALTER TABLE tv_shows ADD COLUMN last_air_date TEXT DEFAULT ''"),
        ("number_of_seasons", "ALTER TABLE tv_shows ADD COLUMN number_of_seasons INTEGER DEFAULT 0"),
        ("number_of_episodes", "ALTER TABLE tv_shows ADD COLUMN number_of_episodes INTEGER DEFAULT 0"),
        ("episode_run_time", "ALTER TABLE tv_shows ADD COLUMN episode_run_time INTEGER DEFAULT 0"),
        ("networks", "ALTER TABLE tv_shows ADD COLUMN networks TEXT DEFAULT '[]'"),
        ("created_by", "ALTER TABLE tv_shows ADD COLUMN created_by TEXT DEFAULT '[]'"),
        ("title_auto", "ALTER TABLE tv_shows ADD COLUMN title_auto INTEGER DEFAULT 0"),
        ("watched", "ALTER TABLE tv_shows ADD COLUMN watched INTEGER DEFAULT 0"),
        ("watched_at", "ALTER TABLE tv_shows ADD COLUMN watched_at INTEGER DEFAULT 0"),
        ("match_source", "ALTER TABLE tv_shows ADD COLUMN match_source TEXT DEFAULT ''"),
        ("added_at", "ALTER TABLE tv_shows ADD COLUMN added_at INTEGER DEFAULT 0"),
        ("fetched_at", "ALTER TABLE tv_shows ADD COLUMN fetched_at INTEGER DEFAULT 0"),
    ])
    _ensure_columns(c, "tv_episodes", [
        ("episode_end", "ALTER TABLE tv_episodes ADD COLUMN episode_end INTEGER DEFAULT 0"),
        ("absolute_number", "ALTER TABLE tv_episodes ADD COLUMN absolute_number INTEGER"),
        ("tmdb_episode_id", "ALTER TABLE tv_episodes ADD COLUMN tmdb_episode_id INTEGER"),
        ("overview", "ALTER TABLE tv_episodes ADD COLUMN overview TEXT DEFAULT ''"),
        ("still_path", "ALTER TABLE tv_episodes ADD COLUMN still_path TEXT DEFAULT ''"),
        ("air_date", "ALTER TABLE tv_episodes ADD COLUMN air_date TEXT DEFAULT ''"),
        ("runtime", "ALTER TABLE tv_episodes ADD COLUMN runtime INTEGER DEFAULT 0"),
        ("tmdb_rating", "ALTER TABLE tv_episodes ADD COLUMN tmdb_rating REAL"),
        ("watched", "ALTER TABLE tv_episodes ADD COLUMN watched INTEGER DEFAULT 0"),
        ("watched_at", "ALTER TABLE tv_episodes ADD COLUMN watched_at INTEGER DEFAULT 0"),
        ("missing", "ALTER TABLE tv_episodes ADD COLUMN missing INTEGER DEFAULT 0"),
        ("added_at", "ALTER TABLE tv_episodes ADD COLUMN added_at INTEGER DEFAULT 0"),
    ])
    c.execute(_TV_SEASONS_DDL)
    c.execute("CREATE INDEX IF NOT EXISTS idx_tv_seasons_show ON tv_seasons(show_id)")
    c.execute("CREATE INDEX IF NOT EXISTS idx_tv_seasons_library ON tv_seasons(library_id)")
    c.execute("CREATE INDEX IF NOT EXISTS idx_tv_shows_tmdb ON tv_shows(tmdb_id)")
    c.execute("CREATE INDEX IF NOT EXISTS idx_tv_episodes_season"
              " ON tv_episodes(show_id, season, episode)")
    c.execute("UPDATE tv_shows SET added_at=updated_at WHERE COALESCE(added_at,0)=0"
              " AND COALESCE(updated_at,0)>0")
    c.execute("UPDATE tv_episodes SET added_at=updated_at WHERE COALESCE(added_at,0)=0"
              " AND COALESCE(updated_at,0)>0")
    try:
        pk_cols = [r["name"] for r in c.execute("PRAGMA table_info(tmdb_cache)") if r["pk"]]
    except sqlite3.OperationalError:
        pk_cols = []
    if set(pk_cols) != {"media_type", "tmdb_id"}:
        old_cols = _columns(c, "tmdb_cache")
        shared = [col for col in _TMDB_CACHE_COLUMNS
                  if col in old_cols and col != "media_type"]
        _rebuild_table(c, "tmdb_cache", _TMDB_CACHE_DDL, shared,
                       copy_extra="media_type",
                       extra_values=("COALESCE(media_type,'movie')"
                                     if "media_type" in old_cols else "'movie'"))
        logger.info("v21 tmdb_cache 复合主键迁移完成（存量行 media_type=movie）")
    c.execute(_TMDB_CACHE_INDEX_DDL)


# v22：TV NFO 所有权哈希（T3 落盘）：tvshow.nfo / 每集 <stem>.nfo 的外部改动保护。
def _m22(c) -> None:
    _ensure_columns(c, "tv_shows", [
        ("nfo_hash", "ALTER TABLE tv_shows ADD COLUMN nfo_hash TEXT DEFAULT ''"),
    ])
    _ensure_columns(c, "tv_episodes", [
        ("nfo_hash", "ALTER TABLE tv_episodes ADD COLUMN nfo_hash TEXT DEFAULT ''"),
    ])


# v23：TV 花絮/剧场版登记（extras.show_id）+ 未匹配集标记（tv_episodes.needs_review）。
def _m23(c) -> None:
    _ensure_columns(c, "extras", [
        ("show_id", "ALTER TABLE extras ADD COLUMN show_id INTEGER"),
    ])
    _ensure_columns(c, "tv_episodes", [
        ("needs_review", "ALTER TABLE tv_episodes ADD COLUMN needs_review INTEGER DEFAULT 0"),
    ])
    c.execute("CREATE INDEX IF NOT EXISTS idx_extras_show ON extras(show_id)")


# v24：整理审计表 organize_moves（撤销/还原；此前整理未留痕，只能靠 scan_state 兜底）。
def _m24(c) -> None:
    c.execute(_ORGANIZE_MOVES_DDL)
    _ensure_columns(c, "organize_moves", [
        ("obj", "ALTER TABLE organize_moves ADD COLUMN obj TEXT NOT NULL DEFAULT 'file'"),
    ])
    for ddl in _ORGANIZE_MOVES_INDEX_DDL:
        c.execute(ddl)


# v25：本地确认集（TMDB 无对应集时清 needs_review 且不被重刮覆盖/重标）。
def _m25(c) -> None:
    _ensure_columns(c, "tv_episodes", [
        ("local_only", "ALTER TABLE tv_episodes ADD COLUMN local_only INTEGER DEFAULT 0"),
    ])


# v26：TV 按季/按集演职（Plex 式三层浏览）：tv_seasons.cast 本季常驻阵容、
# tv_episodes.episode_credits 单集客串+导演（季详情 episodes[] 条目免费带来，
# 无需逐集请求；series 级改存 aggregate_credits 全剧聚合）。
def _m26(c) -> None:
    _ensure_columns(c, "tv_seasons", [
        ("cast", "ALTER TABLE tv_seasons ADD COLUMN cast TEXT DEFAULT '[]'"),
    ])
    _ensure_columns(c, "tv_episodes", [
        ("episode_credits", "ALTER TABLE tv_episodes ADD COLUMN episode_credits TEXT DEFAULT '{}'"),
    ])


# v27：外部元数据源（Phase 2）——external_meta 表 + match_index.alt_titles（别名召回）
# + tmdb_cache.seasons_json（TV 离线季详情回放）。
def _m27(c) -> None:
    c.executescript(_EXTERNAL_META_DDL)
    _ensure_columns(c, "match_index", [
        ("alt_titles", "ALTER TABLE match_index ADD COLUMN alt_titles TEXT DEFAULT ''"),
    ])
    _ensure_columns(c, "tmdb_cache", [
        ("seasons_json", "ALTER TABLE tmdb_cache ADD COLUMN seasons_json TEXT DEFAULT '{}'"),
    ])


def _m28(c) -> None:
    """Confirmed directory ownership survives scans; previews form the undo journal."""
    c.executescript("""
CREATE TABLE IF NOT EXISTS tv_directory_bindings (
  library_id INTEGER NOT NULL,
  path TEXT NOT NULL,
  show_id INTEGER NOT NULL,
  season INTEGER,
  override_season INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY(library_id, path)
);
CREATE INDEX IF NOT EXISTS idx_tv_directory_show ON tv_directory_bindings(show_id);
CREATE TABLE IF NOT EXISTS tv_binding_history (
  id TEXT PRIMARY KEY,
  library_id INTEGER NOT NULL,
  state TEXT NOT NULL DEFAULT 'preview',
  payload TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);
""")
    _ensure_columns(c, "tv_episodes", [
        ("match_source", "ALTER TABLE tv_episodes ADD COLUMN match_source TEXT DEFAULT ''"),
        ("binding_conflict", "ALTER TABLE tv_episodes ADD COLUMN binding_conflict INTEGER DEFAULT 0"),
    ])


def _m29(c) -> None:
    """File changes survive navigation/restart until a complete scan covers them."""
    c.executescript("""
CREATE TABLE IF NOT EXISTS fs_changes (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  library_id INTEGER NOT NULL,
  action TEXT NOT NULL,
  path TEXT NOT NULL,
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_fs_changes_library ON fs_changes(library_id, id);
""")


def _m30(c) -> None:
    """Persist source frame rate for native per-title decoder capability checks."""
    _ensure_columns(c, "media_info", [
        ("fps", "ALTER TABLE media_info ADD COLUMN fps REAL DEFAULT 0"),
    ])


def _m31(c) -> None:
    """Independent TV airing snapshots, catalogues and durable background queue."""
    c.executescript("""
CREATE TABLE IF NOT EXISTS tv_airing_snapshots (
  tmdb_id INTEGER PRIMARY KEY,
  payload TEXT NOT NULL DEFAULT '{}',
  baseline_at INTEGER NOT NULL DEFAULT 0,
  checked_at INTEGER NOT NULL DEFAULT 0,
  next_check_at INTEGER NOT NULL DEFAULT 0,
  attempted_at INTEGER NOT NULL DEFAULT 0,
  error TEXT NOT NULL DEFAULT '',
  lease_owner TEXT NOT NULL DEFAULT '',
  lease_until INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_tv_airing_due ON tv_airing_snapshots(next_check_at);
CREATE TABLE IF NOT EXISTS tv_airing_catalogs (
  tmdb_id INTEGER NOT NULL,
  season INTEGER NOT NULL,
  payload TEXT NOT NULL DEFAULT '{}',
  checked_at INTEGER NOT NULL DEFAULT 0,
  next_check_at INTEGER NOT NULL DEFAULT 0,
  pending INTEGER NOT NULL DEFAULT 0,
  revision INTEGER NOT NULL DEFAULT 0,
  error TEXT NOT NULL DEFAULT '',
  lease_owner TEXT NOT NULL DEFAULT '',
  lease_until INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (tmdb_id, season)
);
CREATE TABLE IF NOT EXISTS tv_airing_events (
  event_id TEXT PRIMARY KEY,
  tmdb_id INTEGER NOT NULL,
  tmdb_episode_id INTEGER,
  season INTEGER NOT NULL,
  episode INTEGER NOT NULL,
  title TEXT NOT NULL DEFAULT '',
  air_date TEXT NOT NULL,
  discovered_at INTEGER NOT NULL,
  active INTEGER NOT NULL DEFAULT 1
);
CREATE INDEX IF NOT EXISTS idx_tv_airing_events_show ON tv_airing_events(tmdb_id, air_date);
CREATE TABLE IF NOT EXISTS tv_airing_control (
  id INTEGER PRIMARY KEY CHECK(id=1),
  fingerprint TEXT NOT NULL DEFAULT '',
  retry_at INTEGER NOT NULL DEFAULT 0,
  error TEXT NOT NULL DEFAULT ''
);
""")


def _m32(c) -> None:
    """Independent opt-in online source and content identities, without local paths."""
    for statement in ONLINE_SCHEMA_STATEMENTS:
        c.execute(statement)


def _m33(c) -> None:
    """Reusable network profiles and online source-purpose policy references."""
    for statement in NETWORK_SCHEMA_STATEMENTS:
        c.execute(statement)


def _m34(c) -> None:
    """MacCMS action compatibility options; stable online IDs stay unchanged."""
    _ensure_columns(c, "online_sources", [
        ("provider_options", "ALTER TABLE online_sources ADD COLUMN provider_options TEXT NOT NULL DEFAULT '{}'"
         " CHECK(json_valid(provider_options) AND json_type(provider_options)='object')"),
    ])


def _m35(c) -> None:
    """Independent device/mode favourites, progress and revocable write claims."""
    for statement in ONLINE_STATE_SCHEMA_STATEMENTS:
        c.execute(statement)


def _m36(c) -> None:
    """Private online poster snapshots, without changing saved playback identities."""
    for statement in ONLINE_ARTWORK_SCHEMA_STATEMENTS:
        c.execute(statement)


def _m37(c) -> None:
    """Restart-safe TV ingestion suggestions and confirmation snapshots."""
    c.executescript("""
CREATE TABLE IF NOT EXISTS tv_ingestion_reviews (
  show_id INTEGER PRIMARY KEY,
  library_id INTEGER NOT NULL,
  dirty INTEGER NOT NULL DEFAULT 1,
  dirty_revision INTEGER NOT NULL DEFAULT 0,
  fingerprint TEXT NOT NULL DEFAULT '',
  preview_id TEXT NOT NULL DEFAULT '',
  state TEXT NOT NULL DEFAULT 'pending',
  plan TEXT NOT NULL DEFAULT '{}',
  metadata TEXT NOT NULL DEFAULT '{}',
  params TEXT NOT NULL DEFAULT '{}',
  checked_at INTEGER NOT NULL DEFAULT 0,
  retry_at INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_tv_ingestion_library ON tv_ingestion_reviews(library_id,state);
CREATE TABLE IF NOT EXISTS tv_ingestion_previews (
  id TEXT PRIMARY KEY,
  payload TEXT NOT NULL,
  consumed TEXT NOT NULL DEFAULT '[]',
  created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS tv_ingestion_metadata_checks (
  tmdb_id INTEGER NOT NULL,
  season INTEGER NOT NULL,
  missing_key TEXT NOT NULL,
  status TEXT NOT NULL,
  retry_at INTEGER NOT NULL,
  PRIMARY KEY(tmdb_id,season)
);
""")


def _m38(c) -> None:
    """Probe results belong to one exact source revision, including legacy rows."""
    _ensure_columns(c, 'media_info', [
        ('source_revision', "ALTER TABLE media_info ADD COLUMN source_revision TEXT NOT NULL DEFAULT ''"),
    ])
    _ensure_columns(c, 'scan_state', [
        ('source_revision', "ALTER TABLE scan_state ADD COLUMN source_revision TEXT NOT NULL DEFAULT ''"),
    ])


def _m39(c) -> None:
    """Durable online downloads survive viewing sessions and source failures."""
    for statement in ONLINE_CACHE_SCHEMA_STATEMENTS:
        c.execute(statement)


def _m40(c) -> None:
    """Bind TV organization undo to the original filesystem object."""
    _ensure_columns(c, "organize_moves", [
        ("object_identity", "ALTER TABLE organize_moves ADD COLUMN object_identity TEXT NOT NULL DEFAULT ''"),
    ])


def _m41(c) -> None:
    """Add a local title watchlist without migrating progress or online favourites."""
    for statement in _TV_WATCHLIST_STATEMENTS:
        c.execute(statement)


def _m42(c) -> None:
    for statement in LIVE_SCHEMA:
        c.execute(statement)


def _m43(c) -> None:
    c.execute(CHECK_SCHEMA)


def _m44(c) -> None:
    _ensure_columns(c, "live_checks", [
        (name, f"ALTER TABLE live_checks ADD COLUMN {name} {kind}")
        for name, kind in (("media_kbps", "REAL"), ("fps", "REAL"), ("codec", "TEXT"),
                           ("sample_width", "INTEGER"), ("sample_height", "INTEGER"))
    ])


def _m45(c) -> None:
    """Metadata for online recommendations. Existing viewing records stay intact."""
    c.execute(ITEM_TRAITS_DDL)


_MIGRATION_STEPS = [(1, _m1), (2, _m2), (3, _m3), (4, _m4), (5, _m5), (6, _m6),
                    (7, _m7), (8, _m8), (9, _m9), (10, _m10), (11, _m11),
                    (12, _m12), (13, _m13), (14, _m14), (15, _m15), (16, _m16),
                    (17, _m17), (18, _m18), (19, _m19), (20, _m20), (21, _m21),
                    (22, _m22), (23, _m23),                      (24, _m24), (25, _m25),
                    (26, _m26), (27, _m27), (28, _m28), (29, _m29), (30, _m30),
                    (31, _m31), (32, _m32), (33, _m33), (34, _m34), (35, _m35), (36, _m36),
                    (37, _m37), (38, _m38), (39, _m39), (40, _m40), (41, _m41), (42, _m42), (43, _m43),
                    (44, _m44), (45, _m45)]


def init_db() -> None:
    with _lock, _conn() as c:
        # 启动自检 SQLite 特性（评审 B6/R02-B4）：JSON1 与 FTS5 缺失时给明确错误，
        # 而不是运行到一半抛 OperationalError 让人摸不着头脑
        try:
            c.execute("SELECT json_valid('1')")
        except sqlite3.OperationalError as e:
            raise RuntimeError("SQLite 缺少 JSON1 扩展，jzmedia 无法运行") from e
        try:
            c.execute("CREATE VIRTUAL TABLE IF NOT EXISTS __fts_probe USING fts5(x)")
            c.execute("DROP TABLE IF EXISTS __fts_probe")
        except sqlite3.OperationalError as e:
            raise RuntimeError("SQLite 缺少 FTS5 扩展，jzmedia 无法运行") from e
        fresh = not c.execute("SELECT 1 FROM sqlite_master WHERE type='table' LIMIT 1").fetchone()
        if fresh:
            os.makedirs(settings.media_root, exist_ok=True)
        c.executescript(SCHEMA)
        refresh_movie_fts = _migrate(c)
        if fresh:
            from ..library_roots import register_local
            register_local(c, DEFAULT_LIBRARY_ID, settings.media_root)
        from ..viewing import init_schema
        init_schema(c)
        c.execute("CREATE INDEX IF NOT EXISTS idx_movies_library_tmdb ON movies(library_id,tmdb_id)")
        # v17/v18 索引：旧库在迁移里建表列后补，新库此处兜底（故不能写进 SCHEMA）
        c.execute("CREATE INDEX IF NOT EXISTS idx_libraries_media"
                  " ON libraries(media_library_id)")
        c.execute("CREATE INDEX IF NOT EXISTS idx_collections_media"
                  " ON collections(media_library_id)")
        # FTS 旧 trigger 内容表形态自愈（content= 老库直接重建）
        sql = (c.execute("SELECT sql FROM sqlite_master WHERE name='movies_fts'").fetchone() or [""])[0]
        if "content=" in sql:
            c.execute("DROP TABLE movies_fts")
            c.executescript(SCHEMA)
    from .search import rebuild_fts, fts_needs_rebuild
    from .tmdb_cache import seed_tmdb_cache_from_movies
    from .match_index import seed_match_index_from_cache
    from .external import seed_match_index_from_external
    from .tv_watchlist import prune_orphan_shows, resolve_matched_movies
    with _lock, _conn() as c:
        c.execute("PRAGMA journal_mode=WAL")   # R02-D2：写不阻塞读、崩溃恢复更好
        c.execute("BEGIN IMMEDIATE")
        c.execute("""DELETE FROM tv_local_watchlist WHERE kind='movie' AND target_id<0 AND NOT EXISTS (
            SELECT 1 FROM movies m WHERE m.id=-tv_local_watchlist.target_id AND m.library_id=tv_local_watchlist.library_id)""")
        prune_orphan_shows(c)
        resolve_matched_movies(c)
    seed_tmdb_cache_from_movies()
    seed_match_index_from_cache()
    seed_match_index_from_external()
    # v24：整理审计回填——此前整理未留痕，从 scan_state 配对补齐 legacy 批次（只做一次）
    try:
        from .tv import backfill_legacy_organize_moves
        _n = backfill_legacy_organize_moves()
        if _n:
            logger.warning("organize_moves 回填 %d 条历史移动（legacy 批次，可撤销）", _n)
    except Exception as e:
        logger.warning("organize_moves legacy backfill failed: %s", e)
    # R02-D3：FTS 与 movies 行数一致时跳过全量重建（大库启动不再 O(n) 连接+写）；
    # 可能改动电影搜索字段的迁移仍强制重建，保证索引与数据一致。
    if refresh_movie_fts or fts_needs_rebuild():
        rebuild_fts()


def health_check() -> dict:
    """健康自检（评审 B6/R01-D4）：DB 可读 + 数据目录可写；不抛错。"""
    ok, err = True, ""
    try:
        with _lock, _conn() as c:
            c.execute("SELECT 1")
    except Exception as e:
        ok, err = False, str(e)[:200]
    writable = os.access(os.path.dirname(DB_PATH) or ".", os.W_OK)
    db_bytes = 0
    try:
        db_bytes = os.path.getsize(DB_PATH)
    except OSError:
        pass
    return {"ok": bool(ok and writable), "readable": bool(ok),
            "writable": bool(writable), "error": err, "bytes": db_bytes,
            "schema_version": SCHEMA_VERSION}


def _dump_list(v) -> str:
    try:
        return json.dumps(v or [], ensure_ascii=False)
    except Exception as e:
        logger.warning("dump list failed, write []: %s", e)
        return "[]"


def _row_to_dict(row: sqlite3.Row) -> dict:
    d = dict(row)
    for k in ("genres", "tags", "origin_countries", "genre_ids"):
        try:
            v = json.loads(d.get(k) or "[]")
            d[k] = v if isinstance(v, list) else []
        except Exception:
            d[k] = []
    return d


def _attach_media_libraries(c: sqlite3.Connection, items: list[dict]) -> list[dict]:
    """Add card provenance in one lookup; video-library names are not media names."""
    if not items:
        return items
    rows = c.execute(
        "SELECT l.id AS library_id, ml.id AS media_library_id, ml.name"
        " FROM media_libraries ml LEFT JOIN libraries l ON l.media_library_id=ml.id"
    ).fetchall()
    by_library = {r["library_id"]: r for r in rows if r["library_id"] is not None}
    by_media = {r["media_library_id"]: r for r in rows}
    for item in items:
        media_id = item.get("media_library_id")
        row = by_media.get(media_id) if media_id is not None else by_library.get(item.get("library_id"))
        item["media_library_id"] = row["media_library_id"] if row else media_id
        item["media_library_name"] = row["name"] if row else ""
    return items


def _film_key(tmdb_id, movie_id) -> tuple:
    """海报粒度键：有 tmdb_id 按 tmdb，无按单行 id（与分组 GROUP BY 一致）。"""
    try:
        tid = int(tmdb_id) if tmdb_id is not None else None
    except (TypeError, ValueError):
        tid = None
    if tid:
        return (tid, None)
    return (None, int(movie_id))


def _version_row(row: sqlite3.Row) -> dict:
    return {"id": row["id"], "file_path": row["file_path"], "edition": row["edition"] or "",
            "spec": row["spec"] or "", "library_id": row["library_id"]}


def _attach_versions(c: sqlite3.Connection, d: dict) -> dict:
    key = d.get("tmdb_id")
    lib_id = d.get("library_id")
    if key:
        sql = "SELECT id, file_path, edition, spec, library_id FROM movies WHERE tmdb_id=?"
        params = [key]
        if lib_id is not None:
            sql += " AND library_id=?"
            params.append(lib_id)
        vers = [_version_row(r) for r in c.execute(sql + " ORDER BY file_path", params)]
    else:
        vers = [{"id": d["id"], "file_path": d["file_path"],
                 "edition": d.get("edition") or "",
                 "spec": d.get("spec") or "",
                 "library_id": d.get("library_id", DEFAULT_LIBRARY_ID)}]
    d["version_count"] = len(vers)
    d["versions"] = vers
    return d


def _attach_page_versions(c: sqlite3.Connection, items: list[dict]) -> list[dict]:
    """按本页的（视频库、TMDB）键批量取可见版本，不受代表行的搜索条件限制。"""
    versions = {(d["library_id"], d["tmdb_id"]): [] for d in items
                if d.get("tmdb_id") and d.get("library_id") is not None}
    keys = list(versions)
    # 每键两个参数，兼容 SQLite 的 999 参数上限。
    for start in range(0, len(keys), 400):
        batch = keys[start:start + 400]
        values = ",".join(["(?,?)"] * len(batch))
        # 固定由本页键驱动索引查找，避免观看模式视图先扫描所有可见电影。
        rows = c.execute(
            f"WITH page(library_id, tmdb_id) AS (VALUES {values})"
            " SELECT m.id, m.file_path, m.edition, m.spec, m.library_id, m.tmdb_id"
            " FROM page p CROSS JOIN movies m ON m.library_id=p.library_id AND m.tmdb_id=p.tmdb_id"
            " ORDER BY m.file_path", [v for key in batch for v in key])
        for row in rows:
            versions[row["library_id"], row["tmdb_id"]].append(_version_row(row))
    for d in items:
        key = d.get("library_id"), d.get("tmdb_id")
        if key in versions:
            d["versions"] = versions[key]
            d["version_count"] = len(versions[key])
        else:
            _attach_versions(c, d)
    return items


def _collections_for_film(c: sqlite3.Connection, tmdb_id, movie_id,
                          media_library_id=None) -> list[dict]:
    """影片所属手工合集（合集跟随媒体库：media_library_id 给定时只返回同媒体库合集）。"""
    tid, mid = _film_key(tmdb_id, movie_id)
    lib_sql, lib_params = "", []
    if media_library_id is not None:
        lib_sql = " AND col.media_library_id=?"
        lib_params = [int(media_library_id)]
    if tid:
        rows = c.execute(
            "SELECT col.id, col.name FROM collections col "
            "JOIN collection_members cm ON cm.collection_id=col.id "
            "WHERE cm.movie_tmdb_id=?" + lib_sql + " ORDER BY col.name",
            (tid, *lib_params)).fetchall()
    else:
        rows = c.execute(
            "SELECT col.id, col.name FROM collections col "
            "JOIN collection_members cm ON cm.collection_id=col.id "
            "WHERE cm.movie_id=?" + lib_sql + " ORDER BY col.name",
            (mid, *lib_params)).fetchall()
    return [dict(r) for r in rows]


def _like_esc(s: str) -> str:
    """转义 LIKE 通配符（配合 ESCAPE '\\' 使用）。"""
    return s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")


__all__ = ['_conn', 'init_db', 'SCHEMA_VERSION', 'DEFAULT_LIBRARY_ID', 'health_check',
           '_dump_list', '_row_to_dict', '_film_key', '_attach_versions',
           '_collections_for_film', '_lock', 'SCHEMA', 'TMDB_FIELDS', 'LOCAL_FIELDS',
           'APP_SETTING_KEYS', 'logger']
