# Android TV 客户端协议 1

本页供修改电视客户端或服务端接口时查阅，记录必须保持的兼容约定。构建和连接步骤见 [README](../README.md)，验证步骤见[测试指南](testing.md)。

APK 与服务器通过[统一发布](../../docs/developer/releasing.md)从同一提交构建，版本以根 [version.properties](../../version.properties) 为准。设备仍可分别安装升级，因此通过协议握手确认兼容性；首次正式签名发布的最低服务端发行版本尚待确定，见[待验收事项](../../docs/roadmap/android-tv.md)。媒体探测与旧缓存重探由服务端维护，见[播放核心设计](../../docs/developer/playback.md#从能力到播放计划)。

本地媒体使用 `/api/stream`，在线点播使用 `/api/online`，电视直播使用 `/api/live`。各自管理播放会话和观看记录。

## 连接、认证与能力

### 握手与令牌

`GET /api/stream/client-info` 为无需令牌的握手，返回示例：

```json
{
  "protocol_version": 1,
  "features": ["android_tv", "independent_sessions", "tv_search", "tv_actor_search"],
  "auth_required": false,
  "name": "演示视频库",
  "version": "0.22.3",
  "server_id": "0123456789abcdef0123456789abcdef"
}
```

`POST /api/stream/client-check` 返回相同内容，不更改用户配置或媒体；两种握手首次调用时都可能生成并持久化实例身份，见下方[局域网发现](#局域网发现)。POST 走已有写操作认证中间件，用于验证当前连接的令牌：

- 未配置令牌可直接通过。
- 已配置时使用 `X-Api-Token` 或 `Authorization: Bearer`，错误令牌返回 401。
- GET 握手成功不等于写操作令牌通过。响应绝不包含服务器令牌。

APK 当前使用 `X-Api-Token`，仅发往保存的服务器 origin 和路径范围，拒绝携带凭据跨 origin 重定向。API 连接使用可取消请求；连接改变、退出和过期响应不得重新进入旧页面或启动旧播放器。

### 可选搜索能力

`tv_search`（片名）与 `tv_actor_search`（演员）是独立的可选能力，不提高播放协议版本。缺少接口时仅对应搜索功能提示升级，浏览和播放继续可用。参数、演员身份和资料范围见[搜索接口](search-design.md#服务端与兼容)。

从 0.41.0 起，`ai_discovery` 声明服务器支持电视智能找片。电视将确认后的整句提交到 `POST /api/ai/search/results`，沿用当前媒体库和观看会话。后续追问携带上一轮的 `session_id` 和服务器签发的设备 Cookie。详情返回使用同路径下的 `/refresh` 复核可见条目，复用已有片单。公开片目需要用户选择扩大范围，在线点播另行检查 `online_vod` 和观看模式。

`online_vod` 是独立的可选能力。APK 完成 `client-info/client-check` 后保存该能力，接受 `features` 数组中的成员或对象中显式的 `online_vod:true`；缺失、错误类型或 `false` 不启用。连接克隆及观看模式切换沿用握手结果，不按版本号猜测支持情况；旧服务器仍走原本地媒体流程。

`online_alternatives_v2` 声明分步查找和验证换线能力。电视通过 `POST /api/online/playback/alternative-tasks` 创建任务，再调用 `/{task_id}/advance`，根据排队时长继续、显示合格候选，或用 DELETE 取消。选择时，电视用 `X-Online-Recommendation` 提交目标会话并读取一次目标线路的状态，准备好后接管。支持缓存标识的服务端可通过 `X-Online-Playback-Context: cache` 返回缓存命中状态。新版电视连接缺少 v2 能力的服务端时提供原有播放和手工选线；服务端为旧电视保留 `online_alternatives` 及单次探测接口。

主动比较复用 `online_alternatives_v2`，创建任务时附加 `?priority=quality`。候选的尺寸、帧率、编码、媒体码率和估算依据均为可选字段，缺失时仍可按原有信息换线。旧服务器可忽略优先级。多档点播在电视本机切换，自动沿用 Media3 默认策略，画质优先解除视口限制并保留自适应，最高画质固定设备支持的最高码率，流畅优先尝试 1280 × 720 及以下。点播和直播分别按本电视、服务器及观看模式保存偏好，均不提高最低服务端协议要求。

### 本地想看

`features` 包含 `local_watchlist` 时显示想看页和本地电影、剧集的详情操作。播放协议仍为 1。旧服务端缺少此能力时，电视沿用原浏览和播放流程。

`GET /api/tv-client/watchlist` 必须指定具体 `media_library`，支持 `limit` 和 `offset`。返回 `items`、`has_more`、`limit` 和 `offset`。条目提供本地 `id`、`kind:movie|show`、标题、海报和年份，从条目进入现有详情。

`GET`、`PUT` 和 `DELETE /api/tv-client/watchlist/{kind}/{id}` 使用同一媒体库参数，返回 `{saved: boolean}`。电视读写都发送 `X-Watchlist-Mode` 和 `X-Watchlist-Generation`。读取可同时省略两者，写入要求这两个头且沿用配置过的 `X-Api-Token`。服务端从观看会话确定模式，按当前可见性核对标题。上下文过期返回 `409 watchlist_scope_changed`，失效会话沿用观看保护的锁定响应。重复加入或移除可安全重试。清单在相同服务器、媒体库、观看模式之间跨电视共享。

### 观看模式与保护会话

`features` 中的 `viewing_modes` 是可选能力，播放协议仍为 1。旧服务端不显示模式入口；新服务端对没有观看会话的旧客户端按普通模式过滤，隐藏手工标记的隐私内容。模式为 `normal`、`children`、`private`，内容筛选和资源鉴权由服务端统一执行。

电视请求携带 `X-Viewing-Client: tv`，从 `GET /api/viewing/session` 获取 `session_token`，以后向当前服务器的 JSON、海报、字幕、字体、直连、HLS 和进度预览请求都发送 `X-Viewing-Session`。凭据遵循现有同源及部署前缀边界，不进入 URL、日志或备份。设备 token 和连接令牌一起由 Android Keystore 加密保存；每次重新连接先完成 `POST /api/viewing/lock`，确认撤销旧隐私及管理授权后才展示媒体，儿童模式由服务端保持。

已携带的 token 无效或响应试图替换该 token 时，电视保留锁定状态，不自动删除凭据或重试为普通会话。用户在“检查连接”中确认“重建本机观看会话”后才无凭据申请新会话；新会话为普通模式，服务器隐私标记不变。

`POST /api/viewing/mode` 切换模式，`unlock` 仅解锁内容保护管理，`lock` 撤销授权并回普通模式（儿童模式保持），`password` 设置或修改共用保护密码。密码只存在于输入弹窗内存。模式、解锁、锁定、密码和活动接口都返回完整会话；`generation` 或模式变化后停止本机播放、清页面状态及海报缓存、回首页。仅管理授权变化不重启普通模式的播放。

电视每 15 秒发送 `POST /api/viewing/activity` 的真实 `user_activity` 和 `playing` 状态；私密浏览无操作 15 分钟锁定，实际播放豁免，暂停后重新计时。管理授权不会因播放而延期。后台、Home、待机和退出立即遮挡私密内容并撤销会话；网络失败时保持遮挡，重试成功后才能显示媒体。正在验证的晚响应也不能在后台重新打开私密内容。观看模式失效错误与服务器访问令牌错误分别处理。

`GET /api/viewing/policy?kind=movie|show&id=...` 读取内容保护设置，`PATCH /api/viewing/policy` 提交 `kind`、`ids`、`is_private` 和 `children_override: auto|allow|block`，修改需要管理授权。电影按服务器的多版本规则统一处理，剧集按整部剧处理。普通模式的详情提供加入入口，隐私模式的详情提供移出入口，儿童模式不提供管理入口。

普通和儿童的本机搜索历史分开存储；隐私查询和最近演员只保留在 API 会话内存。修改内容保护或检测到同模式的内容代际变化时清本机搜索历史，避免刚转为隐私的片名仍留在旧查询中；正常模式切换保留各自历史。重连也核对上次保存的代际。隐私页面不参与 Compose 保存状态，导航恢复仅保存安全首页；私密窗口不生成系统截图。海报缓存按连接会话隔离，模式变化或锁定使旧加载结果失效，不能只清列表而留下旧海报或返回栈。

<span id="局域网发现-1"></span>

### 局域网发现

电视端不依赖名字解析（纯 IPv4 电视可能解析出不可用的 IPv6，且 DHCP 会换地址），改为**客户端主动扫描 + 按 `server_id` 认亲**：

- `GET /api/stream/client-info` 追加 `name`（默认视频库名，回落 `jzmedia`）、`version`（根 `version.properties`）、`server_id`（持久 UUID，存 `app_settings`，首次握手时生成；删除或重建数据库后更换，换 IP 或保留数据库重装不变）。字段为向后兼容追加，老客户端可忽略；写入失败时身份可为空，客户端不将其作为可发现实例。
- 电视连接页“扫描端口”默认 `8080`，支持填写 `1`～`65535` 中的一个端口；Docker 映射到宿主机 `58080` 时应填 `58080`。端口无效时显示提示，不发出探测请求；扫描期间锁定端口输入。
- 选择“扫描局域网”后，取本机 IPv4 站点地址推导 /24，逐个并发 GET `http://<ip>:<port>/api/stream/client-info`（连接 700ms/读取 1200ms，总超时 2.5s，24 并发），只收录返回 `protocol_version` 与 `server_id` 的响应。一次扫描只使用选定端口，不遍历多个端口。
- 选择“停止扫描”后可修改端口并立即重新扫描。旧扫描的进度、结果、错误和结束回调均失效；尚未返回的 HTTP 探测只等待自身超时，不改变新扫描的界面状态。
- 结果进确认弹窗（名称 · 版本 · 地址，`auth_required` 标需令牌，协议不一致置灰并提示升级服务端）：扫描完成自动弹出，已保存同 ID 的项预选中；选中直接切到“连接到 xxx？”确认态，确认即按原连接流程验证令牌后保存（需令牌但令牌栏空时按钮变为“去填写令牌”，关窗后地址已填好）。保存的连接同时记录 `server_id`，下次扫描到同 ID 不同地址时提示“已保存的服务器现位于 xxx”。

发现使用客户端 HTTP 探测，不依赖服务端 UDP 广播；Docker 必须映射对应 TCP 端口，并保证电视能访问宿主机地址。自定义端口不改变 /24 扫描范围，也不能解决跨网段或模拟器 NAT 下的路径不可达；已知可达地址时可直接手填连接，无需先被扫描发现。`client-info` 本就未鉴权，新增字段只暴露存在性；连接仍需用户确认与令牌。

客户端实现位于 `data/ServerDiscovery.kt`、`data/DiscoveryScan.kt`、`ui/TvApp.kt` 的 `ConnectionScreen` 和 `data/ConnectionStore.kt`。服务端见 `app/routers/stream/media.py` 和 `app/store/settings.py`。回归覆盖 `ServerDiscoveryTest`、`DiscoveryScanTest`、`test_discovery_server.py` 和 `test_android_tv_playback.py`。

### 播放能力声明

以下 POST 请求显式传 `client: "android_tv"` 和 `caps`：

- `/api/stream/versions`：根据候选版本及设备能力排序。
- `/api/stream/{id}/decide`：选择 `direct|remux|audio_transcode|video_transcode` 或 `blocked`。
- `/api/stream/{id}/sessions`：创建 HLS 客户端会话。
- `/api/stream/prewarm`：可选预缓存接口，使用同一能力和产物规则。

旧客户端不传 `client` 时仍按 `web` 处理。不能用浏览器 `mse` 或 `native_hls` 冒充 Android 原生播放器能力。

| `caps` 字段 | 语义 |
| --- | --- |
| `video` / `audio` | 设备实际解码器能力，按已有编码名称记录严格布尔值 |
| `probes` | 服务端 `vcaps` 与各音轨 `caps` 的具体候选格式检测结果 |
| `containers` | 原生媒体解析器支持的容器，如 `mp4`、`mkv`、`webm` |
| `hls` | 原生播放器能否处理 HLS |
| `hls_audio` | HLS 封装允许复制的音频编码；必须同时有设备解码能力 |
| `audio_track_selection` | 原文件播放中能否切换音轨 |
| `hdr_formats` | 明确支持的 HDR 格式列表，不能由品牌、`native_hls` 或普通 HEVC 能力推断 |
| `subtitles.webvtt` | 兼容文本字幕能力 |
| `subtitles.ass` | 原生 libass 的 ASS/SSA 字幕渲染能力 |

APK 通过 Media3/MediaCodec 查询解码器，再按片源的宽、高、帧率、profile/level、声道数和采样率补充检测。通用 H.264/AAC 能力代表可接受的服务器输出；高规格源格式不支持时，不能连带关闭较低规格的输出能力。

当前 APK 的 HLS 音频复制保守仅声明 AAC/MP3；源文件能解 DTS 或 Dolby 不意味着它们可以安全复制进 HLS。HDR10/HLG 结合解码器与显示能力声明。

Dolby Vision 首期只检测 HEVC 10 bit、无兼容基底的单层 P5。APK 按当前片源宽高、帧率和杜比 level 查询 `video/dolby-vision` 硬件解码器，并同时核对显示器的 Dolby Vision 能力；通过后才在本片 `hdr_formats` 中上报 `dolby_vision`，不能用普通 HEVC Main10 能力代替。旧服务端未提供 `dv_level` 时，按实际像素率和宽度推导预检所需 level；实际封装中的 profile、level 和轨道支持状态仍由 Media3 再次检查。P7 等其他杜比格式不随此检测放宽。

P5 只允许保留原视频的直放、重封装或仅音频转码。降低视频分辨率、图片字幕烧录或解码能力不足时，服务端阻止普通视频转码；新版 APK 连接旧服务端时也会在创建会话前拒绝这类计划。实际提取的轨道若不再是可解的 P5 Dolby Vision 格式，APK 停止并提示选择兼容版本。使用自动／原画画质和本机显示的文本或 PGS 字幕可避免主动要求视频重编码；“兼容播放”不提供 P5 到 SDR 的转换。此行为沿用协议 1 和既有能力字段，无需数据库迁移，真机颜色和播放体验仍需验证。

fMP4 master 的 `CODECS` 必须包含整个音频组的实际输出编码并集，不能只写默认音轨；Media3 会据此解析其他 rendition。无法复制的音轨以输出 AAC 描述。

## 播放请求与时间轴

### 媒体类型与资源地址

播放、进度等接口均需带真实 `kind: movie|episode|extra`；三种 ID 空间相互独立，不能只根据整数 ID 判断归属。源文件/海报/字幕地址使用服务器返回值并按当前连接解析，不能将 NAS 路径当成电视本地路径。

海报字段 `poster_path`、`show_poster`、`cover`、`season_poster` 可能带 `posters/` 前缀或只有相对路径。统一去掉开头 `/` 和已有的 `posters/`，再拼接 `/posters/`；`tv/123.jpg` 与 `posters/tv/123.jpg` 均请求 `/posters/tv/123.jpg`。保留子目录、旧文件名和连接的部署前缀，不推断新文件名；空路径显示占位。

### 创建会话

HLS 创建请求示意（`caps` 必须来自当前设备检测）：

```json
{
  "client": "android_tv",
  "kind": "episode",
  "quality": "auto",
  "audio": 0,
  "sub": null,
  "start": 450,
  "caps": {}
}
```

请求字段：

- `caps` 必须来自当前设备检测，示例空值仅用于说明字段，不代表具备可播放能力。
- `start` 是源视频秒数，必须有限且非负。
- `quality` 为 `auto|source|1080p|720p`。
- `audio` / `sub` 是媒体接口返回列表中的索引。

`ff_index` 是 FFmpeg 流序号，不能与 Media3 的 `Format.id` 直接比较（例如 MKV 使用容器 TrackNumber）。APK 对直连按音轨顺序与数量对应；不确定或无法解码时改走 HLS。fMP4 优先按服务端 `NAME=audioN` 选 rendition，TS 单轨模式切换时新建会话。

`decide` 返回 `direct_url` 时，原文件由 Media3 播放且源时间从 0 开始。HLS 返回 `session_id`、`playlist_url`、`method`、`plan`、`subtitle_mode`、`media_start`、`initial_time`、`complete` 和 `caps_hash`。

### 起播与源时间

| 时间字段 | 单位与用途 |
| --- | --- |
| `start` | 源视频秒数，请求的续播/跳转位置 |
| `media_start` | HLS 片内 0 对应的源秒数；copy 可落在更早的关键帧 |
| `initial_time` | HLS 片内起播秒数，传给 Media3 时乘以 1000 |
| 源播放位置 | `media_start + player.currentPosition / 1000`，用于进度、字幕和界面 |

例如从 450 秒续播：复用完整缓存时为 `media_start=0, initial_time=450`；产物从 445 秒开始时可为 `media_start=445, initial_time=5`。

### HLS 跳转与定位

完整缓存可直接在片内定位。未覆盖目标的进行中 HLS 跳转须创建新会话；不能把目标源时间直接写入局部 HLS 进度。播放器关闭旧的本机会话，再创建新请求，不影响其他设备。

进行中的 HLS 清单持续增长，但内容仍是点播。Media3 的占位时间轴可能把初始 0 替换为直播默认位置；APK 先暂停准备，真实时间轴到达后，仅对当前请求执行一次 `seekTo(initial_time × 1000)` 再按用户意图播放。后续清单更新不能重复归零。回归必须包含真实服务端尚未转完的清单，静态 VOD 无法覆盖此问题。

进度预览是可选能力：APK 只读 `GET /api/stream/{id}/previews?kind=...` 返回的拼图清单，并从同源 `pages` 读取图片；服务端时间戳为源视频秒数。服务端启用自动生成后，可在扫描新片后加入闲时队列，按所设时段生成，APK 不需新增请求。用户在播放设置中明确选择手动生成时才发 `POST`，生成中的部分页可显示，目标页缺失时不沿用旧图。旧服务端返回 404 时隐藏生成入口，跳转本身不依赖预览接口。

网页维护端确认片尾损坏后，清单仍为 `state=ready`，另含 `completion=known_tail_missing`、`available_count`、排他的 `coverage_end` 与 `warning`。原 `duration/count` 保持不变；APK 在目标时间达到覆盖截止点或采样索引达到实际帧数时返回无图，并显示片尾缺少预览的提示，播放与跳转仍使用原片时长。覆盖声明缺失字段或数值非法时不采用该清单；旧服务端未提供这些可选字段时保持原行为。服务端只接纳完整图片页，旧 APK 也会因未覆盖页不存在而停止显示图片。

清单中的 `width`、`height` 表示单格图片像素，裁剪坐标按该尺寸计算，不能视为 dp。预览框保持 240×135 dp，新服务端的 480×270 像素单格可覆盖 2 倍屏幕密度；旧版 160×90 像素清单仍可读取。拼图解码保留原始像素尺寸，显示时再缩放到预览框；图片缓存按解码后的字节数计量，上限 32 MiB，可容纳两张 2400×1350 像素的 5×5 ARGB 拼图。

电视浏览页每 15 分钟读取可选的 `GET /api/data-usage`。仅当 `over_limit=true` 时提示用户到网页系统维护清理；旧服务端返回 404 或暂时离线时隐藏提醒，不影响浏览和播放。该附加接口不改变播放协议版本。

## 会话、预缓存与资源限制

### 独立会话与共享任务

每次成功的 `POST sessions` 都返回新的客户端 `session_id`。服务器内部按 `(kind, id, 完整产物键)` 原子共享 FFmpeg 任务：产物键包括源路径/size/mtime、封装、实际音频策略、视频输出、烧录字幕及精确起点；输出目录含该键 SHA-256。改变只影响客户端显示的文本字幕或同一 fMP4 音轨选择，不应重新生成相同产物。

### 保活与释放

`POST /api/stream/sessions/{sid}/ping` 保活；读取 playlist / 分片也认领并刷新会话。APK 播放期间定期保活。

`DELETE /api/stream/sessions/{sid}` 仅释放该 sid；只有最后持有者离开才终止仍在运行的 FFmpeg。预缓存是独立持有者，关闭电视不会取消仍在进行的预缓存任务。

### 并发与清理

`MAX_TRANSCODES` 限制完整进程生命周期，默认 2；同产物加入已有任务不再占一个名额。创建新产物满额返回 429，不抢占别的设备。预缓存任务在异步作业状态中报告资源不足。客户端显示服务器繁忙并允许重试/返回，不无限重试或自动关闭其他会话。

尚未取流的会话由服务器短期回收兜底；已有 sid 的过期响应由客户端主动 DELETE。启动中、活动任务及被使用的缓存目录不被 TTL/手动缓存清理删除，停服回收 FFmpeg。

## 字幕、进度与生命周期

### 字幕时间轴

媒体接口合并内嵌与外挂字幕。普通文本使用 `/api/stream/{id}/sub/{idx}.vtt?kind=...`，APK 解析 WebVTT 并在源时间上显示，支持字号和延迟。声明 `subtitles.ass=true` 时，支持此能力的服务端为 ASS/SSA 返回 `subtitle_mode=ass_client`；APK 下载 `/api/stream/{id}/sub/{idx}.ass?kind=...` 和 `/api/stream/{id}/fonts?kind=...` 列出的字体，由独立于 Media3 的原生 libass 图层渲染。字体文件使用清单返回的 URL，沿用服务器地址解析与认证范围，不自行拼接 NAS 路径；旧清单的附件 URL 缺少 `kind` 时，APK 补上当前媒体类型。

ASS 图层按视频 contain 后的实际画面区定位，使用原字幕的字体、样式、排版和动画；控件显示不改变字幕位置。字号“小／中／大”对普通文字应用 0.8／1／1.2 的字体缩放，默认“中”保持原字号；固定定位样式仍保留脚本尺寸。字体清单为空时使用系统字体；原字体不可用时可能出现字体替代，维护者可在服务端数据目录 `fonts/` 投放有权使用的字体。原生字体库扫描 `/system/fonts/` 和 `/product/fonts/`，不由 APK 批量复制系统字体。

服务端列出的字体下载失败、字体资源超限、字幕加载、初始化或渲染失败时，当前轨道回退到同轨 WebVTT 并提示，兼容文本会丢失原 ASS 样式。字体清单先按解析后的 URL 去重，再允许下载最多 128 个独立字体；多字幕轨共用同一字体时只下载、注册一次。单字体上限 32 MiB，总量上限 64 MiB；这些限制只影响客户端字体读取，不修改服务器文件。失败提示及 `JzPlayback` 日志标明字幕文件、字体清单、下载、注册或解析阶段，资源超限时说明对应限额。重新选择 ASS 轨道可以再次尝试渲染；客户端渲染字幕切换不重开音视频会话。

协议仍为 1。旧 APK 仅声明 `subtitles.webvtt`，新版服务端继续返回 WebVTT；旧服务端也可能为新版 APK 返回 WebVTT，需要升级服务端才能启用 ASS 图层。文本切轨时 APK 重新查询播放决定，按服务端返回的 `subtitle_mode` 选择 ASS 或 WebVTT。

电视手动点播可选择默认或手选的 PGS 轨道。APK 在 `decide` 和 `sessions` 中都发送 `sub=null`，避免已有服务端将图片字幕烧录进视频。直放与 HLS 都通过 `/api/stream/{id}/sub/{idx}.sup?kind=...` 获取所选轨道，`idx` 取合并清单序号。APK 将最多 128 MiB 的 SUP 流式写入应用缓存，按 90 kHz 时间戳索引字幕，按需解码当前画面并缩放到视频区域。切轨或退出会取消读取并清理临时文件。

PGS 加载失败时保持视频播放，可重新选轨。非 P5 片源还可手动选择服务器烧录。此时 APK 才向服务端提交 PGS 索引。旧 APK、VobSub 等其他图片字幕仍沿用 `subtitle_mode=burn`。进入或退出烧录需要重新准备播放。手机请求电视播放的图片字幕规则见[手机请求电视 App 播放](#手机请求电视-app-播放)。

内嵌图片字幕的 `sub_ff_index` 是源文件绝对流号，服务端 overlay 使用 `[0:<ff_index>]`，不能当成字幕类型内序号 `[0:s:<ff_index>]`。外挂图片字幕仍使用第二输入的 `[1:s:0]`。

WebVTT、ASS 和本机 PGS 的内部字幕时间统一为 `cueSourceTime = media_start + player.currentPosition / 1000 + subtitleDelay`；界面显示的“延迟”符号与内部偏移相反。`media_start` 只换算一次，不能在源播放位置上再次叠加，否则续播后会错位。无字幕和烧录字幕不重复绘制客户端图层。

### 进度与完成

`GET/POST/DELETE /api/stream/progress?version_id=...&kind=...` 复用网页进度；POST 的 `position`、`duration` 是源秒数。全家共享且最后保存为准。

本节描述本地媒体；在线点播的设备隔离与写入顺序见[在线点播与设备状态](#在线点播与设备状态)。

客户端区分“标为已看”的进度阈值和 Media3 的真正结束事件；下一集只由真正结束触发，并复用服务端 `/next` 的选集结果。

完成阈值为观看达到 95%，或观看达到 80% 且剩余不超过 300 秒；短片不能仅因总时长不足 300 秒而算看完。服务端 `playback_completion.py`、网页 `progress.js` 与 APK `PlaybackModels.kt` 必须保持一致。旧服务器仍可连接，但旧的继续观看/下一集判定需升级服务端才会修复，无需重扫。

### 连续播放与用户意图

APK 将用户的播放 / 暂停意图与播放器缓冲状态分开，跳转、换画质及初始 HLS 定位后保留意图。

连续播放只在本次观看会话传递倍速、音轨与字幕偏好；按语言、名称及轨道属性匹配下一集，不复用文件内序号，无匹配时提示回退。已关闭字幕保持关闭。打开设置暂缓结束倒计时，单次取消不修改长期自动连播开关。

`/api/tv/episodes/{id}/next` 可额外返回 `exists` 与 `missing`，仅反映服务端已知状态，不新增远程探盘；旧客户端可忽略。APK 遇到明确离线的下一集不自动开流，提示返回选集。字段缺失时兼容旧响应，由实际播放请求处理失败。

### 请求超时与退出清理

| 请求类型 | 读取超时 | 总超时 |
| --- | --- | --- |
| 普通 API、图片 | 15 秒 | 20 秒 |
| 媒体探测、decide/sessions、文本字幕与字体 | 150 秒 | 180 秒 |
| PGS 提取与下载 | 210 秒 | 300 秒 |

所有请求继续遵循页面或播放请求取消，不将普通浏览超时套用到首次转码准备。

退出、Home、待机或 Activity 停止时，客户端停止播放、释放 Media3/媒体会话、取消过期读取、保存最终进度并释放本机 HLS sid。更新画质/切片源以请求代际判定晚响应；不能在用户退出后继续起播。进度写入失败会记录，但不阻止本机停止声音。

## 在线点播与设备状态

`OnlineApi` 使用既有 `JzApi` 的服务器地址、`X-Api-Token`、`X-Viewing-Client: tv` 与 `X-Viewing-Session`。JSON 与媒体请求仅发往当前服务器 origin 和部署前缀，拒绝跨 origin／路径范围的凭据转发与重定向。来源 API、媒体出站路由及允许主机仍由服务端独立策略控制，电视不接受上游 URL、NAS 路径或代理凭据。

创建播放会话时，客户端只提交 `OnlineIdentity(source_id,item_id,kind,episode_id?,line_id?)`；在线 ID 不属于本地媒体的整数 ID 空间。播放描述必须是当前精确身份、同源 `/api/online/sessions/{session_id}/media`、`processing:passthrough`、`transport:mp4|hls` 与 `time_offset_seconds:0`，不接受新增处理方式或任意 URL。MP4 数据源串联不超过 8 MiB 的 Range 读取，区分单个区间完成与整片结束，校验范围及完整文件长度，支持定位后继续读取；HLS 仅加载网关返回的清单及当前会话资源。两条路径都由电视 Media3 解码，不调用本地 `/api/stream` 转码、预览、ASS 提取或字幕烧录入口。

| API 范围 | 电视用途 |
|---|---|
| `/api/online/catalog/{sources,browse,search,detail}` | 来源选择、目录／分类／年份浏览、显式单源查询、精确线路／分集刷新 |
| `/api/online/catalog/search-sessions` 及会话读取、`more` 接口 | 按需收集搜索结果，在已提交关键词下组合筛选分类和年份 |
| `/api/online/catalog/artwork/{source_id}/{token}` | 读取服务端发放的同源海报，不直接连接上游图片地址 |
| `/api/online/sessions` | 为本机稳定身份创建、释放独立播放会话 |
| `/api/online/state/library` 与 `/api/online/state/items/{item_id}` | 收藏、历史、继续观看及所选身份进度 |
| `/api/online/state/progress/claim` 与 `/api/online/state/progress` | 绑定已归属会话的写入资格与有序保存 |
| `/api/online/catalog/health` | 当前配置最近的 API／媒体实际请求观察；不触发上游探测 |
| `/api/online/sources/{source_id}/host-check` | 在当前内容详情显式检查候选主机，只读取该内容的目录资料 |
| `/api/online/sources/{source_id}/allow-hosts` | 经确认后，按检查指纹向当前来源追加所选精确主机 |

详情出现 `host_not_allowed` 或 `target_host_not_allowed` 时，电视提供“检查媒体主机”。这两个 POST 复用服务器的来源管理接口、写令牌和设备管理授权；保护开启且未解锁时，先完成既有管理验证。检查提交当前内容的 `external_id`，候选涵盖其全部线路、分集和海报地址，不解析候选 DNS、不访问候选主机，也不展开 HLS 或重定向。字段与服务端限制由[在线来源配置 API](../../docs/developer/api.md#在线来源配置)维护。

电视按候选主机提供可用遥控器逐项切换的多选列表，默认全选，只有“确认添加”才提交 `hosts` 与 `expected_fingerprint`；确认前返回或取消不写配置。追加作用于当前服务的整个来源，保留已有主机和其它配置，发生变更后由服务端撤销该来源已有会话。`409 online_source_changed` 要求重新检查，不沿用旧指纹保存；保存成功但详情刷新失败时保留已保存状态，只重载详情，不重复追加。接口返回 `404` 时提示通过网页配置或升级服务端。连接、观看身份或当前详情变化后，旧检查和保存响应不能覆盖新页面。

目录能力由 `/api/online/catalog/sources` 中每个来源的 `capabilities.browse` 显式声明，不从 `online_vod` 或版本号推断。支持时进入在线页面或切换来源自动请求 `/api/online/catalog/browse`，参数为 `source_id`、`page`、`category_id` 与可选 `year`；目录浏览仅在 `capabilities.browse=true` 且 `capabilities.year_filter=true` 时显示年份选项。年份由上游执行，可与分类组合；当前服务端为已核对的暴风接口及量子主站 JSON HTTPS 接口 `https://cj.lziapi.com/api.php/provide/vod/` 声明年份能力，未声明能力的来源不提交年份请求，不能按来源名称或其它量子域名推断支持。

响应中的 `categories` 使用来源返回的 `id/name/parent_id`，电视不自行生成分类。无关键词的目录浏览中，父类“综合条目”仍请求父类自身 ID，不声称聚合子类。

搜索内组合筛选由来源的 `capabilities.search_filters` 显式声明，缺省为 `false`，不从版本号、目录能力或年份能力推断。开放后，电视创建搜索会话，读取已收集结果；选择大类时提交包含全部后代的范围，具体细类按精确分类处理。分类、年份与已提交关键词同时生效，清除单项只取消该条件；编辑未提交的输入不改变当前结果。旧服务端或未开放的来源继续使用仅含来源、关键词和页码的 `/search`，隐藏搜索内筛选，选择“浏览”可回到目录。仅开放样例允许在不支持目录浏览时空词查询。

搜索会话首次只读一页上游资料，电视展示前 20 条；切换筛选先读内存，不足时只启动一次有界补充。主动“加载更多”或“继续检索”才推进下一批，进行中的补充可用独立 GET 观察进度。`partial` 或 `loading` 的已找到数量不是最终总数，只有完整读取后才显示总数或无匹配内容。创建和补充 POST 不自动复试连接；离开、换词或换来源取消当前请求，晚响应受请求代际约束。会话读取或补充返回 `410` 时，同一次用户操作最多重建一次，保留词、分类和年份，清除旧代结果前缀；再次失败交由用户重试。接口字段、状态和服务端预算统一见[在线目录 API](../../docs/developer/api.md#在线目录)。

在线遥控键盘在电视本机使用随包词库将拼音转换为用户选择的汉字；不发送输入过程，也不构建来源片名索引。候选由读音映射生成，排序不代表词频，片名可能需要逐字输入。选择“搜索”才把已确认的文本提交当前来源，英文／数字和系统输入法仍可用；来源是否匹配中文词由来源决定。

来源目录和详情海报只接受空路径或属于当前来源的 `/api/online/catalog/artwork/{source_id}/{token}`。沿用服务器部署前缀与电视观看鉴权，不接收外部 URL；图片在电视端有界解码和缓存，失败显示标题占位，不阻止进入详情。目录翻页、普通搜索翻页及渐进搜索追加均沿用已提交的条件，不受尚未确认的输入影响；切换来源或观看身份取消旧请求，过期响应不能替换当前内容。可播放选集按钮以完整在线身份绑定播放和断点；自适应分页、跳集及倒序仅改变展示，不重写来源次序或下一集判断。定位上次观看仅定位匹配身份，不自动播放。

显式播放前读取精确选中身份的断点，记录读取失败仍可从零播放；权限拒绝停止。首帧前完成有界 writer claim，首帧后才保存历史；记账失败不触发媒体转码。所有写入冻结发起读取时的 `X-Online-State-Scope`，`writer_revision/seq` 防止旧页面覆盖新播放；冲突后不重新抢写。清历史递增状态 epoch，使本设备、同模式的旧 writer 失效，未来明确重新播放才申请新资格。有效新序号保存滚动延长两小时空闲期限，重复包不续期。字段和上限由[服务端状态 API](../../docs/developer/api.md#在线收藏与进度)维护。

在线收藏、历史和续播属于观看 token 的本电视身份，普通／隐私分别保存，不是账户级网页／电视同步；来源停用仍保留记录并允许清理。页面的目录条件、查询、结果、详情、线路和焦点仅驻留当前连接／观看身份的内存，退出页面取消旧请求；详情返回或关闭播放器后可恢复原条目和滚动位置。模式、generation、连接或授权变化清除旧内容与播放，儿童模式隐藏入口并拒绝直达。

自动连播只持久化本电视、服务器与模式下的布尔偏好，默认关闭；只有当前 Media3 的真实结束事件可触发同来源、条目、线路目录刷新；本地缓存连播改读保存的资料快照。紧邻下一集不支持时停止，不跨源、跨线、跳集或按已看比例提前推进；旧 ended、取消或离开不能打开新会话。会话失效仅按既有精确身份有界重建，首播格式错误不会无限续建；实际编解码能力和声画仍需真机验收。

### 服务器本地缓存

电视通过 `GET /api/online/cache/items?include_storage=false&include_entries=false` 浏览共享缓存。列表按 `kind` 区分电影和剧集，电影统计缓存线路数，剧集统计分集数。`state_counts` 提供下载、排队等状态的任务数。可选的 `active_entry` 只提供一项下载或暂停任务，缺失时仍可显示数量和状态。旧服务端省略 `kind` 时按剧集处理，忽略查询参数时从返回的 `entries` 汇总状态。

海报墙只在可见且有活动任务时每 3 秒更新摘要。进入缓存详情后，电视每 2.5 秒读取当前作品的 `GET /api/online/cache/items/{item_id}/progress`，以完整任务列表替换旧状态，按原始身份匹配分集。任务结束或离开详情后停止更新。旧服务端缺少此路由时，首次无业务错误码的 404 会触发同一作品详情查询。已删除、无权限或观看范围变化时丢弃旧任务，不回退至视频源。

继续观看、历史和收藏中可用的作品优先使用 `cached_poster_path`。该路径必须匹配当前条目的缓存封面地址，缺失或无法加载时再尝试同一来源的 `poster_path`。

选中电影或剧集后，电视通过 `/api/online/cache/items/{item_id}` 读取保存的详情与缓存任务。缓存文件保存在服务器。详情响应顶层提供原始 `external_id`，内部 `detail` 保持目录详情的原字段；封面允许同源 `/api/online/cache/artwork/{item_id}`。搜索打开详情时先查询 `/api/online/cache/lookup?source_id=...&external_id=...`，没有缓存时再读取来源；旧服务端返回 404 时保留原目录流程。

缓存播放仍提交原 `OnlinePlaybackIdentity`，增加请求头 `X-Online-Cache-Only:true`；首次、重试与会话续期都携带，服务端无完整缓存时返回 `409 online_cache_not_ready`，不自动回源。单个来源停用不阻止缓存播放，在线总开关、观看身份和儿童限制保持。缓存连播使用保存的原始顺序，下一集没有 ready 缓存时停止，用户明确选择联网后才请求来源并去掉该请求头。缓存删除及损坏会止播，不能自动重新联网打开。

手动切集与自动连播共用相邻集查找逻辑。缓存播放通过保存的详情定位同线路的相邻项，禁止跳过不支持的分集。目标集独立读取断点并申请进度写入资格。手动切集不依赖连播偏好，也不会将当前集标记为播放完毕。切集取消或已离开播放器后丢弃迟到的结果。

缓存列表、详情、请求和焦点沿用现有连接／观看代际隔离，返回恢复原条目及分集。下载、暂停和删除由网页管理；缓存接口字段及保护边界见[服务端本地缓存 API](../../docs/developer/api.md#在线剧集本地缓存)。

## 电视直播

最低服务端要求为协议 1 且声明 `live_tv`，不依赖 `online_vod`。旧服务端和儿童模式隐藏入口。来源、订阅地址及主机审核只在网页端管理。电视沿用观看会话和同源认证，收藏与最近播放按设备身份和观看模式隔离。

- `GET /api/live/channels` 使用服务端默认的可用列表。电视过滤 `available=false` 的线路和没有可用线路的频道，按号码排序。`PUT /api/live/channels/{id}/favorite` 提交目标收藏状态。
- 直播开启时，电视还会读取可选的 `official_pages`，旧服务端缺少此字段时隐藏官网入口。默认只接受内置的 HTTPS 观看页面。仅当 `custom` 为布尔值 `true` 时，才允许经过客户端校验的自定义 HTTPS 网页，显示域名并等待用户再次确认。交给外部浏览器时不携带 JZMedia 凭据，不创建播放会话。设备没有可用浏览器时保留原播放并提示改用手机或电脑。
- 可选的 `summary` 按线路统计 `ready`、`pending` 和 `failed`。直播已开启、频道表为空且 `pending > 0` 时，电视每 5 秒刷新一次，出现可用频道就起播。没有可用线路时，若有官网入口则优先提供“官网直播”，否则提示到网页检查来源或失败原因。旧服务端缺少统计字段时直接使用频道表。
- 首帧出现后若仍有待检线路，电视每 5 秒更新一次频道表，直到检测结束、读取失败或退出播放。手动刷新和收藏操作优先。刷新不重建当前会话，读取失败时保留原频道表，晚到的响应不能覆盖后续换台或收藏。服务端关闭直播会停止播放。
- `POST /api/live/sessions` 提交频道 ID、画质偏好和可选线路 ID。响应必须属于当前频道与允许的线路，媒体入口限于本服务器的 `/api/live/sessions/{sid}/media`，子资源限于同一会话的 `resources/{rid}`，兼容反向代理前缀并拒绝重定向。
- Media3 按 HLS 滑动窗口默认位置起播。首次出画后向当前会话的 `feedback` 提交 `playing`、起播耗时和已知画面高度。持续缓冲时报告 `stall`，失效时报告 `failed`。直播不申请点播进度写入权。
- 线路可带服务器抽测的 `width`、`fps`、`codec`、`media_kbps`。旧服务端没有这些信息时仍能手动选线。当前播放的尺寸、编码、帧率、档位和丢帧取自本机会话，码率缺失时可用分片大小和节目时长估算。
- Media3 在每次选线时先清除旧的画面尺寸约束。自动档优先选择不超过 1920 × 1080 的轨道，流畅优先档为 1280 × 720，高清优先档不额外限制。没有符合尺寸的轨道时允许选择更高分辨率的可解码轨道。
- 5 秒没有首帧时调用频道的 `probe`。8 秒仍无首帧、连续缓冲 5 秒、30 秒内两次至少 2 秒的缓冲，或播放报错时，若有备线则通过 `exclude_line_ids` 排除失败线路，最多自动换线两次。频道只有一条可用线路时，等待 700 毫秒后仅重连一次。401、403 和 429 不自动恢复。连续稳定播放 60 秒或用户主动换台、重试后重置次数。
- 换台、退后台、关闭、观看身份变化或投屏接管时停止本机解码和声音，取消旧请求并删除对应直播会话。已过期的异步响应不能重新开始播放，另一台设备的会话继续独立运行。

## 手机请求电视 App 播放

`tv_app_handoff` 为协议 1 的可选能力。连接成功且 Activity 在前台时，`TvCastReceiver` 向当前服务器注册稳定安装 UUID，接收 ID 与密钥只保留在内存；每 3 秒轮询心跳，15 秒未收到心跳则服务器移除在线设备。手机明确选中这个 App，再通过统一投屏 API 请求播放；不接管任意未绑定媒体，不扫描或自动选择首台电视。注册／轮询接口与字段见[服务端 API](../../docs/developer/api.md#前台电视-app-接收)。旧服务端缺少能力或返回 404 时，仅接收入口不可用，普通浏览和手动播放继续工作。

初始命令传 `version_id`、真实 `kind`、源时间轴 `position`、零基 `audio` 和服务器字幕索引 `sub`，其中 `sub=-1` 显式关闭。App 根据自身 caps 重新决定 direct／HLS，显式起点不读取旧断点也不调用 DELETE 清除全家共享进度。手机的 HLS sid、NAS 文件路径和观看凭据不能传到电视。服务端同时检查手机与电视的观看权限，电视未解锁时需由用户在电视调整模式。

接收器以命令 ID 去重并重试 ACK，不能重复播放同一命令；执行前检查连接、前台 epoch、session_id 与 `valid_for_seconds` 的单调时钟有效期。退出前台取消轮询、注销、停止本地声音并释放资源，快速 Home 再返回也不能执行旧响应。播放／跳转等动作在本地发起后才 ACK，STOP 必须先同步释放本地播放器再 ACK；首帧、缓冲与实际进度通过后续心跳报告，不能以 ACK 伪装为 PLAYING。

手动点播、关闭播放器或新投屏使原 remote session 失效，旧 STOP／ACK 冲突只能处理其匹配会话，不影响之后的手动播放。服务器取消／替换／过期导致 ACK 409 时，也只释放对应的旧远程播放。远程播放不自动接续下一集，使用 App 正常的进度写入接口记录断点；手机回切前必须获得电视停止确认。

此入口禁止自动图片字幕烧录：决定／会话请求不携带图片字幕索引，仅 direct 原文件且源字幕顺序／数量可准确映射到 Media3 轨道时原生选择图片字幕；无匹配、外挂图片或 HLS 中无该轨道时关闭并提示。WebVTT／ASS 沿用客户端渲染，手机临时字幕不上传。电视手动点播原有图片字幕策略保持独立。

## 修改时核对的位置

Android 文件位于 `app/src/main/java/org/jzmedia/tv/` 下；Python 路径相对仓库根目录。[局域网发现](#局域网发现)的实现与回归见对应小节。

### 握手、地址和认证

- 源码：`data/JzApi.kt`、`app/routers/stream/media.py`。
- 回归：`JzApiTest`、`test_android_tv_playback.py`。

### 原生能力与播放方案

- 源码：`NativeCapabilities.kt`、`app/caps.py`、`app/playback/`。
- 回归：`test_android_tv_playback.py`。

### 时间轴、轨道与退出

- 源码：`PlaybackController.kt`、`PlaybackModels.kt`。
- 回归：Android playback 单测、`test_stream_cache_seek.py`。

### 多端会话与共享任务

- 源码：`app/routers/stream/`。
- 回归：`test_stream_multiclient.py`、`test_stream_sessions.py`。

执行方法与真实后端验证边界见[测试指南](testing.md)。
