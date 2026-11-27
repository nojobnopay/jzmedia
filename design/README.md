# jzmedia 设计资产

`design/` 管理跨端设计的唯一母版与定义；`requirements.json`、`catalog.json` 和导出清单由生成器维护。

## 图标与品牌

功能图标用 24×24 视框、1.7 描边、圆端点和连接，播放、评分和收藏的实心状态单独登记；颜色跟随所在控件。

### 品牌含义

品牌修订 3 采用用户选定的 A「点映」：红底、白色 J 与播放尖角连成一体，J 顶部向左延伸为片架横梁，平衡左上留白，16px/32px 标记保留光学校正版。固定字标已转路径，不依赖浏览器或电视字体。

`jz` 来自作者 `joey.zhou` 的姓名缩写与 GitHub 身份，`media` 表达个人家庭媒体管理。标记以 J 承接个人署名，播放尖角与片架横梁表达观看和收藏，用简洁轮廓体现本土化、小而美的定位；完整 `jzmedia` 名称由字标表达。此方向于 2026-10-04 从四款候选中选定，候选展示与本地验证输出留在 `output/`，正式资产以本目录母版为准。

### 小尺寸与跨端验收

小尺寸以轮廓辨认为优先：16px 版加粗弯钩，横梁上下沿与主要竖边对齐像素网格，32px 版单独校正横梁位置；Web 与帮助站的 `favicon.svg` 直接导出16px版，浏览器优先选择 SVG 时也能获得修正。32px PNG 使用对应校正版；48px、触屏图标、512px 与 TV 图标使用主版。图鉴用 16/20/24/26/32/48 CSS px、深浅背景展示标记，字标按 TV 实际 23dp 对应的 23px 和 32px 展示；浏览器 CSS px 预览不能替代 TV 实际密度与远距离验收。

## 维护入口

| 文件 | 负责的内容 |
| --- | --- |
| `assets.json`、`icons/*.svg`、`brand/*.svg` | 稳定语义 ID、母版、网格、来源、修订、主题适配和废弃替代关系 |
| `tokens.json` | Web 语义令牌与 Android 颜色引用、尺寸、焦点规则；Android 颜色引用同一语义令牌而非复制色值；CSS px、Android dp 和目标显示分辨率分开记录 |
| `contracts.json` | 动态图标的取值范围与来源、原生/专用控件的逐用途例外；新增未登记 SVG、动态名或普通裸按钮检查失败 |
| `platform-profiles.json` | 各控件实际逻辑几何规格、动态表达式和源码位置；浏览器测量与源码规范分开 |
| `requirements.json` | 自动扫描全部生产 Vue / Kotlin 的逐位置用途、关联资产、控件类别、尺寸单位、命中区、状态、可访问名称责任 |
| `exports.json`、`raster-hashes.json` | 跨端品牌输出路径、实际像素层/密度、安全区、透明度、版本与内容哈希 |
| `catalog.json` | 隔离组件目录使用的数据，合并资产、用途和导出规格；不进入产品导航 |
| `acceptance/` | 实际验证环境、尺寸/密度、结果与限制；构建、模拟器和真机分开记录 |

Web 和手机网页共享 SVG，电视由同一母版生成 Compose `ImageVector`。1080p/4K 是显示环境，不能据此复制两份相同图形。`AppIcon` 的 `forward` 表示导航前进；`PlayerIcon` 的 `forward` 显式映射为 `skip-forward-10`，后退同理，数字已转路径。装饰图标不重复播报，按钮和链接提供名称；纯图标按钮必须设置 `aria-label`。正常文字、快捷键、屏幕键盘字母、媒体图片及字幕不属于业务图标。

历史图标的外部来源未在原仓库记录：每项保留迁移路径和 Git 基线，不据此推断授权信息；新绘路径单独标注。字标采用 DejaVu Sans Bold 的固定轮廓，许可证随母版保存在 `brand/DEJAVU-LICENSE.txt`。

## 修改与生成

以下命令从仓库根目录执行。

### Step 1：修改定义与调用点

1. 在 `assets.json` 新增语义 ID 和使用目的，创建只含 `path` 的母版。禁止 SVG 文本、变换、滤镜、外链和字体依赖；`fill-rule` 支持 `evenodd`。改款沿用语义 ID，递增修订并记录变化；删除先登记替代关系。
2. 更新 `tokens.json` 或调用点；动态取值与专门的原生按钮在 `contracts.json` 显式登记，避免图标名与行为漂移。

### Step 2：生成并检查产物

功能图标、令牌和使用清单仅需 Python 标准库；生成后查看隔离图鉴：

```sh
python scripts/build_design.py
python scripts/build_design.py --check
node scripts/smoke_design_system.mjs --demo
```

### Step 3：更新品牌位图（仅品牌变更）

品牌位图维护使用独立环境，与产品依赖分离：

```sh
python -m venv /tmp/jzmedia-design-env
/tmp/jzmedia-design-env/bin/pip install -r design/requirements-render.txt
/tmp/jzmedia-design-env/bin/python scripts/build_design.py --render-brand
/tmp/jzmedia-design-env/bin/python scripts/build_design.py --check --render-brand
```

`--check` 是只读检查，比较所有文本生成物、实际用途清单、跨端别名及 PNG/ICO 实际尺寸；默认通过哈希检查位图内容与母版同步。`--check --render-brand` 进一步重新渲染到内存逐字节比较。ICO 显式写入 16、32、48 三个真实图层，不从 32px 位图声明不存在的 48px 层。

### Step 4：提交母版与产物

提交母版和生成物；禁止手工修改 `frontend/src/generated/`、Android `ui/generated/` 或导出的品牌资源。Web、帮助站、APK 的普通构建消费已提交产物，互不依赖。品牌资源统一使用 `scripts/build_design.py --render-brand` 维护。

## 网页助手插画

`illustrations/assistant/` 保存小放映机的三张透明 WebP 母版。`projector-idle.webp`、`projector-drag.webp`、`projector-talk.webp` 分别用于待机、拖动和交谈。三张图采用同一 256×256 画布、主体比例与基线，保留透明边缘供网页叠放在不同背景上。按钮的可访问名称由页面提供。

更新插画时在同目录的 `manifest.json` 记录来源、表情及各文件的 SHA-256。运行 `python3 scripts/build_design.py` 生成 `frontend/src/assets/assistant/`，再运行 `python3 scripts/build_design.py --check` 核对尺寸、透明标记及导出内容。组件导入这些本地 WebP，Vite 在应用构建时生成带内容哈希的访问地址。常规素材生成和校验仅需 Python 标准库。

## 文档演示海报与人物

`demo-artwork/` 保存内置生图工具制作的原创电影与剧集海报、横幅剧照和虚构人物肖像，仅供隔离演示及文档拍摄使用。影片名与人物均为虚构；生成提示词、日期、尺寸和文件摘要保存在 `demo-artwork/manifest.json`。生成原图经 FFmpeg 等比缩放并编码为 WebP 母版；保留海报中的片名，不用矢量占位图替代。

修改母版或清单后运行 `python3 scripts/build_design.py`，再运行 `--check`。生成器校验母版摘要并更新 `scripts/fixtures/generated/demo-artwork.json`；`scripts/fixtures/uiReviewData.mjs` 读取该目录，在原有 SVG 图片响应中嵌入本地 WebP，不请求外部图片。素材不打入产品前端包，也不写入真实媒体库。教程截图按[素材流程](../docs/assets/README.md)重新拍摄，不能用生图直接生成操作界面。

## 文档分镜与场景插画

`doc-storyboards.json` 维护剧集归属、剧集整理与投屏三组演示的准确文字、关系和状态；`doc-illustrations/` 保存内置生图工具制作的投屏设备桌面与移动场景母版，提示词、来源、尺寸与摘要见该目录的 `manifest.json`。三组步骤均由 HTML 排版：剧集归属展示目录对应关系，整理展示前后目录树，投屏由 `picture` 选择适合视口的设备插图。AI 只提供设备场景，不把场景图作为真实界面、特定模型或 GIF 输出的实测证据。

修改源后运行 `python3 scripts/build_design.py`，再运行 `python3 scripts/build_design.py --check`，生成并检查 `docs/assets/illustrations/` 的两张 WebP、`docs/.vitepress/theme/storyboards.mjs` 与素材逐文件清单。帮助站通过 `DocStoryboard` 展示，图文与移动端布局规则见[图文与演示组件](../docs/developer/documentation.md#图文与演示组件)，全部步骤的原尺寸审查见[文档构建与检查](../docs/developer/documentation.md#构建与检查)。`docs/assets/diagrams/` 中的三张早期概念 SVG 由 `scripts/capture_docs_diagrams.py` 归档保留，不经过这套分镜生成流程。

## 验收与边界

检查桌面 1440px、手机 390/375px 和播放器 320px；普通/悬停/按下/焦点/选中/禁用/忙碌状态、减少动画、长文本及可访问名称。电视记录模拟器或设备的分辨率、实际 density、字体比例及遥控器输入；模拟器通过不能替代真机远距离辨识。

播放器底栏的六个快捷控件与画面右上角工具均需在手机和全屏测量点击区域；竖向音量、倍速、字幕/音轨和设置面板检查互斥、触摸、键盘及焦点返回。具体布局与行为以[播放器界面规范](../docs/developer/design-system.md#播放器)为准；模拟音量限制与 DLNA 接收端不等同于真实手机、电视验收。

用途清单记录的是源码需求，声明的 44px 触摸目标必须由浏览器测量确认；`display_size` 中的表达式和 `component/CSS contract` 是动态组件约束，不冒充测量值。通用图标组件的参数契约列出允许的图标集合，实际调用位置在同一清单中单独记录。截图一律使用隔离 API/合成媒体，禁止为素材采集操作真实媒体库。
