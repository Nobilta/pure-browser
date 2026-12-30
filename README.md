# Pure 浏览器

[中文](README.md) · [English](README.en.md) · [文档中心](docs/README.md)

[![CI](https://github.com/Nobilta/pure-browser/actions/workflows/ci.yml/badge.svg)](https://github.com/Nobilta/pure-browser/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/Nobilta/pure-browser)](https://github.com/Nobilta/pure-browser/releases/latest)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Android%2010%2B%20%C2%B7%20arm64--v8a-3ddc84)](#安装与迁移)

Pure 浏览器是一款约 3.4 MB 的开源 Android 浏览器，基于系统 WebView，配合 Kotlin / Jetpack Compose 与 Rust 原生广告过滤引擎构建。无需账号，没有资讯流，不接入第三方统计 SDK。标签、书签、历史、密码和设置默认保存在本机。你可以查看或关闭[匿名崩溃与版本统计](docs/features.md#匿名崩溃与版本统计)。

**[下载最新版](https://github.com/Nobilta/pure-browser/releases/latest)** · [主要功能](#主要功能) · [进阶工具](#进阶工具与隐私) · [安装与迁移](#安装与迁移) · [反馈问题](https://github.com/Nobilta/pure-browser/issues)

支持搭载 64 位 Android 10 及以上的 ARM64 设备，界面提供简体中文、繁体中文和英文。最新版本请看上方 Release 徽章或 [GitHub Releases](https://github.com/Nobilta/pure-browser/releases/latest)（旧版迁移过渡包固定为 0.27.0）。

### 几个不太一样的地方

- **小体积且全开源**：安装包约 3.4 MB，不捆绑账号、广告或商业化服务，源码和构建脚本全部公开。
- **不连电脑也能调试网页**：手机端直接查看网络请求、控制台日志、修改 Cookie / Storage，以及点选并临时编辑 DOM。
- **不占系统 VPN 的应用内 DoH**：内置多家加密 DNS 与自定义地址，支持延迟测速和按域名分流（内网走系统 DNS、其余走 DoH）。
- **真正省额度的双语翻译**：按视口滚到哪翻到哪，支持 DeepL / Azure / 自托管 LibreTranslate（API 密钥经本机 Keystore 加密），中断后可接着翻。
- **把常驻页和本地文件当正经场景来做**：支持固定标签页（滑动与「清空」均跳过），本地 HTML 支持按需授权资源文件夹且重启可恢复，还自带只读 Markdown / JSON / CSV 查看器。

## 主要功能

日常浏览最常接触的六个部分，完整说明和兼容边界见[功能说明](docs/features.md)。

<table>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/zh/home.png" width="210" alt="首页搜索框和 Bing 引擎切换按钮"></td>
<td valign="top">

<h3>简洁首页与灵活地址栏</h3>

首页只留搜索入口和自选快捷方式。首次启动默认选中 Bing。地址栏在顶部时，点首页搜索框右侧的引擎名即可切换，浏览器会记住你的选择。也可以添加自定义搜索引擎与以图搜图引擎。顶部地址栏默认随滚动收起，也可固定或移至底部常驻。深色模式、网页自动深色、浏览器全屏和可选下拉刷新都在外观设置里，UA 标识可按网站单独配置。

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/zh/reader.png" width="210" alt="阅读模式和朗读控制"></td>
<td valign="top">

<h3>阅读模式与后台离线朗读</h3>

阅读模式自动提取文章正文，可调字号、行距和护眼底色，退出后保留原网页滚动位置和翻译状态。在原网页或阅读模式里都能调用本机语音引擎朗读，优先匹配对应语言的离线音色；锁屏、切到别的应用或退出阅读模式后依然继续听。

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/zh/translation.png" width="210" alt="原文和逐段译文"></td>
<td valign="top">

<h3>划词翻译与按视口双语对照</h3>

选中网页或阅读模式里的文字即可就地翻译。整页翻译支持「替换原文」或「双语对照」，按当前视口分批请求、滚到新段落再继续翻，避免一次性把长文额度耗光；中断后保留已译内容并支持「继续翻译」。除免登录服务外，还支持自填 DeepL、Azure Translator 或自托管 LibreTranslate，API 密钥由系统 Keystore 加密保存。

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/zh/tabs.png" width="210" alt="标签缩略图网格与固定标签"></td>
<td valign="top">

<h3>标签预览与防误关固定标签页</h3>

标签面板打开即定位到当前页，保留实时预览图与站点图标；支持搜索标签、滑动关闭、长按标签按钮新建标签和底栏横滑切标签。长按卡片可直接固定常用页并置顶，固定后左右滑动或点「清空」都不会误关（搜索状态下点「清空」也只关闭当前命中的未固定标签），点图钉即可解锁。

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/zh/menu.png" width="210" alt="网页操作菜单"></td>
<td valign="top">

<h3>顺手的页面工具箱</h3>

底部菜单把书签、历史、下载、页内查找、无痕模式、桌面版网站、阅读、翻译、广告过滤、手动元素屏蔽和页面二维码集中在一屏内；「更多工具」里还收进了离线扫码、朗读、网页归档（MHTML / 正文 / PDF）、查看源码和开发者工具。

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/zh/video.png" width="360" alt="横屏视频增强播放"></td>
<td valign="top">

<h3>增强视频播放与 DLNA 投屏</h3>

全屏支持手势滑动调节进度、亮度和音量，长按临时 2× 加速；支持 0.5×–5× 倍速、画面比例适配、镜像、屏幕锁、后台继续播放、画中画以及 DLNA 投屏。增强播放可按网站单独开关，默认倍速与后台播放独立设置。

</td>
</tr>
</table>

## 进阶工具与隐私

下面四块是平时手机浏览器里较少做深、但用起来很省事的能力：

<table>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/zh/devtools.png" width="210" alt="手机端开发者工具网络抓包"></td>
<td valign="top">

<h3>免连电脑的手机端开发者工具</h3>

不用插数据线连电脑，在手机上打开「更多工具 → 开发者工具」就能实时采集页面网络请求（含状态码、耗时、类型筛选与过滤规则命中说明）、查看控制台日志、浏览和编辑 Cookie / LocalStorage / SessionStorage，或者直接在页面里点选并临时修改 DOM 元素。

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/zh/dns.png" width="210" alt="应用内安全 DNS 服务列表"></td>
<td valign="top">

<h3>不占 VPN 的应用内安全 DNS（DoH）</h3>

只作用于本浏览器，不占系统 VPN 槽位也不安装根证书。内置 DNSPod、阿里云、Cloudflare、Google 以及自定义 DoH 端点，支持一键「测试延迟」；还提供「全部域名 / 仅名单中的域名 / 排除名单中的域名」三种分流模式，方便把内网域名留给系统 DNS。

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/zh/local-viewer.png" width="210" alt="本地 Markdown 只读查看器"></td>
<td valign="top">

<h3>本地 HTML 资源授权与安全文档查看器</h3>

从文件管理器打开本地 HTML 可直接渲染；若页面引用了相对路径（含 `../`）的本地 CSS、脚本或图片，可在底部按需授权资源文件夹，开启「恢复上次会话」后固定的本地网页重启也能恢复。打开本地 Markdown、JSON、XML、YAML/INI 或 CSV/TSV 时，由独立只读查看器渲染或格式化高亮，支持自动编码识别（UTF-8 / GB18030）与全文查找，不执行脚本也不联网。

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/zh/backup.png" width="210" alt="分组加密备份选择内容"></td>
<td valign="top">

<h3>离线细粒度加密备份</h3>

不绑定云账号。在「设置 → 备份与恢复」里可从 9 类数据中自由勾选，多项设置还能展开挑具体子项。备份文件用你设定的密码在本机加密保存，恢复前先预览变更摘要，没有勾选的数据在恢复时保持本机原样。

</td>
</tr>
</table>

### Rust 广告过滤与现代用户脚本

- **Rust 原生广告过滤引擎**：默认关闭，开启后按需下载 EasyList、EasyPrivacy 等列表，也可添加自定义订阅、按站点开关或手动点选屏蔽元素。支持子框架元素隐藏、原生 CSS `:has(...)`、`:style(...)`、域限定 `:has-text(...)`、跟踪参数自动剥离（`$removeparam`）、无害空替身防报错（`$redirect` / `$redirect-rule`）、`$badfilter` 跨订阅规则撤销，以及 6 个内置安全 scriptlet。
- **现代油猴用户脚本**：支持源码高亮编辑、`.tld` 与带防回溯保护的线性正则匹配、`document-body`、`window.onurlchange`、`GM_download`、`GM_notification`、带关闭句柄的 `GM_openInTab`、常用 GM 存储与跨页值监听、`GM_xmlhttpRequest` 和脚本菜单；不安全或未实现的接口会明确提示并保持禁用，详见[用户脚本说明](docs/features.md#用户脚本)。

### 下载续传与离线保存

- 支持 **HTTP(S)、FTP 与 HLS 点播视频**，下载前可改文件名与保存目录；支持按状态筛选、长按多选批量操作、并发连接数与限速配置。
- 遇到临时下载链接过期失效时，支持**替换新地址并校验文件一致后继续断点续传**，不必从头重下。
- 当前浏览网页还可直接保存为 MHTML 离线包、纯正文文本，或调用系统打印存为 PDF。
- 默认使用内置下载器，也可以每次由系统选择**第三方下载器**，或指定 ADM、1DM 等应用。普通模式会附带可用的来源页和 User-Agent。Cookie 默认关闭，仅能对指定应用开启，切换应用或模式后需重新授权。无痕外发会让接收方看到下载网址，浏览器不会附带来源页和 Cookie。从内置确认框手动外发失败时，可继续按已选的文件名和目录下载。

### 克制的隐私与安全边界

- **外部应用跳转先报应用名**：网页唤起第三方 App 前会先解析目标应用名并询问（例如「打开『某某应用』？」），同时剥离网页附加的危险组件和标志。
- 站点下载权限只有「询问」和「阻止」。**内置下载器和无痕模式每次都先在浏览器内确认**。启用外部下载器后，普通模式下符合条件的网页链接会直接交给外部应用，指定应用时，同一页面重复触发同一链接只自动交付一次；关闭系统选择器后可再次选择。
- **密码本机加密、绝不自动提交**：支持设置主密码；仅在顶层 HTTPS 页面且满足脚本隔离条件时响应点击填入，多账号由你挑选，绝不代为提交表单。
- **透明的无痕边界**：无痕历史、无痕标签与固定状态退出即清；你主动保存的书签、设置和已接受的下载会保留并继续完成。旧版系统 WebView 若不支持多配置文件隔离，会在无痕标签页常驻提示，详见[兼容范围](docs/incognito-policy.md#兼容范围)。
- **匿名崩溃与版本统计**默认勾选，完成引导后仅在普通模式前台运行。版本统计按 UTC 时间每天最多发送一次。崩溃报告不含异常原文、文件名、设备标识或浏览内容。无痕期间不上报，也不在本地记录崩溃。首次引导和「设置 → 隐私与数据 → 诊断与统计」都能查看上报内容或关闭统计。

## 安装与迁移

在手机上打开 [GitHub Releases](https://github.com/Nobilta/pure-browser/releases)，从对应版本的 **Assets（附件）** 下载 APK，打开后按系统提示安装（如有需要请允许当前来源安装）。

从 1.0.0 起，新版可以和旧版并存。

| 你的情况 | 操作步骤 |
|---|---|
| 首次安装 | 直接安装最新版的 `PureBrowser-v<版本>-release.apk`。 |
| 正在使用旧版 | 用 `PureBrowser-v0.27.0-migration.apk` 覆盖安装旧版；打开后按提示安装内置接收版并迁移数据，完成后再用最新版 `PureBrowser-v<版本>-release.apk` 覆盖升级接收版。 |
| 已装新版，数据还在旧版 | 用 0.27.0 过渡版覆盖旧版，选择「手动导出备份」，勾选分组、设置密码并保存文件；在新版打开「设置 → 备份与恢复 → 恢复浏览器备份」，选中文件并核对预览后恢复。 |

在「设置 → 备份与恢复 → 云备份与同步」连接自己的 WebDAV 服务器后，可以手动上传加密快照，也可以授权本机保存备份密码，按天或按周自动备份。恢复前可预览快照包含的内容。

手机可与 Floccus 等桌面工具通过同一份 XBEL 文件双向同步全部书签或指定文件夹，支持明文和 Floccus 口令加密格式。也可从 XBEL 或 Netscape HTML 单向合并书签，或经确认覆盖本机全部书签。连接凭据与已授权保存的口令在设备上加密存储，不随备份导出。

确认新版数据完整后再卸载旧版，备份密码请妥善保管。恢复会覆盖备份中包含分组的本机数据；网站登录态、网站存储、网站与系统权限、无痕会话不迁移，下载只迁移记录，已下载文件请自行保留。详见[浏览器备份与迁移](docs/features.md#浏览器备份与迁移)。

后续版本直接覆盖安装即可。在「设置 → 关于与更新」里可以手动检查更新或关闭启动检查；安装前会校验摘要、包名、版本、签名和设备兼容性，手动下载时可用同版本的 `SHA256SUMS` 核对。

[更新日志](docs/changelog.md) · [发行渠道说明](docs/releasing.md#平台职责与切换准备)

## 从源码构建

项目使用 Kotlin、Jetpack Compose 和 Rust，支持 macOS、Linux 和 Windows（Windows 请在 Git Bash 中运行脚本）。请先按[构建指南](docs/building.md#环境与版本来源)准备 JDK、Android SDK/NDK、Rust、Node.js 和 Python。

```bash
git clone https://github.com/Nobilta/pure-browser.git
cd pure-browser
./build-and-test.sh --quick      # 运行自动检查
./gradlew :app:assembleDebug     # 构建调试版 APK
# ./build-and-test.sh --release  # 签名 Release 并运行发布检查
```

调试版输出在 `app/build/outputs/apk/debug/app-debug.apk`，默认构建 ARM64。更多细节见[构建指南](docs/building.md#宿主设备和-apk-架构)、[发布指南](docs/releasing.md)与[测试指南](docs/testing.md)；代码结构与界面约束见[架构说明](docs/architecture.md)、[UI 设计规范](docs/design-system.md)和[无痕模式设计契约](docs/incognito-policy.md)。

## 反馈与贡献

遇到 bug 或有改进想法，欢迎[提交 Issue](https://github.com/Nobilta/pure-browser/issues)，反馈问题时请附上应用版本、Android 版本和复现步骤。安全漏洞请按[安全策略](SECURITY.md)私下报告。

欢迎提交 Pull Request，动手前可以先看[开发约定](docs/testing.md#开发约定)和[行为准则](CODE_OF_CONDUCT.md)。

## 许可

项目源码采用 [MIT 许可](LICENSE)，过滤规则与其他第三方组件的许可见[第三方说明](docs/third-party-notices.md)。
