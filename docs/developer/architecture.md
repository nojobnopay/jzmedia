# 系统架构

[开发者文档](README.md)

jzmedia 的核心是**单进程 FastAPI 服务**：Vue 网页和独立 Android TV 客户端共用 API，SQLite（WAL / FTS5）保存库、元数据、任务相关持久记录及播放进度，`StorageBackend` 统一读取本地或远程媒体。服务同源托管 Vue 构建结果、海报、`/help/` 帮助站和 `/api`；耗时扫描、整理和预览生成由进程内 `jobkit` 后台任务推进。

接手网页播放时，先看清两个阶段：**浏览器发起请求，服务端 `playback.plan` 决定怎么播；播放器再按返回的 URL 取媒体。** `direct` 通过支持 HTTP Range 的 blob 接口原样直放；需要处理的片源由播放会话组织 FFmpeg，通常以 HLS 返回播放器。调用 FFmpeg 可能只换封装或只转音频，具体区别见下方[播放计划表](#网页播放)。

## 播放总览

### 控制流：谁决定怎么播

虚线表示控制流，只传能力、选择、播放计划和 URL。浏览器的 `caps.js` 提供实测能力；FastAPI stream 路由从 `store` 查询片源，经 `StorageBackend` 取得可读源，并按需用 `media.py` / ffprobe 探测，结果缓存到 `media_info`。最终由服务端 `app/playback/plan.py` 的 `plan` 综合片源、能力、画质、音轨和字幕选择作出决策。

```mermaid
flowchart TD
  B[浏览器 Vue / caps.js]
  A[FastAPI stream 路由]
  P[playback.plan 服务端决策]
  B -.->|POST decide：能力与播放选择| A
  A -.->|片源探测结果与客户端能力| P
  P -.->|返回方案与 URL，经路由回浏览器| B
```

### 媒体流：片源怎样到播放器

实线按媒体交付方向画出字节流。播放器收到 `direct` 后请求 blob URL；其他可播放方案先由浏览器 `POST /api/stream/{id}/sessions` 创建会话，服务端重新核对计划并创建或复用 FFmpeg 任务，再返回会话 URL。**会话负责组织处理和取流，FFmpeg 不直接向浏览器推流。**

```mermaid
flowchart TD
  S[StorageBackend 读取片源]
  D[blob / media_response]
  F[FFmpeg 按计划处理媒体]
  C[数据目录：HLS 列表与分片]
  H[FastAPI 会话媒体路由]
  V[浏览器 video 播放器]
  S -->|direct| D
  D -->|HTTP Range 原文件字节| V
  S -->|会话提供可读输入| F
  F --> C
  C --> H
  H -->|HLS 经 hls.js 或原生 HLS| V
```

本地与挂载片源可直接提供文件路径；SMB 直读经服务端内部 Range 代理供 ffprobe / FFmpeg 读取，浏览器通过同源媒体接口取流。图中展示常规 HLS 路径；部分浏览器的 MP4 兼容计划由同一会话输出完整短片，再经会话媒体接口以 Range 提供，详见[浏览器检测与兼容回退](playback.md#浏览器检测与兼容回退)。

这两张图聚焦媒体库片源播放；独立在线来源的透传路径见下文。扫描、整理及预览任务另走[扫描与维护任务](#扫描与维护任务)，不会作为每次播放的必经阶段。

## 请求路径

### 浏览页面

端到端以一次海报墙访问为例：浏览器 `GET /` 拿到 SPA → `GET /api/movies?media_library=2` 读库 → `store` 查询 → JSON 返回影片列表 → 图片走 `/posters/...` 静态。关键词搜索使用搜索接口，继续观看另取最近播放接口。详情、人物、合集同理，只是换路由与查询；筛选条件在 SQL 层按“维度内 OR、维度间 AND”拼装（标签多选除外）。

### 扫描与维护任务

扫描入库另走后台：`POST /api/jobs/scan` 建任务后返回 `job_id`，`scanner` 线程经 `StorageBackend.iter_tree` 遍历 → 分类/匹配/持久化 → `scan_state` 记增量；前端轮询 `GET /api/jobs/scan` 或具体 job ID 看进度。目录整理先预览再确认；重建 NFO 与缩略图按各自任务接口显式启动，不能假定每个任务都带相同的预览协议。取消是协作式，已经完成的操作保留。

剧集通过 `tv_ingest` 统一衔接上传、扫描和详情的资料补缺与整理建议，待办和预览快照持久保存；文件发现对账与物理整理分开，确认时重新核对展示过的动作。缩略图立即批量生成另有持久盘点状态，先以 HTTP 202 返回，再由后台盘点并提交到持久影片队列，最后由单个执行器抽帧。两类任务的恢复边界不同，分别见[剧集入库检查](api.md#统一剧集入库检查)与[预览队列和批次](api.md#队列与批次)。

### 网页播放

1. `PlayerModal.vue` 调用 `caps.js` 检测格式/显示能力，经 `POST /api/stream/{id}/decide` 上报能力和播放选择；必要时按返回的片源编码实测后再次决策。
2. `app/routers/stream/media.py` 解析电影、集或花絮片源并取得探测结果，调用 `playback.plan` 返回下表中的方案；无法安全播放时返回 `blocked` 并提示原因。
3. `direct` 使用返回的 `direct_url`，复用电影、剧集或花絮 blob 接口及 `app/routers/blob.py` 的 `media_response`。其他可播放方案通过 `app/routers/stream/session.py` 建会话，取得 `playlist_url`（HLS）或兼容路径的 `media_url`（MP4）。
4. 页面状态与进度仍通过 API 写库；播放缓存、缩略图属于服务数据目录，可重新生成。播放会话与扫描等 `jobkit` 维护任务分别管理。

| 服务端计划 | 媒体处理 |
|---|---|
| `direct` | 原文件通过 HTTP Range 直放，不调用 FFmpeg |
| `remux` | FFmpeg 换封装，视频 copy，所选音轨可 copy |
| `audio_transcode` | 视频 copy，仅音频转码 |
| `video_transcode` | 视频重编码，音频按需 copy 或转码；字幕烧录也需重编视频 |

后面三种方案通常交付 HLS。`copy` 表示保留该轨的编码数据。多音轨 fMP4 HLS 会逐轨决定音频处理方式，`remux` 会话的其他音轨也可能转成 AAC。计划、字幕和会话时间轴的细节见[播放核心设计](playback.md#从能力到播放计划)。

在线播放使用独立来源、内容身份和设备会话；服务端解析地址并透传受限媒体字节，播放设备负责解码。该路径不读取 NAS 片源，也不调用本地转码、字幕烧录或缩略图生成，见[在线播放描述](playback.md#在线播放描述)。

### 电视播放

Android TV 先通过 `/api/stream/client-info` 握手，再显式上传 `client=android_tv` 及设备能力，使用同一播放计划、进度和媒体存储。直放时客户端使用 `direct_url`。需要 HLS 时，客户端创建播放会话并取得独立的 `sid`。相同片源和输出计划可共享一个 FFmpeg 任务，释放某个 `sid` 只解除对应会话的持有关系。APK 日常可独立构建，发行与 Docker 镜像共用版本及源码提交，见[统一发布](releasing.md)；客户端协议见仓库 `android-tv/docs/protocol.md`。

## 启动与退出

`app/main.py` 在 lifespan 中创建目录、执行迁移、迁移旧海报目录、探测转码后端、启动远程挂载看门狗，并在退出时清理预览任务、播放会话和挂载。模块导入不应触发文件操作。外部接口通过各 router 注册；生产构建的 `frontend/dist` 挂载为 SPA。

`jobkit`、活动 HLS session、转码后端探测缓存和部分锁都在进程内，因此**必须单 worker**。加多个 `uvicorn --workers` 会让请求命中不同进程，出现查不到会话或任务的现象。若未来改成多实例，需先重设计任务、缓存锁及会话状态共享，不是只修改部署参数。

## 读写边界

- `app/config.py` 读取环境变量；部分键由 SQLite 中非空设置覆盖。Docker Compose 的宿主媒体路径只用于挂载，业务代码使用 `settings.media_root`、`settings.data_dir` 和库表路径。
- `store` 负责持久资料和版本迁移，不在路由里散写 SQL。路径操作走 `storage` 与 `library_paths`，保护视频库边界。
- 写 API 可选令牌鉴权，网页播放器的 POST 决策、会话和进度请求也需要令牌。GET、海报与媒体直链不受写令牌保护，但观看模式独立限制可见内容，管理读取也可能要求保护密码解锁；三者的区别见[认证和安全边界](api.md#认证和安全边界)。当前仍是家庭可信网络中的设备级保护，没有多用户登录与完整权限系统。
- 日志经 `app/log.py`，新失败路径要记录上下文，不能静默吞异常。

部署视角见 [安装教程](../getting-started/deployment.md)；改代码前从 [模块划分](modules.md) 找归属。
