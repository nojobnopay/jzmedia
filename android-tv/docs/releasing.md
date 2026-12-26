# 打包与升级

Docker 镜像与 Android TV APK 通过仓库根[统一发布流程](../../docs/developer/releasing.md)同步构建、统一版本并记录同一源码提交。默认交付可安装的 Debug 试装包；本页说明 Android 签名、覆盖升级及单端开发打包。

版本来源是根 [version.properties](../../version.properties)。统一发布使用 `vX.Y.Z` 标识；旧的 `android-tv-vX.Y.Z` 仅保留历史，不再创建独立 Android 发行版本。

## 交付 Debug 试装包

### Step 1：取得统一交付产物

按[统一发布](../../docs/developer/releasing.md)更新版本、提交并推送标签，由 Actions 同步检查、构建和发布。发布成功后从 GitHub Releases 取得 APK、同名 `.apk.sha256`／`.apk.json` 及 `manifest.json`；本机手工构建则在根 `output/releases/vX.Y.Z/` 取得。清单应将 APK 与 Docker 镜像关联到相同完整 Git 提交。手动运行 Actions 只做验证，不上传可交付 APK。

默认 APK 为 `jzmedia-tv-X.Y.Z-debug.apk`。`-debug` 表示 Debug 构建与签名，不代表正式版；未签名的 `-unsigned.apk` 不能安装或交付。

### Step 2：核对签名和覆盖升级

云端发行从 Actions Secret 恢复原 Debug 密钥，并使用独立证书 SHA-256 Variable 核验，配置见[云端签名与权限](../../docs/developer/releasing.md#cloud-signing)。本地电脑的 Debug 密钥仍可能不同。先按[环境准备](../README.md#step-1准备环境首次一次)安装 Python、JDK 和 SDK Build-Tools，再从 `android-tv/` 运行预检，将路径替换为当前安装版与准备安装的 APK。

```sh
python3 tools/tv.py check-upgrade "/实际路径/旧包.apk" "/实际路径/新包.apk"
```

预检从 APK 读取应用标识、版本名和版本码，并验证实际签名。通过后，核对输出的签名指纹与 APK SHA-256 是否和随包的 `.apk.json`、`.apk.sha256` 及 `manifest.json` 一致。签名或应用标识有差异时，先取得兼容的安装包。版本检查失败时，核对是否按旧包、新包的顺序传入，并确认发行版本和版本码均已递增。[apksigner 官方说明](https://developer.android.com/tools/apksigner)

预检通过且随包记录一致后，在测试设备执行覆盖安装，安装入口见 [README](../README.md#已有-apk安装并连接)。

**预期结果：** 可以启动且原连接配置保留。

历史试装包使用过不同的调试密钥。找不到旧密钥时，先保留现有安装与本机配置。Debug 应用标识为 `org.jzmedia.tv.debug`，正式版为 `org.jzmedia.tv`。首次另装正式版时的数据归属见[在电视安装](../README.md#step-2在电视安装)。

### Step 3：随包记录验收结果

交付 APK、校验文件及统一清单，在发布说明补充：

- 签名证书指纹与兼容服务器／协议。
- 实际测试设备、Android/API 与已测场景。
- 已知限制。

旁附 JSON 记录源码和签名检查结果。设备验收按[测试指南](testing.md)执行，结果随对应版本交付。

## 正式 Release 的额外步骤

ASS/SSA 渲染依赖的声明和固定源码版本随 APK 保存于 `assets/third_party/ass-subtitles.txt`。更新 `ass-kt` 时，核对 AAR、原生库、静态链接依赖及随包声明。首个正式版的原生库、对应源码与重链接材料见[分发许可待办](../../docs/roadmap/android-tv.md#核对分发材料)。[字幕库上游](https://github.com/peerless2012/libass-android/tree/504f64a325059ab5188c4c9d0eddc99c9356a23a)

### Step 1：准备正式密钥

正式密钥在仓库外保管并备份；密码通过环境提供，不写进源码或命令历史。配置以下变量后，统一发布才允许使用 `build --apk-variant release`：

| 环境变量 | 内容 |
| --- | --- |
| `JZMEDIA_ANDROID_KEYSTORE` | 仓库外正式 keystore 文件的绝对路径 |
| `JZMEDIA_ANDROID_STORE_PASSWORD` | keystore 密码 |
| `JZMEDIA_ANDROID_KEY_ALIAS` | 签名密钥别名 |
| `JZMEDIA_ANDROID_KEY_PASSWORD` | 签名密钥密码 |

四项必须完整。`apksigner` 验证失败或使用 Debug 证书时，不能完成正式交付。密钥创建与保管见 [Android 官方签名指南](https://developer.android.com/studio/publish/app-signing)。

### Step 2：构建并验证升级

配置签名并确认工作树干净后，在仓库根目录构建正式包。

```sh
python3 scripts/release.py build --apk-variant release
```

产物名为 `jzmedia-tv-X.Y.Z.apk`。Release 构建启用 R8 代码优化和资源缩减。首次在目标电视上单独安装，确认能连接，分别验证原片直放、HLS 播放、ASS 字幕与遥控器焦点。下一正式版本交付前，用留存的首包和新包执行[覆盖升级预检](#step-2核对签名和覆盖升级)，再验证覆盖安装后配置保留。

**预期结果：** 正式签名验证通过，测试设备安装成功、同签名升级保留配置，发布说明记录验证范围。脚本完成不代表这些真机步骤已经执行。

## 单端开发打包

日常构建和安装只需 [README](../README.md) 的 `build`／`install`。需要查看带版本名的 Android 本地产物时，在 `android-tv/` 执行：

```sh
python3 tools/tv.py package debug
```

默认输出位于仓库根 `output/android-tv/`。脚本核对 Gradle 元数据和根版本源，生成 APK、`.apk.sha256` 与 `.apk.json`，拒绝同名但内容不同的覆盖。此入口仅构建 Android，不生成双端发布清单；对外交付仍用统一流程。

`package release` 在未提供正式签名配置时只能生成 `jzmedia-tv-X.Y.Z-unsigned.apk`。它不能直接安装，也不能替代统一发布的签名检查。依赖缓存完整时可加 `--offline`；Windows 将 `python3` 换成 `py -3`。

## 为什么区分本地构建与交付

本地 APK 可随源码反复生成；交付包须能唯一追溯内容和签名，因此按统一版本命名并与镜像绑定到同一源码提交。日期、功能名和验收结论放在发布记录中，不放进 APK 文件名。服务器与电视仍可分别安装升级，连接时继续检查[客户端协议](protocol.md)。
