---
outline: 2
---

# API 与后台任务

[开发者文档](README.md)

运行实例的 `/docs` 是各请求体和响应字段的即时来源。下面只列业务分组及会影响客户端实现的约定，避免将文档固定在每个小字段上。

按模块跳转：[库与认证](#库作用域) · [在线视频与网络](#在线来源配置) · [任务与缩略图](#任务模式) · [文件与客户端会话](#文件管理变更与扫描) · [剧集入库、播出与归属](#上传与浏览体验接口) · [新手引导](#新手配置) · [智能辅助](#智能辅助)。

常用入口：[库作用域](#库作用域) · [认证和权限](#认证和安全边界) · [任务模式](#任务模式) · [健康与容量](#健康与磁盘容量) · [缩略图与缓存](#进度缩略图与缓存) · [客户端例子](#客户端例子)。

| 前缀 | 主要功能 |
|---|---|
| `/api/health`、`/api/data-usage`、`/api/settings` | 健康、应用数据占用、设置来源及保存 |
| `/api/onboarding`、`/api/tmdb/check` | 新手配置进度、TMDB 凭据直连验证 |
| `/api/media-libraries`、`/api/libraries` | 媒体库连接和视频库 CRUD/检查 |
| `/api/movies`、`/api/search`、`/api/facets` | 电影、搜索筛选、详情、匹配、批量操作 |
| `/api/tv` | 剧/季/集、播出与入库对照、待确认、手工绑定、观看和播放文件 |
| `/api/tv-client` | TV 客户端的片名/拼音搜索、本库演员候选和参演作品 |
| `/api/collections`、`/api/persons` | 合集、人物作品 |
| `/api/files`、`/api/fs`、`/api/extras` | 归档预览/执行、文件操作、花絮 |
| `/api/jobs` | 扫描、刮削、整理、重建 NFO/索引/元数据等任务 |
| `/api/stream` | 能力决策、会话/HLS、字幕、断点、预缓存和缩略图 |
| `/api/cast` | DLNA 发现、前台电视 App 接收、播放控制、投屏状态和电视取流 |
| `/api/metadata` | 外部来源状态及诊断 |
| `/api/viewing` | 观看模式、内容可见性与儿童筛选资料补全 |
| `/api/ai` | 智能辅助配置、连接检查、设置问答、找片、筛选建议与匹配建议 |
| `/api/online/settings`、`/api/online/sources`、`/api/online/network` | 在线功能开关、来源、网络配置及持久身份；当前仅提供管理接口 |

## 库作用域

读接口可以按 `library` 视频库或 `media_library` 媒体库聚合过滤；写任务通常在 body 传 `library_id` 或 `media_library_id`。视频库工具应显式传 `library_id`，不要依赖缺省全库行为。未知媒体库的读筛选要返回空集合而非退化成全库。新增接口要覆盖“未指定、单视频库、媒体库聚合、不存在的媒体库”四种情况。

文件操作显式指定的视频库不存在时返回 404；只有省略库参数的兼容入口才使用默认库。扫描全部时仅处理视频库及其父媒体库均已启用的范围，全部停用时不启动默认库扫描。

当前四档播放由 POST `/api/stream/{id}/decide` 接收 `caps`；GET 兼容变体仅用保守默认。电影、分集、花絮播放时通过 `kind` 隔离媒体探测、进度和会话。文件直链及 HLS 分片读取是 GET，支持断点/Range 的接口不能被通用 JSON 包装破坏。

网页 `caps.mp4_compat=true` 使用普通 MP4 短片兼容传输；`versions.transport` 为 `mp4`，`sessions` 返回 `media_url`、空 `playlist_url`，并保留 `media_start/initial_time`。`clip_duration` 为完成文件的实际秒数，客户端据此准备下一片，不能依赖缺失的浏览器媒体元数据；其他传输此字段为 0。MP4 的 `complete` 只表示当前片段完成，客户端不得把它当作全片结束；获取下一片仍用原片时间创建会话，关闭时释放当前和预取 sid。格式及时间轴规则见[播放核心设计](playback.md#浏览器检测与兼容回退)。

## 认证和安全边界

写操作令牌、当前设备的观看会话和管理解锁分别检查，提供写令牌并不代表已解锁管理或隐私内容。

### 写操作令牌

配置 `JZMEDIA_TOKEN` 或设置页令牌后，`app/main.py` 对 `/api` 下的 POST/PUT/PATCH/DELETE 校验 `X-Api-Token` 或 `Authorization: Bearer`；两者同时提供时优先使用非空 `X-Api-Token`。设置变更立即改变有效令牌。`/api/viewing/mode`、`unlock`、`lock`、`activity` 四个观看会话端点不要求此令牌，仍执行各自的会话与密码检查；密码设置、内容策略修改和其他写操作继续要求令牌。

设置页新令牌须至少 8 位，使用可打印 ASCII 字符（英文字母、数字或半角符号），不能包含中文、全角字符或控制字符。`PUT /api/settings` 先校验本次全部字段，再在同一事务中保存；字段校验或数据库写入失败时，不保留本次请求的部分修改。字段省略或为 `null` 时保持原值，显式空串恢复对应环境配置或默认值。

网页播放的 POST `decide/sessions/progress` 同样需要写令牌。常规 GET、海报或媒体读取不受写令牌限制，仍受下述观看模式限制；在线来源配置是例外，其管理 GET 也校验已配置的访问令牌。新增配置或媒体写操作须使用 `/api` 路径和写 HTTP 方法，不能通过 GET 绕过令牌；现有读取接口可能按需填充图片或探测缓存。

### 观看会话与管理解锁

`GET /api/viewing/session` 创建或读取当前设备会话，返回 `mode`、`enabled`、`management_unlocked`、`generation` 等状态。网页使用服务端设置的 `jz_viewing` HttpOnly Cookie；电视以 `X-Viewing-Client: tv` 请求该接口，从响应读取 `session_token`，后续携带 `X-Viewing-Session`。会话凭据与写操作令牌独立，不能互相替代。

受保护实例遇到未知网页 Cookie 时，返回 `401 viewing_session_invalid`。网页在用户确认后可向同源的 `POST /api/viewing/reconnect` 发送 `X-Viewing-Reconnect: browser`，取得新的普通会话状态和 HttpOnly Cookie。这个入口与首次连接使用相同的访问条件。缺少 Cookie、Cookie 已可识别或请求带有电视凭据时，返回 `409 viewing_reconnect_unavailable`。已有会话、管理授权和保护设置保留原值。

启用保护后，普通、儿童、隐私模式分别限制当前设备可见的列表、详情、图片和媒体。管理接口还需有效管理授权，GET 请求也可能被拒绝。请求范围由 `app/viewing_http.py` 与 `app/viewing.py` 共同检查；公开用户操作见[儿童模式与隐私模式](../user-guide/settings.md#儿童模式与隐私模式)。

`POST /api/viewing/unlock` 接收保护密码并授予当前会话管理权限，不切换观看模式；儿童模式需先通过 `/api/viewing/mode` 验证密码退出，再解锁管理。进入隐私模式同样使用 `/mode`。`/lock` 撤销管理与隐私授权，儿童模式保持；密码变更会撤销既有授权。客户端需识别响应的 `X-Viewing-Generation`，在模式或授权变化后刷新内容，清除不再可用的页面状态。

### 区分认证失败

| 响应 | 含义 | 客户端处理 |
|---|---|---|
| `401`，无观看保护 `code` | 写操作令牌缺失或错误 | 核对实例令牌 |
| `401`，`code=viewing_session_invalid` | 网页持有服务端已无法识别的设备会话 | 显示“重新连接设备”，等用户确认 |
| `401`，`code=viewing_locked` | 隐私授权过期或电视会话失效 | 依设备类型重新验证或连接 |
| `403`，`code=management_required` | 当前会话未解锁管理 | 退出儿童模式后验证保护密码 |

保护密码错误另以 `protection_password_invalid` 返回，不能当成写令牌错误。敏感响应、日志和诊断不得泄露保护密码、会话凭据、写令牌或 SMB 密码。

## 电视直播

`GET /api/stream/client-info` 的 `features` 包含 `live_tv` 表示支持直播协议。沿用协议 1、设备观看会话及写令牌。以下接口前缀为 `/api/live`，管理接口遵循内容保护的管理验证。

| 接口 | 用途 |
| --- | --- |
| `GET /sources`、`PATCH /settings` | 管理员读取来源、更新总开关 `enabled` |
| `POST /sources/domestic`、`POST /sources/regional`、`POST /sources/builtin` | 分别启用国内电视台精选、地方台精选、iptv-org 中国区目录。独立启停，任一操作都会开启直播 |
| `POST /sources/preview`、`POST /sources` | 提交名称 `name` 及订阅地址 `url`、文件内容 `content`、单频道 HLS 地址 `stream_url` 三者之一。核对频道和主机后，用同一观看身份提交一次性 `ticket` |
| `POST /pages`、`PUT /pages/{id}` | 用 `name` 和公开 HTTPS 网页 `url` 添加或编辑官网。保存后使用新列表中的 ID |
| `DELETE /pages/{id}`、`POST /pages/reset` | 删除一个官网入口或恢复整份内置目录。不修改直播开关 |
| `POST /backup/export`、`POST /backup/preview`、`POST /backup/confirm` | 导出、预览及合并[直播源备份](#直播源备份) |
| `PATCH /sources/{id}`、`POST /sources/{id}/refresh`、`DELETE /sources/{id}` | 修改 `enabled`、批准待审的 `allow_hosts`、立即刷新或移除来源 |
| `GET /channels` | 返回总开关及频道的分组、台号、别名、收藏、最近观看和线路。默认只返回有可用线路的频道及其可用线路 |
| `PUT /channels/{id}/favorite` | 提交目标状态 `enabled`，返回 `favorite` |
| `POST /channels/{id}/probe`、`POST /sources/{id}/probe` | 请求后台复检一个频道或整个来源。整源复检需要管理权限 |
| `GET /network`、`PATCH /network` | 管理员读取或更新直播专用的连接方式 |
| `POST /network/compare` | 管理员对同一条已批准的线路分别测试直连和指定代理 |
| `POST /sessions` | 用 `channel_id`、可选 `line_id`、`quality`（auto、hd、smooth）和 `exclude_line_ids` 创建会话。返回频道、线路、会话标识及同源 HLS 地址 |
| `GET/HEAD /sessions/{id}/media`、`GET/HEAD /sessions/{id}/resources/{rid}` | 读取主清单以及会话专属子清单或分片 |
| `POST /sessions/{id}/feedback`、`DELETE /sessions/{id}` | 上报 `event`（playing、stall、failed），可带 `height` 及 `startup_ms`。退出时删除本机会话 |

### 直播来源和线路状态

- 直播开启时，`GET /channels` 可另带 `official_pages`，缺少时按空列表处理。每项有 `name`、`url`、搜索别名数组 `aliases`，新版另有 `id` 和 `custom`。客户端只在用户操作后打开已知官网或标记为 `custom: true` 且通过 HTTPS 地址检查的网页。官网独立于订阅、线路和播放会话。`GET /sources` 在直播关闭时也返回管理列表和 `pages_modified`。
- `GET /sources` 的每个来源有 `directory`，国内精选为 `domestic`，地方台为 `regional`，社区目录为 `iptv-org`，自定义订阅和文件为 `null`。单频道预览不联网，确认后按静态文件保存。`count` 按获准主机上的频道去重计数。`pending_hosts` 和 `pending_channels` 用于审核新主机。
- 每个来源的 `summary` 及直播开启时 `GET /channels` 顶层的 `summary` 均按线路统计 `ready`、`pending`、`failed`。后者统计所有已启用来源中获准的线路，在列表过滤前计数。手动复检仍在排队或执行时，顶层 `rechecking` 为真。直播关闭时 `enabled` 和 `rechecking` 为假，列表为空，三项计数为零。
- `GET /channels?include_unavailable=true` 另列待检和失败线路，不放宽主机审批。线路包含 `state`、`reason`、`checked_at`（Unix 秒，未检测为 0），只有 `state=ready` 时 `available` 为真。旧服务端可能只提供 `available`，客户端需兼容缺少检测字段和汇总的响应。
- `GET /channels` 的线路可带 `width`、`fps`、`codec` 和 `media_kbps`。画面高度沿用 `height`，优先使用设备反馈，再取检测高度或目录标注。其余字段来自线路抽测，可能为空，不能推断设备正在使用该档。
- 复检返回 `{"started":true}` 表示已提交请求。30 秒内的重复请求会合并，没有新增待检任务时返回 `{"started":false}`。结果从频道接口读取，判定规则见[直播线路检测](playback.md#直播线路检测)。

### 直播源备份

三个接口都需要管理权限。导出时提交 `password`（8 至 128 个字符），返回的 `content` 原样保存为 `.jzlive` 文件。文件最大 64 MiB，内含加密的订阅和线路地址。反向代理需允许相应的请求大小。请勿记录请求体、响应体或密码。

预览提交 `password` 和 `content`，只在本地校验。结果含 `sources`、`pages` 及各项的 `skipped`、`reason`，并用 `enabled`、`enable_changed` 和 `replace_pages` 说明导入后的开关及官网变更。用同一观看身份在 5 分钟内提交一次性 `ticket` 确认。计划变化或凭据失效时返回 409，需重新预览。成功返回 `added_sources`、`added_pages`、`skipped` 三项计数。合并规则见[把直播源迁移到 NAS](../user-guide/watch-live.md#把直播源迁移到-nas)。

### 直播网络

- `PATCH /network` 提交 `mode`，取值为 `inherit`（跟随服务默认）、`direct` 或 `profile`。仅 `profile` 需要指定已保存的共享代理 `profile_id`。读写均返回 `mode`、`profile_id`、可选代理 `profiles`（仅含 `id` 和 `name`）与实际连接方式 `effective`（`direct` 或 `proxy`）。
- `POST /network/compare` 提交 `channel_id`、`line_id`、`profile_id`，结果中的 `direct` 和 `proxy` 各含 `ok`、耗时 `ms` 和 `reason`。测试不接受任意 URL，不保存连接方式，也不更新线路检测结果。

## 在线来源配置

读取模板与保存开关、来源配置均在本地完成。`host-check` 会通过上游目录检查指定节目或首页样本，[播放诊断](#online-diagnosis)会根据上下文读取目录、运营方帮助页或媒体样本。总开关默认关闭；创建来源的 API 省略 `enabled` 时仍默认关闭，网页新增表单会默认提交 `enabled:true`。关闭时仍可管理来源，以便先完成配置。正式网页入口为“在线”，管理入口为“设置 → 在线视频源”；目录与播放分别使用下述独立接口。

| 请求 | 行为 |
|---|---|
| `GET /api/online/settings` | 返回总开关 `{enabled:false}` |
| `PATCH /api/online/settings` | 必须提供布尔 `enabled`，持久保存总开关 |
| `GET /api/online/source-templates` | 返回本地配置建议 `{items:[...]}`。每项的 `api_base_url` 为模板当前地址，`known_api_urls` 列出已核对的同运营方接口，用于在换址时辨认已有来源 |
| `GET /api/online/discovery` | 列出已配置的来源与本机已知候选，返回候选 ID、名称、出处、目录地址与启用状态 |
| `POST /api/online/discovery/refresh` | 管理员提交 `{}` 使用服务默认出口，也可传 `directory_route` 选择 `{"mode":"direct"}` 或 `{"mode":"proxy","profile_id":"…"}`。临时规则只用于抓取公共名单。返回列表和 `directory_status`（已更新、缓存或内置候选），档案失效返回 409 |
| `POST /api/online/discovery/{candidate_id}/probe` | 提交 `{}` 按来源网络配置取样。可用 `probe_route` 对单个来源临时换出口，用 `extended:true` 延长取样。已有源可提交本轮 `probe_token` 与 `hosts` 复测所列 `missing_hosts`。并发已满时 429 携带 `Retry-After` |
| `POST /api/online/discovery/{candidate_id}/enable` | 提交本轮 `probe_token` 和可选的 `poster_hosts`，原子保存核对过的主机。确认采用实测出口时一并提交 `apply_route:true`。空目录没有启用凭据，重复提交同一确认可复用原结果，来源或网络修订变化时返回 409 |
| `POST /api/online/sources/{source_id}/host-check` | 管理员提交 `{}` 检查来源首页样本，或提交 `{external_id}` 检查指定节目。默认返回兼容电视的主机报告。网页发送扩展请求头后可按节目名称和海报域名确认 |
| `POST /api/online/sources/{source_id}/allow-hosts` | 提交 `{hosts,expected_fingerprint}`，在同一事务检查完整来源指纹并只追加主机；冲突返回 409，变更后撤销该来源旧会话 |
| `POST /api/online/sources/{source_id}/host-migration-preview` | 按草稿接口地址、允许主机和本地已核对的公告预览主机替换，返回待确认的变更与草稿指纹 |
| `GET /api/online/sources` | 返回 `{items:[...]}`，按优先级、创建时间和 ID 排序 |
| `POST /api/online/sources` | 创建来源并返回 `201`；返回持久随机 ID |
| `GET /api/online/sources/{source_id}` | 读取单个来源及其当前 `configuration_fingerprint`，不存在返回 `404` |
| `PATCH /api/online/sources/{source_id}` | 原子更新已提供的字段，可一并确认主机迁移；可用 `enabled:false` 停用并保留身份 |
| `POST /api/online/sources/{source_id}/replace-catalogue` | 显式切换到另一套节目目录。原子创建独立来源并停用原来源，返回 `{previous,source}` |

探测默认最多试三个样片，单个样片最多 4 秒、整个来源最多 12 秒。`{"extended":true}` 将这两项上限分别延长至 8 秒和 20 秒，连接与读取继续使用网络档案中更短的超时。响应包含 `measured`、`catalog_only`、`empty` 或 `failed` 状态，以及实读的 `sample_bytes`、可空的 `sample_kbps` 和 `realtime_ratio`。有序的 `attempts` 记录各次取样的 `stage` 和 `reason`。

单源复测可传 `"probe_route":{"mode":"direct"}` 或 `"probe_route":{"mode":"proxy","profile_id":"…"}`，对该来源的 API 和媒体使用同一出口。响应的 `tested_route` 标识本次选择的临时规则，沿用现有配置时为 `null`。确认缺失主机并复测时提交同一出口。成功取样后，以该轮票据和 `apply_route:true` 确认，将出口保存到同一来源的 `api` 和 `media` 规则。其他用途保留原有规则或继承关系。临时出口只得到 `catalog_only`、确认标志与票据不符等情况返回 `422 online_discovery_route_unconfirmed`。`refresh` 的 `directory_route` 只用于公共名单。

`host-migration-preview` 接收 `{api_base_url,allowed_hosts}`，可用单项 GET 的 `configuration_fingerprint` 作为 `expected_fingerprint` 检查编辑基线。此操作只读取本地配置。返回 `{expected_fingerprint,changes}`，其中每项含 `old_host`、`new_host`、`kind`（`api`、`media` 或 `image`）及 `notice_url`。仅在接口主机变化时生成候选。旧、新地址均为已核对的同一运营方 JSON 接口时，也会按原允许列表及草稿筛选媒体或封面替换。公告链接供管理员核对。

确认时 PATCH 提交与预览相同的 `api_base_url` 和 `allowed_hosts`，另传 `host_migration:{expected_fingerprint,selected_old_hosts}`。此指纹取自**预览响应**；数组可为空，新 API 主机始终加入。只替换勾选的旧主机，来源 ID 与网络规则保留。配置已变更或预览草稿失配返回 `409`，应重新预览；非法主机或候选之外的选择返回 `422`，来源不存在返回 `404`。普通 PATCH 若仅修改接口地址，移除原 API 主机并加入新的主机；若显式提交 `allowed_hosts`，按该列表保存并包含当前 API 主机。整源移除尚无 DELETE 接口。

更换片库时向 `replace-catalogue` 提交新的 `api_base_url` 和预览确认的 `host_migration`，可附来源 PATCH 支持的其他配置字段。接口验证预览指纹及所选主机，以新 ID 创建来源、复制网络规则、停用旧来源并在旧名称末尾加“（旧片库）”。原地址和缺少确认均返回 422。响应丢失时可原样重发最近一次请求，返回相同的两个来源。任一来源的配置随后有修改，或使用已消费的预览提交不同草稿时返回 409。旧来源保留原地址、条目、收藏、进度和缓存，原有活动会话在首次换库时撤销。新来源使用独立节目和分集 ID。

主机检查与追加还需先通过 `/api/viewing/session` 取得设备身份，并遵循管理授权与已配置的写令牌。网页和电视复用这两个管理接口。`host-check` 通过来源的 API 出口读取目录，遵循目录期限、取消和并发限制。提交 `{external_id}` 读取指定节目详情。提交 `{}` 时读取首页，优先选取海报使用未获准主机的节目，其次选首页首项，必要时再读取所选节目的详情。空首页返回 `404 online_host_check_empty`。候选来自节目的播放线路、分集及海报，仅检查地址格式和主机规则，不探测候选域名、HLS 子资源或重定向。量子官方 `liangzi` 线路的已识别网页地址也可作为主机候选，检查不会读取该网页。默认报告返回 `source_id`、`external_id`、`missing_hosts`、`allowed_hosts`、`rejected_count` 和 64 位小写十六进制 `configuration_fingerprint`。请求头 `X-Online-Host-Report: 2` 额外返回 `title` 和 `missing_poster_hosts`。后者包含服务端在此来源配置下从该节目列表或详情中读到的待允许海报域名，也是 `missing_hosts` 的子集。`allow-hosts` 接收 1–128 个精确主机与该指纹，在同一写事务核对完整来源状态，仅追加用户选择的主机，不覆盖并发编辑；已有主机的无变化追加不撤销会话。指纹过期返回 `409 online_source_changed`，需要重新检查。发生变更时撤销当前来源已有播放会话，配置影响使用该来源的所有设备。

创建来源必须提供 `name`、`provider`、`api_base_url`，提供方支持 `maccms` 与固定开放样例 `open_catalog`。可选 `allowed_hosts` 为精确主机名列表，自动包含 API 主机，不支持通配符；`enabled` 默认 `false`，`priority` 为 0–1000 的整数、默认 100，数值越小越优先。地址只接受无内嵌账号密码、查询参数或片段的 HTTP(S) 基础地址；保存时只检查结构和字面地址，不发 DNS 或网络请求。实际读取执行[公网目标与头部策略](playback.md#在线远程读取)，保存成功不代表来源已经可播放。

来源模板包含 `id/name/provider/api_base_url/allowed_hosts/provider_options/description/homepage/network_note/status`。`status` 为 `unverified` 或 `api_observed`；后者仅说明已有有界 API 读取记录，不表示媒体可播放或当前服务器直连可用。此接口沿用其它来源管理 GET 的鉴权和 `no-store`，候选及验证范围见[来源目录](../user-guide/watch-online.md#online-source-directory)。管理员选定模板后仍须调用正常创建接口；模板不是自动订阅或允许任意目标的入口。

`provider_options` 为严格对象，`search_action` 可选 `list/detail/videolist`、默认 `list`，`detail_action` 可选 `detail/videolist`、默认 `detail`。更新时提交该对象会整体替换，未提供的子项恢复默认；省略对象则保留原值。MacCMS 据此选择 Provide JSON 的 `ac` 参数；开放样例忽略这两个兼容选项。开放样例使用固定基础地址与媒体主机，见[配置参考](../getting-started/configuration.md#在线视频源)。

更新时省略字段保持原值，显式 `null`、未知字段、修改 `provider` 或无效地址返回 `422`，本次其它字段也不保存。停用来源或修改其 `api_base_url`、`allowed_hosts`、`provider_options` 会撤销相关活动会话；仅改名或优先级不撤销。验证错误不回显提交的地址或凭据。上述全部管理接口（包括 GET）均校验已配置的访问令牌，保护启用时还需管理解锁；令牌未配置时保持现有局域网开放行为。配置响应使用 `Cache-Control: no-store`。

稳定身份见[在线数据模型](data.md#在线来源与稳定身份)，播放描述的同源路径与处理约束见[在线播放描述](playback.md#在线播放描述)。

### 播放诊断与方案确认 {#online-diagnosis}

使用已取得观看设备身份及管理权限的请求。客户端在播放上下文中携带原节目、线路、分集的标识，在来源选择后发起检查。来源的 API 与媒体分别使用各自已配置的网络规则。

| 请求 | 行为 |
|---|---|
| `POST /api/online/sources/{source_id}/diagnosis` | 提交 `question`，可附 `external_id`、`item_id`、`line_id`、`episode_id`、`error_code`、`cache_only`。代理媒体访问失败并且用户同意本轮临时直连测试后，才发送 `compare_direct:true`。响应含 `status`、`answer` 和 `evidence`，有可执行修改时附 `proposal` |
| `POST /api/online/sources/{source_id}/diagnosis/{proposal_id}/confirm` | 用户同意当前提案后提交空对象。服务端核对授权、来源与网络配置，保存后按原上下文复测。保存回执的 `status` 为 `applied`，`answer` 与 `evidence` 说明本次复测结果 |

证据项含 `tool`、`label`、`outcome`、`detail`、`checked_at`（Unix 秒）。目录检测通过需要收到可解析的 MacCMS 节目数据。服务端在同一 API 出口复查失败后，才考虑已识别的同一运营方发布的候选。运营方网页工具仅从登记的 HTTPS 帮助页和明确的 JSON 栏目读取受限大小的 HTML；证据会给出 `page_url`、栏目说明和读取时间。帮助页不可达或栏目结构变化时，记录采用随版本收录地址的原因。两种出处的候选都必须通过本机检查。

`proposal.kind` 为 `api` 时可核对 `old_url`、`new_url` 和 `changes`。其中仅包含本次验证的 API 主机替换。公告中的播放和封面主机可通过 `host-migration-preview` 单独预览和选择。若有原节目标识，生成诊断提案还需核对节目和所选线路上的媒体样本。代理播放失败且允许临时比对时，只有同一线路直读取样成功才可能生成 `media_direct` 提案，写入目标仅为这个来源的 `media` 网络规则。

客户端展示差异和五分钟有效期 `expires_at`（Unix 秒），仅对当前提案接受同意。设备、提案或配置版本不匹配返回 `409`，需要重新诊断。诊断并发已满可返回 `429`。同一有效提案重复确认返回已保存的回执，复测中的 `verification_status` 为 `pending`。最终回执的 `verification_status` 是复测结果，目录可读或取得媒体字节后，仍应由设备重新播放验证。

## 在线网络管理

这些接口沿用在线来源配置的管理解锁、访问令牌及 `no-store` 规则。关闭在线功能时仍可配置；请求不连接代理或目标站点，不提供任意 URL 的连通性测试、解析或转发。

| 请求 | 行为 |
|---|---|
| `GET /api/online/network/profiles` | 返回 `{items:[...]}`，仅包含公开配置和 `has_credentials` |
| `POST /api/online/network/profiles` | 创建直连或代理档案并返回 `201` |
| `GET /api/online/network/profiles/{profile_id}` | 读取档案，凭据不回显 |
| `PATCH /api/online/network/profiles/{profile_id}` | 部分更新；类型不可更改，省略凭据保留，明确清除或替换凭据 |
| `DELETE /api/online/network/profiles/{profile_id}` | 未被引用时删除并返回 `204`；存在引用返回 `409` |
| `GET /api/online/network/default` | 返回应用默认 `{rule,revision}`，初始规则为 `direct` |
| `PATCH /api/online/network/default` | 必须提供完整 `rule`；应用默认不能选择 `inherit` |
| `GET /api/online/sources/{source_id}/network` | 返回 `{source_id,policy,revision}`；未配置的来源规则默认全部继承 |
| `PATCH /api/online/sources/{source_id}/network` | 部分更新来源 `default` 或 `api/media/image/subtitle/subscription` 规则；每个已提供的规则整体替换 |
| `GET /api/online/sources/{source_id}/network/effective?purpose=media` | 解释指定用途的有效出口、选择层级、档案与修订号、配置指纹及 DNS 边界；不连接站点 |

档案必需 `name`、`mode`。`proxy` 档案还需 `proxy_url`；账号密码使用只写的 `username/password` 字段，不能嵌在地址中。可配置连接/读取超时、每池连接数和 CA 路径；完整参数范围及凭据更新语义见[配置参考](../getting-started/configuration.md#在线来源的网络策略)。未知字段、显式 `null`、错误类型或不匹配的档案引用返回 `422`，不存在的来源或档案返回 `404`。错误不反射提交的凭据或地址。

每次 `POST` 创建独立档案，不按名称或地址去重。复用时引用已有 ID，编辑时对该 ID 发起 `PATCH`。档案可被多个来源、应用默认及[电视直播](#电视直播)共用。更新会影响后续采用它的新网络快照，改变直播正在使用的网络连接还会撤销直播会话。`DELETE` 检查来源默认、各用途规则、应用默认和直播网络的引用。即使规则当前未被采用或来源停用，保存的引用仍需先解除。界面的空白认证字段表示省略对应 `PATCH` 字段，与 API 显式提交空串替换的含义不同。

规则格式为 `{mode:"inherit"|"direct"|"proxy",profile_id:null|"np_..."}`；`inherit` 不能带档案，`proxy` 必须引用代理档案，`direct` 可不带档案或引用直连档案。例如将 API 设为代理、媒体设为直连时，提交两个对应用途规则；其它用途保持继承。

有效规则解释不包含代理凭据。直连与代理均返回 `target_dns:"local_pinned"`、`destination_validation:"required_per_request"`，表示内部读取客户端必须在每次请求执行目标策略；该端点不解析 DNS、不连接站点，也不验证来源已经可播放。代理目标使用已批准公网 IP 的 CONNECT 隧道，无法使用该隧道时失败，不切换出口。

`create_online_client(source_id,purpose)` 是提供方、海报读取与会话网关使用的服务端内部工厂，从同一数据库读快照检查总开关、来源启用状态，并绑定来源允许主机与网络策略。API 查询用 `api`，媒体与 HLS 子资源用 `media`，海报用 `image`。上游认证授权由服务端独立的 `HeaderGrant` 提供，不接受管理请求中的 jzmedia 令牌、观看 Cookie 或任意上游请求头。GET/HEAD、逐跳重定向与认证隔离的完整约束见[在线远程读取](playback.md#在线远程读取)。公开读取仅使用固定来源的目录或已登记会话和资源，不提供任意 URL 转发接口。

## 在线目录

目录接口需要有效设备观看会话，即使未启用保护也须先调用 `GET /api/viewing/session`。它们不要求管理解锁，儿童模式仍拒绝；来源管理接口继续要求管理权限。只允许下表中的精确请求路径和参数，未知或重复查询参数返回固定 `422 invalid_online_catalog_request`。渐进搜索会话的 POST 沿用既有写方法访问令牌策略：配置了访问令牌时仍需携带，GET 不增加访问令牌要求。

| 请求 | 返回与行为 |
|---|---|
| `GET /api/online/catalog/sources` | `{enabled,scope_token,items:[{id,name,provider,priority,capabilities,configuration_token}]}`；总开关关闭时列表为空，不访问上游 |
| `GET /api/online/catalog/search?source_id=src_...&q=片名&page=1` | 单源搜索；返回来源、元数据条目、`page/page_count/total` |
| `GET /api/online/catalog/browse?source_id=src_...&page=1&category_id=...&year=2026` | 浏览来源最近更新或实际分类；返回搜索结果同型结构，并包含 `categories:[{id,name,parent_id}]` |
| `GET /api/online/catalog/recommendations?source_id=src_...` | 读取当前来源的[推荐片单](#在线推荐片单)，只接受来源 ID |
| `POST /api/online/catalog/search-sessions` | 创建或复用渐进搜索会话；请求包含 `source_id/q`、可选 `refresh` 和筛选窗口条件 |
| `GET /api/online/catalog/search-sessions/{session_id}` | 按筛选窗口条件读取已收集结果与进度，不访问上游 |
| `POST /api/online/catalog/search-sessions/{session_id}/more` | 按请求体中的筛选窗口条件补充检索；已读结果足够时直接返回 |
| `GET /api/online/catalog/detail?source_id=src_...&external_id=123` | 返回稳定条目身份、简介、年份、全部线路、分集和可选归因链接 |
| `GET /api/online/catalog/related?source_id=src_...&external_id=123` | 可选的同源其他季、同类内容与名称相关候选；只接受稳定身份，不接受标题或上游地址 |
| `GET /api/online/catalog/artwork/{source_id}/{token}` | 读取此前目录或详情登记的海报；不接受上游 URL 参数 |

`q` 最多 100 字符，MacCMS 搜索要求非空；开放样例可空词搜索，通用目录浏览使用 `/browse`。`page` 为 1–1000；`external_id` 为 1–128 个 ASCII 字母、数字、下划线或连字符；`category_id` 可省略或为空，否则同样最多 128 个上述 ASCII 字符。分类来自上游真实分类，浏览保留来源顺序，推荐由独立接口提供。来源管理页的“测试来源”读取 `/browse` 第一页，只验证目录响应。

`/browse` 和 `/search` 可选 `priority=background`，仅接受该字面值；省略时保留原前台响应。后台成功返回原目录结构并附 `status:"ready"` 与 `configuration_token`，后者是本次完整来源及网络快照的不透明摘要，与来源列表中的同名字段对应。名额忙或被前台抢占时返回 `200 {status:"deferred"}`；真实断连、总期限耗尽、权限或配置变化仍返回固定错误，不降级成暂缓。

后台读取最多 8 秒，不自动重试，不借用前台连接池；与推荐共用全进程最多一路低优先工作，并计入总共四路、每设备一路的原额度。前台请求取消后台实际 I/O，等待工作退出释放名额后再接管。网页每 15 分钟最多检查一次可见页；先校验当前来源和观看范围，再核对返回的配置摘要，不能把新配置结果暂存到旧缓存。

`capabilities.year_filter` 默认 `false`，当前仅已核对的暴风 `https://bfzyapi.com/api.php/provide/vod/` 与量子备用 JSON `https://cj.lziapi.com/api.php/provide/vod/` HTTPS 接口，在使用默认详情动作 `detail_action=detail` 时声明支持；不扩展到其它域名或接口。`/browse` 的 `year` 可省略或为空，否则必须为 1000–9999 的四位 ASCII 年份，并由来源接口实际过滤，可与 `category_id` 组合，目录翻页保留所选条件；未声明支持的来源返回 `422 online_year_filter_unsupported`，不访问上游。旧 `/search` 契约保持不变，仍不接受分类或年份；支持组合筛选的客户端使用下述搜索会话接口保留关键词与筛选条件。普通目录浏览的年份能力未声明支持时，电视保留状态说明并停用年份操作，网页不显示年份控件。

分类 `parent_id` 为空表示根；缺失父类、孤儿、自环及环形父链降为根分类，最多 256 类。普通 `/browse` 查询父分类仍按其 ID 原样请求，不隐式聚合子分类。

`capabilities.search_filters` 默认 `false`，声明服务端可通过渐进搜索会话组合关键词、分类及年份。当前仅开放量子备用接口 `https://cj.lziapi.com/api.php/provide/vod/`，允许省略尾斜杠或显式使用 443 端口，且要求 `detail_action=detail`、`search_action=list|detail`。未验证域名、路径或动作保持 `false`；旧服务器缺少该字段时按 `false` 处理。未开放的来源创建搜索会话返回 `422 online_search_filter_unsupported`，不访问上游。

搜索会话标识为 `srch_` 加 32 位小写十六进制字符。创建请求的 `q` 必须为非空且最多 100 字符的单行文本；`refresh` 默认 `false`，同一范围与关键词在新鲜期内可复用，`true` 创建新会话。三个接口共用筛选窗口条件：`category_id` 默认空；`category_scope=exact|descendants` 默认 `exact`，后者包含指定分类及其全部后代；`year` 默认空，非空时沿用四位年份格式，匹配元数据开头的合法四位年份，允许地区等后缀。`offset` 是筛选结果中的起始位置，范围 0–5000，默认 0；`limit` 为 1–100，默认 20。GET 使用查询参数，两个 POST 使用 JSON 请求体。

响应为 `{session_id,version,source,configuration_token,query,status,items,categories,scanned,found,total,has_more,can_continue,error_code,validated_at}`。`items` 仅含请求的筛选窗口；`scanned` 为已读原始条目数，`found` 为已读部分的匹配数。`status` 为 `loading/partial/complete/error`；只有全部搜索页完整读取且校验通过才为 `complete`，此时 `total` 为精确匹配数，其余状态均为 `null`。`has_more` 同时表示缓存中还有匹配项或尚可补充检索；`can_continue` 仅表示能否继续读取上游，完整结果仍可能有缓存窗口未展示。未完成且没有匹配项不能解释为最终零结果。`version` 随成功追加源页递增，`validated_at` 为会话新鲜期基准的毫秒时间戳。

新会话首次最多读取一个未筛选源页，每页 100 条；每次 `/more` 以满足 `offset+limit` 个匹配项为目标，最多读两个源页，共用 8 秒期限，不自动遍历全部搜索页或自动重试。客户端按需显式续查或刷新，不为搜索会话安排全量后台刷新。成功读取的连续前缀逐页发布，独立 GET 可在 POST 期间观察进度；匹配项保留来源搜索顺序。追加检索复用后台名额，前台操作优先；HTTP 取消中断该次 POST 的上游 I/O，工作实际退出后释放名额。失败保留已提交前缀及固定 `error_code`，页码、总数、分类树或 ID 不一致时停止继续检索，不将部分结果标为完整。

会话仅保存进程内目录摘要，每会话最多 5000 条、50 个源页、8 MiB，全局最多 8 个会话、64 MiB，并按 LRU 淘汰。达到预算返回或携带 `online_search_limit_reached`，需缩小关键词。缓存按设备、观看代次、保护修订、来源及完整网络配置和关键词隔离；每次交付与源页读取前后仍复核权限和配置。新鲜期 15 分钟，读取不延长；闲置 30 分钟淘汰。过期会话在保留期内仍可 GET 已读内容，但 `/more` 拒绝继续；重启、淘汰或范围不匹配也可使标识失效。遇到 `410 online_search_session_expired`，客户端保留关键词及筛选条件，从 `offset=0` 重建一次新会话，并替换旧显示前缀，不能混合不同会话的数据。搜索会话不创建本地媒体记录或读取视频。

搜索与浏览条目提供 `external_id`、文本元数据及可选的服务内 `poster_path`，不创建本地媒体记录；详情按来源和内容种类保存独立在线身份。海报路径是不透明的来源绑定租约，受当前观看权限、来源与网络配置检查约束；停用来源、配置变化或租约失效后需重新读取目录或详情，不能将它作为持久图片地址保存。

实时详情可额外返回横图路径 `backdrop_path`，取自来源的 `vod_pic_slide`，使用与海报相同的服务内图片租约和权限检查。横图缺失、主机未获准、地址无效或与海报相同时返回空串。横图不会触发主机授权提示，离线详情不复用该租约。旧服务端省略此字段时按无横图处理。

浏览、搜索（含渐进搜索）、相关推荐和实时详情返回布尔字段 `poster_host_blocked`。值为 `true` 表示来源给出了格式有效、符合主机检查条件的海报地址，但其主机尚未获准，页面可提示用户检查该节目的海报主机。该标记来自本次目录读取的配置快照，不会触发额外网络请求。缺失或格式错误的地址、离线缓存详情返回 `false`。旧服务省略该字段时，客户端按 `false` 处理。

列表和详情还提供可选的 `category/category_id/parent_category_id/remarks/genres/actors/directors/area/language/subtitle`。文本去除 HTML；题材最多 16 项、演员 24 项、导演 12 项，缺失或格式不合适的可选资料返回空值。更新备注直接来自来源，不用 `vod_total` 等不可靠字段生成分集。展示类别与现有播放 `kind` 分开，补资料不会重建在线身份、收藏或进度。

浏览、搜索（含渐进搜索）、推荐、相关推荐和详情共用四个可空字段。MacCMS 的 `vod_douban_score` 和 `vod_score` 分别映射为 `douban_score` 和 `source_score`，取值大于 0 且不超过 10。`vod_hits_week` 和 `vod_hits` 分别映射为 `weekly_clicks` 和 `total_clicks`，只接受最多 12 位的正整数。日点击超过周或月点击、分期点击超过总点击时，省略周点击。周和月可能跨期，不互相比大小。

指标只取自本次来源响应，列表不会逐项请求详情。客户端兼容字段缺失和 `null`，优先展示片源标注的豆瓣分，缺少时才展示站评。两类点击数各自标明时间范围，不能用作播放量。缓存详情保留保存时的数值。

来源列表的 `scope_token` 仅用于区分服务进程、设备观看身份、generation 与保护 revision 下的目录缓存，不是状态 API 的写入意图 token。`configuration_token` 是来源及完整网络配置快照的不透明摘要。客户端复用目录前须重新读取来源列表，两者均匹配且来源仍启用才能恢复；摘要不包含可读配置、上游地址或凭据。

详情的每条线路为 `{id,label,entries}`，播放项为 `{label,identity,transport,supported,reason}`。支持项携带稳定播放身份；不支持的封装、未适配的播放器网页或不在允许主机中的目标返回 `supported:false`、`identity:null`，不泄露上游地址。同一线路内只有集名及原始地址均完全相同的重复播放项会合并，并保留首次出现的位置；同名但地址不同仍返回 `provider_ambiguous_identity`，不靠序号或签名地址生成新的分集身份。数量预算按合并前的原始项计数。简介按纯文本显示；海报只经上述登记路径和图片用途策略读取，缺失时 `poster_path` 为空。只有开放样例归因中的官方项目和许可链接可作为外部超链接返回，不能当作媒体入口。

海报响应只接受 JPEG、PNG、WebP，单张最多 1 MiB，读取期限为 10 秒，服务进程最多同时读取两张；不在服务器解码或缩放。成功图片可在进程内缓存最多 16 MiB、512 条、10 分钟，并在 `DATA_DIR/online-artwork/` 保留最多 128 MiB、2048 条、24 小时的原图文件。磁盘容量包含元数据，命中不延长绝对期限，晋升到内存也不延长原图期限；过期、损坏及超预算内容自动回收，磁盘不可用时继续按正常网络流程读取。

两级图片缓存均按来源、完整来源及网络配置和图片地址摘要隔离；磁盘文件名与管理元数据不保存上游 URL、请求头或凭据，原图只经授权租约接口读取，不增加静态目录。每次命中仍复核当前权限、配置与租约，HTTP 响应继续 `no-store`。相同图片的并发读取合并，参与读取与等待的请求合计最多 64 个；等待与磁盘操作仍计入本请求期限，取消或权限撤销不影响其他合法请求的权限。租约自最近一次目录或详情登记起最多保留 30 分钟，图片读取本身不续期；服务重启后须通过新目录租约复用仍有效的磁盘原图。读取失败只影响封面展示，不改变目录条目或媒体播放身份。

图片连接独立于 API 与媒体客户端，最多保留四个闲置连接、同一分区最多两个，闲置 5 秒或创建后 30 秒过期。分区包含观看身份、代次、保护修订、完整来源及网络配置，以及图片的精确 origin；每次借用仍构造当前客户端并核对完整 DNS 地址集合和 TLS 信任。只有原图完整读取、长度与类型校验、响应关闭及最终权限复核均成功后才归还；错误、取消和跨 origin 重定向均不保留连接。图片上游请求不自动重试，不增加既有两路图片读取名额。

搜索、详情和播放解析共用有界提供方入口：每进程最多 4 个、每设备最多 1 个活动查询；30 秒总期限覆盖 DNS、连接池等待和上游读取。通常满额立即拒绝；下述可选推荐被抢占时允许有界的前台等待，不为普通查询建立等待队列。JSON 最多 2 MiB、每页最多 100 项、每条目最多 16 线路、单线路最多 2000 项且所有线路合计最多 8000 个播放项（包含不可播放项）。旧版电视客户端仍限制总数为 2000，需更新客户端才能解析更长的内容。取消 HTTP 查询或创建会话会中断上游 I/O，并由实际工作退出后释放槽位；取消等待不提前释放仍在工作的配额。

MacCMS 的前台浏览、搜索和详情 GET 的主请求，在网络连接／读取超时或上游 `502/503/504` 时最多自动重试一次。两次尝试共用原查询名额和 30 秒绝对期限，剩余不足 1 秒不发起新尝试；首个客户端关闭后才重新创建同来源、同 API 出口的客户端。每次请求前后及交付前复核访问权、来源与完整网络快照，配置变化返回 `online_source_changed`。认证、限流、DNS／目标安全拒绝、畸形响应或体积超限不重试；可选分类发现、相关推荐、播放解析、取流及主机检查不继承此策略。总期限耗尽仍返回 `504 provider_timeout`，显式取消保持 `410 provider_cancelled`。

上述前台操作可独占复用同一 API origin 的连接。进程最多保留 8 个闲置客户端，闲置 5 秒或创建后 30 秒即过期；现有维护任务清理到期项，停机清理闲置项并让在用客户端退出后关闭。池按观看身份、代次、保护修订、完整来源及网络快照隔离，不增加并发名额或等待队列。每次读取仍创建候选客户端核对最新网络与 TLS 信任，并重新验证完整 DNS 答案；仅批准地址集合一致、信任状态一致且全程未跨 origin 时借用旧连接，不修改旧连接的地址绑定。只归还完整读取并解析成功的客户端；失败、取消、配置变化和跨 origin 重定向均丢弃，自动重试强制新建。该连接复用不缓存 HTTP 响应；推荐、播放解析、取流与主机检查仍用独立客户端。

前台浏览成功校验的非空分类树可在进程内缓存 300 秒，最多 32 条、512 KiB，每棵最多 256 个分类。缓存按观看身份、代次、保护修订、完整来源及网络快照隔离，命中和交付仍复核访问权与配置。主目录请求始终读取来源；仅当它成功但未返回分类时才复用树，未命中则沿用最多 3 秒的可选分类发现。错误、空树和校验失败不写入缓存，缓存不能代替失败的主请求。

读取前后复核观看权限、总开关、来源启用及影响解析的来源配置指纹；变化返回 `online_source_changed`，不把旧结果交付成新配置的结果。错误使用固定 `code`：例如 `provider_catalog_busy` 为 `429`，`provider_timeout` 为 `504`，上游限流为 `provider_rate_limited`；播放项数量超限为 `provider_entry_limit`，响应字节超限为 `provider_response_limit`（均为 `502`），不会静默截断分集；不把上游认证错误当成 jzmedia 登录失败，也不返回上游响应正文。

### 在线推荐片单

`capabilities.recommendations` 仅在 MacCMS 来源上启用。缺少该字段时客户端沿用普通目录。响应为 `{source,configuration_token,status,partial,sampled,trending,personalized,top_rated}`。三组分别对应正在热播、猜你喜欢、近期高分，各最多 10 项，沿用目录卡片并增加 `reason_label`。客户端校验来源和配置摘要后按组显示，点击海报再请求普通详情。

`sampled` 是本轮按来源条目编号去重后的候选数。后台按需取最近更新的前三页，优先请求每页 50 项，单页仍限 100 项和 2 MiB。第一页过大时可改用默认页大小从头读取，计入最多 3 次目录请求。共用 8 秒后台额度，单次最多 3 秒。忙或被抢占返回 `deferred`，未支持的来源返回 `unsupported`。成功为 `ready`，后续页暂时失败时可保留已读候选并标记 `partial:true`。断开、总超时、权限或配置变化不会作为部分成功交付。

完整候选在进程内最多缓存 5 分钟、32 份、合计 2 MiB，按设备、观看代次、保护修订、来源和网络配置隔离。首页为空却报告非零总数或多页时返回 `invalid_provider_response`，后续页意外为空时标记部分结果。这两种情况都不写入缓存。每次读取重新登记海报并按当前范围重新排序。

推荐请求不会创建条目、播放会话或进度。打开详情时，数据库版本 45 的 `online_item_traits` 随条目保存分类、题材和演职员。旧记录优先使用当前候选中可匹配的资料，不会逐条回源补读。

热度优先采用本地唯一匹配的 TMDB 周榜名次，再参考同源周点击和累计点击。缺失、零值、无区分度的点击指标不用于排序，矛盾的周数据降级。高分片单按片源的 `vod_douban_score` 原值筛选和排序，显示时才四舍五入到一位小数。

已配置 TMDB 时，服务端通过现有 TMDB 网络设置异步读取综合周榜首页，整次读取限 8 秒，缓存 1 小时，失败后 5 分钟内不重试。请求不包含片名、片源或观看记录。匹配前会跳过分类或备注中明确标出的预告、花絮与解说条目。

个性化只使用当前设备、模式和来源下最近 40 部有偏好信号的作品。收藏、完播、进度达到 60 秒或已知片长的 20% 分别计 3、2、1 分，同一作品跨集和线路取最高分。按共同题材与导演、演员、细分类分别乘以 3、2、1，再累加匹配分数。已收藏或已有正进度、完播的条目不再作为个性化候选。

### 其他季与相关推荐

`capabilities.related` 默认 `false`，MacCMS 来源声明支持；开放样例不进行关联查询。响应为 `{source,external_id,current_season,status,partial,series,related,name_related}`；`status` 是 `ready`、`deferred` 或 `unsupported`，`partial` 默认 `false`，只在 `ready` 且有可用候选时可为 `true`。三组卡片沿用目录元数据与不透明 `poster_path`，另含可空的 `season` 和固定 `reason`，依次为 `inferred_season`、`same_category`、`name_related`。合计最多 12 张；当前条目不出现在候选中，无结果的组为空。

系列关系由明确的片名季标记、相同根名与具体分类保守推断，不代表来源提供了系列 ID。短名称需额外资料佐证；无季号、同名跨类或存在同季多个独立版本时保留为名称相关。不同季的年份或演员变化不单独否定关系，缺少第一季也不补造。候选继续使用各自的来源与稳定条目 ID，不写入在线身份、收藏或进度，不触发播放地址解析、跨季连播或媒体读取。

一次查询仍最多 8 秒、3 次元数据请求，不逐卡补详情或遍历目录。优先复用同一观看身份刚读取的可信详情元数据；没有有效快照时才补读目标详情，再读取一页根片名搜索和按需一页具体分类。搜索与分类各有最多 3 秒的独立子期限，任一路超时或上游失败时可保留另一路的有效候选并返回 `partial:true`；没有有效候选则继续返回固定错误，不将失败伪装为空推荐。部分结果不缓存，完整成功的真实空结果可以缓存。断开、总期限耗尽、权限或配置变化不按部分成功降级。

推荐占用原有查询额度，全进程最多一路。前台操作可取消占位推荐，等待实际工作退出后接管；抢占等待最多 4 个并受前台原期限限制。名额忙碌或被抢占的推荐返回 `200 deferred`，客户端可手动重试，不循环轮询。

目标元数据与完整推荐结果共享同一进程内缓存，合计最多 32 条、2 MiB、120 秒，按设备观看代次、保护修订、来源和完整网络快照隔离。目标快照不含线路与播放地址；登记前后复核详情读取时的完整配置，不能将旧元数据标为新配置。命中仍检查当前访问权、来源与网络快照，推荐卡片重新登记海报租约；不缓存错误，不将缓存当作持久关系表。关联失败不影响已加载详情、选集或播放。

### 最近来源观察

`GET /api/online/catalog/health?source_id=src_...` 需要同样的设备观看身份，不需要管理解锁。它只解释已有观察与当前配置，不发上游请求、不解析 DNS、不解密代理凭据或建立 TLS 上下文。未知或重复查询参数返回固定 `422`。

响应为 `{source_id,cache_scope:"process",max_age_seconds:1800,purposes:{api,media}}`。每个用途包含 `state`（`unknown/success/failure/stale/disabled/local`）、有效 `mode`（`direct/proxy`）、`configuration_fingerprint`、观察时间、距今秒数、`stage`（`catalogue/manifest/bytes`）、固定类别、耗时与 `reason`；不返回目标地址、代理凭据或路径。取消不作为来源失败；旧操作晚到的结果不会覆盖更新的操作。含义和容量边界见[在线来源观察](playback.md#在线来源观察)。

## 在线收藏与进度

`/api/online/state` 接口使用设备观看 Cookie 或既有电视观看会话头，即使保护关闭也不可省略；不需要管理解锁，儿童模式拒绝。服务端在同一数据库事务内确定设备、普通／隐私模式及权限，客户端不能传 owner、mode、上游地址或本地媒体 ID。所有响应使用 `no-store`，错误返回固定 `code`，不反射输入。

| 请求 | 返回与行为 |
|---|---|
| `GET /api/online/state/library?section=continue&limit=20&offset=0` | 收藏、继续观看或历史列表，返回 `{items,total,limit,offset,generation,scope_token}` |
| `GET /api/online/state/items/{item_id}?episode_id=ep_...&line_id=ln_...` | 读取收藏状态、条目最近进度与精确选中身份进度，以及当前可播放状态 |
| `PUT /api/online/state/items/{item_id}/favorite` | 请求 `{favorite:true}` 或 `{favorite:false}`，返回条目 ID 和最终收藏状态 |
| `DELETE /api/online/state/items/{item_id}/history` | 删除该条目所有分集／线路进度，返回删除数量与新的 `scope_token` |
| `POST /api/online/state/progress/claim` | 请求 `{session_id,expected_revision}`，为已归属会话申请写入资格 |
| `POST /api/online/state/progress` | 提交当前 writer 的有序位置、暂停与真实完播快照 |

`section` 为 `favorites/continue/history`，`limit` 为 1–100、默认 20，`offset` 为 0–1000。列表项为 `{item,source,favorite,progress,available,reason,episode_label,poster_path,cached_poster_path}`。条目包含稳定 ID、来源、提供方外部 ID、类型和标题，来源包含 ID、名称、类型及启用状态。`available` 结合总开关、来源启用状态和完整本地缓存判断，不替代解析或设备播放验证。最近已完成内容不进入“继续观看”；未成功写入首帧后的进度也不进入历史。读取单项返回 `{item_id,favorite,last_progress,selected_progress,available,reason,generation,scope_token}`，按可选分集和线路选择精确断点，不自动借用另一线路的位置。

记录中的 `poster_path` 是按当前来源配置签发的目录海报入口。`cached_poster_path` 是同一来源、同一条目的服务器缓存海报入口，旧服务可省略该字段。两者均可为空。列表读取不访问视频源或检查磁盘文件。网页优先请求缓存海报，文件缺失或图片解码失败时再尝试目录海报。观看授权失效时停止取图。

所有成功状态响应都包含服务端 `generation` 与不透明 `scope_token`。每次 PUT、POST、DELETE 必须携带发起该意图时冻结的 `X-Online-State-Scope`，同时遵循已配置的全局写令牌；GET 不要求这个 header。token 绑定设备、模式、观看 generation、保护 revision 与清理历史的命名空间 revision，不能把旧回调换成当前页面最新 token 后重发。失效 token 返回 `409 online_state_scope_changed`。

claim 不接收任意播放身份，而是核对 `session_id` 的设备归属。客户端先读精确选中状态，用其 `writer_revision`（没有则 0）作为 `expected_revision`。成功返回 `{identity,writer_id,writer_revision,expires_at,progress,generation,scope_token}`；GET 不返回 `writer_id`。申请资格不会改变已有播放位置或最近观看时间，未真正写入过的 claim 响应 `progress:null`；单项读取可能返回 `updated_at:0` 的资格行，仅供下一次比较 revision，不能当作已观看记录。

进度请求严格为 `{writer_id,writer_revision,seq,position,duration,paused,completed}`：`seq` 从正整数开始递增，位置为有限非负秒数，时长为正秒数或 `null`。相同序号与相同内容幂等，旧序号、旧 writer 或不同内容重用同一序号返回 `409 online_progress_writer_conflict`；发生冲突不自动重新读取和抢占 writer。writer 的 2 小时空闲期限只由完整校验通过的新序号保存延长，重复幂等包不续期，过期或被替代后不能靠迟到包恢复。网页和电视遇到临时网络错误时会重试同一请求，保留原申请版本或进度序号和完整内容。暂时无法保存时，后续进度仍可提交。用户向后 seek 可以减少位置。`completed:true` 仅描述真实 ended，要求有效时长及接近实际终点的位置，不接受归零的完播包；新一轮重播需新会话与新资格。

来源或总开关关闭后，已有记录可读、可取消收藏、可清历史，未过期且权限仍有效的已有 writer 可提交最终快照；新收藏与新 claim 要求总开关开启，且来源启用或该条目有完整本地缓存。每设备与模式最多 500 个收藏、1000 条完整身份进度，达到相应上限返回 `429 online_favorite_limit` 或 `online_progress_limit`。普通／隐私模式和不同设备彼此隔离，不承诺跨设备账户同步。

删除历史在同一事务中递增本设备、本模式的状态命名空间，返回新的 `scope_token`；旧 writer 与在途 claim 不能将删除的记录写回。客户端采纳新 token 只用于之后新的显式操作，其它旧页面须重新开始播放。数据键与写入期限见[在线收藏与观看进度](data.md#在线收藏与观看进度)。

## 在线电影和剧集缓存 {#在线剧集本地缓存}

`/api/online/cache` 管理服务端共享的电影和剧集缓存。读取需要有效设备观看会话；写操作还遵循管理验证及写令牌规则，儿童模式拒绝。在线总开关关闭后仍可读取快照、暂停和删除缓存；新增、继续、重试和播放要求总开关开启。单个来源停用不会阻止读取或播放已完成缓存。接口不接受媒体 URL 或磁盘路径，所有响应使用 `Cache-Control:no-store`。

| 请求 | 请求与返回 |
|---|---|
| `GET /api/online/cache/items` | `{enabled,items,storage}`，按节目分组的任务及磁盘容量 |
| `GET /api/online/cache/items?include_storage=false` | `{enabled,items}`，只读取节目及任务状态 |
| `GET /api/online/cache/items?include_storage=false&include_entries=false` | 按作品返回 `ready_count`、`total_count` 和仅含非零任务数的 `state_counts`，省略容量与逐集明细。可选的 `active_entry` 按创建顺序取首个下载中任务，没有下载时取首个暂停任务，字段与单条缓存任务相同 |
| `GET /api/online/cache/storage` | 与列表中 `storage` 字段相同的容量对象 |
| `GET /api/online/cache/items/{item_id}` | `{enabled,external_id,detail,entries,supports_batch_retry}`；保存的 `CatalogDetail` 及缓存任务，不访问上游 |
| `GET /api/online/cache/items/{item_id}/progress` | `{enabled,item_id,entries}`，仅读取该节目的缓存任务进度。无任务时返回 404 |
| `GET /api/online/cache/lookup?source_id=src_...&external_id=123` | 按来源和外部 ID 查快照。没有缓存或对应多个条目时返回 404 |
| `GET /api/online/cache/artwork/{item_id}` | 持久本地封面；没有保存的封面返回 404 |
| `POST /api/online/cache/tasks` | 电影提交 `{source_id,item_id,line_id,kind:"movie"}`，剧集提交 `{source_id,item_id,line_id,episode_ids}`。接受后返回 202 和 `{tasks}` |
| `POST /api/online/cache/tasks/{task_id}/actions` | `{action:"pause"}`；也支持 `resume`、`retry` |
| `POST /api/online/cache/tasks/retry` | `{ids:[任务ID]}`，一次 1–20000 项。按首次出现顺序去重并返回 `{results:[{id,retried,error_code}]}` |
| `POST /api/online/cache/entries/delete` | `{ids:[缓存ID]}`；返回 `{results:[{id,deleted,error_code}]}` |

`GET /api/online/cache/items` 的明细条目在具备管理权限和所需令牌时可包含布尔值 `in_use`，表示读取列表时该缓存是否有有效播放会话。没有此字段时占用情况未知。列表不返回观看设备、用户或会话标识。

缓存列表的节目分组新增 `kind`（`movie` 或 `tv`）。旧服务端只支持剧集，客户端可将缺省值视为 `tv`。电影按所选线路提交，不传 `episode_ids`。服务端重新读取详情，核对内容类型和线路，只接受有唯一可播放条目的电影线路。重复请求按完整播放身份去重。

详情和 `lookup` 快照中的 `supports_batch_retry: true` 表示提供批量重试接口，写入时仍需管理授权及所需令牌。旧服务端缺少此字段时，客户端可以隐藏批量重试入口。

批量重试仅将仍处于 `failed` 状态的任务重新入队。HTTP 200 时逐项读取结果，`retried:true` 表示已入队。任务已删除返回 `online_cache_not_found`，状态不符返回 `online_cache_action_unavailable`。单项存储错误不影响其余可重试任务。

任务条目包括 `id/task_id`、`identity`、`label/line_label`、`state`、`downloaded_bytes/total_bytes`、`completed_resources/total_resources`、`speed_bytes_per_second`、`error_code` 和 `duration_seconds`。状态为 `queued/downloading/paused/failed/ready/deleting`，总字节数尚未知时为 null。缓存成品及资源路径只在服务端保存；失败返回固定错误代码，不返回来源响应正文或签名地址。

已完成缓存复用下述播放会话接口，播放描述形状保持不变；缓存命中在来源解析之前执行。缓存损坏返回明确错误，不自动改走来源。删除会先撤销相关下载和本地播放，再删除受控目录；失败结果可重试。恢复、完整性与存储约束见[持久本地缓存](playback.md#在线剧集持久本地缓存)。

缓存入口创建或重建播放会话时发送 `X-Online-Cache-Only:true`，无完整缓存返回 `409 online_cache_not_ready`，避免删除与续期竞态触发联网。省略此头保留普通在线入口的本地优先行为；该头只接受字面值 `true`，不修改身份或播放描述协议。

## 在线播放会话

会话网关与独立网页播放器连接 MacCMS JSON 或显式启用的开放样例提供方。未命中完整本地缓存时，创建前重新读取所选内容、线路与分集的当前地址；不能在请求中提交播放 URL 或上游请求头。提供方支持不等于该站点已经通过连通性或长期播放验收。前端接口及开发机隔离入口见[在线网页播放器](playback.md#在线网页播放器)。

客户端先调用 `GET /api/viewing/session` 并保留设备 Cookie；电视端使用已有 `x-viewing-session` 机制。即使保护功能关闭，创建、读取和关闭也须携带有效设备会话。启用保护后的儿童模式暂时返回 `403`，不会获得未分类的在线资源。POST 和 DELETE 沿用配置过的全局写令牌，GET/HEAD 不要求该写令牌，但必须与创建者为同一设备及有效观看 generation。

| 请求 | 行为 |
|---|---|
| `POST /api/online/sessions` | 请求体直接使用 `OnlinePlaybackIdentity`；完整缓存命中或提供方可用时返回 `201` 和同源播放描述 |
| `GET /api/online/sessions/{session_id}/media` | 读取已绑定入口；MP4 支持单 Range，HLS 返回完整重写清单，即使收到合法单 Range 探测也返回 `200` |
| `HEAD /api/online/sessions/{session_id}/media` | 读取入口元信息；远程清单不读取响应体，本地清单读取并重写以返回准确长度，均不发送正文 |
| `GET /api/online/sessions/{session_id}/quality` | 仅读取本机 MP4 会话已播放的文件信息。返回可空的 `size_bytes` 和可取得的画质字段。HLS 返回空对象 |
| `GET/HEAD /api/online/sessions/{session_id}/resources/{resource_id}` | 读取当前会话登记的不透明资源 |
| `DELETE /api/online/sessions/{session_id}` | 关闭本设备当前会话并返回 `204`，中断其上游读取 |
| `POST /api/online/playback/alternatives` | 兼容旧客户端的单次探测接口，返回 `items` 和 `partial` |
| `POST /api/online/playback/alternative-tasks` | 能力 `online_alternatives_v2`。提交当前播放身份，获得当前设备与观看模式专属的 `task_id` |
| `POST /api/online/playback/alternative-tasks/{task_id}/advance` | 推进一个步骤。响应包含 `items`、`status`、`retry_after_ms` 和 `partial`。在 `queued`、`running` 时可继续推进，`partial`、`done` 为终态。有结果即可选择 |
| `DELETE /api/online/playback/alternative-tasks/{task_id}` | 取消任务并释放本轮探测。已返回的短时推荐凭据仍可用于确认 |
| `POST /api/online/sessions` 带 `X-Online-Recommendation` | 请求体沿用目标播放身份，头部携带候选的 `recommendation_token`。建会话时核对当前节目与来源配置，命中缓存则核对缓存资料。凭据过期或内容变化返回 409 |

创建分步任务可带查询参数 `priority=quality`，请求体仍为当前播放身份。省略或传 `speed` 时沿用卡顿换线逻辑。画质比较返回的候选可含 `width`、`height`、`fps`、`codec`、`media_kbps` 和 `quality_basis`。最后一项区分分片估算 `segment`、整文件估算 `file` 和上游标称 `declared`。媒体码率和下载速度 `throughput_kbps` 均以十进制 kbps 表示。缺失或空值表示未知。旧服务器可能忽略该查询参数或对 MP4 信息接口返回 404，客户端仍能播放和使用已有的换线能力。

身份包含 `source_id`、`item_id`、`kind`；电影的 `kind` 为 `movie`，分集为 `episode` 且必须带 `episode_id`。可选 `line_id` 为 `ln_` 加 32 位小写十六进制字符，未选择时从序列化结果省略，兼容早期单线路身份。多线路电影未选择线路时返回 `provider_line_required`；失效线路或分集明确失败，不自动改播其它线路或集。服务端核对来源、条目种类、分集及线路归属，未知身份返回 `404`。URL、headers、处理方式或其它未知字段均不接受，验证失败返回固定 `422`，不回显请求内容。播放描述固定 `processing:"passthrough"`、`time_offset_seconds:0`，不包含上游 URL、凭据或本地文件路径。

量子官方 `liangzi` 网页线路在创建会话时静态解析，成功仍返回上述 `hls` 播放描述，不增加公开字段或改变播放身份。`422 provider_page_unsupported` 表示网页结构或动态表达式暂不支持；`502 provider_page_invalid` 表示响应类型、字段或目标地址无效。两者均不返回网页正文或签名，客户端可提示重新加载或手动选择 `lzm3u8`。网页读取和正式媒体客户端的网络配置不一致时返回 `409 online_source_changed`，需要重新创建会话；普通网络、超时和取消沿用既有错误码。具体边界见[在线提供方与目录](playback.md#在线提供方与目录)。

创建请求断连或取消时中断提供方的上游操作，同步工作仍持有其结果；工作结束后会回收尚未交付的会话，不能仅取消等待而遗失创建结果。描述经过序列化、连接状态和来源指纹复核后才提交；仍能返回错误响应时，创建取消使用固定 `410`、`code:"online_create_cancelled"`。这不保证网络传输一定送达客户端：响应提交后的丢包仍依赖客户端释放和服务端期限兜底。前端对收到的晚到会话执行释放，也不会把它挂到已关闭或换身份的媒体元素。

所有响应使用 `Cache-Control:no-store` 和 `X-Content-Type-Options:nosniff`。未知或其它设备的会话/资源返回 `404`；设备会话缺失、失效或观看权限撤销返回 `401`。媒体读取遇到临时并发或进程在途预算不足时返回 `503 request_limit`；会话或字节窗口额度耗尽返回 `429`。无效/超限 Range 返回 `416`，超大上游响应可返回 `413`，协议错误返回固定类别而不转发上游正文。发送响应头前耗尽单次取流总期限返回 `504`，发送后出现超时或错误则中断响应体。来源停用会撤销远程会话，关闭总开关会撤销全部在线会话，权限变化由新请求和每秒维护任务复核。期限、缓冲、HLS 支持范围及精确字节限额集中见[在线会话与透传限额](playback.md#在线会话与透传限额)。

## 任务模式

`app/jobkit.py` 的注册表保留进程内进行中及近期已完成任务。启动端点通常返回 `job_id`，前端轮询状态；提供取消接口的任务才可请求取消。取消属于协作式，worker 要检查停止标志，已完成子操作不自动回滚。单个任务的审计或持久结果（例如 `organize_moves`、`fs_changes`）仍在 DB，与内存任务状态分开。页面刷新可继续查询现有任务；服务重启或已完成记录被淘汰后，旧 job ID 不保证可查询，应检查实际库状态再决定是否重启任务。

整片预缓存有独立持有关系，当前没有用户取消入口，关闭播放器不会取消；使用方法与限制见[远程预缓存](../user-guide/playback-previews.md#为远程播放预缓存)。

整理、恢复、缓存清理等接口以 dry-run/预览体现计划，再经显式执行参数确认。应用路由层应验证请求范围，执行层仍需再次校验只读、目标占用及源存在性。[存储设计](storage.md)。

## 健康与磁盘容量

### 版本与源码追溯

`GET /api/health` 返回根版本源的 `version` 和 Android 递增编号 `version_code`，完整源码提交放在 `build_commit`；旧字段 `build` 保留提交前 12 位。统一构建的镜像通过构建信息提供提交，源码运行时读取本仓库 Git；无法取得提交时返回 `unknown`。这些字段用于与[发布清单](releasing.md)核对，不代表运行实例的设备兼容性已验收。

### 容量含义

`GET /api/health` 的 `disks` 返回数据目录与转码目录所在文件系统的容量，不扫描媒体库或统计缓存文件。`data`、`transcode` 各含 `ok` 和 `filesystem_id`；容量按标识去重放在 `filesystems`，每项包含 `id`、`total_bytes`、`used_bytes`、`available_bytes`。`same_filesystem` 为 `true` / `false`；某一目录的文件系统无法识别时为 `null`。标识只用于当前运行环境内的关联，不能作为跨机器或重启后的永久磁盘身份。

`available_bytes` 是应用进程可用的空间，可能少于总量减去已用量（文件系统可保留部分空间）。同卷的两个目录共享一份容量，不能相加。容量是容器/进程可见文件系统的快照，不等于媒体库大小、转码缓存限额或宿主物理磁盘总量。

`GET /api/data-usage` 另外遍历应用数据目录，返回 `total_bytes`、`warning_bytes`（应用数据总预算，默认 20 GiB）、`over_limit`、`categories`（`database/posters/previews/transcode/other`）与 `ok/error`。不跟随符号链接，不进入 `DATA_DIR/mounts` 或配置的 `MEDIA_ROOT`；不把原始媒体算进总量。占用统计缓存约一分钟，`?refresh=true` 强制重新统计；总预算及超限状态每次按当前配置计算。达到总预算会提示并暂停闲时进度缩略图，不会删除数据库或海报；两项缓存各自的回收规则仍生效。

### 采集失败与监控

采集失败时对应目录返回 `ok:false` 和 `{code,message}` 错误，`disks.ok` 为 `false`，不回显原始路径或异常；目录不存在时不创建目录，也不改查父目录猜测容量。错误码包括 `not_found`、`permission_denied`、`not_directory`、`invalid_path`、`unsupported`、`unavailable`。现有顶层 `status` 仍由数据库和媒体可读性决定；监控容量时应同时检查 `disks.ok`，空间告警阈值由部署者确定。

## 进度缩略图与缓存

### 缓存额度

`GET /api/cache-settings` 返回全服务当前生效的 `data_warning_gb`、`transcode_cache_gb`、`preview_cache_gb`，结构和数据库字段保持兼容；`data_warning_gb` 在界面解释为“应用数据总预算（软上限）”。默认分别为 20、10、10；未保存时后两项读取 `TRANSCODE_CACHE_GB` / `PREVIEW_CACHE_GB`。读取保留已有超配组合和旧播放额度 0，不因联动校验回落默认值；0 仍表示仅按 24 小时 TTL 清理。

`PUT /api/cache-settings` 要求完整提交这三个数值，单位 GiB，支持一位小数，最大 102400；保存时最小值依次为 1、0.1、0.1。非法、非有限数或未知字段返回 422。保存前强制获取最新完整占用统计：基础数据为 `database + posters + other`，其预留为基础数据加 `max(基础数据 × 10%, 1 GiB)`，向上取整至 0.1 GiB。两项缓存额度加该预留超过总预算时返回带可读原因的 422；统计失败返回 503。这些失败均不写入任何一项。

实际缓存占用超过新额度不阻止保存有效分配。成功时以单条 `app_settings.cache_limits` JSON 原子持久化，立即优先于环境变量，并唤醒闲时队列重新检查条件；本请求不执行缓存删除，后续维护沿用活动内容保护规则。基础数据增长不自动修改用户额度，客户端提示重新分配。两接口均受管理权限约束，PUT 同时遵循写操作令牌鉴权。[界面分配与清理流程](../user-guide/settings.md#调整应用数据与缓存)。

### 队列与批次

自动生成时段、暂停状态及全服务预览排队总量由 `GET /api/stream/previews/auto` 返回，`queued` 包括当前正在处理的影片。立即批量生成、手动重试和闲时生成共用持久影片队列与单个执行器，未完成项在服务重启后恢复。`GET /api/stream/previews/queue?library_id=<id>&offset=0&limit=50` 分页返回未开始项 `items`，另以 `running` 返回当前影片；`total` 只统计等待项，不包含当前影片。省略 `library_id` 查询全服务，最多每页 100 项。同一队列快照的分页共享 `revision`，完成项退出队列。

队列项与当前项的 `source` 区分 `auto`（闲时生成）、`retry`（手动重试）和 `batch`（立即生成），保留原有当前项的 `auto` 布尔字段；批次成员另含 `batch_id`。响应中的 `batches:[{batch_id,pending,running,remaining}]` 按当前库的全部队列项汇总，不受分页影响；`remaining` 为本批等待与处理中数量之和，批次无剩余项后不再返回。客户端用队列数量、当前片的 `frames/frame_total` 与批次剩余量表示进度，不能用单片 job 的 `done/total` 表示整队进度。立即请求不抢占当前任务；调度可跳过暂不符合运行条件的闲时项，但不改变这些项的显示顺序或闲时规则。

`POST /api/stream/previews/jobs {"library_id":<id>}` 以 HTTP 202 返回 `{state:"accepted",submission}`，全库盘点和入队在后台执行，请求内不逐项访问片源或生成图片。同库仍在盘点时重复提交返回同一任务，不启动第二轮盘点。通过轻量接口 `GET /api/stream/previews/submissions/latest?library_id=<id>` 的 `{submission}` 获取该库最近任务；无任务时为 `null`。该接口不等待队列对账或磁盘占用统计；`GET /api/stream/previews/auto?library_id=<id>` 也可返回该状态，其它全服务字段的范围保持不变。

`submission` 包含 `id/library_id/state/phase/total/checked/added/promoted/ready/already_queued/unavailable/batch_id/error`。`state` 为 `running/done/error/cancelled`；运行阶段 `phase` 依次为 `listing`（读取全库条目）、`checking`（校验片源和成品）、`queueing`（复核候选并保存队列），完成后为 `done`。`total` 在列举完成前为 `null`，之后表示全库条目数；`checked` 是已盘点数量，与处理队列的等待数量分开。最近任务状态保存在 `DATA_DIR/.previews-submissions.json`；刷新网页可以恢复进度，服务重启后的未完成盘点标记为中断并允许重新提交，已经持久入队的影片继续保留。

立即批量和已有影片加入闲时队列使用同一套源修订及目录快照校验。盘点期间发生改名、目录移动、源文件替换、删除或扫描增删记录时，本次结果不会提交到队列；立即任务为 `state:error` 并给出重试说明，闲时入队返回 409。最终复核时源文件缺失或存储离线仍可返回 410／503。已有队列保留，文件变更日志只由扫描确认，不由预览盘点清账。

盘点成功后的 `added` 为新增影片数，`promoted` 为从闲时任务提升为本批立即任务的数量；已运行、已单独重试或属于其他立即批次的影片计入 `already_queued`，保留原归属。已有新版成品计入 `ready`，源文件不可用计入 `unavailable`；没有新增或提升项时 `batch_id` 为 `null`。立即批次和手动重试不受自动生成开关与闲时时段限制，仍遵守播放转码让行规则；普通闲时项继续遵守原有时段、播放与预算条件。客户端提交响应丢失时应先查询最近任务，查询失败时保留待核实状态，避免重新触发盘点。

### 已生成与失败清单

`GET /api/stream/previews/completed?library_id=<id>&offset=0&limit=50` 按当前视频库分页列出可用预览的电影、分集和花絮；省略 `library_id` 查询全服务，`limit` 为 1–100。返回 `{items,total,offset,limit}`，每项包含 `kind/id/library_id/title/file_name/frames/interval/quality_revision/needs_update`；`frames` 为实际可用帧数，兼容的旧画质成品以 `needs_update:true` 标记。每部影片最多一项，按视频库、电影/分集/花絮、ID 顺序排列。仅计入与当前片源、采样配置匹配并通过完整性校验的普通成品或手动接纳的片尾缺失成品；后者另含 `completion/available_count/coverage_end/duration/warning/key/confirmed_at`。离线、过期和未经确认的部分产物不计入；抽帧达到 100% 不等于完整成品。

完成清单复用持久目录索引，按当前库批量读取候选资料并核对源文件属性；已验证且目录、清单签名未变的成品复用结果，返回页内项目仍检查图片页。`total` 不是每次对全部拼图的物理审计：外部原地破坏未展示项目的图片时，可在该页校验后纠正计数。旧缓存首次使用时需发现目录、读取清单并校验本库匹配成品，索引不可用时回退直接读取缓存；[索引更新与校验机制](playback.md#倍速缩略图与预缓存)见播放设计。接口可维护可重建索引，不修改媒体或预览清单，不探测原片、启动 FFmpeg 或更新缓存访问时间，使用与队列接口相同的管理权限；网页展开已生成清单时按需调用，刷新及分页独立于队列轮询。

`GET /api/stream/previews/failed?library_id=<id>&offset=0&limit=50` 返回 `{items,total,offset,limit}`，参数范围与已生成接口一致；每项包含 `kind/id/library_id/title/file_name/failed_at/error_code/error`，`failed_at` 为 Unix 秒，按失败时间倒序排列。每个视频仅保留最近一次未解决失败，名称和库归属使用当前媒体记录，已删除媒体不显示。查询为片尾确认候选读取片源文件属性及缓存清单，不读取媒体内容、解析读取 URL 或启动探测与生成；符合条件的条目另含 `tail_acceptance:{key,failed_at,available_count,coverage_end,duration,missing_seconds}`。失败记录独立持久化，生成成功或手动接纳片尾缺失后清除，取消或重新排队时保留；已有旧版成品但升级失败时可同时出现在两份清单。读取失败返回可读错误，不将损坏记录作为空清单。接口受管理权限保护。

### 手动接纳片尾缺失

`POST /api/stream/previews/failed/{kind}/{id}/accept-tail` 提交 `{library_id,key,failed_at,available_count,confirmed:true}`，其中快照字段来自失败条目的 `tail_acceptance`。仅允许当前片源最近的解码失败，已有连续完整页覆盖至少 95% 时长且未覆盖尾段不超过 300 秒，并且没有该项的排队或运行任务。服务端再次检查片源缓存键、清单、图片页和失败记录；条件或快照变化返回 409，库归属错误返回 404。成功返回 `state:ready`，保留原页图片和原 `duration/count`，不启动抽帧；普通超时、网络与环境错误不能通过此接口接纳。

带提示清单使用 `completion:"known_tail_missing"`、`available_count`、排他的 `coverage_end`，以及 `warning:{code:"confirmed_tail_damage",message:...}`。`available_count` 是已提交的完整页格数，`coverage_end` 是实际可显示预览的截止秒数，不代表精确的片源损坏位置。客户端在此边界之外返回无图；不能缩小原 `count` 后把末图重复到片尾。完成清单、自动队列和批量生成将其视为已完成，警示与普通失败 `error` 分开。

`DELETE /api/stream/previews/completed/{kind}/{id}/tail-acceptance` 提交 `{library_id,key,confirmed_at}`，快照字段来自已生成条目。成功返回 `state:partial`，撤销确认并恢复原解码失败，已有图片页保留；不自动排队，需要继续时调用失败重试接口。普通完整成品不能撤销片尾确认。两项写接口遵循管理权限和写操作令牌鉴权，确认只对当前片源及采样配置生效。

### 重试与取消

`POST /api/stream/previews/failed/{kind}/{id}/retry {"library_id":<id>}` 将失败视频作为手动请求加入处理列表末尾，返回 `{"state":"queued"|"already_queued"|"running"}`。仅在闲时队列中的同项会改为手动重试并移到队尾；已在立即任务或重试队列、或正在运行时不重复加入。手动重试不受自动生成开关和时段限制，沿用立即批量生成的播放转码让行规则。排队请求持久化，重启后恢复；可用现有单项移出接口取消并移出当前重试，仅影响这一项，失败原因保留。本接口遵循管理权限及写操作令牌鉴权。

`POST /api/stream/previews/queue {"library_id":<id>}` 将已有本地库中未完成预览的可播放项加入闲时队列，返回新增、已有成品、已排队、源文件不可用的数量。`DELETE /api/stream/previews/queue/{kind}/{version_id}?library_id=<id>` 只移出指定影片，无论来源是闲时、重试还是立即批次；目标正在处理时同时取消该片，其余影片继续。批量移出使用 `POST /api/stream/previews/queue/remove`，请求包含 `library_id`、从列表获得的 `revision`，以及 `items:[{"kind":"movie","id":1}]`；全选跨分页时改传 `all_pending:true`，可用 `exclude` 排除个别 `{kind,id}`。服务端先保存持久队列，再提交移出结果，始终排除正在处理项；清空后仅当前影片继续完成。队列版本变化返回 409，需刷新后重新选择。移出保留已有预览页及上次失败原因。

`POST /api/stream/previews/batches/{batch_id}/cancel {"library_id":<id>}` 取消指定库中该批剩余影片，包括属于本批的当前影片，返回 `{removed,cancelled}`；`removed` 为移出数量，`cancelled` 表示是否同时取消当前影片。其他批次、单独重试和闲时任务不受影响；批次已经结束或移出时返回 `{removed:0,cancelled:false}`。原有 `POST /api/stream/previews/jobs/{job_id}/cancel` 保留单片运行任务的取消兼容，不能用于取消持久批次；播放器内发起单片生成的接口保持不变。上述写接口遵循管理权限及写操作令牌鉴权。

### 清理与单片状态

`POST /api/stream/previews/cache/clean {"dry_run":true|false}` 先预览再清理全部进度缩略图，不删除持久队列，生成任务运行时返回 409。原有 `POST /api/stream/cache/clean` 只清理可回收播放缓存。扫描摘要的 `preview_auto.queued` 表示新排队项数。

`POST /api/stream/previews/cache/clean-obsolete {"dry_run":true|false}` 检查或清理确认废弃的缩略图目录。响应中的 `candidates`、`candidate_bytes` 和 `reasons` 描述检查结果，`skipped` 按保护原因计数；执行时重新检查，`removed`、`freed` 和 `failed` 报告实际结果。运行中的生成任务返回 409。旧清单缺少归属信息时，需要所有相关库的扫描和片源状态均可确认才会清理；没有完整扫描证据、离线或待处理变更的库会保守跳过。该接口不修改自动队列或失败记录。

`reasons` 按 `deleted`（媒体已删除）、`replaced`（片源或采样配置已变且已有完整替代成品）、`superseded`（已有更优规则完整成品）和 `invalid`（无法关联当前媒体的缓存）计数。`skipped` 包括 `in_use/offline/protected/unknown`；已发给客户端的缓存、活动会话与队列关联项，以及目录或文件在最近 24 小时内被访问或修改的缓存均受保护。无法安全读取的目录或符号链接不作为可删除候选；其它盘点或清理正在运行时也返回 409。

响应兼容新增 `skipped_details`，所有字段都是跳过目录数，缺项为 0；当前服务固定返回以下六项。每个跳过目录只记录本次检查命中的一个主要原因，合计与 `skipped` 的合计相等，不能据此推断该目录只有这一项保护条件。旧服务未返回此对象时，客户端仍可按 `skipped` 展示概要。

| 字段 | 暂时保留的原因 |
| --- | --- |
| `replacement_missing` | 当前片源没有可替代旧图的完整预览，或确认前替代成品已失效 |
| `scan_required` | 缺完整扫描证据、扫描状态变化或仍有待扫描变更 |
| `recently_used` | 目录或文件最近 24 小时被访问或写入 |
| `in_use` | 正在使用、排队、已发给播放器，或提交前目录又被修改 |
| `source_unavailable` | 视频库停用、连接或片源读取状态无法确认 |
| `unknown` | 归属、目录安全性或其他提交前状态无法确认 |

该接口始终检查全服务，不接收当前扫描库作为删除范围。扫描后的维护提醒只提供入口；点击后先请求 `dry_run:true`，确认后才请求 `dry_run:false`。新版预览链接仅打开当前视频库的资料维护，不能视为已提交抽帧。提醒按库保存在当前浏览器的本地存储，不是服务端队列或跨设备待办；检查无候选且无保留项，或实际清理全部成功且无保留项，才解除本次已核对的提醒。

实际清理先将确认的目录移入 `previews/.cleanup-trash/<batch>/<key>`，再删除其中的文件；被保留的中断残余由服务启动时的后台恢复或下次实际清理继续回收。实际清理响应可附 `recovered`、`recovered_bytes`，分别表示本次回收的先前残余目录数和字节数，与当前候选的 `removed`、`freed` 分开统计。`dry_run:true` 只盘点，不移动目录或执行残余恢复。[清理的并发与提交边界](playback.md#倍速缩略图与预缓存)见播放设计。

单片 `GET /api/stream/{version_id}/previews` 返回该片预览清单；运行中的任务另含 `frames`、`frame_total`（当前片已抽帧数与总数），尚未轮到该片时返回 `queued`。客户端以清单 `state=ready` 判断是否完成，不能只凭已有图片页数判断。

## 客户端例子

### 文件管理变更与扫描

`GET /api/fs/changes?library=<id>` 返回该视频库的 `{library_id,pending,count,revision,actions,last_changed_at,paths,active_jobs}`；省略 `library` 返回 `{items,count}`。变更按成功物理操作写入持久日志（schema v29）；预览和未落盘的失败不记入，部分成功保留。`paths` 仅展示最近至多 20 个路径。

`active_jobs` 包括收到取消请求但 `worker_finished:false` 的复制任务；客户端不能仅凭 `state:cancelled` 判断后台写入已经结束。同库仍在复制时启动扫描返回 409。成功完整扫描只清除开始时的变更水位；失败、取消、离线或扫描过程中新增的变更仍待核对。扫描结果 `summary.fs_changes` 提供已清除数量及剩余摘要。

电影与分集的改名/移动保留原记录 ID 和播放断点；删除立即同步记录。`rename/move` 预览中的 `followers` 列出同茎关联文件及冲突。`GET /api/fs/list` 的 `limit/offset/has_more/total_files` 需要完整处理，不能只显示默认第一页。

电影墙调用 `POST /api/movies/batch-delete`，提交 `{ids,dry_run:true}` 取得 `plans[].files` 和 `preview_id`。确认时提交同一组 `ids`、`dry_run:false`、`confirm:true` 和原 `preview_id`。缺少标识或清单变化返回 409，需要重新预览。客户端应读取执行结果中每部影片的状态和失败文件，不能仅以 HTTP 200 判断全部文件已删除。

文件浏览器调用 `POST /api/fs/delete`，以相同的 `library_id` 和完整的 `paths` 预览、确认。电影详情调用 `DELETE /api/movies/{id}/files`，确认时建议使用预览返回的 `plans[0].rel` 作为 `name`，旧式文件名只有解析到预览中的同一文件才能确认。两个接口都需要原 `preview_id` 和 `dry_run:false`，正片还需要 `confirm:true`。旧客户端缺少预览凭据或目标身份变化时返回 409。执行结果按项返回，非空目录会跳过。

### 文件内容预览与下载

`GET /api/fs/blob?library=<id>&path=<库内相对路径>` 精确读取指定视频库的文件，`library` 和 `path` 必填；未知库/缺失文件/目录返回 404，非法或越界路径返回 422，拒读返回 403，离线返回 503。只读库可读取；不回退默认库、不猜同名文件、不创建媒体记录或待扫描变更。

默认下载原文件，支持本地与远程 Range（206 / 416）；`inline=1` 仅对允许的图片、PDF、视频类型内嵌显示，其他类型仍按附件下载。`mode=text` 仅返回前 65536 源字节解码后的纯文本，响应头 `X-Preview-Truncated: true|false`、`X-Preview-Limit: 65536` 说明截断情况。HTML/SVG 不作为页面执行。

已入库视频预览仍使用现有电影/分集/花絮播放接口；前端 `PlayerModal.preview` 默认 `false`，文件预览设为 `true` 后禁用观看进度读写、清除、已看和连播事件。未入库视频仅原文件预览，不新增临时入库身份。

### 匹配规则测试

`PUT /api/libraries/{library_id}/matching-rules` 提交 `{expected, providers}`。两个数组分别为预览时生效的来源顺序和期望保存的顺序。服务器核对旧值后保存，成功返回 `{providers}`；其他操作已改动规则时返回 409，用户需重新核对当前值再确认。视频库不存在时返回 404，无效来源或顺序返回 422。

`GET /api/metadata/test-search?library=<id>&q=<片名>` 必须指定存在的视频库和非空片名。服务端根据库类型选择电影或剧集，并严格按该库保存的来源顺序查找；响应为 `{library_id,kind,chain,items,source,elapsed_ms}`。空结果的 `source` 为 `null`，不能视为连接检测成功。此接口不调用 AI，也不绑定媒体；TMDB 凭据直连验证仍使用 `POST /api/tmdb/check`。

TMDB 上游 HTTP 失败保留状态码与简短原因，不在接口错误或异常文本中回显含 API Key 的请求地址；图片下载失败日志也不记录原始 URL。普通资料请求对 429 和可重试的 5xx 仍最多重试两次；后台播出检查保持单次请求，由持久队列安排重试。

### 儿童筛选资料补全

`POST /api/viewing/refresh` 接收可选的 `library_id`：正整数指定单个视频库，`null`、省略字段或省略请求体表示全部媒体库；不存在的视频库返回 404。网页在“访问保护”中独立选择范围，不复用扫描或顶栏选库。任务仅处理范围内已有 TMDB 匹配、但儿童筛选资料不足的电影和剧集，不扫描或修改媒体文件。

范围在启动时固定，并随任务状态的 `library_id` 返回。单库任务的本地资料写入、电影搜索索引同步和剧集分集重算均限于所选视频库；其他库中的同一 TMDB 作品不随本次任务更新。TMDB 资料缓存仍跨库共享，同库多版本可共用补全结果，远程请求按作品去重。

使用 `GET /api/viewing/refresh/{job_id}` 查询进度，`POST /api/viewing/refresh/{job_id}/cancel` 取消；取消后应等待 `worker_finished:true` 再启动新任务。同范围的运行中任务返回原任务及 `resumed:true`，其他未结束任务冲突返回 409。任务不存在或服务重启后返回 404，客户端应清理旧任务引用；其他状态读取失败可重试。接口受管理权限保护，POST 同时遵循写操作令牌鉴权。

### 系列信息补全

`POST /api/collections/suggest/backfill` 接收 `media_library`（兼容 `media_library_id`）、`limit`（1–200，默认 50）和 `force`。媒体库范围在启动时固定，仅选取该范围内缺少系列信息的电影；省略范围表示全服务。旧字段 `library` / `library_id` 按视频库映射到父媒体库，未知 ID 对应空范围。不会为仅存在于其他库的作品发起补全；同一 TMDB 作品仍共用资料缓存，资料变化时按既有规则同步其各库版本的文字资料，保留手工标题与标签，不写媒体文件或 NFO。

启动响应和 `GET /api/collections/suggest/backfill/status?job_id=<id>` 状态包含 `media_library_id`（全服务为 `null`）、`force` 和 `limit`。仅当运行中任务的范围、强制参数及批量上限全部一致时复用任务并返回 `resumed:true`；存在其他参数的运行中任务时返回 409。网页切换媒体库或离开页面后停止旧任务的前端自动续跑，已经提交的后台批次继续处理原范围；用户也可通过取消按钮停止剩余处理。

状态查询及 `POST /api/collections/suggest/backfill/cancel {"job_id":"<id>"}` 对明确指定但已失效的任务返回 404，不改查或取消另一任务；兼容入口省略任务 ID 时仍处理最近任务。网页收到任务已失效的响应后停止跟踪，可重新发起补全。

### 合集成员清理

`POST /api/jobs/clean-collections` 同步清理历史遗留的悬挂合集成员，不创建后台 job。省略 body 或 `dry_run` 时仅预览；`media_library_id` 可限定待处理合集，省略则检查全部合集。此接口不使用 `library_id` 限定视频库，也不按磁盘是否在线判定成员失效；成员存在性规则见[数据模型](data.md#主要实体)。

先传 `{"dry_run":true,"media_library_id":2}` 核对结果，再以同一作用域传 `dry_run:false` 执行。两种响应都含 `dry_run`、待清理数 `total` 和清理后将为空的 `empty_ids`；预览另含最多 20 条 `sample`，执行另含实际移除数 `removed`。预览不锁定快照，执行会重新检查当前记录。仅删除合集成员行，保留空合集和物理文件；`empty_ids` 不包含原本就没有成员的空合集。实例设置了令牌时须按下方[认证规则](#认证和安全边界)发送凭据。

### 常用调用

以下 id 均为示例值，演示用隔离环境或只读查询，不要对真实库执行写操作。

范围过滤（`library` 视频库，`media_library` 媒体库聚合；未知媒体库返回空集合）：

```http
GET /api/movies?media_library=2&limit=1
→ {"items": [{"id": 875, "title": "古董局中局", "library_id": 2, ...}]}

GET /api/movies?media_library=9999&limit=1
→ {"items": [], "has_more": false, ...}
```

任务启动/查询/取消（扫描示例；响应 `state` 含 `idle/running/done`）：

```http
POST /api/jobs/scan {"library_id": 2}
→ {"job_id": "…", "resumed": false, ...}

GET /api/jobs/scan
→ {"state": "idle"}              # 无任务时
→ {"job_id": "…", "state": "running", "done": 12, "total": 300, ...}

POST /api/jobs/scan/{job_id}/cancel   # 协作式取消，已完成项保留
# 不同范围的扫描并发启动返回 409（“另一个范围的扫描正在进行”），同范围返回 resumed:true 复用。
```

`POST /api/jobs/tmdb-refresh` 同为后台任务（立即返回 `{job_id, total}`，同上轮询/取消；进度含 `changed` 与 `failed[{tmdb_id,title,error}]`，失败项带原因且不中断整批）：

```http
POST /api/jobs/tmdb-refresh {"library_id": 2}
→ {"job_id": "…", "resumed": false, "total": 308}

GET /api/jobs/tmdb-refresh/{job_id}
→ {"state": "running", "done": 12, "total": 308, "changed": 3, "failed": [], "current": "星际穿越"}

POST /api/jobs/tmdb-refresh/{job_id}/cancel   # 协作式取消，已完成项保留
```

IMDb 离线数据导入通过 `POST /api/jobs/import-imdb` 启动，接受服务器文件路径 `path` 和可选条数上限 `limit`，返回 `job_id`。用 `GET /api/jobs/import-imdb` 在重新打开设置后读取最近任务，或用 `GET /api/jobs/import-imdb/{job_id}` 查询指定任务。`POST /api/jobs/import-imdb/{job_id}/cancel` 请求取消，`cancelling` 表示仍在等待导入停止，`cancelled` 表示已停止并保留 `done` 条已写入记录。停止前再次启动会返回原任务及 `resumed: true`。

归属预览/执行（token 15 分钟有效；磁盘或规则变化后确认返回 409，需重新预览）：

```http
POST /api/tv/bindings/preview {"library_id": 3, "tmdb_id": 12345, "target_show_id": 72, "directories": [{"path": "Season 01"}]}
→ {"groups": [...], "conflicts": [...], "can_apply": true, "token": "…"}

POST /api/tv/bindings/apply {"token": "…"}   # 用户确认上述预览后执行
```

`/apply` 只接收预览 token，没有 `dry_run` 模式；需要重新核对时调用 `/preview`。撤销的 `/undo` 才通过 `dry_run:true|false` 区分预览与执行。

`kind=movie|episode|extra` 隔离探测、断点和会话目录；同一整数 ID 不能跨 kind 复用。`kind=episode` 的版本接口只返回同剧同季同集的多版本。`library_id` 指视频库，`media_library_id` 指媒体库，写任务优先显式传视频库 id。

### 原生客户端握手与会话

`GET /api/stream/client-info` 返回 `{protocol_version:1, features:["android_tv","independent_sessions","tv_search","tv_actor_search","viewing_modes"], auth_required}`，另含局域网发现使用的 `name`、`version` 与持久实例身份 `server_id`。GET 不验证写令牌；`POST /api/stream/client-check` 返回相同信息并通过现有写操作鉴权校验令牌，不改变用户配置或媒体。首次握手可能生成并保存 `server_id`。功能通过 `features` 单独协商，新增检索与发现字段没有提高播放协议号；电视扫描范围和确认流程见仓库 `android-tv/docs/protocol.md`。

TV 客户端对 `versions/decide/sessions/prewarm` 显式传 `client:"android_tv"` 及原生 `caps`，旧客户端省略 `client` 仍按 web 处理。具体容器、HDR、音轨和逐片格式能力字段见仓库 `android-tv/docs/protocol.md`。`GET /api/tv-client/search` 支持 `q/kind/media_library/limit/offset`；演员 `/actors` 与 `/actor-works` 使用同一媒体库范围，作品查询中的 `actor` 为服务器返回的不透明 key。

每次 `POST /api/stream/{id}/sessions` 返回独立 `session_id`，相同输出共享转码任务和成品；DELETE 只释放该 sid。创建会话请求可带成对的 `client_id`（16–64 位字母、数字、`_`、`-`）与递增整数 `request_seq`：同一播放器的新请求撤销旧请求，过期请求返回 409。新产物占满 `MAX_TRANSCODES` 时返回 429，不能关闭其他设备来腾出名额。时间轴、复用及回收约定见[播放设计](playback.md#会话时间轴与清理)。

P5 专用计划通过 `plan.color_pipeline="dovi_p5_sdr"`、`color_revision`、`decoder`、`tone_mapper` 和 `encoder_backend` 标识实际转换路径；`height` 仍表示实际输出高度。会话创建可额外传 `auto_max_height:720`，仅限制 P5 自动画质的输出，其他画质和视频不受影响。客户端应在同一播放器内保留这一降档上限，避免自动升回 1080p。

`GET /api/stream/backends` 的 `dovi_p5.enabled` 表示网页试验开关（默认关闭），`experimental:true` 标记试验状态，`available` 仅表示硬件能力。关闭时网页计划返回 `blocked/dovi_p5_web_disabled`，电视原视频不受影响。`dovi_p5` 分别给出 HEVC Main10 解码、H.264 编码、Intel Vulkan 和组合链的检查结果；`validated_real_p5:false` 表示合成能力检查不能代替实际片源验收。P5 会话心跳和诊断增加 `processing_speed`、实际解码／转色／编码后端，以及 `failure_code`、中文 `failure_reason` 和可选的 `recommended_height:720`。自动 1080p 因性能失败时可降档一次；`dovi_metadata_invalid`、`dovi_pipeline_unavailable` 或 720p 再次失败应停止，不进入普通软件转码或封装兼容重试。

`POST /api/stream/sessions/{sid}/ping` 认领并保活当前 sid，可省略请求体，兼容已有客户端；新客户端可传可选字段 `position`、`paused` 和 `playback_rate`。`position` 为原片绝对秒数，不是 HLS 片内时间，需为非负有限值；`paused` 为布尔值，`playback_rate` 范围为 0.25～4。服务端结合视频分片需求控制提前生成窗口，不修改持久观看进度；仅发送旧式空心跳时，仍可按实际视频分片请求推进需求。窗口与预缓存共享规则见[按需生成窗口](playback.md#按需生成窗口)。

心跳响应和会话调试提供 `buffer_paused`、`ahead_seconds`、`lookahead_seconds`、`window_supported` 和 `flow_reason`。`running` 表示 FFmpeg 尚未退出，包含缓冲足够而暂停的情况；不能把窗口暂停当作生成失败或整片完成。心跳另用 `complete`、`failed` 区分完整成品与中断，`ahead_seconds` 在尚无可用列表或整片预缓存时可为 `null`。

电影和剧集的 `recent-played` 条目以 `can_resume` 表示是否可以从该断点继续。启用 `include_finished` 时仍可据此区分记录与可续项目。剧集条目的 `backdrop_path` 是本地剧照路径，缺图时为空。

`GET /api/tv/recent-played` 的条目 `id/show_id` 指剧，实际可播放分集在 `progress.version_id`，不能把 `id` 直接传给分集播放。电影、分集完成判定共同使用至少 95%，或至少 80% 且剩余不超过 300 秒的条件。

电影/剧集列表、继续观看、相关推荐、人物作品、合集及其成员，以及 TV 客户端搜索/演员作品的卡片条目提供 `media_library_id` 和 `media_library_name`；名称属于父媒体库，区别于视频库的 `library_id/library_name`。电影和剧集条目提供可空的 `tmdb_rating`；剧集继续观看使用与剧名/海报对应的整剧评分，合集不合成评分。字段为向后兼容追加，不改变现有筛选或去重范围。

## 详情图片

`GET` 或 `HEAD /posters/…` 优先使用本地文件。电影、剧集、季海报和剧集背景文件缺失时，仅对当前观看范围内仍引用该路径的作品，按已保存的 TMDB 图片地址尝试补图。电影和剧集优先使用手选地址。补图不覆盖已有文件，不触发扫描或重新匹配。下载失败时仍返回 404，同一来源和尺寸在一分钟内不重复下载。

`GET /api/movies/{id}/backdrop` 优先返回本地横版背景缓存；缺图时只按已有 TMDB 缓存中的图片路径下载，不重新刮削影片。缺少背景为 404，下载失败为 502，前端保留渐变底色；图片请求独立于电影详情 JSON，避免拖慢资料加载。季和单集详情的 `show_backdrop_path` 沿用所属剧集的本地背景，空字符串表示暂无图片。

## DLNA 投屏

| 请求 | 行为 |
| --- | --- |
| `POST /api/cast/discover` | 搜索服务器局域网的 MediaRenderer；返回 `items`、建议的 `base_url` 和 `scope=server_lan` |
| `GET /api/cast/devices` | 仅读设备缓存，不触发搜索 |
| `POST /api/cast/devices` | 接收 `{location}`，从指定局域网 HTTP 描述地址验证 DLNA MediaRenderer 并加入设备缓存；返回 `{item,base_url}` |
| `POST /api/cast/sessions` | 接收 `{device_id,version_id,kind,position,base_url?,receiver_type?,audio?,sub?}`；`receiver_type=dlna`（默认）或 `jzmedia_tv`，`kind=movie\|episode`，`position` 为源视频绝对秒数，`audio` 为源音轨零基索引，`sub=-1` 关闭字幕、非负为服务器字幕索引 |
| `GET /api/cast/current?version_id=…&kind=…` | 返回该版本当前有效投屏的 `{session}`；无投屏为 `null` |
| `GET /api/cast/sessions/{sid}` | 返回内存中的最近电视状态，不发起网络轮询 |
| `POST /api/cast/sessions/{sid}/control` | `{command,value?}`；命令为 `play/pause/stop/seek/volume`，`seek` 单位秒，音量范围 0–100 |
| `GET /api/cast/media/{sid}`、`HEAD` | DLNA 会话限定的原文件或已完成单音轨 MP4 读取；GET 复用 Range，响应 MIME 与 DLNA 头一致 |

搜索、手动注册与控制遵循现有写请求令牌；电视取流不要求全局令牌，URL 仅含随机会话 ID。手动注册要求完整的私有 IPv4 HTTP 描述地址，服务端不使用 DNS、代理或重定向，并核对 MediaRenderer 与 AVTransport；设备保存在当前进程内，重启后需重新添加。设备列表超过 120 秒需重新搜索或注册，搜索请求在 5 秒内复用结果，重新搜索时会保留本次运行中手动注册的设备。媒体 ID 由现有播放行与存储层解析，不接受任意文件路径或外部媒体 URL；不存在的版本返回 404，文件缺失 410，离线 503。投屏网络和固定地址见[部署指南](../getting-started/deployment.md#dlna-投屏网络)。

会话包含 `receiver_type` 与不透明 `id`，客户端不可把 App ID 作为 DLNA 描述地址。`state=PREPARING` 表示 NAS 正在准备完整单音轨文件，`prepare_progress` 为 0–1 或 `null`，`prepare_message` 说明阶段；只允许 `stop` 取消，不对电视发送播放控制。`TRANSITIONING` 表示请求已发出、状态仍待电视确认；`PLAYING` 是电视回报的状态。创建、查询和控制返回的会话包含 `resume_pending`（布尔）及 `resume_target`（源视频绝对秒数或 `null`）：起点尚待电视完成续播时为待恢复状态，目标不是实报位置。客户端应在发起瞬间冻结绝对起点，不发送 HLS 分片内的相对时间。

服务端独立轮询，确认自有 `TrackURI` 与电视就绪后限次请求起始 Seek，并以电视有效位置确认完成；待恢复时 `position_known=false`，临时零秒不覆盖断点。恢复完成、取消或限次失败后 `resume_pending=false`、`resume_target=null`，失败原因保留在 `warning`，之后仅按有效电视实报记录。手动 `seek/stop` 取消自动续播目标。

只有回报的 `TrackURI` 与当前 DLNA 投屏一致、位置有效时才记录进度，`position_known=false` 不可推算当前位置；`last_position` 保留最近有效断点，供电视停播后切回手机使用。电视切换到其他媒体后标为 `REPLACED`，不覆盖进度或继续控制新媒体。设备命令失败返回 502，格式未获接收端声明支持返回 422。DLNA 会话为内存状态，最多保留 24 小时；服务重启需重新投屏。

DLNA 显式选择多音轨中的音轨时，异步准备视频 copy、所选声音转 AAC 双声道的完整 faststart MP4；旧请求省略 `audio` 仍使用原文件。不能安全重封装的 HDR／DV 等返回 422，推荐电视 App。`sub>=0` 的 DLNA 请求返回 422 并推荐 App，不增加字幕烧录。App 接收则传递源音轨与服务器字幕索引，`base_url` 不参与 App 播放。

### 前台电视 App 接收

握手 `features` 中的 `tv_app_handoff` 为协议 1 的可选能力。旧服务端返回 404 时，APK 关闭接收功能并保留手动播放。

| 请求 | 行为 |
| --- | --- |
| `GET /api/cast/apps` | 返回 `{items,protocol_version:1}`；仅列在线 App 的公开名称、地址、不透明 `id` 和 `receiver_type=jzmedia_tv`，不含接收密钥 |
| `POST /api/cast/apps/register` | `{device_id,name,protocol_version:1}`；安装标识为稳定 UUID，返回 `receiver_id`、临时 `receiver_token`、`heartbeat_seconds=3`、`ttl_seconds=15` |
| `POST /api/cast/apps/{receiver_id}/poll` | `{foreground,session_id?,state,position?,duration?,error?}`；返回 `{command:null\|{id,session_id,action,payload,valid_for_seconds}}` |
| `POST /api/cast/apps/{receiver_id}/ack` | `{command_id,accepted,error?}`；接收器完成本地动作后确认，重复同一结果幂等，取消／替换／过期的迟到确认返回 409 |
| `DELETE /api/cast/apps/{receiver_id}` | 退出前台／连接时注销，不再接收命令 |

注册遵循全局访问令牌和观看会话认证；轮询、确认、注销还需 `X-Receiver-Token`。密钥只保留在内存和请求头。注册绑定电视当前观看会话，手机和电视权限都允许时才能发送媒体，不向电视委托手机权限。重新注册同一安装标识会轮换密钥并废弃旧命令。

公开设备的 `name` 与会话 `device.name` 使用同一显示名，`app_name` 保留 App 原注册名。服务端仅在实际连接来源为局域网 IP、该 IP 只有一个在线 App 且已有发现缓存只有一个 DLNA 设备 ID 时，采用其友好名；不读取转发头、不为命名发起搜索。已确认名称在本次注册期间保留，发现缓存过期不会使它退回型号；重新注册重新核对，出现同 IP 歧义时撤销关联。未关联时回退到 App 注册名，原有不透明设备 ID 和控制接口不变，兼容旧 APK。

初次 `play` 的 payload 为 `{version_id,kind,title,position,audio,sub}`；恢复播放的 `play`、`pause`、`stop` 为 `{}`，`seek` 为 `{position}`。命令 60 秒过期并通过 ID 去重；`valid_for_seconds` 是本次响应时剩余有效时间，APK 用单调时钟与前台代际再次核对。App 会话为 `WAITING_FOR_APP → LOADING →` 真实状态，仅向已在线且明确选中的 App 发出，不提供离线排队或后台唤醒。

App 控制仍用统一 sessions/status/control，操作最多等待 8 秒 ACK；未确认返回 504，并不假设电视已停。App 系统音量由电视遥控器操作，`volume` 返回 422。App 的实际进度接口负责保存断点，轮询只报告状态。图片字幕在此入口仅尝试精确映射的原生直放，不能支持时提示并关闭；不调用自动烧录。完整客户端生命周期见仓库 `android-tv/docs/protocol.md` 的“手机请求电视 App 播放”。

## 上传与浏览体验接口

### 上传与入库结果

`POST /api/uploads` 保持电影返回字段兼容；查询参数新增 `media_type=movie|tv`、`mode=files|dir`。类型必须与目标视频库一致，停用和只读库返回 409。TV 散文件须传 `show_id` 或 `show_title`，以及 `season`；已有剧必须属于目标库。

返回 `media_type/library_id/show_id/episode_id/status`，无法识别的文件返回 `skipped_tv_unknown`，写入成功但登记异常为 `stored_scan_warn`，不要当作已成功入库。

TV 上传登记待检查状态；整批结束后通过下方统一入库接口处理成功落盘的剧，取消上传也检查已成功部分。远程上传使用 `open_write(overwrite=False)` 原子提交，目标并发出现同样返回 409。

### 统一剧集入库检查

`POST /api/jobs/tv-ingest` 的 `ids`、`library_id`、`media_library_id` 必须三选一，分别表示指定剧、一个视频库、一个媒体库中的启用剧集视频库。`source` 为 `manual/detail/upload/scan`；`retry_metadata` 默认 false，显式重试可绕过同一缺项的本地重查间隔，仍遵守资料源冷却与限流。整理选项为 `actions`、`allow_torrent`、`allow_absolute_shows`，默认采用全部整理动作和保护规则。

普通 `ids` 必须非空，最多 500 项。重新检查已有预览时，可同时提交 `scope_preview_id` 与明确的非空 `ids`；所有 ID 必须属于该快照，且当前视频库归属保持一致。只有携带快照的请求可超过 500 项。快照不存在、所选 ID 越界或剧集归属变化返回 409；参数组合不合法返回 422。该参数只固定重新检查的对象范围，新的整理执行仍须使用重新检查返回的 `preview_id`。

视频库或媒体库请求可传 `pending_only:true`，只处理接收请求时服务端待办列表中的剧；`include_ignored:true` 只能与 `pending_only:true` 一起使用，额外纳入已忽略项目。服务端先解析并冻结确切 ID 集合，再将任务排队，worker 不重新扩展库范围；待办或整个库为空时，任务正常结束，摘要中 `preview_id` 为空、`plans` 为空、`total=0`，不回落到全库扫描。

```http
POST /api/jobs/tv-ingest {"ids": [72], "source": "manual", "retry_metadata": true}
→ {"job_id": "…", "resumed": false, ...}

GET /api/jobs/tv-ingest/{job_id}
→ {"state": "running", "phase": "metadata", "done": 0, "total": 1, ...}
→ {"state": "done", "summary": {"preview_id": "…", "plans": [...], "metadata_results": [...], "auto_prompt": true, ...}}

POST /api/jobs/tv-ingest/{job_id}/cancel   # 协作式取消，成功补齐的资料保留

POST /api/jobs/tv-organize {"preview_id": "…", "ids": [72], "dry_run": false}
→ {"job_id": "…", ...}
```

检查依次执行文件发现、资料补全和整理预览；扫描后的接续复用本次发现结果。可靠资料先保存到应用，NFO/海报按视频库策略和外部修改保护更新，移动与重命名只由确认后的整理任务执行。分集按精确季集号补缺；已有 ID 时按 ID 补字段，保护手工绑定、本地集、目录编号及归属冲突。同一批次的同剧同季资料请求复用，成功季合并缓存，失败季保留旧资料。

新剧匹配保留目录中的显式 TVDB／IMDb 提示；只有来源标为目录提示的标识才参与该优先查找，不复用先前匹配遗留的 ID。远程无匹配或来源暂不可用时，可回放本地 `tvshow.nfo` 并按上述保护规则补分集 NFO；无有效 NFO 时保留原有未匹配或来源失败状态。

单剧发现的对账摘要为 `reconciliation={replaced,removed,changed,review,issues,incomplete}`，统一入库结果在每剧 `metadata.files` 中携带同一摘要，`summary.metadata_results` 也保留该字段；文件核对问题同时进入 `metadata.issues`。`replaced` 表示承接原身份的改名替换，`changed` 表示同路径片源变化，`removed` 为清理的失效旧记录，`review` 为需核对项。库扫描使用 `replaced_episode/changed_episode/tv_reconcile_review` 状态与 `count` 汇总，失效清理沿用 `removed_episode`；`tv_reconciliation` 结果还提供完整摘要及按剧归并的 `by_show`。

对账只在当前受管范围完整枚举且前后结果一致时进行；离线、取消、应用内复制尚未实际退出、临时文件或读取不完整时保留原记录。零字节视频仍视为未完成，正常的空字幕或标记文件不阻断扫描。已取得的未完成对账摘要以 `incomplete` 及问题项说明原因，也不继续补资料或生成物理整理项；枚举后的复核遇存储离线时，库扫描保留该摘要及 `library_offline` 问题码，同时返回 `library_offline` 状态，不执行失效记录清理。首次枚举即失败或任务取消时沿用对应错误或任务状态。扫描任务 API 在本库已有复制任务时直接返回 409；直接单剧检查则返回未完成对账摘要。外部工具的传输进度需用户先确认完成。

改名替换须在同库同剧内，采用明确季集号而非绝对集号映射，完整集号区间一致；分段若存在则须为一致的标准 `-partN` 标记。没有归属冲突或区间重叠，且只有一个旧缺失文件与一个新候选、没有其他现存版本时，才承接原分集 ID、观看和手工资料。原文件仍在按新增版本处理；歧义或编号不确定时保留旧记录并标记 `missing`，不跨剧或未知剧根猜测对应关系。

状态可为 `queued/running/done/cancelled/failed`，处理阶段 `phase` 包括 `discover/metadata/media/preview`。完成摘要的 `plans` 沿用整理分组、冲突、需手工处理项及最终季分布，每剧追加稳定的 `fingerprint` 和 `metadata={filled,status,issues}`；`metadata_results` 还包含 `show_id`，用于区分请求失败、官方资料暂缺和匹配待确认。`auto_prompt` 与 `auto_prompt_ids` 标明可自动展示的剧，客户端按逐剧版本去重；手动入口仍可查看当前全部计划。单纯补资料成功或只有待核对项时，不应把空的整理预览显示为自动确认弹窗。

待办与提醒决定通过以下接口持久化：

```http
GET /api/tv/ingestion-reviews?library_id=3
→ {"items": [...], "count": 2}

POST /api/tv/ingestion-reviews/decision {"preview_id": "…", "ids": [72], "decision": "deferred"}
POST /api/tv/ingestion-reviews/decision {"preview_id": "…", "ids": [72], "decision": "ignored"}
```

待办查询支持 `library_id`、`media_library_id` 或 `show_id` 过滤；`include_ignored=true` 可读取忽略项。`deferred` 保留待办，`ignored` 隐藏当前建议版本，两者都不再自动展示相同变更；新增/替换文件或整理计划变化形成新版本。决定必须对应当前预览，不能用迟到请求忽略新的建议。

携带 `preview_id` 的整理执行绑定该次展示的动作和选项；执行前核对文件、绑定和命名策略，预览变化返回 409，客户端保留选择并重新预览。指纹排除资料检查时间与观看进度。兼容接口继续可用，新网页入口统一使用此流程；全量 `tv-scrape` 与 NFO 重建仍为独立维护任务，不自动触发整理弹窗。

入库检查、待办及执行均为管理操作。自动详情检查已有授权时才启动，401/403 静默留待手动操作，不能因为浏览详情主动要求认证。同范围任务复用，重叠范围排队；取消是协作式停止，已成功补资料和文件动作保留，后台实际退出后才释放重叠任务。

`GET /api/jobs/tv-organize/history?library_id=<id>` 列出所选视频库的整理批次。通过 `POST /api/jobs/tv-organize-restore` 预览后，网页在确认请求中提交预览摘要中的 `batch_id` 与 `preview_id`，以及原先选择的视频库和动作类型。如果期间可撤销的文件、目录或其身份已改变，任务状态会变为 `failed`，需重新预览。旧客户端可继续按原接口提交明确的撤销操作。

### 扫描状态复用

`GET /api/jobs/scan` 返回正在运行或最近的扫描任务，墙上与设置工具共用状态。扫描只复用相同作用域/选项，不同范围返回 409；剧集入库检查则协调重叠范围并排队，不能把另一库的任务当成本次完成。扫描结果的 `summary.root_reviews` 按视频库 ID 返回待核对目录及确认令牌。核对挂载后，通过 `POST /api/libraries/{id}/accept-scan-root` 提交 `{token}`，然后重新发起扫描。根目录离线时返回 503，确认期间目录再次变化时返回 409。手动核对 `GET /api/files/missing` 和清理 `POST /api/files/clean` 会跳过不可核实的库，可从 `unavailable_libraries` 与 `root_reviews` 获取原因和恢复入口。手动清理的 `ids:[]` 表示选中零项。扫描完成摘要的 `tv_ingest` 提供统一入库预览结果，客户端直接接续展示，无需重新发现文件。

### 相邻分集与版本

`GET /api/tv/episodes/{id}` 新增 `previous_episode/next_episode`，与 `/next` 使用相同版本与多集区间规则。季详情支持 `version` 筛选和分页，新增 `versions/distinct_count`；`episode_count/watched_count` 仍为全季文件数。季详情的 `last_played_episode_id` 指向所选版本中最近有正数播放进度的文件，覆盖所有分页，无记录时为 `null`。手动标记已看不会生成观看位置。`next_episode` 随文件返回已有观看进度。

季详情可选传入 `include_index=1`，返回当前版本筛选下全部文件的 `episode_index` 数组。每项依次为文件 ID、起始集号、结束集号，单集文件的起止集号相同。索引与分页顺序一致，不受 `offset` 和 `limit` 截断。省略参数时不返回索引。

相邻分集只读本地记录。已知缺失的相邻集仍返回 `exists=false`、`missing=1`，供客户端提示并阻止连播，不能当作末集或直接跳到后续集；剧、季详情的续播推荐则排除已知缺失的文件。

### 片源修订与媒体缓存

`GET /api/stream/{version_id}/media?kind=episode` 在读取探测缓存前复核当前源修订；`refresh=1` 强制重新探测，响应中的 `source_revision` 标识实际被探测的文件。修订是服务端生成的不透明字符串，客户端不应自行拼接。源修订不符、旧缓存没有修订或探测版本过旧时重新 ffprobe；处理前后复核到修订或数据库路径变化返回 409，文件缺失为 410，存储离线为 503。客户端应重新打开媒体，而不是继续使用旧轨道信息。

`GET /api/stream/{version_id}/fonts?kind=episode` 的附件字体 URL 增加 `revision=<32位小写十六进制>`。读取 `/fonts/{name}` 时该参数可省略以兼容旧客户端；显式旧修订与当前片源不符返回 409，需重取字体清单。内置字体 URL 保持独立。内嵌字幕和字体按视频源修订缓存，外挂字幕转换按字幕自身修订缓存，旧文件的生成物不会因修改时间回退被当成新文件内容。

这些检查不更改既有观看进度，也不将已经打开的会话自动迁移到新片源。FileStation 等外部替换完成后，通过详情检查或库扫描对账，再关闭旧播放器并重新播放；路径、大小及修改时间都未变的字节替换无法可靠识别，不做整部文件哈希或实时 NAS 监控。

### 概览待办

`/api/tv/stats` 保留 `shows/episodes`，增加 `seasons/pending/episode_review/by_library`；电影 `/api/jobs/stats` 增加 `by_library` 待办统计。概览待办深链指定具体 `library`。

### 资料重建

`rebuild-meta` 新增 `nfo` 开关（默认 true），与 `artwork` 独立，至少选择一项；旧客户端行为不变。单片与全库修复仍分别使用 `ids` 和 `library_id`。

## 剧集播出与入库对照 {#剧集播出与收藏对照}

网页端使用以下增量接口，现有 `/shows/{id}`、季/集详情、播放、版本筛选和观看进度接口保持原有本地文件语义。入库对照按当前剧所属媒体库内启用的 TV 视频库合并同一已确认 TMDB 作品，不能跨媒体库借用入库；官方目录项不代表可播放文件。

### 入库与官方目录 {#收藏与官方目录}

`GET /api/tv/shows/{show_id}/collection`

仅读本地 DB；返回 `status/status_text`、`checked_at/next_check_at/error`、`latest_episode`、`seasons`、`missing_seasons` 与 `confirmed/media_library_id`。不请求 TMDB、不核验 NAS 文件。

`GET /api/tv/shows/{show_id}/seasons/{season}/catalog`

按需读取官方季目录，命中有效缓存时不联网；缺失/过期时受租约与冷却约束获取。返回季信息及 `items`、`checked_at/stale/refreshing/error`。

`GET /api/tv/shows/{show_id}/seasons/{season}/poster?tmdb_id=<id>`

只按已缓存官方季海报路径按需下载到应用图片缓存；显式 TMDB ID 必须仍与本剧匹配。已有文件直接返回，缺图/身份不符为 404，下载失败为 503 并有短期冷却。

### 推荐与检查状态

`GET /api/tv/updates?media_library=<id>`

必须指定正整数媒体库 ID；仅读本地播出事件及入库记录，返回 `{items,checked_at,error}`。每部剧一条，含本地详情入口与尚未入库的 `events`；未知媒体库返回空集合。

`GET /api/tv/airing/status`

仅读状态，返回 `configured,total,checked,pending,failed,catalog_pending,catalog_failed,last_checked_at,next_check_at,running,current,error,retry_at`。剧级计数按启用库中已确认 TMDB 剧去重。

`POST /api/tv/airing/check`

`{}` 检查全部合格剧，或 `{show_id}` 检查指定本地剧对应的 TMDB 作品；沿用写操作鉴权，返回状态快照及 `status:"queued"`，不等待联网完成。手动操作不绕过失败冷却。

### 入库数量与状态 {#收藏数量与状态}

季卡的 `official_count` 是来源集数，`collected_count` 是可确认的去重入库数，`local_count` 仅指当前本地剧的有效编号数。剧快照与季目录独立缓存，`collected_count` 超过旧快照的 `official_count` 时客户端保留入库数量并显示“总数待更新”，不生成大于 1 的比值。

`collection_state` 为 `collected|uncollected|uncertain`；客户端遇 `uncertain` 不应把未能对照的条目算成缺集。`airing_state` 独立为 `aired|upcoming|unknown`，日期按 UTC 日比较。`missing_seasons` 只含已播、完全未入库的正季，不含特别篇和未来季。

### 无法确认入库的原因 {#无法确认收藏的原因}

`collection_reason` 区分资料缺失、编号不明和需要人工处理的情况：

| 值 | 含义 |
| --- | --- |
| `''` | 没有待说明原因 |
| `catalog_missing` | 官方目录信息不足 |
| `numbering_unresolved` | 本地季或已知官方目标季的编号暂不能可靠对照 |
| `coverage_incomplete` | 跨季覆盖范围不明，不能断言其他季缺集 |
| `match_review` | 分集实际存在 `needs_review/binding_conflict` |
| `show_unconfirmed` | 整剧尚无 TMDB ID，或剧级匹配待确认 |

`catalog_missing` 不否定已有 TMDB 匹配，也不表示后台进度；客户端不显示人工待核对徽标。`coverage_incomplete` 同样使用中性说明，不显示人工核对徽标。`match_review` 只影响实际需要核对的季或分集；`show_unconfirmed` 不使用尚未确认作品的官方总数。

数量展示遵循以下规则：

- 官方总数已知，且入库按官方坐标确认：显示“已确认入库 N/M 集”；本地数量更大时另列“本地 X 集”。
- 只有 `local_count`：显示“已入库 X 集 · 官方 M 集”，不能将本地数量直接用作官方分母的分子。
- 总数未知或非官方季：省略分母。
- 入库状态已确定：显示“已入库 N/M 集”。

状态仍保守保留 `uncertain`，不能因改善文案而放开缺集推荐；已经可靠确认的单集可独立返回 `collected` 和空原因。此字段不触发额外周期请求。

### 检查覆盖率与本地来源

状态中的 `checked` 表示至少成功取得过一次剧级快照的数量，不等同于全部资料当前均有效；`pending/failed` 包含有待处理或失败季目录的剧，`catalog_pending/catalog_failed` 另列季目录数量。`last_checked_at` 是最近一次剧级成功时间。墙响应的 `checked_at` 同样不能代替全库覆盖率，完整检查状态应读取 `/airing/status`。

分集目录与最近播出条目的 `sources` 指向真实本地来源，含 `show_id/library_id/library_name/season/episode/episode_id`；跨季手工匹配时必须使用这里的本地编号导航或播放，不把官方条目 ID 当作本地集 ID。季卡来源按实际本地剧与季聚合。多版本只计一个官方集，跨季多集或绝对编号无法验证时保守返回待核对。

### 缓存周期与事件修正

服务启动后先补齐启用库的播出基线，再按独立时钟维护：非结束剧每 7 天，已完结/取消剧每 90 天；季目录通常缓存 7 天，结束剧目录缓存 30 天。无有效凭据时不联网。首次基线只产生近 7 天的播出候选，后续保留最近 30 天；推荐资格按真实播出日期和当前收藏实时计算，不以发现时间冒充新播出。网页每周展开和事件去重属于当前浏览器偏好，不能用来调整服务端检查时间。

后续来源修正会同步事件的季集号、标题和播出日期，保留原 `event_id` 与首次发现时间。改为未来/无效日期的事件或在完整季目录中被撤回的分集会停用，不再进入推荐；再次恢复有效时沿用身份，避免重新当作新事件。

### 失败响应与前端保留

上游失败返回缓存及业务 `error` 码，包括 `not_configured/invalid_credentials/rate_limited/timeout/unavailable/invalid_response/not_found`；失败不覆盖上次成功时间。上游认证失败不能转换为应用 401，只有应用写令牌未通过时才返回 401。剧不存在为 404，尚未确认 TMDB 匹配的目录/手动检查为 422，目录获取期间换绑为 409。

客户端需保留旧内容、显示资料时间，取消或作废切剧/切库后的晚响应。维护面板应同时识别 POST 的排队状态和状态接口的 `running`，只在面板可见时轮询进度。

## 剧集目录归属

归属规则、历史记录及分集字段见[数据模型](data.md#主要实体)。扫描按最长路径前缀应用规则，目录整理/恢复同步改写规则路径；已确认目录的资料刷新只按精确季集匹配。

| 接口（前缀 `/api/tv/bindings`） | 用途 |
|---|---|
| `GET /directories?library_id=&show_id=` | 仅从 SQLite 返回已扫描目录与绑定，首屏不访问媒体存储；`show_id` 可选 |
| `POST /directories/refresh` | `{library_id, show_id?}`；启动实体目录盘点，发现尚未扫描的目录 |
| `POST /suggest`、`POST /suggest/start` | `{library_id, paths, tmdb_id?}`；最多 12 个目录，`/start` 为后台任务版本 |
| `POST /preview`、`POST /preview/start` | 预览归属变更；最多 50 个非嵌套目录，请求结构见下方 |
| `POST /apply`、`POST /apply/start` | `{token}`；执行服务器保存的预览，15 分钟有效，同 token 重试幂等 |
| `GET /jobs/{job_id}` | 查询盘点、建议、预览或执行任务；结果位于完成态的 `result` |
| `GET /history?library_id=` | 最近 30 条已执行/已撤销记录 |
| `POST /undo` | `{token, dry_run:true}` 预览；`dry_run:false` 撤销 |

预览请求结构（`?` 表示可选字段）：

```text
{
  library_id, tmdb_id, target_show_id?,
  directories: [{path, season?, override_season?}],
  replace_manual?, allow_duplicates?
}
```

预览返回 `groups/conflicts/warnings/duplicates/can_apply`；只有无冲突才返回 `token`。确认重新校验磁盘指纹、源目录快照、目标剧与分集签名，在 SQLite 事务内变更归属和季号，沿用现有 episode ID。观看状态不参与过期校验、不随撤销回滚。

规则/路径/新增分集变化会拒绝旧预览或撤销（409）；存储不可读返回 503，资料请求 HTTP 错误返回 502。接口不移动或写入媒体文件，可用于只读媒体库。规则绑定的剧在普通重新匹配入口禁止直接换成其他条目，改用归属弹窗。

## 新手配置

### 读取进度

`GET /api/onboarding` 仅查询本地数据，返回 `version/status/step/library_id/kind/import_mode/tmdb_skipped`、最近一次 `upload_result` 和派生的 `target_valid/library_verified/tmdb_verified/upload_allowed/max_step/can_complete/show_welcome/content`。`content` 含全局记录数、目标库入库数、待处理数和最多 5 条详情入口数据；读取不触发网络诊断、媒体盘点或任务。

### 更新进度与完成条件

`PATCH /api/onboarding` 部分更新步骤（1–4）、目标、导入方式及 `status=active|deferred|completed`。目标可以清空。初始状态为 `not_started`；进度按实例保存至 `app_settings.onboarding_state`，无需新增表或迁移。客户端报告的上传数量仅供展示，不作为入库完成证据；完成条件不足返回 409，非法字段返回 422。

### 验证 TMDB 凭据

`POST /api/tmdb/check` 不接收临时凭据，使用已保存的有效配置和代理直接访问 TMDB `/3/authentication`。单请求短超时、不重试，不查缓存或备用来源。诊断成功或上游错误均返回 200 和 `{ok, code, message, elapsed_ms}`；上游 401 映射为 `invalid_credentials`，不冒充应用鉴权错误。应用自身未授权仍由中间件返回 401。

### 验证视频库

`POST /api/libraries/{id}/check` 沿用原响应，记录与当前库配置关联的检查结果。配置变化后旧检查失效。只读不妨碍扫描和完成入库。

### 复用既有导入接口

向导沿用 `/api/settings`、媒体库／视频库接口、`/api/jobs/scan` 与 `/api/uploads`，所有操作显式指定目标视频库。

TMDB／存储凭据不保存到引导公开状态；内部验证指纹不返回客户端。升级安装已有电影或分集时不自动展示欢迎卡片，自动生成的空默认库则仍需引导。

## 智能辅助

AI 服务默认关闭。所有产生外部调用的入口使用 POST，沿用应用写操作鉴权；GET 设置只返回公开配置与用量，不触发模型请求。

| 接口 | 请求与行为 |
|---|---|
| `GET /api/ai/settings` | 返回启用状态、服务商、地址、模型、超时、每日上限、`api_key_set/api_key_masked/api_key_source` 和当日 `usage`，不返回完整 Key |
| `PATCH /api/ai/settings` | 部分更新 `enabled/provider/base_url/model/api_key/timeout_seconds/daily_limit`；完整校验成功才保存，保存后清空 AI 结果缓存 |
| `POST /api/ai/check` | 使用已保存的有效配置做一次真实 JSON 输出检查；关闭智能辅助时也可显式测试，不使用缓存，计入当日次数 |
| `POST /api/ai/assistant` | 浏览时显式提问，提交 `{channel, question, history?}`。频道接受 `movie`、`tv`、`collections`、`online`、`search` 和 `settings`。问题最多 500 字，历史最多四组 `{question, answer}`。响应含 `mode`（`social`、`ai` 或 `local`）、`answer` 和可为空的 `reaction`。普通模式下明确请求换址时，本地回复可附 `open_settings: "online_source"`，供网页将当前请求转交设置助手。网页通过 `X-Viewing-Mode` 传入提问时的观看模式。服务端核对实际观看权限，儿童和隐私浏览使用本地回复 |
| `POST /api/ai/settings-assistant` | 提交 `{question, section?, history?}`。设置答复返回 `answer`、`topics`、`mode` 和可选建议 `suggestion`。教程引用来自本版手册，配置更改须由用户在网页确认。日常互动返回 `mode: "social"`、空 `topics`、`suggestion: null` 和表演动作 `reaction`（`wave`、`smile`、`cry`、`dance` 或 `null`）。设置问题在模型不可用或答复校验失败时返回本地手册说明 |
| `POST /api/ai/search` | `{q, kind:"movie"\|"tv", media_library_id?, library_id?}`；`q` 最多 500 字符，返回 `filters/summary/warnings` 供用户核对，不执行本地查询 |
| `POST /api/ai/search/results` | `{q, kind?, kinds?, media_library_id?, library_id?, source?, session_id?, filters?}`。返回有序作品、范围、逐项依据、资料不足和追问标识。会话标识与设备 Cookie、进入页面、观看身份及库范围配套使用 |
| `POST /api/ai/search/results/refresh` | 提交上次的 `session_id` 及同一页面与库范围，重新核实可见作品和观看状态，恢复返回位置。此请求不调用模型 |
| `POST /api/ai/match` | `{kind:"movie"\|"tv", id}`；按该行所属视频库查候选，返回 `query/year/candidates/summary/warnings`，不更改绑定或媒体文件 |

浏览与设置问答均由网页提供近期对话。选择“新对话”后，下一次请求的 `history` 为空。服务端在调用模型前排除问题或回答中检测到敏感内容的整轮问答。浏览助手在本地识别带 `source` 和 `item` 的在线详情链接，不访问粘贴的地址。

普通模式下，`movie`、`online` 或 `search` 频道的明确找片请求可收到 `mode: "local"` 和 `search_media: true`。网页将本次提交的 `question` 带入电影页的智能搜索，调用 `POST /api/ai/search/results` 查询当前媒体库。

设置对话可以在本地识别明确的在线视频源换址请求，返回 `suggestion.kind = "online_source"`。`template_id` 标识内置运营方模板，`api_base_url` 可携带用户指定的公开目录地址，两项均可为空。网页让用户核对已有来源、目标地址和勾选的域名替换，同一运营方模板的已知换址按镜像更新，其他地址由用户选择片库关系，再调用相应的管理接口。聊天响应本身只生成建议。

用户报告在线资源播放故障时，浏览或设置对话可返回 `diagnose_online:true` 及可空的 `diagnosis_template_id`。网页选择来源后调用播放诊断接口。启用模型时，服务端可将症状类别、已有工具结果状态和可选的只读工具名交给模型排序。模型不可用或返回未知工具时，使用本地检查顺序；网络目标和配置提案均由服务端根据实际检测结果生成。[诊断和确认请求](#online-diagnosis)

### 服务商与配置

配置 `provider` 为 `deepseek`、`opencode_go` 或 `compatible`。地址是 API 根目录，客户端追加 `/chat/completions`，不跟随重定向；不继承 TMDB 代理或系统代理。

`opencode_go` 只接受 `https://opencode.ai/zen/go/v1`，UI 预填模型 `glm-5.3-flash`，直接传模型 ID、不加 `opencode-go/` 前缀；仅支持 Chat Completions，不切换到 Messages 或 Responses 协议。

自定义兼容服务允许空 Key，DeepSeek 与 OpenCode Go 要求 Key。API 部分更新不会因仅修改 `provider` 就自动重置地址或模型，应一并提交完整有效组合。

网页编辑器读取设置时带 `X-AI-Settings-Repair: 1`。配置无效时，响应为 200，并用 `invalid_fields` 将字段名映射到可公开的错误说明。服务商和基础地址出错时，对应表单值留空，其他异常字段提供安全的修正初值。已有有效密钥只显示掩码。读取修正草稿不会写入配置或调用模型。普通 GET 对无效配置仍返回 400，实际模型调用仍要求完整配置有效。

### 密钥与环境值

`api_key` 空串表示保留；`clear_api_key:true` 明确删除 DB 密钥并恢复环境值，不可与新 Key 同时提交。当前实际密钥格式无效时，管理员可提交新密钥，或显式提交 `ignore_invalid_api_key:true` 删除无效数据库密钥，并在环境密钥格式无效时忽略它。此标志不能与新 Key 或 `clear_api_key:true` 同时使用。后续格式有效的环境密钥仍可生效。只有一套有效配置，切换服务商时由操作者填写对应 Key，不存在分服务商密钥槽位。配置错误返回 400，请求体不符合业务 schema 返回 422。

有效配置按 DB → 对应环境变量 → 默认值解析，环境变量为 `AI_ENABLED/AI_PROVIDER/AI_BASE_URL/AI_MODEL/AI_API_KEY/AI_TIMEOUT_SECONDS/AI_DAILY_LIMIT`。默认关闭、超时 12 秒、每日上限 100 次；超时可设 2–60 秒，每日上限为 1–10000 次。设置存在数据库中，脱敏回显不等于加密存储。

### OpenCode Go 的会话与用途

OpenCode Go 请求使用 jzmedia 自己的 User-Agent 和每次业务操作的 `x-opencode-session`。同一搜索中的规划和选片共享会话，不同操作独立。会话标识不含媒体路径或凭据。2026-11-19 已在隔离片库使用 `glm-5.3-flash` 实测智能找片。服务商的客户端要求见[官方使用范围](https://opencode.ai/docs/console/go/#where-can-i-use-it)。

### 用量与限额

`usage` 含 UTC `date`、`requests/input_tokens/output_tokens`。每次实际尝试在网络请求前原子预占次数，失败也计次；本地输入校验失败、未启用、缺少必需 Key 或缓存命中不计次。Token 按上游返回的有效使用量累加，未报告时不推算费用。匹配最多调用两次模型；第二次失败时仍可返回来源已验证的候选，但注明尚未完成 AI 核对。

### 搜索范围与建议

自然语言找片使用 `/search/results`。`kind` 是入口页面类型，`kinds` 可显式指定电影、剧集或两者。`source` 选择 `library` 或 `public`；公开片目使用 TMDB。追问随原作用域一起提交 `session_id`。结果的 `items` 含作品类型、标题、年份、来源、理由、引用依据和可用详情入口；本地路由使用 `detail_path`，库外条目可以使用 `external_url`。结果另含 `intent/status/summary/warnings`；需要辨认对象时返回 `clarification`，片单对照见 `comparison`。会话过期返回 `session_expired`，可以重新发起搜索。

在已有片单上切换资料来源时，可以同时传原 `session_id`、新 `source` 和 `reuse_plan: true`。服务端直接复用已确认的要求、评分口径与数量，并在新范围获取候选。

`/search` 保留旧客户端使用的筛选建议格式。搜索的库范围由服务器解析，儿童模式限制智能搜索。结果缓存与用量遵循已有客户端规则；一次显式提交一般使用一次规划调用，语义选择或比较最多再调用一次。查询上映榜与分集播出日期时使用相应时间字段。公开评分榜采用 TMDB 单一来源，至少 100 票；本地评分不以票数推算。

### 候选绑定约束

匹配候选的 `bindable` 由服务器根据 TMDB 标识、详情来源、可信外源缓存及既有目录归属确定；`false` 时前端不展示绑定按钮，显示 `bind_reason`。原因可能是仅有索引线索，也可能是剧集已有目录绑定、需要通过“归属与季号”调整；已有目录绑定仍允许确认当前同一 TMDB 作品。外源确认通过既有 `/bind-external` 接口按来源和 ID 恢复可信缓存或取得详情，缺失详情不能用当前旧标题冒充新绑定。业务校验拒绝的模型结果会移出 AI 缓存，重试可重新请求。

### 失败响应与人工确认

连接检查、找片和匹配请求遇模型不可用时返回 HTTP 200 与 `{ok:false, code, message}`，包括 `disabled/not_configured/invalid_credentials/rate_limited/timeout/daily_limit/invalid_result` 等；上游 401 不转换成应用令牌提示。设置问答在这些情况下返回 `mode:"local"` 和本地手册入口，修改建议为空。条目不存在返回 404，应用自身鉴权失败仍为 401。网页保留普通搜索与手动匹配。智能找片直接返回结果，匹配建议经用户确认后才调用绑定接口。[架构与验收边界](metadata.md#智能辅助的边界)。
