# 开发与验证

[开发者文档](README.md)

## 环境

依赖安装、路径配置与后端启动统一见 [Linux/WSL 宿主直接运行](../getting-started/deployment.md#宿主直接运行)。Docker 部署按[安装教程](../getting-started/deployment.md#docker-部署)准备镜像，再用 Compose 或 `docker run` 启动容器；在容器内运行与在宿主直接运行是两种部署方案。

量子网页线路的静态解析使用运行时依赖中的 Tree-sitter 与 JavaScript 语法库，随 `requirements.txt` 安装并锁定版本。它们只构建语法树，不需要浏览器或 JavaScript 执行环境；适配范围见[在线提供方与目录](playback.md#在线提供方与目录)。

前端开发服务器在 `frontend/` 执行 `npm run dev`，监听 5173，将 `/api`、`/posters`、`/help` 代理到 8080；后端服务仍须运行。帮助站独立开发与构建见[文档制作与发布](documentation.md#构建与检查)。Docker 本机热重载 override 文件不适用于 NAS 部署。

## 修改功能的最短路径

1. 查 [模块划分](modules.md) 找拥有该逻辑的层；先确认接口/数据模型是否已有相近字段。
2. 对纯解析、计划和规则写有区分度的测试；对存储/数据库变更测试真实迁移、只读、目标冲突与范围。
3. 涉及媒体文件的测试使用临时目录和合成片源，不在开发期对真实媒体库执行整理或删除。
4. 修改前后端契约时同步请求模型、页面状态、异常路径及对应文档；播放改动检查元素销毁、会话晚到、字幕时间轴与 HLS 缓存。
5. 在提交前运行适当测试；每项功能形成一条可独立审阅的本地提交。PR 和 `main` 分支推送会自动运行下方的日常 CI；版本标签触发的检查、构建与发布，以及手动云端发行验证见[统一发布](releasing.md)。

## 验证命令

以下命令均从仓库根目录执行。

### 日常 CI

GitHub Actions 的 `.github/workflows/ci.yml` 在 PR 和 `main` 分支推送时并行运行四组检查：

- 后端：安装测试依赖与 FFmpeg，运行 Python 静态检查和 pytest。
- 网页、文档与设计：核对设计生成物，运行前端测试、lint 与构建，再运行帮助站 `verify`。
- 浏览器：安装锁文件对应的 Playwright Chromium，以独立任务验证设置草稿、搜索与匹配、电影详情迟到响应；使用真实 Vue 页面和隔离 API，并保留七天诊断附件。
- Android TV：使用锁定的 JDK 与 SDK 配置，通过 `tv.py test` 运行工具测试、文档检查、JVM 单测与 Lint。

这些检查使用隔离数据和模拟服务，无需签名或发布凭据。同一 PR 或 `main` 分支有新提交时，会取消尚未完成的旧运行。所有检查成功表示本次 CI 通过；失败时从 Actions 中对应 job 的首个失败步骤定位，并在本地运行下方的相同入口复现。

Docker 镜像、交付 APK 及发布验证由独立的 Release 工作流负责。设备播放、遥控器和真机兼容性仍按 Android TV 验收流程验证。

### 后端与前端

```bash
.venv/bin/python -m pytest -q
.venv/bin/python scripts/check_python.py
python3 scripts/build_design.py --check
npm test --prefix frontend
npm run lint --prefix frontend
npm run build --prefix frontend
```

后端测试包含 schema 迁移、多库隔离、SMB、扫描、整理、外源、Android 原生能力及多客户端播放会话；前端测试包含纯函数、模板绑定、字幕 composable 初始化，以及根目录 `tests/online_*.test.mjs` 的在线夹具资源释放和诊断策略契约。`npm test --prefix frontend` 串行运行这些 Node 测试，日常 CI 与发布检查共用该入口。`tests/conftest.py` 在导入应用前设置临时数据/媒体目录；`pytest.ini` 每例超时 120 秒，线程堆栈兜底 240 秒。改动范围小时先运行相关用例，提交前按仓库要求检查全套结果；如果仓库中已有与本次无关的警告/失败，记录基线及差异，不把未通过说成通过。

`check_python.py` 包装 pyflakes，只对脚本内固定白名单的导出门面及同名重导出保留例外，其余未使用、未定义等诊断阻断检查。新增文件不自动加入白名单，不能用宽泛忽略隐藏真实错误。

### 隔离冒烟

辅助冒烟会在隔离临时目录写测试数据，不访问真实片库：

```bash
.venv/bin/python scripts/smoke_multi_library.py
.venv/bin/python scripts/smoke_metadata_offline.py
node docs/node_modules/playwright/cli.js install chromium
node scripts/smoke_settings_ui.mjs --drafts-only
node scripts/smoke_ai_ui.mjs
node scripts/smoke_movie_context.mjs
```

全部维护工具的用途、读写边界与运行前提见仓库 `scripts/README.md`。

### 帮助站与 Android TV

修改帮助站后运行 `npm --prefix docs run verify`，依次完成格式 lint、源链接检查、构建、测试及产物检查，确保测试读取本次构建；局部文档检查见[文档制作与发布](documentation.md#构建与检查)。

Android TV 使用独立 Gradle 工程，先读仓库 `android-tv/AGENTS.md` 与 `android-tv/README.md`，不通过前端 npm 或 `start.sh` 构建 APK。对外交付时按[统一发布](releasing.md)从同一提交同步构建镜像与 APK，并记录版本、哈希和签名类别。

### 运行诊断

播放器改动按触及的路径做人工复验。续播、跳转、切档或字幕改动要核对源时间和字幕对齐。会话改动要覆盖准备中关闭、断网恢复、退出后声音停止及最终进度保存。新增设备或编码时，记录实际走的直连、重封装或转码路径，以及声画、HDR 色彩和子进程释放结果。预览与控件调整要检查倍速映射、跨页取图、全屏和窄屏。[播放链路](playback.md)

2026-10-03，用户在 Edge 中逐片播放了当时媒体库的视频，确认字幕显示正常。浏览器版本、编码和字幕类型未逐项记录。新环境的复验应记录浏览器、系统、片源特征和部署方式。

线上诊断从 `/api/health`、`/api/stream/backends`、媒体库 check/diag、任务状态和播放器“复制诊断信息”开始。日志由 `app/log.py` 统一输出。数据库和数据目录都位于 `settings.data_dir`，除测试临时目录外不要在模块导入期创建。

## 文档同步

修改部署变量同步 [配置参考](../getting-started/configuration.md)；改变页面流程同步 [用户手册](../user-guide/README.md)；改变模块/关键不变量同步本目录；计划与待验收事项进入仓库 `docs/roadmap/`；阶段性测试总结写入提交或 PR 说明，长期约束并入对应参考文档。根 README 保持入口作用，避免重新堆入完整 API 与历史实施日志。页面、媒体素材与构建规范见[文档制作与发布](documentation.md)。

Agent 文档工作使用仓库 `.agents/skills/jzmedia-docs/SKILL.md`。先判断本次变更影响的正文，按读者用途更新或审核；纯审核只报告问题，不修改文件。仅内部重构且使用方式、接口与约束未变时，无需为了同步而新增文档。
