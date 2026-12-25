# Pure 浏览器

[中文](README.md) · [English](README.en.md) · [文档中心](docs/README.md)

[![CI](https://github.com/Nobilta/pure-browser/actions/workflows/ci.yml/badge.svg)](https://github.com/Nobilta/pure-browser/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/Nobilta/pure-browser)](https://github.com/Nobilta/pure-browser/releases/latest)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Android%2010%2B%20%C2%B7%20arm64--v8a-3ddc84)](#安装)

Pure 浏览器是一款基于系统 WebView 的开源 Android 浏览器，无需注册账号。读外文网页时可以逐段对照译文，读长文时可以锁屏接着听，出门前还能把网页存下来离线阅读。换手机时，一份加密备份就能带走常用标签、密码和脚本。

**[下载最新版](https://github.com/Nobilta/pure-browser/releases/latest)** · [核心功能](#核心功能) · [查看截图](#截图) · [安装与迁移](#安装) · [反馈问题](https://github.com/Nobilta/pure-browser/issues)

适用于搭载 64 位 Android 10 或更高版本的 ARM64 设备。界面支持简体中文、繁体中文和英文。

> 本文介绍当前源码。1.0.0 正式版和 0.27.0 迁移过渡版已经发布，可从 GitHub Releases 下载。**旧版用户请先保留旧应用及其数据**，参见[迁移步骤](#安装)。

## 核心功能

- **首页与浏览**　首页可添加自定义快捷方式。首次设置默认选中 Bing，也可更换或添加搜索引擎。顶部地址栏可固定或随滚动收起，底部地址栏常驻。支持深色模式、全屏浏览和按网站设置浏览器标识。「设置 → 外观与操作 → 下拉刷新」默认关闭。
- **标签、书签与历史**　长按标签按钮新建标签。标签列表自动定位到当前页，可搜索标签或滑动关闭卡片。可以开启「滑动底栏切换标签」，也可以在启动时恢复普通标签。支持页内查找、历史搜索、书签文件夹、拖动排序、批量操作和书签导入导出。
- **阅读与朗读**　阅读模式提取原文，可调字号、行距和底色。返回网页后保留阅读位置和翻译状态。网页和阅读模式都能用设备语音引擎朗读，优先匹配离线音色，退出阅读模式后也能继续听。
- **网页翻译**　在网页或阅读模式中选中文字，点「翻译选中文本」。翻译整页时，可以用译文替换原文，也可以逐段对照阅读。滚动和页面动态加载时会继续翻译。可使用免登录服务或配置自己的翻译接口。
- **视频与投屏**　全屏时滑动调节进度、亮度和音量，长按临时加速。支持 0.5×–5× 倍速、画面适配、后台播放、画中画和 DLNA 投屏。可按网站开关增强播放，默认倍速和后台播放独立设置。
- **下载与离线保存**　支持 HTTP(S)、FTP 和 HLS 点播。下载前可改文件名和目录。可搜索和筛选任务、批量暂停或继续下载，设置并发数和 HTTP／FTP 共享限速。链接失效后可更新地址，经校验后续传。可将已加载的网页存为单个 MHTML 文件，单独保存阅读正文，或通过系统打印另存为 PDF。
- **密码管理**　生成、保存和更新密码。密码库在本机加密，可加设主密码。如果顶层 HTTPS 登录页只有一个匹配账号，且 WebView 支持脚本隔离，点一下输入框就能填入。其他情况需确认或选账号，表单由你提交。无痕模式下可以手动保存密码，浏览器不会主动提示。
- **备份与恢复**　在「设置 → 备份与恢复」中可按需勾选数据，默认选中全部 15 组。书签、历史、普通标签、密码、油猴脚本及其数据等可保存在同一个加密文件里。部分数据无法读取时，可查看清单后只备份可读分组。恢复前可预览，未包含的分组保留本机数据。
- **广告过滤与油猴脚本**　过滤默认关闭，开启后按需下载 EasyList、EasyPrivacy 等规则。可单独开关本站过滤、添加订阅、过滤 App 引导和 Cookie 提示，或手动屏蔽元素。支持脚本源码高亮与编辑、常用 GM 存储接口、值变化监听、跨域请求和脚本菜单，详见[用户脚本说明](docs/features.md#用户脚本)。
- **本地文件与源码**　本地 HTML 打开后直接显示网页。若无法确认文件管理器传来的授权，系统会请你重新选择 HTML 文件。缺关联资源时底部会提示一次，点击或从「更多工具」手动选择资源文件夹后加载。「更多工具 → 查看源码」支持行号、语法高亮、查找和自动换行。文本查看器支持 Markdown、格式化 JSON、XML 和配置文件高亮、CSV／TSV 表格。预览和原文都能查找、选中复制。[本地文件说明](docs/features.md#本地文件)列出了大小限制和超长文件的显示方式。
- **开发者工具**　筛选控制台消息、重用历史命令、检查网络请求、选取和临时编辑 DOM 元素。可查看、编辑和批量删除 Cookie、Local Storage 和 Session Storage 中的条目，长文本支持分页编辑。
- **二维码与图片**　为网页生成二维码，用相机或本地图片离线扫码。长按图片可保存、分享或以图搜图，识图引擎可单独选择或自定义。
- **安全 DNS 与站点信息**　可选 DNSPod、阿里云、Cloudflare、Google 或自定义 DoH 服务，测量延迟并指定使用安全 DNS 的域名。输入地址时保留指定协议，省略时内网 IP 和 localhost 默认用 HTTP，公网地址默认用 HTTPS。点地址栏的站点图标可管理权限、查看可用的 SSL 证书和 SHA-256 指纹。
- **无痕与隐私**　无痕历史仅在本次会话中可见，退出后清除。主动保存的书签、设置、下载记录和文件会保留。已接受的下载可以完成，退出后无法跨无痕会话续传或重试。支持按网站管理权限和清理浏览数据。

具体用法、WebView 兼容性、HLS 支持范围和无痕隔离边界见[功能说明](docs/features.md)。

## 截图

| 首页 | 网页浏览 | 菜单 |
|:---:|:---:|:---:|
| <img src="docs/screenshots/zh/home.png" width="210" alt="首页的搜索框与扫码入口"> | <img src="docs/screenshots/zh/browsing.png" width="210" alt="网页与顶部地址栏"> | <img src="docs/screenshots/zh/menu.png" width="210" alt="网页操作菜单"> |

| 标签预览 | 阅读模式 | 双语对照 |
|:---:|:---:|:---:|
| <img src="docs/screenshots/zh/tabs.png" width="210" alt="当前标签在缩略图网格中的位置"> | <img src="docs/screenshots/zh/reader.png" width="210" alt="带朗读和排版工具的阅读界面"> | <img src="docs/screenshots/zh/translation.png" width="210" alt="英文原文和逐段中文译文"> |

**横屏视频增强播放**

<img src="docs/screenshots/zh/video.png" width="680" alt="全屏视频的进度、倍速和投屏控制">

## 安装

在手机上打开 [GitHub Releases](https://github.com/Nobilta/pure-browser/releases)，从对应版本的 **Assets（附件）** 下载安装包。打开 APK 后按系统提示安装，如有需要，允许当前来源安装应用。

1.0.0 使用新包名 `com.purebrowser`，可与旧版 `com.mybrowser` 同时安装。两份安装包均已发布，请按下表选择安装方式。

| 你的情况 | 操作 |
|---|---|
| 首次安装 | 直接安装 `PureBrowser-v1.0.0-release.apk`。 |
| 正在使用旧版 | 用 `PureBrowser-v0.27.0-migration.apk` 覆盖安装旧版。打开过渡版，按提示安装内置的 0.99.0 接收版并迁移数据。迁移完成后，用 `PureBrowser-v1.0.0-release.apk` 覆盖升级接收版。 |
| 已装 1.0.0，数据还在旧版 | 用 0.27.0 过渡版覆盖旧版，选择「手动导出备份」，勾选分组、设置备份密码并保存文件。在新版打开「设置 → 备份与恢复 → 恢复浏览器备份」，选择加密文件并核对预览后再恢复。 |

**确认新版数据完整后再卸载旧版。** 请妥善保管备份密码。恢复会替换备份中相应分组的本机数据。网站登录状态、网站存储、网站和系统权限、无痕会话不会迁移。下载只迁移记录，文件请自行保留。详见[浏览器备份与迁移](docs/features.md#浏览器备份与迁移)。

后续新版可以直接覆盖升级。在「设置 → 关于与更新」中可以手动检查更新或关闭启动检查。浏览器先查 CNB，失败或没有新版时再查 GitHub。安装前会校验文件摘要、包名、版本、签名和设备兼容性。手动下载时可用同一版本的 `SHA256SUMS` 核对文件。

[更新日志](docs/changelog.md) · [发行渠道说明](docs/releasing.md#平台职责与切换准备)

## 从源码构建

项目使用 Kotlin、Jetpack Compose 和 Rust。构建支持 macOS、Linux 和 Windows，
Windows 请在 Git Bash 中运行脚本。请先按[构建指南](docs/building.md#环境与版本来源)准备 JDK、
Android SDK/NDK、Rust、Node.js 和 Python。

```bash
git clone https://github.com/Nobilta/pure-browser.git
cd pure-browser
./build-and-test.sh --quick      # 运行自动检查
./gradlew :app:assembleDebug     # 构建可安装的调试版
# ./build-and-test.sh --release  # 签名 Release 并运行发布检查
```

调试版位于 `app/build/outputs/apk/debug/app-debug.apk`，可与正式版同时安装。
默认构建 ARM64。模拟器与 ABI 选择见[构建指南](docs/building.md#宿主设备和-apk-架构)。签名与发版见[发布指南](docs/releasing.md)。
Windows Git Bash 如需指定 Python，可使用 `PYTHON=python ./build-and-test.sh --quick`。
`--release` 需要先配置签名。测试选择、设备回归及脚本目录见[测试指南](docs/testing.md)。

代码组织见[架构说明](docs/architecture.md)，界面修改遵循 [UI 设计规范](docs/design-system.md)。
涉及无痕的修改须遵循[无痕模式设计契约](docs/incognito-policy.md)，共享主动保存的成果与偏好，隔离会话数据，保留正常功能及已接受的下载。

## 反馈与贡献

遇到问题或有功能建议，欢迎[提交 Issue](https://github.com/Nobilta/pure-browser/issues)。
描述问题时，请附上应用版本、Android 版本和复现步骤。安全漏洞请按[安全策略](SECURITY.md)私下报告。

欢迎通过 Pull Request 改进项目，开始前可以阅读[开发约定](docs/testing.md#开发约定)与[行为准则](CODE_OF_CONDUCT.md)。

## 许可

项目代码使用 [MIT 许可](LICENSE)。过滤规则和其他第三方组件的许可见[第三方说明](docs/third-party-notices.md)。
