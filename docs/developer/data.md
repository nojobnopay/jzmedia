# 数据模型与迁移

[开发者文档](README.md)

数据源在 `app/store/_base.py`，使用 Python 标准库 `sqlite3`，不使用 ORM。发行版本以根 `version.properties` 为准，数据库版本由 `SCHEMA_VERSION` 单独维护。启动 `init_db()` 检查 SQLite JSON1/FTS5、建表、按 `PRAGMA user_version` 执行幂等迁移，再视需要重建索引。连接启用 WAL、`busy_timeout=5000` 和 `synchronous=NORMAL`。

按主题跳转：[主要实体与本地表](#主要实体) · [剧集入库与播出表](#剧集入库检查与待办) · [在线来源、状态与缓存表](#在线来源与稳定身份) · [FTS 与字段所有权](#fts-与字段所有权) · [安全迁移步骤](#安全迁移步骤)。

最近迁移为 v28 剧集目录归属及历史、v29 文件实际变更日志 `fs_changes`、v30 媒体探测帧率 `media_info.fps`、v31 独立剧集播出快照与检查队列、v32 在线来源与稳定内容身份、v33 网络档案与来源用途规则、v34 MacCMS 接口兼容选项、v35 设备及观看模式隔离的在线收藏与进度、v36 在线海报受控快照、v37 统一剧集入库待办与整理预览、v38 媒体探测与扫描的片源修订、v39 在线剧集持久缓存任务与共享资料快照。v40 为 `organize_moves` 增加撤销校验使用的 `object_identity`。v41 添加电视本地想看清单。v42 添加电视直播，沿用已有的观看身份。v43 增加直播线路检测记录，v44 为检测记录补充画质字段。直播迁移均不重建影片 FTS。当前 ffprobe 缓存版本为 `PROBE_VERSION=5`，旧探测结果在播放时重新获取。以上新增字段和清单无需重新扫描整库。

## 主要实体

```mermaid
erDiagram
    media_libraries ||--o{ libraries : "一个媒体库多个视频库"
    libraries ||--o{ movies : "按视频库归属"
    libraries ||--o{ tv_shows : "按视频库归属"
    tv_shows ||--o{ tv_seasons : "剧含多季"
    tv_seasons ||--o{ tv_episodes : "季含多集"
    movies ||--o{ extras : "movie_id 归属"
    tv_shows ||--o{ extras : "show_id 归属"
    movies }o--o{ persons : "movie_person 关联"
    movies }o--o{ collections : "海报粒度成员"
    libraries ||--o{ tv_directory_bindings : "目录归属规则"
```

外键只表达归属方向；`media_info`、`playback_progress` 按 `(kind, item_id)` 键隔离电影/分集/花絮，不做硬外键。`tmdb_cache` 主键是 `(media_type, tmdb_id)`，电影与剧集的数值 id 空间独立。合集成员按海报粒度（同 `tmdb_id` 全版本）归并，不是按单个文件行。

`delete_movie` 与完整扫描后的 `delete_movies_not_in` 同步删除对应 `collection_members` 引用，空合集保留。历史残留成员由 `store.prune_dangling_members` 核对：TMDB 键在 `movies` 中没有同 ID，或影片 ID 键没有对应行时才认定为悬挂引用；存在性查询覆盖全部电影记录。可限定待处理合集所属的媒体库，接口预览与执行见[合集成员清理](api.md#合集成员清理)。

### 媒体与观看记录

| 表 | 作用/关键关联 |
|---|---|
| `media_libraries` | 存储连接/根目录、凭据、只读、健康状态；一个媒体库有多个视频库 |
| `libraries` | 视频库类型 `movie/tv`、`media_library_id`、子路径、命名档、落盘策略及来源链 |
| `movies` | 文件版本行，`UNIQUE(library_id,file_path)`；同片多个文件经匹配关系归并展示 |
| `tv_shows` / `tv_seasons` / `tv_episodes` | 剧、季、集镜像；分集含本地匹配/观看等字段，另有 `match_source`（归属来源）与 `binding_conflict`（归属冲突标记） |
| `tv_directory_bindings` | 目录归属规则：主键 `(library_id, path)` → `(show_id, season, override_season)`；扫描与重扫沿用，整理/恢复同步改写路径 |
| `extras` | 电影/剧集花絮，分别通过 `movie_id`/`show_id` 归属 |
| `media_info` | 按 `(kind,item_id)` 缓存 ffprobe 结果、帧率 `fps`、`probe_ver` 与 `source_revision`，音轨 JSON 保存声道与采样率等信息 |
| `playback_progress` | 按 `(kind,item_id)` 隔离电影、分集、花絮续播 |
| `tv_local_watchlist` | v41，按媒体库、观看模式、视频库、类型与作品身份保存添加时间 |
| `persons`、`movie_person`、`collections`、`collection_members` | 演职员关联和媒体库级合集 |

本地电影尚未匹配时，“想看”使用文件记录的本地身份。匹配成功后，同一视频库的版本合并到对应 TMDB 作品，保留最早的添加时间。移除原文件后，仍可从清单打开另一个可见版本。删除未匹配的电影记录时，其想看条目随之清理。剧集归属调整期间，暂时消失的剧会从清单隐藏，撤销归属并恢复原剧后可再次显示。

v38 给 `media_info` 与 `scan_state` 增加 `source_revision TEXT NOT NULL DEFAULT ''`。修订由视频库、规范化相对路径、大小和后端完整精度的修改时间生成，不读取或散列整部媒体。`media_info` 的旧空修订行在下次使用时重新探测；探测提交前复核当前片源与数据库路径，变化时不写入过期结果。扫描发现同路径片源变化时使派生探测信息失效，保留媒体身份、匹配、观看状态和断点。缓存与处理规则见[片源替换与派生缓存](playback.md#片源替换与派生缓存)。

### 剧集入库检查与待办

v37 在新库初始化和幂等迁移中建立下列表，读写通过 `app/store/tv_ingest.py`，供 `app/tv_ingest.py` 的统一检查流程使用。

| 表 | 键与持久内容 |
|---|---|
| `tv_ingestion_reviews` | 以 `show_id` 关联剧，保存视频库、待检查修订、稳定变更指纹、当前预览、整理与资料摘要及 `pending/deferred/ignored/clean` 状态 |
| `tv_ingestion_previews` | 随机预览 ID，保存动作、选项、逐剧指纹及已执行的剧 ID，约束重复提交和预览后的文件变化 |
| `tv_ingestion_metadata_checks` | 主键 `(tmdb_id,season)`，保存缺项集合、检查结果和下一次可重试时间，同季新增缺项可重新检查 |

待办状态属于服务端的剧，不按浏览器分开。“稍后”保留待办，“忽略”隐藏当前指纹，两者均抑制相同变更的自动弹窗。指纹覆盖文件事实、绑定、命名策略和最终动作，排除观看进度及检查时间，普通重载不会产生新建议。新的文件或整理变化生成新指纹。后台任务进度仍使用进程内注册表，重启后根据持久待检查记录和当前文件重新检查；已经成功的资料和审计动作保留。

### 缩略图盘点与扫描证据

`app/store/preview_scan_health.py` 在首次扫描时按需建立 `preview_scan_health` 表，保存每库扫描 token、库配置指纹与完整扫描成功标记。它独立于逐文件的 `scan_state`，不增加 schema 迁移版本。只有同一配置下未重叠、完整成功的扫描才能留下有效证据；失败、取消、正在扫描、库配置变化或仍有文件变更待扫描时均按未知处理。废弃缩略图清理以此判断失效媒体是否已经可靠对账，不把缺失证据当作空库。

全库盘点状态和可重建的成品索引分别保存在 `DATA_DIR/.previews-submissions.json`、`DATA_DIR/.previews-inventory.sqlite3`，不属于应用数据库表；影片队列仍保存在 `DATA_DIR/previews/auto-queue.json`。重启后的盘点中断与队列恢复规则见[缩略图盘点和队列](playback.md#倍速缩略图与预缓存)。

### 电视直播

v42 的 `live_sources` 保存来源、启停状态、批准与待审主机、刷新时间和修订。订阅和 `live_lines` 里的流地址使用实例凭据密钥加密，迁移时一同保留 `secret.key`。频道 `live_channels` 以规范台号或频道标识合并，线路以来源与规范 URL 的摘要区分。`live_health` 记录线路实测速度、首帧、分辨率和失败冷却。`live_watch` 按设备、观看模式、频道记录收藏和最近成功播放时间。目录刷新时替换线路，保留已收藏或看过的频道身份。

国内电视台精选和 iptv-org 社区目录在 `live_sources` 中各有独立 ID，类型同为 `builtin`。区分目录使用[直播接口](api.md#直播来源和线路状态)的 `directory` 字段。审批范围和启停状态按来源分别保存。

v43 的 `live_checks` 以 `line_id` 为主键，随线路删除。表中记录检测状态 `state`、结果说明 `reason`、上次检测时间 `checked_at`、下次计划时间 `next_at`、手动请求时间 `requested_at` 和连续失败次数 `failures`。v44 添加可空的 `media_kbps`、`fps`、`codec`、`sample_width` 和 `sample_height`，下次复检时填写。新库和迁移 `_m43` 共用 `CHECK_SCHEMA`，`_m44` 只添加缺失列。升级时保留来源、收藏及播放记录，旧线路没有检测记录时按待检处理。接口还会结合结果时效和播放冷却判定[当前线路状态](playback.md#直播线路检测)。

## 在线来源与稳定身份

v32 的独立在线表由 `app/store/online_schema.py` 定义，新库与迁移 `_m32` 使用同一组幂等语句。读写通过 `app/store/online.py`，不向本地影片路径或现有观看记录中写公网地址。

| 表 | 身份与归属 |
|---|---|
| `online_sources` | 持久随机 `src_` ID；提供方类型、显示名称、API 基础地址、允许主机、启停、优先级和 `provider_options` |
| `online_items` | 持久随机 `itm_` ID；`UNIQUE(source_id,kind,external_id)`，电影与剧集及不同来源彼此隔离 |
| `online_episodes` | 持久随机 `ep_` ID；`UNIQUE(item_id,external_id)`，父项必须是在线剧集，季集号和排序为独立资料 |
| `online_item_artwork` | v36 `app/store/online_artwork_schema.py`；以 `item_id` 保存受控海报源地址与配置指纹快照，供后续租约校验复用 |

提供方外部 ID 接受文本或整数并规范化为文本；影片标题、分集排序及临时播放地址均不参与主键。资料更新保留既有 ID 与创建时间；来源改名或切换同一片库的接口地址不改变 ID，换成不同片库时应建立新来源，不能仅按同名合并。来源提供方类型创建后不可更改，停用保留配置和身份，目前不提供硬删除接口。

v34 幂等地增加 `online_sources.provider_options` JSON 对象列，旧行的 `{}` 按模型补全为 `search_action:list`、`detail_action:detail`；不改变既有在线 ID。API 提交该对象时整体替换，省略对象时保留原值；完整取值见[在线视频源配置](../getting-started/configuration.md#在线视频源)。

MacCMS 搜索只返回有界元数据，不全量导入片库；读取详情后才原子保存在线条目及分集身份。线路 ID 为 `ln_` 加 32 位十六进制标识，由线路名称导出；剧集分集外部键由线路名称和集名共同导出，不含数组序号、临时 URL 或排序。重复线路名或同线重复集名明确拒绝，避免猜测身份。电影多线路通过播放身份中的可选 `line_id` 选择，线路无需另建长期播放 URL 表。

详情中的简介、年份、线路与支持状态作为响应返回，不将播放 URL、上游请求头或简介写入上述身份表；未命中完整本地缓存时，实际播放前会重新解析所选内容、线路及分集。在线收藏与持久进度使用下述独立表，本地媒体记录与观看进度表不复用在线 ID。

在线存储连接在各自事务内检查父级，局部启用 SQLite 外键并显式关闭连接，不改变其它存储连接的外键行为。总开关存为 `app_settings.online_enabled`，缺失或无效时关闭，不继承环境变量；新来源也默认停用。播放会话使用[进程内注册表](playback.md#在线会话与透传限额)，不新增会话表；持久状态通过独立在线状态接口接入，网页内存仅作临时回退。来源网络规则见下节。

### 在线收藏与观看进度

v35 的 `app/store/online_state_schema.py` 同时供新库与幂等迁移使用，读写在 `app/store/online_state.py`，不修改本地 `playback_progress`。设备身份来自既有观看 Cookie 的服务端哈希，`scope` 为 `normal/private`；客户端不能指定 owner 或模式，儿童访问拒绝。

| 表 | 键与持久内容 |
|---|---|
| `online_favorites` | `(owner_hash,scope,item_id)`；收藏时间，按稳定在线条目归属 |
| `online_progress` | `(owner_hash,scope,identity_key)`；完整来源／条目／分集／线路身份、位置、时长、暂停和完成状态，以及写入资格与顺序 |
| `online_state_scopes` | `(owner_hash,scope)`；清除历史时递增的命名空间修订，用于撤销旧写入 |

每个设备与模式最多 500 个收藏、1000 条完整身份进度，线路和分集各自占用进度项。列表按条目归并最近已写入的进度，网页每页 20 项；只有申请写入资格、尚未首帧保存的行不进入历史。来源或总开关停用不删除记录，已有记录仍可读取、取消收藏和清除历史；新收藏与新写入资格要求总开关开启，且来源启用或该条目有完整本地缓存。

写入资格绑定已归属的播放会话、设备 generation、保护 revision 和状态命名空间 revision，空闲期限为 2 小时。每次完整校验通过的新 `seq` 进度保存都会延长该期限；重复幂等包不续期，已过期或被替代的 writer 不能用迟到包恢复资格。`writer_revision` 使用比较后交换，单个 writer 的 `seq` 必须递增；相同序号与完全相同内容可幂等返回，旧序号或被新页替换的 writer 拒绝。位置可因用户 seek 回退，不用“位置只能增加”代替顺序校验。首次资格申请不覆盖既有位置或更新时间，完成状态保留实际片尾位置；重播需新播放会话和新资格。

清除某条目的历史在同一事务内删除该项的全部身份进度，并递增当前设备与模式的命名空间 revision。此前发出的资格申请、写入和页面回调不能恢复已删除记录；其它已打开旧页也须重新开始播放。收藏不因清历史删除。普通与隐私模式、不同设备之间不合并状态，也不提供账户级跨设备同步。接口与 scope token 约束见[在线收藏与进度](api.md#在线收藏与进度)。

### 在线电影和剧集持久缓存 {#在线剧集持久缓存}

v39 的 `app/store/online_cache_schema.py` 为新库和迁移建立 `online_cache_tasks` 与 `online_cache_snapshots`。每行任务对应来源、条目和线路，剧集另含分集身份，`identity_key` 唯一；保存状态、完成资源、续传校验和成品记录，节目资料通过共享快照引用去重，避免每集重复保存全部选集。缓存属于服务器共享内容，不继承收藏和观看历史的设备 owner，也不修改本地媒体表。

任务可处于排队、下载、暂停、失败、完成或删除中；重启将意外中断的下载重新入队，主动暂停保持。文件写入与 ready 发布分开，缓存资料和资源完整性记录与媒体目录共同构成持久状态；数据库中不保存长期复用的原始签名媒体 URL。专用目录内的 `.cache-identity` 与私有设置 `app_settings.online_cache_root_identity` 共同确认存储身份，删除所有任务后仍保留，避免挂载丢失后向错误磁盘重建缓存。删除任务与文件协调，失败保留可重试状态。路径及恢复约束见[持久本地缓存](playback.md#在线剧集持久本地缓存)。

### 网络档案与来源用途规则

v33 由 `app/store/network_schema.py` 定义网络表，新库和迁移 `_m33` 逐语句建立，不改变 v32 的在线内容身份。读写位于 `app/store/online_network.py`。

| 表/设置 | 作用 |
|---|---|
| `network_profiles` | `np_` 随机 ID、直连/代理类型、代理地址、超时、每池连接数、CA 路径及修订号；代理凭据只以 `credentials_encrypted` 密文保存 |
| `online_network_policies` | 以在线来源 ID 为主键，保存来源默认及 API、媒体、图片、字幕、订阅规则和修订号 |
| `app_settings.online_network_default` | 保存服务默认连接规则与修订号。缺失时为内置直连，损坏时明确报错 |
| `app_settings.live_network` | 保存直播连接规则，缺失时跟随服务默认。直播接口的 `profile` 存为 `proxy` 和共享档案 ID |

规则引用网络档案时校验存在性与直连或代理类型。档案类型创建后不可变，应用默认、在线来源或直播网络引用的档案禁止删除。更改直播网络或其引用的连接参数时，同一事务清空 `live_checks` 和 `live_health`，并递增直播来源修订号。旧连接上尚未完成的检测不能覆盖新结果。

`load_online_network_state` 在一个读事务内取得应用默认、来源规则和引用档案的完整快照，包括仅限服务器使用的凭据密文。后续解析选择有效规则、解密凭据并创建 TLS 上下文；客户端播放描述不包含这些对象。公开配置只返回 `has_credentials`，备份/恢复须同时保留数据库和 `secret.key`。具体优先级与证书边界见[在线网络策略](../getting-started/configuration.md#在线来源的网络策略)。

### 文件变更与任务审计

| 表 | 作用/关键关联 |
|---|---|
| `scan_state` | 文件大小/mtime、`source_revision` 和扫描状态，用于增量、同名覆盖检测与整理后的路径同步 |
| `fs_changes` | 按视频库记录已发生的文件变更；成功完整扫描只清除开始时水位以内的记录，期间新增变更保留 |
| `tv_binding_history` | 归属变更的预览/执行快照与撤销状态机（`preview` → 已执行/已撤销），预览 token 15 分钟有效 |
| `organize_moves` | 剧集整理逐步审计：批次、源/目标、文件或目录、撤销时间 |

### 元数据、配置与用量

| 表 | 作用/关键关联 |
|---|---|
| `tmdb_cache`、`external_meta`、`match_index` | 已获取的来源详情和可离线检索索引 |
| `app_settings` | 数据库优先的运行配置、来源冷却、新手配置状态和智能辅助配置 |
| `ai_usage` | `app/ai/settings.py` 按需建表，按 UTC 日累计实际请求次数与上游报告的 token；不另增 schema 版本 |

### 播出资料持久表

| 表 | 作用/关键关联 |
|---|---|
| `tv_airing_snapshots` | 按 `tmdb_id` 保存播出快照、首次基线时间、成功/尝试/下次检查时间、错误与任务租约 |
| `tv_airing_catalogs` | 主键 `(tmdb_id,season)`，保存官方季目录、缓存时钟、失败重试、`pending`、失效修订号 `revision` 与租约 |
| `tv_airing_events` | 按稳定 `event_id` 去重近期播出事件，保存官方分集身份、季集号、播出日期、首次发现时间及 `active` 有效标记 |
| `tv_airing_control` | 单行保存有效配置指纹、共享错误和下次重试时间，用于凭据错误、限流等整体退避 |

### 剧集播出缓存与收藏对照

v31 的四张表由迁移 `_m31` 幂等建立。快照与季目录按 TMDB 身份共享，不从本地剧 ID 派生，避免不同媒体库重复请求；收藏对照仍限定当前媒体库内启用的剧集视频库，返回实际本地 `show_id/library_id/episode_id`。官方目录不创建 `tv_episodes` 行，也不改变观看进度或目录归属。

播出缓存使用独立 `checked_at/next_check_at`，不将普通刮削的 `fetched_at` 当作播出检查时间。成功快照只同步现有剧表的播出状态和最后播出日期，保留本地编号、季号偏移、标题、通用更新时间和完整资料刮削时间。收藏计算去重多版本及可信多集覆盖，排除 `missing` 文件，无法确认的编号显示待核对。

任务租约保存在 SQLite，防止并发或重启重复认领；过期租约可恢复，过期执行者不能提交结果。季目录的 `revision` 防止旧请求覆盖后来失效的版本；维护状态另以 `catalog_pending/catalog_failed` 统计待处理或失败目录。

事件更新修正季集号、标题与播出日期，但保留原 `event_id/discovered_at`。来源改为未来/无效日期或完整季目录撤回分集时置 `active=0`，不再推荐；恢复后复用原身份。有效事件按官方播出日期保留 30 天，停用事件按首次发现时间保留 30 天。浏览器的每周曝光时间与已展示事件保存在 `localStorage`，不写入这些表。服务端检查周期和浏览器推荐周期彼此独立。

## FTS 与字段所有权

`movies_fts` 是 FTS5 索引，**没有 SQL trigger**。修改 `movies`、`persons`、`movie_person` 相关可检索字段后需调用 `store.resync_fts(movie_id)`；直接手写 SQL 若漏同步会使搜索与详情不一致。启动在迁移或检测到不一致时重建 FTS；设置页也提供手动重建。搜索对中文分词不足的场景可能走 LIKE 回退，大库要留意性能。

`store.rebuild_fts()` 会先清除 `movies` 中已不存在的 FTS 行，再同步存活影片。旁路 SQL 删除留下的旧标题因此不会继续命中搜索，`fts_needs_rebuild()` 的行数检查也能收敛；只遍历存活影片调用 `resync_fts` 无法清理这些残留行。回归见 `tests/test_fts_rebuild.py`。

`TMDB_FIELDS` 与 `LOCAL_FIELDS` 在 `store/_base.py` 分列，来源缓存和本地自有字段不能随意混写。`movies.title_auto` 标明标题能否被更可信来源自动覆盖；`added_at` 是首次入库时间，不应在重扫时刷新。`overview_override` 与观看/评分/标签是本地资料，刷新来源时须保护。

电视客户端的片名拼音检索及演员作品查询分别位于 `store/tv_search.py`、`store/tv_actors.py`，读取现有电影/剧集/人物资料，不另建远程搜索服务，也不替代网页电影 FTS。`playback_progress` 的完成判定由 `app/playback_completion.py` 统一；剧集继续观看响应的 `id` 是剧 ID，实际分集 ID 位于 `progress.version_id`。

## 安全迁移步骤

1. 在 `_base.py` 增加新 schema 列/表及对应迁移步骤；确保旧库可顺序升级，新库直接建全量 schema。
2. 为已有数据提供回填和默认值，迁移过程可重复运行而不破坏数据。
3. 添加空库、旧版本升级和重复初始化测试；注意 `scan_state`/FTS 及外部索引关联。
4. 不在模块导入期 `init_db()`；仅启动 lifespan 或显式测试初始化。
5. 升级前备份数据目录及远程凭据密钥；旧程序未必能直接打开新 schema。

库路径变动要同步数据库和扫描状态，不能只移动磁盘文件。现有整理/恢复提供审计路径；具体约束见 [存储设计](storage.md)。
