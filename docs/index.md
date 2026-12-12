---
layout: home
markdownStyles: false
title: jzmedia 帮助中心
description: 在电脑或 NAS 上安装 jzmedia，添加第一部影片，找片、追剧、看电视直播，按现象排查播放问题。
---

<div class="docs-home-content">
<div class="docs-home-intro">
<div class="docs-home-copy">
<span class="docs-home-kicker">JZMedia 使用指南</span>

# 从第一部影片开始

把电脑或 NAS 里的影片加入片库，在手机、电脑和 Android TV 上接着看。

<div class="docs-home-actions">

[添加第一部影片](user-guide/onboarding.md) [安装与部署](getting-started/deployment.md)

</div>

[电视直播](user-guide/watch-live.md) [播放排障](user-guide/troubleshooting.md#播放与画质) [问小映](#有问题-问小映)

</div>

<DocFigure src="./assets/screenshots/movie-library.webp" alt="电影首页，顶部是推荐影片，下方可以继续观看或浏览全部影片" />

</div>

<div class="docs-home-heading">

## 常用操作

[完整任务目录](user-guide/README.md)

</div>
<div class="docs-home-tasks">
<div class="docs-start" id="先看到结果-再按需深入">

### 第一次使用

- [连接本地目录或 NAS](user-guide/libraries.md#两层结构)
- [上传电影或剧集](user-guide/files.md#上传)
- [连接 Android TV](https://github.com/nojobnopay/jzmedia/blob/main/android-tv/README.md#已有-apk安装并连接)

</div>
<div class="docs-watch">

### 找片与观看

- [搜索电影与在线内容](user-guide/find-movies.md#统一搜索)
- [选集与连播](user-guide/watch-tv.md)
- [切换音轨与字幕](user-guide/subtitles.md)

</div>
<div class="docs-live">

### 电视直播

- [开启直播与选台](user-guide/watch-live.md)
- [添加自己的订阅](user-guide/watch-live.md#添加自己的订阅)
- [切换线路与画质](user-guide/watch-live.md#选台和画质)

</div>
<div class="docs-manage" id="一次入库-四个独立动作">

### 管理片库

- [扫描与匹配](user-guide/metadata.md)
- [预览并确认整理](user-guide/organizing.md)
- [备份与迁移](getting-started/operations.md)

</div>
</div>

<div class="docs-home-heading">

## 常见问题

[更多问题](user-guide/troubleshooting.md)

</div>
<div class="docs-home-faq">
<details>
<summary>目录里有视频，为什么片库里看不到？</summary>

先确认选对了媒体库，清空搜索和筛选条件。新增目录后，检查视频库是否启用，确认服务器能读到文件，再[扫描并核对结果](user-guide/metadata.md)。

</details>
<details>
<summary>直播和在线点播有什么区别？</summary>

想跟着电视台的节目表看，在 **设置 → 电视直播** 开启[直播](user-guide/watch-live.md#第一次启用)。想自己选片、选集，先配置[在线点播的视频源](user-guide/watch-online.md)。两边的来源分别管理。

</details>
<details>
<summary>直播反复缓冲，怎么判断是不是线路问题？</summary>

先换同台的另一条线路，再试其他台。只有一条线路卡顿时可以先换线。多个台都打不开时，检查服务器到来源的连接。[按直播故障排查](user-guide/watch-live.md#无法播放或反复缓冲)

</details>
<details>
<summary>换到 NAS 上，还要重新添加直播源吗？</summary>

只迁移直播源时，先从原服务导出加密备份，在新服务导入后重新检测线路。使用过代理的，还要单独检查 NAS 的直播网络。要一起保留片库和观看记录，请按整机迁移步骤操作。[只迁移直播源](user-guide/watch-live.md#把直播源迁移到-nas) · [迁移整个服务](getting-started/operations.md#换机与恢复)

</details>
</div>

<div class="docs-home-assistant">
<div>

## 有问题，问小映 {#有问题-问小映}

在网页边缘点小放映机，试着问“怎么筛选没看过的电影？”常见用法可以直接问，无需配置模型。

- [找设置](user-guide/settings.md#问设置助手) 让小映带你打开字号设置。启用智能辅助后，也可以告诉它想改多大，核对后再保存。
- [诊断播放问题](user-guide/watch-online.md#online-source-diagnosis) 普通模式下，在播不了的在线分集点“问小映”，检查视频源和播放线路。

[浏览时使用小映](user-guide/settings.md#浏览时使用小映)

</div>

<DocFigure src="./assets/screenshots/xiaoying-settings.webp" alt="小映回答怎么调整字体大小，点回答下方的“打开界面显示”可找到字号滑块" />

</div>

[配置参考](getting-started/configuration.md) · [部署排障](getting-started/troubleshooting.md) · [开发者文档](developer/README.md)

</div>
