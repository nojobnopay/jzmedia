# 文档素材维护

逐文件来源以 [素材清单](manifest.json) 为准。环境、拍摄命令和素材核对流程见[重新拍摄素材](../developer/documentation.md#重新拍摄素材)。

| 目录 | 内容 | 维护入口 |
| --- | --- | --- |
| `screenshots/` | 正式教程的 WebP 截图 | 按场景选择拍摄脚本 |
| `previews/onboarding/` | 四步向导截图与旧链接跳转页 | `scripts/capture_docs.py`；保留兼容入口 `index.html` |
| `videos/` | 操作录屏 MP4、WebP 封面与 WebVTT 字幕 | `scripts/capture_docs.py` |
| `illustrations/` | 投屏设备的桌面与手机版插图 | `design/doc-illustrations/` 母版与 `scripts/build_design.py` |
| `design/` | 帮助站品牌导出物 | `design/` 母版与 `scripts/build_design.py` |

## 清单与日期规则

`provenance_scope: per_asset` 表示混合批次。`assets[]` 每项记录文件路径、用途、字节数、SHA-256 及该文件的来源信息。视口是 CSS 像素；`capture_mode: element` 表示截取元素，图片尺寸可超过视口。

- `verified_at` 保留历史登记日期，实际复拍后才更新。Python 拍摄流程还记录 `captured_at`。仅核对未变化的文件时，使用 `reviewed_at` 与 `review_basis` 记录依据，保留原拍摄日期。
- `source_commit` 标记提交基线。工作区中的拍摄源码或夹具由对应的 `source_sha256`、`source_digest_scope` 或夹具摘要标识。
- 旧清单从顶层继承的来源迁入各条目时注明 `provenance_note`，保留已有独立来源和原拍摄日期。
- `capture_docs_manifest.py` 只为拍摄脚本明确传入 `captured` 的文件登记复拍，包含重新拍摄后字节恰好相同的文件。单独运行此脚本会保留原来源，文件新增、缺失或变化会记入 `unverified_assets`。按对应流程复拍或生成，再登记来源。
- 核对未变化的素材可调用 `main(reviewed={"screenshots/demo-subtitles.webp": "核对依据"})`。文件须与清单中的哈希和字节数一致。

`npm --prefix docs run check` 校验公开正文与分镜引用的素材及其清单哈希。Mermaid 缓存与品牌导出物分别由文档构建和设计工具检查。仍需展示的场景沿用原路径复拍，同步正文和清单。确认正文、兼容入口与脚本的引用后，可从清单、拍摄映射和目录中移除废弃素材，原件可由 Git 追溯。

## 历史来源

- **2026-09-28 至 09-29**：早期教程基线为提交 `86a7143`、schema 28；曾使用主实例的本地/NAS 片库和独立演示实例。桌面主要为 1440×900 CSS、2x，移动为 407×904 CSS、3x。部分画面包含当时的库名称与真实影片资料。
- **2026-10-02**：帮助站加入隔离应用的新手、字幕、整理截图与录屏（早期基线 `ee5dbcc`）。通用 UI、设置、文件管理和 AI 教程另用脚本模拟 API 复拍。
- **2026-10-03**：导航、筛选和后续教程分批更新，早期基线包括 `57b9962`、`8884427`。品牌改为红白 J/播放一体轮廓，旧截图和录屏仍可能出现黄色三角。
- **2026-10-24**：通用 UI 与剧集播出截图分批换用原创演示海报、横幅剧照和虚构肖像，缺图场景保留用于说明未匹配影片。

同一路径历次拍摄的日期、版本和夹具以清单逐项记录为准。
