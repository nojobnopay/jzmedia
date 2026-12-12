# 仓库维护工具

以下命令均从仓库根目录执行。Python 工具使用 `.venv/bin/python scripts/文件名.py`，Node 工具使用 `node scripts/文件名.mjs`。

安装与常规检查见[开发指南](../docs/developer/development.md)，帮助站工具另见[文档维护](../docs/developer/documentation.md)。

## 构建与检查

| 工具 | 用途与输出 |
| --- | --- |
| [release.py](release.py) | 同步统一版本，`check` 校验版本与修改摘要；`notes` 预览摘要，`notes --draft` 从 Git 提交生成待审阅草稿。从同一提交检查并构建 Docker 镜像和 APK；`build --validate-only` 不要求版本说明、不更新发行标签。见[统一发布](../docs/developer/releasing.md)。 |
| [github_release.py](github_release.py) | Actions 的 `preflight/package/publish` 入口：检查标签身份和版本说明、打包九个附件、核验并发布 GHCR 和 GitHub Release；Release 摘要取自同提交的 `CHANGELOG.md`。 |
| [github_pages.py](github_pages.py) | 在线帮助的 `select/verify-source/check-current` 身份检查：核对最新正式发行、源码与部署时状态；流程见[在线帮助发布](../docs/developer/releasing.md#online-help)。 |
| [github_signing.py](github_signing.py) | 从 Actions Secret 恢复既有 Debug 密钥并按证书 Variable 核验；配置见[云端签名](../docs/developer/releasing.md#cloud-signing)。 |
| [check_python.py](check_python.py) | 严格运行 Python 静态检查，仅保留固定导出门面与同名重导出例外。 |
| [build_frontend.py](build_frontend.py) | 按输入摘要构建 `frontend/dist/`；由 `start.sh` 调用，包含删除检测。 |
| [build_docs.py](build_docs.py) | 按输入摘要构建 `docs/.vitepress/dist/`；由 `start.sh` 调用，排除私有资料、路线图和历史报告。 |
| [build_design.py](build_design.py) | 从 `design/` 母版生成跨端资产、令牌、用途清单及文档演示图片目录；调用 [design_doc_storyboards.py](design_doc_storyboards.py) 生成帮助站分镜与插图清单。`--check` 只校验，品牌位图使用 `--render-brand`。详见[设计资产](../design/README.md)。 |
| [check_docs_links.py](check_docs_links.py) | 检查仓库 Markdown 的本地链接、锚点和代码围栏。 |

链接检查默认跳过依赖、构建产物、运行数据和私有目录；`--root docs` 可限定范围。帮助站渲染结果另用 `npm --prefix docs run check`。

## 隔离冒烟与界面审查

这些工具创建临时数据或使用模拟 API；常规运行不需要启动项目的真实服务。浏览器工具使用 `docs/` 的 Playwright 和 `frontend/` 的 Vue/Vite 依赖。

| 工具 | 验证内容 |
| --- | --- |
| [smoke_api.py](smoke_api.py) | 临时后端的扫描、整理、恢复、合集、设置和鉴权等 API；[_smoke_app.py](_smoke_app.py) 是其内部启动器。 |
| [smoke_multi_library.py](smoke_multi_library.py) | 临时双库的扫描、搜索、版本隔离，以及删库保留文件。 |
| [smoke_metadata_offline.py](smoke_metadata_offline.py) | 本地索引、NFO 回放、离线搜索和合成 IMDb 数据导入。 |
| [smoke_settings_ui.mjs](smoke_settings_ui.mjs) | 应用数据总预算与缓存分配、设置草稿离开保护、扫描整理工具栏、文件操作与预览、合成片源播放及 ASS 全屏合成。 |
| [smoke_casting.mjs](smoke_casting.mjs) | 合成电影/分集、真实手机播放器、隔离后端与模拟 DLNA 接收端；需要项目 `.venv` 和已安装的 FFmpeg/FFprobe，不搜索真实设备。 |
| [smoke_ai_ui.mjs](smoke_ai_ui.mjs) | 智能设置、搜索和匹配，模型及 API 均为模拟。 |
| [smoke_assistant_player_diagnosis.mjs](smoke_assistant_player_diagnosis.mjs) | 小映在线播放故障诊断、临时直连比对与确认复测。 |
| [smoke_assistant_source_migration.mjs](smoke_assistant_source_migration.mjs) | 小映在线视频源换址预览、镜像沿用与换片库流程。 |
| [smoke_live_ui.mjs](smoke_live_ui.mjs) | 网页直播与来源管理，使用隔离 API 和媒体事件。先运行 `npm --prefix frontend run build`，再运行 `node scripts/smoke_live_ui.mjs`。 |
| [smoke_live_playback.mjs](smoke_live_playback.mjs) | 构建网页后运行 `node scripts/smoke_live_playback.mjs`。用 FFmpeg、临时目录和回环端口验证 HLS 解码、双窗口观看、故障切线与释放。加 `--adaptive` 可测 1080p 与 360p 间的限速降档和恢复。报告分别在 `output/playwright/live-playback/` 和 `output/playwright/live-adaptive/`。 |
| [smoke_online_ui.mjs](smoke_online_ui.mjs) | 在线视频源配置、浏览、详情、长剧选集、记录与主机授权界面；`--capture-docs` 更新教程图。 |
| [smoke_online_catalog.mjs](smoke_online_catalog.mjs) | 隔离 MacCMS 目录、详情、播放、海报、来源恢复与主机确认，按 `--case` 选择场景。[场景说明](../docs/developer/playback.md#在线播放描述) |
| [smoke_online_search.mjs](smoke_online_search.mjs) | 在线渐进搜索会话、组合筛选与续查。 |
| [smoke_unified_search.mjs](smoke_unified_search.mjs) | 网页统一搜索的独立分页与重试、切库后丢弃旧结果、儿童模式的小映与本地搜索。 |
| [smoke_online_player.mjs](smoke_online_player.mjs) | 在线播放会话、备用线路推荐与切换。 |
| [smoke_online_state.mjs](smoke_online_state.mjs) | 在线收藏、续播进度与清除历史的设备/模式隔离。 |
| [smoke_online_cache.mjs](smoke_online_cache.mjs) | 在线剧集持久缓存任务管理与本地缓存播放。 |
| [smoke_online_range.mjs](smoke_online_range.mjs) | 在线媒体网关 Range 透传与 HLS 预取缓存。 |
| [smoke_online_prototype.mjs](smoke_online_prototype.mjs) | 在线点播端到端原型回归。 |
| [smoke_movie_context.mjs](smoke_movie_context.mjs) | 电影详情切换时的写入目标、迟到响应及离开页面保护；使用真实 Vue 页面与隔离 API。 |
| [smoke_browse_filters.mjs](smoke_browse_filters.mjs) | 电影/剧集筛选的真实 Vue 页面与模拟 API。 |
| [smoke_tv_airing.mjs](smoke_tv_airing.mjs) | 剧集播出/收藏、官方目录、库范围、每周推荐与维护状态。 |
| [smoke_tv_ingest.mjs](smoke_tv_ingest.mjs) | 统一剧集入库检查、资料补全、整理预览与待办决定。 |
| [smoke_mobile_settings_ui.mjs](smoke_mobile_settings_ui.mjs) | 手机视口设置目录、分区导航与底部操作栏。 |
| [smoke_mobile_files_ui.mjs](smoke_mobile_files_ui.mjs) | 手机视口文件管理、预览与扫描提醒。 |
| [smoke_seek_preview.mjs](smoke_seek_preview.mjs) | 播放器进度条拖动缩略图预览与定位。 |
| [smoke_design_system.mjs](smoke_design_system.mjs) | 组件和资产目录；`--capture` 保存截图，`--demo` 启动可交互图鉴。 |
| [ui_visual_review.mjs](ui_visual_review.mjs) | 多视口页面审查与改前/改后比较。 |

### 选择验证范围与输出

- `smoke_settings_ui.mjs`：播放器使用临时 FFmpeg 合成片源，ASS 检查使用合成样式字幕和依赖包字体，覆盖真实 worker、透明合成、手机布局下的全屏画面及字幕像素、兼容切换与关闭清理；`--drafts-only` 限定设置草稿，`--cache-only` 检查总预算、四色分配条、基础数据预留、超配与旧配置、两类清理确认、保存与离开保护及桌面/手机布局，`--player-only` 限定播放器，`--capture-docs` 更新教程图。`--tools-only` 限定扫描整理工具栏，覆盖手机仅当前项显示文字、完整可访问名称、44px 触摸区域与键盘切换、“管理文件”自适应同排或换行及返回工具，检查 320/375/390px 视口和 16/20px 字号；默认完整运行也包含这些检查。手机布局模拟不能代替真机验收。
- `smoke_casting.mjs`：默认验证六个底栏快捷控件、画面右上角工具、竖向音量、倍速/轨道面板及全屏投屏，使用隔离应用与模拟 DLNA 接收端；`--capture-only` 只拍当前界面，配合 `--source 源码快照目录` 拍改前界面。对照图输出到 `output/playwright/casting/before/` 与 `after/`，比较前核对合成媒体 SHA-256；这两个选项不更新正式教程素材。
- `smoke_ai_ui.mjs`：`--demo` 保留演示服务，`--capture-docs` 更新教程图。
- `smoke_tv_airing.mjs`：使用虚构剧集和模拟 API；`--capture-docs` 更新对应教程图。
- `ui_visual_review.mjs`：`--only` 采集指定场景，`--source` 指定源码快照，比较要求相同 fixture 哈希。使用当前工作区更新教程图时，可用 `--capture-docs` 全量导出，或追加 `--only` 导出指定场景。

共享 Vue 预览组件与虚构数据位于 [fixtures/](fixtures/)。临时截图、报告和图鉴保存在 `output/playwright/`，不提交；教程正式素材位于 `docs/assets/`，更新时同时维护素材来源清单。

## 实际网络诊断

| 工具 | 验证内容 |
| --- | --- |
| [probe_online_sources.py](probe_online_sources.py) | 请求实际来源的目录、详情及媒体样本，核对选定网络出口的连通性。 |
| [soak_online_mp4.mjs](soak_online_mp4.mjs) | 对比开发机 Chromium 直连与经指定中继播放 Blender 官方 360p MP4 的起播、卡顿和跳转。中继使用 [public_relay.py](online_diagnostics/public_relay.py)。 |
| [probe_online_hls.mjs](probe_online_hls.mjs) | 用浏览器播放获准的公开 HLS 样例，检查连续播放、跳转及可选中继的表现。 |
| [casting_lan_server.py](fixtures/casting_lan_server.py) | 局域网真机夹具。需要 FFmpeg／FFprobe、独立的空 `/tmp/jzmedia-cast-lan-*` 目录和电视可达的地址；以合成 MP4 对照服务器 DLNA 与小米浏览器，能搜索真实接收器。 |

## 文档演示与素材

| 工具 | 使用方式 |
| --- | --- |
| [preview_onboarding.py](preview_onboarding.py) | 临时数据库与合成媒体演示，不读取项目 `.env`。 |
| [capture_docs.py](capture_docs.py) | 拍摄向导、字幕、整理和播放器教程。 |
| [capture_docs_manifest.py](capture_docs_manifest.py) | 更新 `docs/assets/manifest.json` 中对应素材信息，保留其他拍摄批次及未变化素材的来源。 |

### 演示与拍摄的前后关系

`preview_onboarding.py` 的 `--docs-demo` 增加字幕和整理场景，`--port` 指定端口；进程需在演示期间保持运行。

`capture_docs.py` 连接已经运行的 `--docs-demo` 实例，参数为演示输出的 `/tmp/jzmedia-preview-*` 目录，仅允许连接该隔离实例。除了向导、字幕和整理，还拍摄播放器信息、已有字幕轨选择，以及 1080p 合成片源降至 720p 的示例；播放素材不作为真实影片兼容性证据。

`docs/scripts/` 负责全仓格式 lint、帮助站构建后的链接检查、Mermaid 缓存、预览服务及发行包；[docs/package.json](../docs/package.json) 提供统一命令。生成教程素材的完整顺序见[文档维护](../docs/developer/documentation.md)。

## 现有库的只读诊断

这些工具直接读取配置指定的数据库或存储，不需要 HTTP 服务运行。先设置正确的 `DATA_DIR` 和 `MEDIA_ROOT`；SMB 库诊断可能访问 NAS。

| 工具 | 范围 |
| --- | --- |
| [find_subs.py](find_subs.py) | 从电影探测缓存查找字幕、字体附件及本地同名外挂字幕；`--limit` 限量，`--json` 输出数据，不调用 ffprobe。 |
| [tv_parse_report.py](tv_parse_report.py) | 使用扫描器规则预演 TV 解析结果；支持 `--library`、`--media-library`、`--samples`、`--json`。 |
| [tv_structure_report.py](tv_structure_report.py) | 输出 TV 目录整理预览及元数据待办；支持 `--library`、`--media-library`、`--json`。 |

### SMB 性能基准

[spike_smb_direct.py](spike_smb_direct.py) 保留为独立 SMB 性能基准：测量顺序读、并发读、随机定位和 FFmpeg Range 链路。`--selftest` 使用临时本地样本；真实共享通过 `--url` 和 `SPIKE_SMB_*` 凭据指定，默认只读。

只有显式 `--write-test` 才会在指定测试子目录执行写入、改名和删除。它使用独立实验后端，不能代替生产 `app/storage/` 的回归测试。

## 维护约定

根目录保留稳定的工具入口，跨脚本共享夹具归入 `fixtures/`。后端测试位于 `tests/`，前端测试位于 `frontend/tests/`，帮助站和 Android TV 各自维护测试入口。

已执行且绑定特定本地库、剧集 ID 或历史批次的一次性修复脚本不保留可执行副本；历史实现通过 `git log -- scripts/` 和 `git show <提交>:scripts/<文件名>` 查询。新的通用维护工具需要明确输入、作用域和输出，避免把本地运行记录混入源码或公开帮助站。
