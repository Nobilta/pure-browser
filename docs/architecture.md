# 架构与实现

本文用于定位代码和状态所有者。用户行为见[功能说明](features.md)，UI 规则见[设计规范](design-system.md)，
无痕数据归属以[无痕设计契约](incognito-policy.md)为准。工具版本与构建参数见[构建指南](building.md)。

应用按进程、浏览会话、页面文档和面板窗口划分状态归属。长任务可以跨越界面重建，页面请求与授权仍跟随发起它们的文档；各模块围绕这一关系复用现有仓库和生命周期。

## 代码地图

Kotlin 根目录为 [app/src/main/java/com/purebrowser](../app/src/main/java/com/purebrowser)。下表以此为基准。

| 入口 / 目录 | 职责 |
|---|---|
| `App` | 进程级仓库、隐私清理、系统媒体与投屏控制器 |
| `MainActivity`、`core/BrowserPageHost` | Android 回调与站点策略；页面宿主、WebView 和运行时归属 |
| `tabs/BrowserSessionState` | 窗口的 `AndroidViewModel`，跨 Activity 重建保留普通与无痕标签管理器、待处理启动请求、脚本编辑状态和文件读取结果。无痕会话不写入 `Bundle` |
| `ui/shell` | 浏览器壳、导航、面板窗口、共用动作与动效 |
| `ui/components`、`ui/settings` | 公共视觉组件与设置页面 |
| `tabs`、`data`、`home`、`search` | 标签会话、书签历史、首页和搜索 |
| `site`、`privacy`、`security` | 站点偏好、环境隔离、权限、证书与外部协议 |
| `network` | 安全 DNS 解析、WebView 本地代理与原生请求路由 |
| `download`、`update` | 普通下载、附件响应、页面文件；应用更新与安装包校验 |
| `media`、`dlna`、`qr` | 增强播放器、系统媒体、画中画、投屏和扫码 |
| `translate`、`userscript`、`filter` | 翻译调度、用户脚本、订阅与手动屏蔽 |
| `devtools`、`ui/devtools` | 采集通道、DOM／存储读写和开发工具界面 |
| `password`、`ui/password` | 加密密码库、页面表单通道、账号选择与可选主密码交互 |
| `backup` | 单文件浏览器迁移、旧设置格式兼容、文档选择与预览（`SettingsDocuments.importFromCloudSnapshot` 同时承接云快照恢复） |
| `webdav` | `WebDavClient`（OkHttp + `XmlPullParser`）、`FloccusCrypto`、`BookmarkFileParser`（XBEL／HTML／Floccus 解密解析） |
| `cloud` | `CloudSyncCoordinator`、`CloudSyncSettingsRepository`（非敏感同步偏好）、`CloudSecretStore`（Keystore 保护的凭据密文）、`CloudTasks`／`CloudJob`（自动任务）、`TwoWaySync`（XBEL 双向同步） |
| `telemetry` | `TelemetryManager` 管理普通前台上报和待发队列，`TelemetrySanitizer` 与 [Worker](../cloudflare/telemetry/src/worker.js) 校验相同的结构化字段，见[诊断与统计](#诊断与统计) |
| `print`、`reader`、`text` | 页面打印；阅读提取、会话、朗读与排版样式；本地文本与 HTML 只读查看 |
| `ui/download`、`ui/home`、`ui/library`、`ui/menu` | 下载确认与下载面板；首页仪表盘与快捷入口编辑；书签／历史资料库；菜单与标签面板 |
| `ui/player`、`ui/qr`、`ui/theme`、`ui/translate` | 投屏面板与远端播放控制；扫码面板；配色／形状／字阶唯一来源；翻译面板、浮条与结果弹窗 |
| [rust](../rust) | `adblock` 提供过滤及域名查询的 JNI 入口，域名身份与公共后缀匹配由共享的 `site_identity` 实现；`url_utils` 提供书签解析与源码高亮；`browser_native` 汇集 JNI 导出并链接为单个动态库 |
| [assets](../app/src/main/assets) | 可读的媒体/阅读/翻译/脚本运行时源码及许可证；构建生成压缩脚本，过滤规则仅保留下载来源声明 |
| [validation](../validation)、[release](../release) | 回归夹具和测试；签名验证、更新附件与发布脚本 |

## 状态、并发与持久化

- 进程级操作由 App 持有，页面级操作归宿主/文档，面板级操作归当前 Presentation。异步结果通过已有协程生命周期、owner 和文档标识更新原所属对象。
- Cookie、网站权限、媒体命令和下载响应保持来源身份。同一 URL 可以对应不同文档，归属判断使用文档标识；Profile 获取失败时保留失败状态，避免混用环境。
- 书签、历史和需要确认的设置写入成功后才发布界面状态。`SharedPreferences.commitConfirmed`（`data/ConfirmedPreferences.kt`）负责确认写入；设置导入按分组提交，不是跨组事务，失败分组可见。
- 书签 HTML 导出在系统返回目标 URI 后调用 `BookmarkManager.exportSnapshot`，在同一个数据库读事务中取得条目、目录及两个计数，再在事务外完成 HTML 编码、大小校验和文件写入，不依赖文件选择器打开前的 Activity 内存快照，也不会把并发修改拼成混合结果。系统选择器可能先创建空目标；编码失败不会由应用打开或截断目标流。
- 普通或无痕历史新增记录或重访导致排序变化后，`MainActivity` 调用 `historyLibrary.reloadLoadedPrefix()` 重读当前已加载前缀（至少一页），取消尚未生效的旧分页请求，并按新顺序重新计算 `hasMore` 和下一页 offset；搜索结果超过单次查询上限时，`LibraryPager.readWindow` 按 `SqlLike.MAX_RESULTS` 分批取回已加载行及用于判断下一页的额外一行。
- 网站显示偏好与无痕权限覆盖层共用写锁。单项显示偏好与表单差异在锁内合并最新共享设置；显示偏好共享，权限不互相覆盖。
- 外部文件/网络/Provider 输入按协议边界处理。取消继续传播，编程错误保留原有失败语义；正常空数据、操作成功与可重试失败分别表达。
- Rust 枚举中的 `ResourceType`、`SourceToken` 顺序属于 JNI 契约，Kotlin 与 Rust 同步维护。原生库加载错误在入口处理，其他 JNI 异常作为失败暴露。

## 页面、标签与导航

`ui/shell/PageNavigator` 负责地址/搜索、加载/刷新、历史与外部链接的标签选择；
`core/NavigationReadiness` 协调隐私清理和脚本初始化：先恢复所选标签，再执行最新导航；就绪回调仍排队时到达的新请求也会取消旧请求。窗口重建时，`BrowserSessionState` 保留已接受的外链 `PendingExternalNavigation` 和已验证的文件或下载通知 `PendingLaunch`，不持有旧窗口的回调。当前窗口的 `PageNavigator` 实际打开外链后按 id 消费。等待隐私清理的 HTML 在交给 `openLocalHtml` 时消费，下载定位 `downloadFocusId` 在列表处理后清空。恢复标签期间按最后一个有效请求处理。`ACTION_MAIN` 不替换待办。延迟进入启动无痕模式时保留外链，手动切换模式时丢弃旧会话待办。刷新、历史操作及 WebView 回调同时核对页面与标签归属，异步缩略图还核对文档代次，避免切换期间修改其他标签。
网页下拉刷新由 `ui/shell/PullToRefreshLayout.kt` 承载，它是 `SwipeRefreshLayout` 的子类：默认指示器几何、手势距离与配色统一见[设计规范 §7.2](design-system.md#72-组件状态示例与实现注记不复述-token-值)，这里只接受单指、向下为主、按下时页面已经到顶的手势。`BrowserScreen` 把原有稳定 `FrameLayout` 作为容器的 `content` 子视图（不按子视图索引查找：`SwipeRefreshLayout` 会先加入自己的圆环）后再挂载／替换 WebView；局部 `pullEnabled` 还要求非首页、非 `about:blank`、无加载失败覆盖、无元素选取、无地址栏编辑、非全屏视频、无弹层且不在加载中，`MainActivity` 另在设置 Sheet、独立阅读、全屏视图或欢迎页显示时传入 `pullToRefresh=false`。`ACTION_DOWN` 时 `PageNavigator.pullRefreshStart()` 捕获 `(tabId, WebView, documentEpoch, currentUrl)`，并按按下点做一次 `evaluateJavascript` 的 `elementFromPoint` 命中检查：用 `window.innerWidth`／`innerHeight` 与 WebView 像素尺寸换算到 CSS 视口，命中仍可向上滚动的 `overflow:auto/scroll` 内层容器时本次手势留给 WebView；命中 iframe（不进入其文档）或 `visualViewport.scale` 偏离 1 时也保守地留给网页；不注入常驻监听脚本。松手达到距离后 `MainActivity` 调用 `PageNavigator.reloadFromPull`，仅在身份未变、没有进行中的导航且按下时已到顶时调用现有 `reload()`，沿用隐私、脚本就绪、媒体请求头和表单重提交路径；转横向或增加手指会取消候选并复位指示器。偏好是 `BrowserPreferences.pullToRefresh`（键 `pull_to_refresh`），备份字段为 `BackupBrowser.pullToRefresh`（`settings.browser.pullToRefresh`）。
`PageNavigator` 主动发起导航时，`BrowserState.onNavigationRequested` 更新目标地址并记住离开的文档。网页发起的请求先经 `MainActivity.onMainFrameNavigation` 或 `PopupWebViewClient.shouldOverrideUrlLoading` 判断能否继续。允许加载的请求可能转为下载或返回 HTTP 204，单凭该回调不替换当前文档或站点设置。主文档开始加载时再更新页面状态。`BrowserState.acceptsDocumentCallback` 排除已离开页面的迟到回调。

`TabState.discardSnapshotsForNavigation` 在目标地址变化时同时清除旧文档的恢复状态和缩略图，片段跳转和等价地址保留两者。`PageNavigator` 在改写标签地址前执行检查。网页发起的导航由 `MainActivity.onPageStarted` 在确认新文档开始时检查，转为下载的请求保留原页快照。`loadCurrentTab` 在停放带查找高亮的旧页面时清除其匹配标记。
`TabManager` 持有所选标签。`BrowserPageHost` 绑定前台 WebView 与所属标签，同时持有驻留页面和弹窗关系。前台回调通过 `selectedView` 核对两者，后台弹窗只能请求关闭自己的标签。渲染进程退出时，`releaseRenderer` 按回调中的 WebView 实例释放页面。后台页等下次选中时恢复。前台页由 `MainActivity` 按原标签的重试预算恢复。若用户已经切换标签，则接着加载新选中的标签。

`MainActivity` 接收 Android 回调并执行站点策略，`BrowserContent` 集中 Compose 界面组装。Chromium 的 `shouldInterceptRequest` 运行在工作线程，只读取主线程维护并发布的 `RequestOwnership` 快照（`RequestDocument`：当前 WebView 与 `WorkerDocument`）；主线程在 `pages.current`、`ownerTabId`、当前标签或 `workerDocument` 变化后发布新快照。已从页面脱离的视图请求返回 403；弹窗转正后，若旧 `PopupWebViewClient.shouldInterceptRequest` 仍收到已入队的后台线程回调（此时 `listener.isAlive()` 为 false），回调委托给 `foreground.shouldInterceptRequest(view, request)`，由前台客户端读取同一工作线程快照、执行前台归属与策略并拦截已脱离视图。后台加载的错误判定与前台一致：空描述视为取消，SSL 握手失败保留证书错误标记。`WebViewConfig.apply` 在 Profile 绑定前不设置第三方 Cookie 接受策略，站点 Cookie 策略在绑定后由 `applySiteSettings` 经 `cookiesFor` 设置；`applyCookiePolicy` 也按视图所属 Profile 的 CookieManager 更新。`CurrentSettings` 连接设置页面与 Activity 的服务和操作，密码与过滤设置由同一 `BrowserSheetNavigation` 路由栈保存和恢复。搜索引擎选择和编辑界面由 `ui/settings/SearchEngineSettings` 维护。`BookmarkHomeOperations` 负责书签/首页的验证和完整仓库写入，Activity 负责结果发布、复制图标释放和 Undo 生命周期；不另建页面状态副本。

`MainActivity` 在当前文档首次有效的可见提交或加载完成回调中确认标签可用；失败页重试时，旧错误遮罩持续到新文档可见提交。`BrowserPageHost.markHistoryRecorded` 按 WebView 的文档去重，切到后台完成加载也只登记一次访问。后台页面加载完成截取缩略图时等待 WebView 绘制回调，超过 `PARKED_PREVIEW_TIMEOUT_MS`（2 秒）即放弃本次取图，且仅更新原标签同一文档。

后台标签常驻**没有固定数量上限**。已打开的普通和无痕标签切走时暂停媒体；仍在加载的页面沿用原 WebView，回调更新所属标签，加载完成后挂起。仅在后台新建且尚未访问的链接留到首次选中时加载。
`TRIM_MEMORY_UI_HIDDEN` 与 `TRIM_MEMORY_BACKGROUND` 保留标签缩略图和文档。`TRIM_MEMORY_COMPLETE` 清空普通和无痕标签的缩略图。运行中低内存、旧平台的中度内存压力或分配 WebView 发生 OOM 时，按停放顺序释放普通后台页；极端压力释放后台页面。WebView 归创建它的 Activity 所有，销毁宿主时统一释放。
标签快照的磁盘保存、恢复和备份迁移共用同一组字段上限：`tabs/TabManager.kt` 的 `MAX_TAB_ID_LENGTH`（64）、`MAX_TAB_URL_LENGTH`（8,192）、`MAX_TAB_TITLE_LENGTH`（512）和 `MAX_TAB_GROUP_LENGTH`（40），写出前裁剪 id、标题和分组。新建标签按完整网址导航。网址超出持久化上限时，快照中的地址留空，避免恢复时加载被截断的地址。配置重建时另存当前网页的 WebView 历史。整份快照没有条数或 JSON 长度上限：写出和恢复都不做长度校验，恢复不会因为体积拒绝快照，所以写出的内容都能恢复；备份迁移（`backup/BrowserMigration.kt` 的 `validateTabs`）同样按字段上限逐条校验。完整快照不进入 Activity Bundle。配置重建沿用 BrowserSessionState 的标签，新会话按恢复偏好读取磁盘。包名迁移后的首次新会话按迁移标记读取标签并清除标记。关闭恢复时不额外持久化，私密标签仍只保存在内存。写入标签快照时校验版本，防止替换迁移后旧会话的延迟保存或退出保存覆盖导入结果。

固定的本地 HTML 文件引用由 `TabManager.saveMetadata` 单独写在 `normal_tabs.pinned_local_html`。它只为已固定的普通标签保存内容 URI、显示名称与可选的同目录子页相对路径 `subpage`（当已授权目录并导航至同源子页时），解码时按标签 ID 重新关联并保持固定顺序。`snapshotMetadata` 只导出标签 JSON，因此备份不携带文件 URI 与子页路径；迁移写入时还会清除旧的本机固定文件引用。未固定文件、无痕文件和关闭「恢复上次会话」时都不保存该引用。重新打开由 `BrowserSessionState.openLocalHtml` 在标签选中后读取（带子页路径时会同时校验目录授权与子页可达性）；URI 或子页不可用时 `BrowserScreen` 提供在原标签重选文件的入口。资源目录授权仍由 `LocalHtmlResources` 独立保存，与 HTML 文件本身的授权分开。

手动恢复普通标签时，`App.runSettingsImport` 在 `settingsTransfer.apply` 返回后将标签快照随 `ImportOutcome.importedTabs` 一并发布，由只读属性 `App.importedTabsSnapshot`（`importOutcomeState.value?.importedTabs`）派生；在结果发布前不另持独立副本。启动读取结束、当前 Profile 可用后，处于 `Lifecycle.State.RESUMED` 的窗口消费 `App.importOutcome`，并在 `restore_last_session` 关闭时保留这次恢复。窗口暂停期间未处理的结果留到窗口恢复或新窗口进入前台。未选标签组或该组失败时，沿用正常启动策略。

`TabManager.captureMetadata` 在主线程复制普通标签字段和选中位置。手动导出在后台调用 `snapshotMetadata` 编码。会话保存和恢复共用串行的 `metadataDispatcher`，写入任务携带采集时的 `metadataGeneration`，与 `replaceMetadata` 在同一偏好锁内检查版本。启动时普通标签恢复（含消费从 0.99.0 接收版升级遗留的一次性 `package_migration.restore_tabs` 标记）与页面初始化并行，恢复完成后才展示标签并处理待打开的目标。`MainActivity.onStop` 提交保存后返回。主动退出则由保留会话的 `BrowserSessionState.requestExit` 在 `viewModelScope` 中先写清理标记，再启动本次标签写入；当前 Activity 通过 `exitResults` 接收结果并结束自己的窗口，重建不会取消这段进度。只有可选快照等待受 `EXIT_SESSION_WAIT_MS` 限制，写标记失败保留失败反馈；若进程在后台写入完成前被强行终止，下次启动只能读取已落盘的快照，已成功的清理标记仍可补做。

`PopupSessionStore` 记录真实 JavaScript 窗口关系；手动新标签的来源/返回关系由 TabManager 管理，二者不混用。
后台页面的请求属于自身文档，不更新前台媒体或弹权限窗口。

BFCache 按 WebView 能力启用，恢复时核对实际文档状态并同步翻译状态；URL 和滚动位置只作为页面信息。
`ReaderMode` 的 generation 保护异步正文提取；`reader-extract.js` 在脱离页面的副本上运行 Readability，翻译模块只在副本中还原仍属其管理的原文、移除双语附加块。`ReaderSession` 持有当前来源文档与独立 WebView，`ReaderScreen` 复用全屏窗口及退出动效，不改变原网页视口。阅读正文与底部工具栏分别布局；导航、切页和窗口销毁时释放正文视图，后台或锁屏继续保留。
`ReaderSpeechController` 由来源窗口拥有，使用 application context，不保留 WebView。普通网页与阅读页共用 `ReaderMode.extract` 的正文结果，`reader/ReaderMode.kt` 在解析提取结果时设三项上限：原始 JSON 载荷 18,100,000 字符、正文 `content` 2,000,000 字符、各段长度之和 1,000,000 字符，超限或段落为空即返回空结果；三项目前为解析函数内的内联字面量、未提为具名常量（**已知例外**，后续改阈值时同步更新此处与 `reader-extract.js` 的上游前置上限：`textContent` 200–1,000,000 字符、`content` 2,000,000 字符）。`reader-text.js` 共用段落划分，提取时读取副本，只有独立阅读页添加高亮标记，不为朗读创建隐藏 WebView。阅读页直接复用自己的提取结果，按文章语言分句；单次合成不超过 `ReaderSpeechController.prepare` 传给 `ReaderSpeechText.chunks` 的 `minOf(500, TextToSpeech.getMaxSpeechInputLength())` 个 UTF-16 单元且不拆开代理对。
[Android TextToSpeech](https://developer.android.com/reference/android/speech/tts/TextToSpeech) 仅负责合成，`MediaPlayer` 在浏览器进程播放，避免引擎进程播放时系统媒体按键无法归属浏览器。合成文件排队后立即 unlink，持有读描述符直到播放器接管；结束和错误释放描述符、播放器与唤醒锁，初始化与合成分别有超时反馈。
引擎、语句和焦点回调各有代际归属，暂停、换引擎和文档结束均使旧回调失效。播放复用 `BrowserMediaSession` / `MediaPlaybackService`，段落操作使用 previous/next，不伪造时间轴；网页媒体的迟到播放报告须等待其暂停确认，避免抢回朗读会话。
关闭阅读视图保留朗读控制器；来源文档导航、切换标签／模式和销毁窗口通过同一清理入口结束播放。音色显示与匹配统一转换旧式 ISO-3 代码；对报告名称为 `TTS Accessibility Engine` 的引擎兼容 `chn`／`usa`，其他引擎仍保留这些原始语言含义，传给引擎的音色标识不变。
`ReaderSpeechText.articleLocale` 在文章声明缺失或误标时用汉字为主的正文补充中文语言提示；保留明确的中日韩声明及中文地区，不凭拉丁字母猜测语言。音色选择继续区分自动离线匹配与手动选择，速度使用连续浮点值，不在界面或持久化时量化为固定档位。
朗读显式请求音频焦点，网页媒体仍由 Chromium 管理焦点。段落、正文及私密标题不写入偏好；设备本地仅保存引擎／语言音色选择和速度，完整备份迁移速度。
翻译由 `TranslationController` 维护任务、队列和标签快照；页面切换或停止取消原任务，旧结果不能回写新文档。持续任务按 WebView、文档代际和翻译会话核对归属，同文档的 History API 变址不终止动态内容翻译。页面已有译文时，双语对照后续处理、替换模式动态扫描和替换模式翻译批次分别计数，任一项连续失败达到 `TranslationController.MAX_CONSECUTIVE_FAILURES`（3 次）即停止自动重试（替换批次未达上限前退避 2,000 ms）；对照正常取空/成功或替换扫描成功只清零对应扫描计数，替换批次计数仅在批次成功后清零，扫描丢失时由 `PageTranslator.resumeUnacknowledged` 重新收集。

普通网页和阅读模式共用 `BrowserWebView.startActionMode`。`SelectionCallback.onPrepareActionMode` 先让 WebView 准备菜单，再经 `MainActivity` 按 `TRANSLATE_SELECTION_ACTION_ID` 更新应用菜单项。`TranslationController.translateSelection` 从发起操作的 WebView 读取选区，完成后核对当前视图，阅读模式另核对 `readerSession`。

阅读不修改来源 DOM、标题或样式；提取结果移除可执行内容，在遵循当前普通／无痕 Profile 的独立 WebView 中加载。图片请求沿用来源页面的 Cookie、混合内容和过滤策略，并接入统一的安全 DNS 控制。CSP 禁止文档脚本、嵌入文档和表单，只允许正文图片与应用排版；应用主动执行排版和段落高亮脚本。没有 HTML head 的 XML/SVG 文档跳过桌面视口注入。双语翻译通过 `IntersectionObserver` 调度可见段落，`MutationObserver` 纳入动态内容；替换模式在会话内重扫新增或更新的文本。返回结果应用前再次核对原文版本及节点是否仍可翻译。`__pureTranslateResume(knownIds)` 在恢复标签时重新调度尚未收到回调的段落。页面单独移除译文节点时，`refreshCompareRoot` 重新核对对应原文。

## UI 宿主与媒体

### 浏览器壳层
`BrowserScreen` 参数收敛为 `HomeDashboardConfig`（首页开关、快捷方式回调、当前／可用搜索引擎与切换回调）和 `OmnibarSuggestionsConfig`（书签／历史来源、在线联想开关与搜索回调）等对象；`PageRecovery` 覆盖期间 `AndroidView` 同时把外层 `PullToRefreshLayout` 设为 `View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS`、内层 WebView 设为 `View.IMPORTANT_FOR_ACCESSIBILITY_NO`（原生 `importantForAccessibility`，避免 Compose `hideFromAccessibility` 管不到原生 WebView 子节点），失败清空后恢复 `AUTO`。

`BrowserScreen` 保持顶部地址与底部导航分离；选择底部地址时由 `CombinedBrowserToolbar` 合并展示，`BrowserToolbar` 负责顶部地址模式下的独立底部导航。合并栏依据窗口和字号决定必要换行，不随页面滚动替换成六按钮栏。应用留白、胶囊和进度条外缘规则见设计规范。

`Omnibar` 浏览时显示标题，无标题时由 `ui/shell/AddressHost.kt` 的 `addressHost` 提供主机及端口，编辑时显示完整网址。编辑状态属于 `BrowserState`，候选与输入共用窗口。`SiteInformationAnchor` 复用站点操作和安全区定位，打开时查询当前 WebView 是否持有证书，决定是否显示证书入口。`SecurityChecker` 从该证书生成不可变详情，SHA-256 指纹基于整张 X.509 证书的 DER 编码，公钥显示为 PEM；不为查看详情另建网络连接。已明确接受的证书异常原因与原来的进程级例外一起保存、清除。
`SiteSettingsSheet` 以横向名称／控件行编辑草稿，保存时只合并用户改动。`UserAgent.Preset` 将选择展开为普通 UA 字符串，复用现有站点存储与备份格式；Windows、Mac、Linux 使用选择时的 WebView 主版本，重新识别已保存预设时沿用字符串中的版本，不因 WebView 更新变成自定义项。iOS 和 Firefox 使用固定兼容标识。
`Theme.kt` 是浅/深配色的唯一来源，无痕身份由明确图标与文字表达。`SettingsSheet` 按窗口宽高与字号选择单栏或分类/详情双栏，设置仍写入原有仓库。
密码、脚本与过滤管理作为 `BrowserSheetNavigation` 的设置子路由，共用窗口与父页保存状态；独立操作入口仍由组件自己的窗口承载。`fixedTopBar` 属于 `BrowserPreferences`，仅在顶部地址布局生效，导入导出沿用设置备份。
页面关闭后仍由其 presentation 保留退出动画所需的内容身份，网站设置保存不提前清空正在退场的正文。提示条属于当前可见窗口；开发工具为元素选择而隐藏时暂停反馈所有权，恢复后重新加入窗口顺序。

`SiteIcons` 按完整页面 URL 保存一个本地网站图标并维护 2 MiB 字节上限的内存 `LruCache`（读写锁拆分，命中缓存不触盘），书签与自动首页入口共用；`MainActivity.onIconChanged` 只在普通浏览的已保存页面收到 WebView 图标时更新，不发起补充网络请求。旧书签缓存与首页自动图标副本在读取时迁移，用户自定义图片与文字仍由 `HomeRepository` 管理。`tabs/TabPreview.kt` 的 `tabGridColumns` 与标签网格共享列数规则，`tabPreviewCapture` 计算居中裁切的当前可见源区域，PixelCopy 截取后再按卡片像素等比采样，卡片显示也保持居中。

### 面板与动效

`BrowserSheetNavigation` 管理“菜单 → 子页面”；`BrowserSheetHost` 用一个 Material 3 `ModalBottomSheet` 承载整条路由栈，窗口、锚点、下拉、遮罩与退出都归组件，换页只是 Sheet 内的 `AnimatedContent`。
返回处理归当前页，旧页面释放不能移除新回调；嵌套选项与确认框接管返回。栈深大于一时由 Sheet 内的 `BackHandler` 处理子页返回：它先于 Sheet 自身的关闭，且只在当前页允许关闭时启用；返回在松手时提交换页，没有手势驱动的预览。根页才交给 `ModalBottomSheet` 收起 Sheet，那里的预测性返回跟随手指，可完成也可弹回。
页面挂载时通过 `SheetHost` 发布自己需要的表面形态（宽度上限、表面色、是否可拖动、是否允许关闭），宿主按当前路由读取；`browserSheetDismiss()` 仍然是页面自己的关闭动作。
独立面板由 `StandaloneSheet` 开出自己的 `ModalBottomSheet`，与路由宿主互不影响。
`BrowserMotion` 是 Sheet 内动效参数入口，页面按语义选用公共参数。弹窗成对进出由平台动画资源承载，具体表现见[设计规范](design-system.md#26-动效)。固定标题/操作栏的表单仅滚动内容区域。子页返回只改变路由，不向 Sheet 注入关闭速度。短暂消息由最上层仍挂载的 Sheet/Dialog 宿主显示，避免退出阶段重复显示或被遮挡。

### 媒体生命周期

`FullscreenVideoView` 承载全屏画面及增强控件，`BrowserMediaSession` 管理系统控制与后台服务，
`PictureInPictureController` 管理画中画。用户开启后台播放后，全屏锁屏应继续播放，解锁保持同一全屏；
Home 按现有策略进入画中画。关闭后台播放则暂停。延迟退出由唯一 Job 管理，生命周期变化取消并在恢复焦点时重新判断；
旧媒体 owner token 不能操作新页面。暂停、结束会话、退出全屏与 Activity 暂时失去焦点不可混同。
系统 Stop 立即释放会话与通知，同一媒体的异步暂停确认前忽略迟到的播放状态；暂停确认后，页面重新播放仍可建立会话。

`playback-probe.js` 的 `mediaStates` WeakMap 按媒体元素持有已加载来源、媒体标识、速度与画面变换。画面变换的接管样式在退出全屏时移除，同一视频重入时恢复其镜像、比例和速度；同一元素加载不同的非空 `currentSrc` 时更换媒体标识并清空这些选择，加载中暂时为空的来源不算换视频。`MediaPlaybackTracker.Signal` 将当前媒体的选择传给全屏控件，`FullscreenVideoView` 不再从站点设置初始化或回写镜像、比例。旧站点字段仍参与数据编解码与迁移兼容；持久设置继续由全局视频偏好和站点增强播放开关管理。

## 无痕实现入口

完整政策在[无痕设计契约](incognito-policy.md)，这里仅列实现归属：

- `PrivacyMode` / `PrivacyCleanupBarrier`：独立 Profile、异步清理、失败提示与加载等待。普通清理的范围由 `BrowserPreferences` 保存，手动与退出共用清理实现。主动退出先将范围和时刻写入待处理记录，`BrowserSessionState.onCleared` 在页面释放后启动清理。冷启动通过同一队列恢复该记录，使限时历史清理的边界不受重启时间影响。
- `BrowserSessionState.beginPrivateSession/endPrivateSession`：统一会话身份、脚本 GM 内存值和会话内存历史（`PrivateHistoryStore`）的开始/结束；Activity 重建保持同一会话。
- `UserScriptStore`：私密请求捕获所属存储对象，旧请求不能写入新会话；程序版本通知与安装列表分开。
- `DownloadIdentity`：私密任务的凭据、来源持久化、通知与恢复能力，避免散落新的模式布尔分支。

`BrowserPreferencesRepository.load` 在确认写入进行中返回 `PendingCommit.before`。写入者通过同一偏好文件的监视器串行更新。`snapshotLock` 只保护内存快照，磁盘提交和回滚在锁外执行。安全 DNS 变更监听及窗口恢复通过 `loadAfterChange` 挂起等待已开始的提交或回滚完成。

退出时的普通与私密清理共用进程级队列，重新打开浏览器时等待清理完成。已接受的手动清理由 `BrowserSessionState.clearBrowsingData`（全局）和 `clearSiteData`（单站）在 `NonCancellable` 中完成，单站操作保留原 Profile 与站点归属。窗口重建保留结果，关闭窗口后同一进程继续完成其余项目。只有主动退出清理写入跨进程待处理记录。网站设置面板的当前域名也只保留在该内存状态中，不写入 Activity Bundle。无痕 HTTP 缓存使用 `LOAD_NO_CACHE`；调整缓存策略前需验证独立 Profile 的缓存清理边界。

下载通过 `endPrivateScope()` 结束会话归属：它只把 `sessionIdentity` 换回 `DownloadIdentity.Normal`，并为该会话的私密任务安排清理，保留记录、状态、保存位置和已接受的传输；旧记录的可续传状态不写入存储，`DownloadItem.canResume` 由 `DownloadIdentity.canResumeIn(sessionIdentity)` 在 `localItem` 与 `queryLegacy` 投影时推导，`PrivateSession` 只允许创建它的那个会话续传。已停止任务在退出时安排清理临时数据；活跃任务等待 writer 结束，再清理临时文件、`privatePlaylists` 与请求上下文。前台服务超时会调用 `pauseActiveTransfers()`，暂停可续传的网络任务，已结束的无痕会话中无法续传的传输转为 `FAILED`。页面生成文件仍由原页面管理。保留传输中的播放清单，才能让已接受的 HLS 自动重试继续使用原响应，避免重新消费一次性地址。

## 安全 DNS 与网络入口

### 请求路径

开启安全 DNS 时，WebView 经回环代理连接网站，普通原生调用通过统一入口选择同一路由。域名解析按使用范围选择 DoH 或系统 DNS，网站的 HTTPS 仍由原客户端建立和校验证书。

| 组件 | 职责 |
|---|---|
| `BrowserNetwork` | 原生 HTTP(S) 建连和 FTP 域名解析；保留调用方的 Cookie、重定向、认证、取消与错误处理 |
| `SecureDnsController` | 加载页面前等待 WebView 代理覆盖回调，同步各页面的网络等待状态；设置导入和普通修改共用偏好监听 |
| `LocalDnsProxy` | 只监听回环地址；HTTP 保持请求方法、原始路径和正文，CONNECT 原样转发 TLS |
| `TunnelRelay` | 用单个 selector 和固定大小缓冲区转发已建立的连接，保留流控和半关闭，使驻留连接共享转发线程 |

投屏发现中的描述地址、URLBase 与控制地址来自局域网响应。`RendererHttp` 使用相同的解析策略，在实际建连使用的 DNS 结果及数字地址上拒绝回环、未指定地址、多播和广播；私有地址及链路本地地址仍可作为设备地址。它直接连接经过检查的地址，不再通过另一层代理重新解析。描述文档逐跳验证重定向并禁止 HTTPS 降级，SOAP 不自动重定向。

### 解析与连接复用

DoH 使用 OkHttp 的 RFC 8484 解析器和默认 TLS 校验，内置服务用预置 IP 引导，关闭系统代理回退及端点重定向；没有独立的磁盘 DNS 缓存。
`BrowserNetwork` 长期持有客户端与解析器，自定义端点和引导地址未变时复用同一解析器，范围或名单变化不重建解析器。连接池可复用有效的 HTTPS 连接，协商 HTTP/2 后可并发传输 DNS 查询；当前客户端不提供 HTTP/3。设置页的延迟测试使用独立冷连接，包含建连与 TLS 握手，结束后释放，不能代表连接复用后的耗时。

自定义端点可指定引导 IP；未指定时，解析器仅放行该端点主机名的系统 DNS，引导之外的主机名被拒绝。媒体请求指定的 `Network` 绑定到代理的上游 Socket；走系统 DNS 的域名也通过该 Network 解析，网络失效时释放对应代理。
代理握手使用 `network/LocalDnsProxy.kt` 内部固定线程池：8 个工作线程、最多 32 个排队请求（`ThreadPoolExecutor(8, 8, …, ArrayBlockingQueue(32))`）；从接入开始的统一期限覆盖排队、请求头读取、解析与上游连接，过期关闭两端并移除排队项，溢出连接立即失败。已建立隧道由独立 relay 管理，不占握手线程。
监听器失败或转发线程异常退出时，代理会关闭该路由并通知 WebView 控制器阻止网络加载。后续原生请求、新建页面或修改设置可以重新建立路由。控制器比较实际代理地址并重新应用覆盖，避免继续使用已关闭的端口；不在失败回调中循环重建，也不降级为直连。
普通 HTTP 每条代理连接完成一次请求后关闭；请求体结束后仍监听客户端断连，RST 立即回收，半关闭保留响应方向，仅在持续 5 分钟没有传输时回收（`TunnelRelay` 的 `halfCloseIdleMs = 300_000`，`network/TunnelRelay.kt`；期限只覆盖半关闭端和未升级的普通 HTTP 交换，两端都开放的隧道没有空闲期限）。HTTPS 与 WebSocket 隧道可持续使用；功能范围与用户可见限制见[安全 DNS](features.md#安全-dns)。

### 域名范围

`SecureDnsSettings` 保存全局开关、服务、使用范围和一份规范化的域名名单。`BrowserNetwork.lookup` 按连接目标主机选择解析器；名单按域名及其子域匹配，不依赖顶层页面，也不按 URL 路径或端口匹配。三种模式和空名单的含义见[功能说明](features.md#安全-dns)。
`SecureDnsController` 等待 WebView 代理覆盖／清除回调的上限是 `PROXY_CALLBACK_TIMEOUT_MS`（10,000 毫秒）。超时进入既有的失败状态并保持页面加载限制，下一次导航或设置变化重试；每个等待持有自己的 `CompletableDeferred`，旧尝试的迟到回调只完成它自己，不会解除后来的加载限制。测试通过 `SecureDnsController.Platform` 直接控制回调顺序。

开启时所有受覆盖请求继续进入同一回环代理，只有解析器选择不同，因此网页子资源、跳转、下载与媒体共用规则。失败的 DoH 查询保持失败，不切换系统 DNS；数字地址及 localhost 沿用本地处理。
范围、名单或服务变更由偏好监听更新配置；主开关或故障重建后的代理地址变化需要更新 WebView 代理覆盖。现有连接继续运行，后续解析读取新配置。设置页和备份导入共用域名规范化与校验入口，普通和无痕共用显式偏好；旧备份未提供的字段保持当前值。

## 诊断与统计

`App.telemetry` 安装未捕获异常处理器，初始不记录、不上报。`MainActivity.refreshTelemetry` 在引导、生命周期、设置和导入状态变化后重新判断资格。设置由 `BrowserPreferences.crashAndStatsEnabled` 保存，普通前台窗口由 `TelemetryManager.updateEligibility` 控制。[无痕契约](incognito-policy.md#数据归属)约束所有入口。

- 允许的窗口立即接受 Java 未捕获异常。进入该窗口 5 秒后，`TelemetryManager` 在 IO 调度器上检查历史退出原因和待发队列，持续前台时在下一 UTC 日界重查。每次请求通过 `BrowserNetwork.routed` 选择当前 DNS 路由，连接超时 4 秒，读写各 5 秒，整次调用 8 秒，禁止重定向和自动连接重试。可调试包默认不请求线上端点。
- Android 11 及以上通过 [setProcessStateSummary](https://developer.android.com/reference/android/app/ActivityManager#setProcessStateSummary(byte%5B%5D)) 标记普通前台窗口。仅匹配本机许可、当前构建版本和时间范围的最近一次主进程 [退出记录](https://developer.android.com/reference/android/app/ApplicationExitInfo#getProcessStateSummary()) 可产生 Native 或 ANR 事件。只使用原因枚举，不读取说明和跟踪文件，标记及精确时间不随报告发送。本机许可位于私有目录的 8 字节映射文件中，由 IO 线程打开。调用系统写入标记期间不占用前台状态锁，返回后复核窗口资格才发布本机许可。窗口暂停即将许可清零，下次进程仍可据此排除旧系统标记。
- Java 异常同步写入私有目录 `telemetry/crashes/`。单份最多 32 KiB，保留最新 5 份，检查时清除超过 14 天的文件。渲染进程仅在所属 WebView 仍有效且 `didCrash()` 为真时按 UTC 日去重记录。客户端写入和发送前、服务端写库前都校验字段白名单。Java 最多 48 帧，每帧为 `[类名, 方法名, 行号]`，其他事件的帧数组为空。旧文本报告不会上传。
- `/v1/ping` 每个 UTC 日首次尝试前记录日期，收到成功响应后确认当月和本地首次上报。服务端按收到日期与版本、API、WebView、架构、语言聚合。`daily_stats.first_installs` 保留旧列名，表示本地首次上报。无设备标识，响应丢失可能造成漏计或首报重复，不能精确去重。`daily_stats` 与 `crash_groups` 均以版本码和版本名共同区分版本，接受两段或三段数字版本。看板的滚动 30 天含当天，按上报人日展示前 50 个版本，本月按 UTC 自然月另算。
- `/v1/crash` 按事件类型、异常类型和前五帧生成分组指纹，结合版本号聚合。D1 的 `sample_message` 固定为空，`sample_stack` 保存结构化帧数组。看板的 `recentCrashes` 最多检查 `MAX_CRASH_GROUPS` 组候选，展示最近 `SUMMARY_LIMIT`（50）组通过逐帧校验的样本。`totalEvents` 统计全部留存事件，包含未展示的历史组。D1 跨实例限制同时留存的统计桶（200,000 个）与异常组（10,000 个）。缺少 `telemetry_row_counts` 中的计数行时按对应表实际行数判断容量，达到上限时仍可累计已有分组。Worker 在 D1 写入成功后返回 204，满额导致新分组未写入时返回 503，客户端保留待发崩溃报告。每日 UTC 03:00 清理最后出现超过 90 天的异常组和日期早于 400 天前的计数。应用不写 IP 日志，Worker 进程内限流只使用临时摘要。参见[部署与升级](releasing.md#统计服务部署)和[验证入口](testing.md#匿名崩溃与版本统计)。

## 下载与更新

### 下载归属与提交

`DownloadRequestCoordinator` 按标签文档管理待确认请求；`DownloadPresenter` 负责操作、文件打开与反馈。
一次性 `DownloadResponse` 在确认前归请求，认领后归传输；取消/导航关闭未认领流。已取得附件连接从等待确认到传输开始最多保留 30 秒（`DownloadResponse.hold`），确认后在剩余时间内最多等 5 秒获取并发名额（`download/DownloadManager.kt`）。WebView 主框架响应只有状态为 200 且不含 `Content-Range` 时才标记 `wholeResponse`；`HttpDownloadEngine.downloadResponse` 拒绝其他接管响应并按来源失效收尾，不把分段字节发布成完整文件。显式重试、单流下载和 `fetchTo` 通过 `requireWholeResponse` 拒绝 206 或带 `Content-Range` 的整文件响应。断点续传与并行分片由 `downloadRange` 校验范围。普通媒体子资源的 Range 读取与拖动仍走媒体拦截器，不经过这个整文件发布入口。
`DownloadHandler` 调度任务，`DownloadMetadataStore` 负责记录格式、迁移、隐私裁剪和重启恢复。
`DownloadMetadataStore.saveChanges` 将确认、暂停、重试和取消涉及的记录按 `entry.<id>` 写入偏好，空值表示删除。`load` 用这些增量覆盖 `entries` 全量快照后判断恢复资格。`saveLater` 按提交顺序编码全量快照，按 `revision` 只清除该快照已包含的增量，保留后续更改。
普通下载和网页文件发布后，`DownloadHandler.finishTransfer` 等待 `saveLater(confirmed = true)` 确认完成记录写入，再清理分片并发送完成通知。文件发布和记录写入分属两次操作。`persistMetadata` 包装在 `ExecutionException` 中的普通异常会被记录，随后仍执行收尾：已完成任务释放分片并发送完成通知，任务快照照常发布；只有任务已完成、异常原因属于可恢复存储失败（I/O、JSON、权限、SQLite 或跨进程异常）且 owner 与记录未变时，才尝试 `persistChanges` 补写，二次写盘失败同样记录后继续收尾。异常原因是 `CancellationException` 或 `Error` 时直接重抛，不进入上述后续收尾。持续写盘失败或补写落盘前进程退出时，记录仍可能停在旧状态。
`DownloadHandler` 在新增、移除或状态变化时发布完整列表快照并重建活动行位置；进度刷新通过 `updateProgressRows` 仅更新活动行，历史行沿用原对象与排序。

每个任务的 writer 负责临时文件和发布边界；取消/删除等待原 writer 结束再清理。
HTTP 连接随传输协程取消而关闭，使阻塞读取退出；关闭引起的 I/O 错误继续按取消传播。
更新下载链接复用任务 writer 锁和临时目录，先验证新响应及已保存区间，再提交新地址、断点并请求剩余区间。
详情入口在 IO 线程按需读取有效断点，提交时再确认；进度快照不读取断点文件，也不缓存该资格。
普通 HTTP 断点续传遇到 `HTTP 429` 时沿用临时错误重试策略，保留已验证的区间。不同资源的 ETag 不作为内容相同的证明。校验失败保留旧地址和分段，更新后的首轮续传不静默降级为完整重下。
页面生成文件通过 `PageFileDownload` 的 ArrayBuffer 通道逐块写入，使用不可请求的 `page-file:` 标记，重启不能续传。
`PageArchiveSaver` 使用 WebView 原生 MHTML 捕获，将临时文件交给同一下载确认和 writer。确认前由 `DownloadRequestCoordinator` 持有文件源，取消或离开文档时释放；确认后由下载任务持有，切换标签／退出无痕不取消。
`PageArchiveActivity` 独立只读渲染归档，禁用脚本和网络，浏览器标签的文件访问策略不变。

`DownloadSettings.externalConfig` 根据当前模式和目标构造外部下载配置。运行时自动选择协议，普通模式附带可用请求头，非内置模式允许符合条件的网页下载直接外发。`BackupDownloads` 保留旧的协议、跳过确认和请求头字段供备份往返。恢复时 `SettingsBackupCodec` 校验枚举、包名与组件名，`DownloadSettingsRepository.importSettings` 核对本机目标及已有授权，遵循[外部下载器规则](features.md#外部下载器)。

`MainActivity.submitDownloadRequest` 完成来源、权限、文件名和 Cookie 检查后，将可自动外发的请求交给 `DownloadRequestCoordinator.submitDirectExternal`。它与普通确认共享每个文档的待处理请求、拦截计数和 `MAX_IMPLICIT_DIALOGS` 预算。下载元数据就绪后先以 `DownloadHandler.existingTaskFor` 检查旧任务，仍属当前标签且无已有任务才尝试外发，回调会复核前台状态和接收方配置。指定应用成功启动后，按当前文档、`Request.identity` 与接收组件去重。`DownloadRequestCoordinator.onBrowserResumed` 标识新的前台周期，之后的重复请求进入手动确认，仍占用原文档预算。系统选择器同时只打开一个，返回后可再次选择。元数据就绪时若窗口已退入后台、选择的标签或接收方已改变，原文档保留下载确认。已尝试启动且目标无法打开时，提示并结束本次请求。

确认框通过 `ExternalDownloadCoordinator.launchExplicitFromPending` 校验协议和来源。`DownloadRequestCoordinator.launchPendingExternally` 在外部应用启动成功后释放原响应和目录授权，并关闭确认框。启动失败时保留原响应、已编辑的文件名及目录选择，用户可以继续内置下载。

`SettingsSheet` 保存下载器选择弹窗的打开状态，系统返回先关闭弹窗。`ExternalDownloaderDialog` 每次打开或窗口重建都重新查询候选，按包名显示选中项。查询期间只显示进度，查询失败保留原设置。

`ExternalDownloaderIntentBuilder.buildLaunchIntents` 将指定应用限定到包名和可选组件。系统选择器排除浏览器自身，主操作为 `ACTION_VIEW`，备用操作为 `ACTION_SEND`。文件名通过 `com.android.extra.filename`、`extra_filename` 和 `Intent.EXTRA_TITLE` 提供。请求头用 `headers` 字符串数组按名称和值交替存放，同时提供 `extra_referer`、`extra_useragent` 和获授权的 `extra_cookies`。`ExternalDownloadCoordinator.paramsOf` 和 Intent 构造器都会在无痕模式排除来源页和 Cookie。

文件发布由 `DownloadDestinationWriter` 统一处理 SAF/MediaStore，成功后才显示完成。
目录名称查询在任务锁外进行，授权与选择提交仍核对原确认所有者，取消后不提交旧结果。

### 传输与恢复

| 传输 | 入口 | 恢复与输出 |
|---|---|---|
| HTTP(S) | `HttpDownloadEngine` | Range、validator、长度、最终 URL 与分段边界一致才能续传 |
| FTP | `FtpDownloadEngine` | PASV、TYPE I、SIZE/MDTM；核对版本后 REST，无法确认同一实体则重下 |
| HLS | `HlsDownloadEngine` | 解析子列表、顺序合并、AES-128；播放列表摘要与已提交段落确定断点；容器识别决定最终 `.ts`/`.mp4` 与 MIME |

`DownloadManager.kt` 的 `DownloadHandler.retryTransfer` 对临时网络错误最多重试两次。本地创建、写入和检查点保存失败以 `DownloadStorageException` 直接报告 `DownloadFailure.STORAGE`。`HlsDownloadEngine` 的清单超过 `MAX_PLAYLIST_BYTES`（4 MiB）、子列表跳转超过 `MAX_PLAYLIST_HOPS`（3 次）或 `fetchKey` 收到完整但长度不为 16 字节的 AES-128 密钥时，按 `UnsupportedHlsException` 报告格式不支持。网络截断仍按传输失败处理。
断点使用原子写入，写入失败保持失败语义，保证恢复时读取的是完整快照。无痕退出的传输清理时序见[无痕实现入口](#无痕实现入口)。

### 应用更新

文本与更新请求复用 `BrowserNetwork` 的 OkHttp 客户端和代理选择；`readCancellable` 将协程取消绑定到实际 Call，直至响应消费及关闭结束。重定向、字节上限、校验和换源策略仍由调用方负责。

更新器与普通下载分开：更新逐跳复核来源白名单、摘要、包名、版本、SDK、ABI 和签名。
启动提示和设置页的 `UpdatePanelModel` 分别持有弹窗状态，共用进程内的 `App.updates`。`UpdateRepository`（`update/UpdateRepository.kt`）在 `app_updates` 偏好中保存最近一次通过文件和签名校验且确认 ABI 不兼容的记录；键值由 `incompatibilityKey` 按版本名、文件摘要与设备 ABI 集合构造，重启后仍跳过同一包。未取得 ABI 列表、校验失败和网络失败均不写此记录。已下载的更新包通过校验后直接复用。只有需要重新下载时才检查下载所需空间。
启动请求与待确认结果归 `BrowserSessionState` 的 `viewModelScope` 所有；每个浏览器会话一次，手动入口每次重新请求。
`UpdateRepository.check` 先读取 CNB 固定公开清单。清单失败、不兼容或没有新版时，再查询 GitHub 最新稳定 Release 与 SHA256SUMS。各来源的等待上限见[国内与海外更新验收](releasing.md#国内与海外更新验收)。服务端限流时间也保存在 `app_updates` 中。CNB 清单包含包名、版本、ABI、最低系统版本、大小与摘要，附件地址由固定仓库和版本构造。换源从头下载同版同摘要文件，本地写入失败、取消和校验失败不换源；CNB 的 versionCode 同时与实际安装包比对。
正式版本/附件的流程由[发布指南](releasing.md)维护。

## 过滤、外部调用与备份

### 过滤快照

`FilterController` 持有引擎快照与读写/释放所有权；订阅和手写规则一起进入快照。
预设来源由 `FilterSubscriptions.BUILT_INS` 定义，保存原站、加速地址和默认勾选状态，不包含 APK 规则资源。
`FilterController` 为新安装保存关闭状态；旧安装已有的开关优先，未写过总开关的旧订阅存储沿用之前的开启状态。
`App` 观察总开关。关闭时冷启动跳过订阅正文和引擎构建，首次导航无需等待过滤。打开过滤设置或导出时，`FilterSubscriptions.initialize` 按需读取本地配置与快照。开启后先应用已有规则，再补齐缺失的已勾选订阅。关闭时取消补齐协程。总开关与自动更新开关共同控制 `FilterUpdateJob`。
关闭过滤时添加、勾选和导入只保存配置；开启过滤时，单项首次启用下载成功后才保存开关。启动和导入按需补齐规则。
下载按 EasyList、EasyList China、其他订阅的顺序处理，缺失规则每下载一份即尝试重建引擎，常规刷新在批次结束后应用。`FilterSubscriptions.mutate` 在同一批次内按快照文件名复用已验证的正文，结束后释放临时引用。`FilterController.usesSnapshot` 确认来源与正文均相同时复用现有引擎。目标快照未生效时保留旧引擎，`firstBuild` 仍放行首屏导航，`deferredBuild` 留到下一次显式初始化或更新时重试。

`FilterSubscriptions.checkSize` 计算缓存总量时包含停用项，构建引擎时另计启用且可读的载荷与手写规则。已有记录超限时，`setEnabled` 允许纯停用，新增和重新启用仍需通过预算检查。
内置订阅先请求 `mirrorUrl`，网络或正文校验失败再请求 `url`；自定义订阅只请求其 URL。本地持久化失败和协程取消不触发换源。
HTTP ETag/Last-Modified 绑定 `validatorUrl`，只用于产生当前有效快照的地址；换源不携带另一地址的条件头。`TextDownloader` 在重定向链中只有当前地址仍与起点同源时才发送已有验证器并接受 304；跨源后的 200 正文可以正常使用，但其 ETag/Last-Modified 不会返回给订阅仓库，因此不会把末跳验证器记到起点或 `validatorUrl`。同源重定向和直接请求的 304 保持原语义，旧记录的校验头仍归原站。
有效快照存入应用文件目录，失败保留上次有效内容；自定义订阅转为预设时按新 id 重存有效内容。新增来源时同步默认勾选、数量上限和许可证。
AdGuard 使用官方 Chromium 预编译订阅；引擎不解释源仓库的平台条件。
手动屏蔽匹配、规则有效性、分组与 Rust 接收语法必须一致。
规则统计复用实际加载器，在加载网络规则时排除错误页散文，避免重复解析和复制整份文本；统计结束后先释放网络索引，再统计元素隐藏规则，正常引擎加载的接受规则不变。
元素隐藏样式 `cosmetic-style.js` 的 `MutationObserver` 持续观察 `document` 的 `childList` 子树，以便网页替换 `head` 或覆盖 `adoptedStyleSheets` 后及时恢复隐藏样式，并在顶层文档和 `http(s)` 子框架应用原生 CSS `:has(...)`（含域名限定 `#?#` / `#@?#`）、`:style(...)` 自定义声明、6 个受限参数化 scriptlet 以及带节流与单规则节点预算的 `:has-text(...)` 过程式隐藏；关闭站点过滤时顶层文档同步还原样式与过程式隐藏节点，已执行的 scriptlet 与跨源子框架需刷新页面后清除。`BrowserPageHost.install` 与 `onPopupContentsAttached` 先挂载 `UserScriptRuntime`、媒体、下载与密码等内部通道，最后挂载 `CosmeticFilterRuntime`，让内部引导先捕获原生 `JSON.parse` 与定时器。脚本或存储值变化触发 `UserScriptRuntime.refresh` 时，用户脚本重新注册后也会重新挂载元素过滤，保持下一次文档加载的执行顺序。`$redirect` / `$redirect-rule` 与 `$badfilter` 由 `rust/adblock` 与 `FilterController.evaluate` / `stubResponse` 提供（`$badfilter` 跨订阅与加载顺序精确废止同义规则），`$removeparam` 在 `MainActivity.onMainFrameNavigation` 主框架 HTTP(S) GET 导航前按目标网址由 `FilterController.cleanUrl` 剥离跟踪参数，并交由 `RemoveparamNavigationGuard` 防止重定向或脚本跳转循环。它按最近访问顺序保留最多 32 个标签（`MAX_TABS`），每个标签在 5 秒窗口（`DEFAULT_WINDOW_MS`）内保留最多 4 条改写目标（`MAX_ENTRIES_PER_TAB`），关标签时清理。`PageNavigator.loadObserved` 统一准备导航，并转发请求中观察到的合法 `Referer`。

### 外部应用

外部 App 由站点确认、手势边界、节流与 Intent 清洗控制；可用 scheme 由系统解析。
清除显式 component/selector/package 和 URI 授权，限定 BROWSABLE；网页 fallback URL 由浏览器消费。
`QUERY_ALL_PACKAGES` 用于显示目标 App 名称与本地枚举外部下载器候选（`ExternalDownloadCoordinator.loadCandidates`），不用于上传应用清单；分发渠道的政策需在实际发布时单独核对（IzzyOnDroid 直接分发说明见[发布指南](releasing.md#izzyondroid--f-droid-元数据准备)）。

### 备份与密码

`SettingsDocuments` 持有系统文件选择器、导出提示和导入预览，`MainActivity` 只提供普通标签快照并刷新导入后的运行态；`SettingsExportResultDialog` 通过 `ExportNotice` 展示导出结果。其中 `missingGroups` 是文件未携带的全部组（未选组与失败的已选组），`failedGroups` 只列读取或校验失败的已选组，未勾选不等于失败。恢复提示使用 `ApplyResult.displayApplied`／`displayFailed`：底层搜索仍一次写入并记入 `applied` 的 `search`，展示按文件实际包含的 `webSearch`／`imageSearch` 半组展开为 `SettingsBackup.ALL_GROUPS` 口径。
已确认的恢复由 `App.runSettingsImport` 持有。后台书签同步正在写入时，`SettingsTransfer` 等待当前写入结束后应用备份。同时确认另一份备份会收到操作进行中的提示。
`SettingsTransfer.collectMigration` 在没有缺失组时输出格式 3（`SettingsBackup.PASSWORD_VERSION`，增加密码库，`backup/SettingsBackup.kt`）。手动备份存在未选组或失败的已选组时输出格式 4（`PARTIAL_VERSION`，字段见下）。格式 2（`SettingsBackup.MIGRATION_VERSION`）仍可导入，复用原设置 DTO，并携带显式列出的普通浏览器数据；`LibraryBackup` 用事务保留库的身份、层级与排序。
脚本由 `UserScriptStore` 恢复源码、资源和普通 GM 值，下载由 `DownloadHandler` 恢复不可续传的 `recordOnly` 记录（导入时与 `load` 同样净化文件名、MIME 与目录标签）；不复制 WebView Profile 或设备文件路径。
新文件完整校验后由 App 进程协程逐组应用，结果交给当前窗口；不存在跨数据库／文件／偏好存储的全局事务，失败按组报告。
`EncryptedBackup.decode` 在同一次导入的预检和解码之间复用 `ImportKey`，两遍核对 `salt` 与 `iv` 并分别进行 GCM 认证。`EncryptedBackup` 在设置 DTO 外包裹 PBKDF2-HMAC-SHA256／AES-GCM 认证加密信封，解密成功后才解析和预览；含密码的明文文件不由文档入口导入。
密码导入先按目标库当前保护方式生成密文，确认后的写入随 App 进程任务完成；密码组使用单文件原子替换，其失败单独报告。
`PasswordStore` 是进程唯一写入者，主密码模式只在解锁期间保留派生密钥，默认模式使用 Android Keystore。库放在 noBackupFilesDir，不依赖系统备份搬运设备密钥。
`BrowserPageHost` 在页面首个文档前安装密码通道，支持时使用隔离执行环境；网页来源取自 WebMessage，密码发回原 frame 的 reply proxy。仅隔离脚本报告顶层 HTTPS 页的用户操作时允许直接填入唯一匹配账号，其余受支持的网页需用户选定账号。
分步登录在提交或点击登录／下一步按钮时记录识别到的账号，同源后续密码页沿用；全屏浏览也能触发表单填充，视频全屏不展示填写交互。
`PasswordAccess` 只持有当前窗口的解锁动作，后台清除未确认表单及对话框；配置重建不锁定进程密码库。
格式 1 仍支持缺失字段保留、显式空列表清空和书签／历史合并；权限不从任何备份授予。
过滤订阅等待初始化后采集规则快照；导入后只下载仍缺失的已启用规则。

完整导出由 `SettingsTransfer.collectMigration` 生成，并以短生命周期的 `MigrationExport` 交给加密入口；原始编码不进入导出结果界面。`collect` 逐组读取设置（`browser`、`home`、`webSearch`、`imageSearch`、`downloads`、`filtering`、`sites`）并把失败组记入 `skippedGroups`；迁移数据与 `passwords` 也按具名分组读取。手动备份调用 `partial = true`：未选及读取失败的稳定 ID 写入 `missingGroups`，另用 `MigrationExport.failedGroups` 只记录失败的已选组；没有任何缺失时 schema 为 `PASSWORD_VERSION`（3），否则为 `PARTIAL_VERSION`（4）。默认完整路径要求所有分组，缺组时抛出 `SettingsBackupException`。
`SettingsBackupCodec.prepareExport` 先构造根 JSON 文档（`encodeRoot(streamingLibrary = true)`，库字段保持 `LibrarySnapshot`，不转回对象树），再校验元数据长度、`validateMigration`（完整路径要求全部设置组，部分路径跳过缺失组的必需性并校验过滤快照）、逐组重读设置 JSON、`BrowserMigrationCodec.validateExport`（缺失组跳过）与密码组解码；部分路径最后用 `presentGroups` 对照 `missingGroups` 做互斥、全覆盖校验。未声明的缺失、同时写入又缺失的冲突、未知或重复 ID、不完整的分组都会被拒绝。`SettingsBackupCodec.decode` 对版本 4 读取 `missingGroups` 后按缺失组跳过解码；`webSearch`、`imageSearch` 是搜索对象的两个独立部分，均在 `SettingsBackup.ALL_GROUPS` 中列全。导出预检、保存结果与恢复预览通过 `backupCategories` 和 `backupGroupTitles` 展示完整类别名。部分类别的成员名取自 `backupItemTitle`，单个设置组的导入结果与旧格式标签取自 `settingsGroupTitle`。顶层已知单值字段（`format`、`schemaVersion`、`appVersion`、`exportedAt`、`settings`、`missingGroups`、`migration`、`passwords`）重复出现即拒绝，未知扩展字段仍忽略；`speechRate` 归属 `preferences` 组，缺组时拒绝。`prepareExport` 的搜索校验失败只归于实际失败的 `webSearch`/`imageSearch` 半组。`LibraryBackup.read` 跳过不参与恢复的未知表；`SettingsBackupCodec.decode(open)` 复用预检得到的 schema，不需要的迁移/密码字段直接跳过而非缓存于 `early`。
加密入口把文档流式写入 AES-GCM，再由 Base64 流式写入调用方的输出流，不创建完整 JSON 字符串、明文字节数组或 Base64 字符串。迁移库（`BrowserMigration.library`）是 `LibrarySnapshot`（`backup/LibrarySnapshot.kt`）：`LibraryBackup.collectSnapshot` 在一个读事务内用 `SnapshotWriter`（`backup/SnapshotWriter.kt`，直接写 UTF-8 字节，绕开 `JsonWriter`／`OutputStreamWriter` 的逐字符路径）按默认 64 KiB 分块写为规范 UTF-8 JSON（键顺序 `bookmark_folders`/`bookmarks`/`history` 与行数组同旧格式），不再创建书签/历史 JSONObject/JSONArray 对象树；`BackupJson.writeTo` 在 `migration.library` 位置把快照字节直接写入明文流，其余非库子树仍走 `JsonWriter`。`prepareExport` 使用 `encodeRoot(..., streamingLibrary = true)`，不把快照转回对象树；默认 `encodeRoot(backup)` / `BrowserMigrationCodec.encode` 仍可转树供测试和小调用方。导出所需的设置对象、脚本列表与过滤快照仍驻留（脚本上限 `UserScriptStore.MAX_TOTAL_BYTES` 12 MiB，过滤快照上限 `FilterListFormat.MAX_TOTAL_BYTES` 32 MiB；`FilterSubscriptions.exportBackupSnapshot` 在同一 `mutex` 持有内一次抓取订阅清单、手写规则与规则文件快照，避免与后台更新错位）。翻译 API 密钥由 `TranslationSettingsRepository` 使用 Android Keystore AES-256-GCM 密钥（别名 `pure-browser-translation-keys`）加密落盘，升级后首次加载自动将旧明文迁移为密文并清除明文字段，无法解密的字段显示为空并提示重填或主动清除。`TranslationController` 在 IO 线程串行读写设置，同批保存复用一把密钥，仅在密钥永久失效时重建。导出时已解密的字段随整份备份加密，导入时重新加密落盘。

`App` 以 `loadAsync = true` 构造 `DownloadHandler`，在 IO 线程恢复下载元数据。冷启动期间，下载确认与 `DownloadPresenter.retry` 经 `afterMetadataLoaded` 在后台等待 `metadataReady` 后回主线程执行；主线程调用的 `cancel`、`pause`、`delete` 在元数据未就绪时转入后台 `transferScope` 等待后执行，`pauseActiveTransfers` 在未就绪时直接返回，`updateLink` 在 `Dispatchers.IO` 等待与重启，`SettingsDocuments.preview` 将 `canImportRecords()` 移至 `Dispatchers.IO`。`enqueueOrGetExisting`、`existingTaskFor`、`fileToOpen`、`exportRecords`、`canImportRecords`、`importRecords`、`releaseUnusedDirectoryGrants`、`close` 以及直接同步调用的 `retry` 仍需在后台线程或 `metadataReady` 完成后调用。切换或结束无痕会话只处理内存中的身份与本会话任务，列表在恢复完成后发布。

`LibraryBackup.validate(LibrarySnapshot)` 与旧 `validate(JSONObject)` 共享逐行校验 helper，校验不因表示变化放宽；`prepareExport` 的分组复读按组临时分配，`EncryptedBackup` 不额外复制整份明文或密文。
`EncryptedBackup.decode` 用 `ImportKey` 在一次导入中只派生一次密钥：常规字段顺序下第一次打开流式解密、验证 GCM 标签并记录每个 `VERIFY_BLOCK_BYTES`（64 KiB）块明文的 SHA-256，第二次打开在 `VerifiedBlocks` 逐块核对摘要的同时由 `SettingsBackupCodec.decode(reader)` 物化并校验字段；旧版 `data` 位于 `salt`/`iv` 之前的字段顺序会先做一次只读头部的扫描，共三次打开。`DECODE_BUFFER_BYTES`（8,190）按 Base64 每组 3 字节对齐，避免 Android 10–13 在填充尾部跨缓冲区时重复输出。`BackupJson` 读取严格 UTF-8，保持 BOM、深度、数字精度、尾部内容及字段校验。
明文设置文件 `SettingsBackupCodec.decode(open)` 打开两次：`precheck` 只解析到结束并计数，第二次物化后比较字节数与 SHA-256 摘要。加密文件不经过该入口，而用上述 GCM 标签与块摘要核对。文件不设总容量上限；导入时 `SettingsBackupCodec` 对 migration 的 `library` 字段用 `LibraryBackup.read(JsonReader)` 流式读取（内部同样用 `SnapshotWriter` 规范化）并校验为 `LibrarySnapshot`（分块，大小约等于该库 JSON 的 UTF-8 字节），其余 migration 字段仍是小的 JSONObject；未知字段跳过、重复键 last-wins、整数与 Double token 区分、schema/missingGroups 出现在任意顺序等旧语义保留。云同步与云端凭据边界（`CloudSyncCoordinator`）：
- `CloudSyncSettingsRepository` 的 `cloud_sync_settings` 只存非敏感端点、用户名、HTTP 开关、保留份数与书签同步选项／上次同步状态，不进入 `SettingsBackup` 15 组。`CloudSecretStore` 在独立 `webdav_secret_store` 中保存 `enc_webdav_password`、`enc_floccus_passphrase` 和授权自动备份后的 `enc_backup_password`，使用 Android Keystore AES-256-GCM（AAD 为 `pure-browser-webdav-key-1:<field>`），复用 `PasswordCrypto.seal/open`。`CloudSecretStore.isPermanentKeyLoss` 识别永久失效后，先读取仍可解密的字段，再用另一密钥重新加密。`pure-browser-webdav-keystore` 与 `pure-browser-webdav-keystore-secondary` 交替使用，`secondary_key` 与密文、账号绑定在同一次偏好写入中保存。旧安装默认使用前者。设置保存失败时 `updatingSecrets` 回滚密文、密钥选择及读取错误状态，保存成功后才清理旧密钥。凭据操作在 `Dispatchers.IO` 执行，明文字节数组用完清零。
- 手动上传备份密码由 `CloudSyncCoordinator.uploadEncryptedBackup` 在启动协程**同步 `copyOf()` 自有副本**（因 `SecretDialog` 在 `onSubmit` 返回时立即清零其 `chars`），协程 `finally` 清零自有副本；主密码库未解锁等待期间 `ownedPassword` 由 `onCancel`（解锁弹窗取消／`PasswordAccess.clear()`／`onStop` 丢弃待处理动作）负责清零，不能用外层 `run` 协程完成回调清零（未解锁分支 `action` 尚未执行外层协程就先结束），上传临时文件在 `finally` 中删除；`app.importInProgress` 进行中拒绝启动云上传并提示；手动上传用 `collectMigration` 生成 schema 3 完整快照，定时备份由 `collectScheduledBackup` 收集，关闭会话恢复时生成省略标签组的 schema 4 快照。两者均由 `EncryptedBackup.encode` 写入私有缓存文件，`PUT` 成功后由 `CloudSnapshotPolicy.pruneCandidates` 选出最旧的超额快照。自动清理优先用强 ETag 发出 `If-Match`，否则用有效修改时间发出 `If-Unmodified-Since`。两者均不可用时跳过该文件。用户在备份列表确认删除时，`CloudSyncCoordinator.deleteSnapshot` 按选定的远端路径直接删除。恢复通过 `getToFile` 流式下载至私有缓存（上限 `WebDavClient.DEFAULT_MAX_DOWNLOAD_BYTES`），调用 `SettingsDocuments.importFromCloudSnapshot` 进入现有解密密码 `SecretDialog` 与 15 组预览，临时文件归属随即移交并在解码完成／取消／`onDestroy` 删除；交接前检查 Activity 处于 `STARTED`（否则取消并删临时文件），`importFromCloudSnapshot` 检查无其他导入/导出/预览弹窗后返回 Boolean，拒绝时由协调器反馈进行中状态。
- `WebDavClient` 默认关闭 OkHttp 自动重定向，手动最多跟随 `MAX_REDIRECTS`（5）跳：仅当目标与原始 origin（scheme、host、有效端口）完全一致且不降级时继续，`307/308` 保持方法与请求体，`301/302/303` 仅跟随 `GET/HEAD`；`MKCOL` 只把 `405` 视为已存在；`PROPFIND` 解析以 `response.request.url` 作为最终请求地址处理相对 `<href>`，且仅返回仍位于 `baseUrl` 路径前缀内的条目相对路径以保证后续操作可回填；跨源或降级重定向在发出目标请求前关闭响应并抛 `WebDavException`。Basic 认证按请求显式设置，不使用 `Authenticator` 也不配置 `CookieJar`。XML 用 `XmlPullParser` 开启命名空间处理并关闭 `process-docdecl`，以 `namespace == "DAV:"` 和本地标签名识别节点；`<href>` 按 `/` 分段 `Uri.decode` 后拒绝 `.`、`..`、含 `/`／`\`／NUL 的分段、非目标同源及非集合直接子项（Depth 1 同时忽略集合自身条目）。所有路径参数均为相对 `baseUrl` 的解码路径（`pathSegments` 拒绝 `.`／`..`／反斜杠／NUL）。
- `CloudSyncCoordinator.performBookmarkPull` 按策略分派。单向导入通过 `BookmarkFileParser` 解析 XBEL／HTML；`MERGE` 向所选目录导入，`MIRROR` 由用户确认后在事务中替换整个书签库。
- `BrowserDatabase` v4 按文件夹约束网址唯一性。`BookmarkSyncStore` 持久化同步源、共同基线和本地／远端 ID 映射，`TwoWaySync` 通过 `SyncXbel` 读写桌面文件，使用 `mergeBookmarks` 计算三方合并。无冲突时分别合并标题、网址和父目录；标题或网址冲突时保存两端各自的标题与网址，父目录冲突只选一端父目录而不产生副本。`MergePlan.needsReview` 由移除数（`MergePlan.removals`）与本地未编辑书签被远端替换网址数（`MergePlan.urlReplacements`）共同达到阈值触发，阈值以下的少量网址替换不会触发确认（已知取舍）。`SyncXbel.mayHaveLostIds` 为真时 `TwoWaySync` 直接返回 `bookmark_sync_missing_ids` 失败，不改写远端也不推进基线。同一目录内，书签和子目录分别比较共同条目的相对顺序，新增和移入条目按所在一端的间隙插入。创建文件使用 `If-None-Match`，覆盖已有文件使用强 ETag 和 `If-Match`。`BookmarkSyncLock` 在请求创建锁前保存本次令牌，按服务器、账号和书签路径区分。同一来源复用私有探测文件，清理必须有强 ETag。若发现内容已被替换，保留该文件，下次换用新路径。已知例外为服务器始终缺少强 ETag 时，原路径可能留有一份探测文件。重新同步时，仅在远端锁内容匹配本机令牌且具有强 ETag 时条件删除该锁；旧版创建的锁缺少令牌，需人工确认。持有自己的锁才写入，412 后重新读取与合并一次。
- `TwoWaySync` 执行网络请求时不持有本地书签库锁，导入和备份可同时进行。发出条件写入前重读本地树，本地提交按 `SettingsTransfer.withCloudLibrary`、`CloudSyncCoordinator.saveMutex` 的顺序加锁。只读远端时复核导入代次。远端 PUT 成功后，等本地导入释放库锁，再核对账号、文件、范围、策略和书签库版本。只恢复主题等无关设置时仍保存已上传条目的 ID 映射，以免下次把刚删除的书签当作远端新增。`CloudSyncConfig.libraryRevision` 在书签库恢复时递增，使旧目录、自动同步草稿及旧任务的状态写入失效。已知例外为服务器已收到的写入无法通过本地恢复撤回。
- `SyncXbel.write` 按父目录和节点种类保留相对次序未变的最长子序列，其余节点按合并结果插入。已知例外为手机端没有分隔符的位置字段，同一次排序存在多种等长子序列时，无法还原唯一的拖动意图。
- `CloudTasks` 由应用进程持有，处理普通前台触发、双向模式下的书签编辑和密码库解锁后的到期备份。`CloudJob` 使用联网周期任务 4108（每小时检查书签同步）和 4109（每六小时检查备份是否到期），用户选择的备份间隔由 `backupDays` 定义。

`LibraryBackup.restore(context, LibrarySnapshot)` 逐行解析快照在同一事务内写入，失败回滚。导入期间，`LibrarySnapshot` 占用随实际库数据的 UTF-8 字节数增长。分块只限定单块大小，整份快照、设置对象、脚本和过滤快照仍驻留内存。脚本与过滤快照的分组上限见上文。`SettingsTransfer.apply` 只应用文件中实际存在的组：`missingGroups` 中的组跳过恢复，也不计入 `ApplyResult.failed`；`unmigrated` 只列文件实际包含但未写入的组。

## 本地文件查看

### 文本与只读预览

`PlainTextLoader` 只读取获授权的单个 URI；`TextFormat` 根据 MIME 和通用文本文件名选择展示方式。
外部文件入口由 `text/IncomingDocument.kt` 的 `acceptsIncomingDocument` 核对调用方授权。Android 15 起使用系统调用方权限查询，旧版本同时要求读取授权标志及待打开 URI 出现在 Intent data 或 ClipData 中，不能用另一个文件的授权替代。迁移交接 Provider 不作为浏览文档。已经接收的文档与本地 HTML 原文通过非导出的 `InternalTextViewer` 别名交给同 UID 查看器，无需重新向自身转授 URI 权限。
`TextPreview` 在后台生成 Markdown / JSON / XML、CSV／TSV 表格与配置文件高亮的展示标记，原始文本单独保留，切换和复制不会从 DOM 反向提取。
原文经过 HTML 转义，文件 URI 不直接交给 WebView。XML 复用源码高亮预算；配置文件高亮只处理预算内前缀，其余文本原样显示；JSON 生成标记超过预算时回到完整原文，限制高亮节点数量。
查看器查找复用 `FindBar` 与 WebView 原生查找 API；文档加载完成后查找当前展示文本，切换预览或原文时重新计算匹配，不开启 JavaScript。
`markupPreview(numbered = true)` 对本地 HTML 原文转义并加行号，超出 `SourceHighlighter.MAX_SOURCE_CHARS` 的部分保留纯文本。

查看器的 WebView 不执行 JavaScript，也不读取网络或本地资源；HTML 原文复用该查看器，关闭后返回原标签，不替换其 WebView。

### HTML 与资源授权

外部输入由 `MainActivity` 调用 `acceptsIncomingDocument` 核验。Android 15 及以上通过 `initialCaller` 或 `currentCaller` 核验传入 URI；无法核验时，只有 `canReselectHtml` 命中的打开请求才启动系统文档选择器。授权通过后，仅在 MIME 为空、`application/octet-stream` 或 `*/*` 时对 `content://` 再调用 `contentResolver.getType` 补查类型。系统选择器返回的外部文件 URI 经 `dispatchLaunch` 进入原有会话和编辑器退出检查。读取授权与目录授权的用户行为见[HTML 与资源文件夹](features.md#html-与资源文件夹)。

`BrowserSessionState.openLocalHtml` 在 IO 线程调用 `LocalHtmlDocument.open`。内容流可打开而文件名查询受限时，虚拟地址使用 `index.html`。`LocalHtmlDocument` 保留单个临时授权 URI，挂在 `TabState` 上；`BrowserPageHost` 给对应 WebView 绑定
`WebViewAssetLoader`，在每文件独立的虚拟 HTTPS origin 下返回原始字节。未授权资源目录时主文档挂在探测路径（`PROBE_SEGMENTS`：`__p0__/__p1__/__p2__/__p3__/__p4__/__p5__/<name>`，按归一化后剩余探测段推断最多 5 层上级引用），以便在 Chromium 折叠 `../` 之前记录所需的上级目录层数（`neededUpLevels`）；缺少授权时由 `directoryPrompted` 限制只弹一次非阻断提示，点击或从「更多工具」手动进入 `requestLocalHtmlDirectory` 时校验当前模式、当前标签与同源（自动提示另校验 `resourceTree == null`）。用户选择资源目录后，`LocalHtmlResources.locateFile` 在所选目录树内执行有界 BFS（`MAX_SEARCH_DEPTH` = 5、`MAX_SEARCH_DIRS` = 64；跨 authority 指纹比对另受 `MAX_SEARCH_CANDIDATES` = 64 与 `MAX_FINGERPRINT_BYTES` = 16 MiB 限制）：同 authority 优先按 `DOCUMENT_ID` 匹配，其他来源按名称候选与内容指纹比对。定位后经 `LocalHtmlDocument.applyDirectory` 将虚拟 URL 重映射到树内相对路径，并按 `DirectoryFailure`（`NOT_FOUND` / `TOO_SHALLOW` / `UNAVAILABLE`）区分失败原因。再次更换目录时，`LocalHtmlDocument.remapUrl` 对扩大的父目录或缩小的子目录按公共前缀平移路径，无法可靠映射的相对路径由 `BrowserSessionState.saveLocalHtmlDirectory` 回落到 `opened.url`。关联资源通过 DocumentsProvider 子节点查询解析（精确匹配优先，大小写不敏感回退），未授权或不存在的路径返回 404；
WebView 的全局 file/content 访问保持关闭。标签沿用普通／无痕 Profile 与销毁流程，URI 和虚拟地址不进入持久化标签元数据。
同一标签组中的本地子标签和目的地尚未知的弹出页继承文件引用，明确打开远程地址的子标签不继承；弹出页在 Chromium 接管前绑定加载器，后台标签在首次显示时绑定。
仍在运行的后台弹出页／打开者沿用同一文件请求入口；原文查看和文件分享仅匹配该授权文档本身。
加载器绑定保留给后退恢复；子资源请求须同时满足顶层文档同源、请求的 `Origin`（或 `Referer`）同源，否则返回 404，避免远程顶层页或 iframe 沿用目录授权。WebView 拦截接口不提供发起请求的 frame，不能单靠顶层地址判断。本地响应使用 `Referrer-Policy: same-origin`，默认仅向同源资源提供来源，不在跨源导航和请求中外发虚拟地址。

资源目录及文档相对路径（`tree` + `dir:`）由 `LocalHtmlResources` 保存，`LocalHtmlDocument` 在既有虚拟来源中按目录子节点读取资源。文件读取、授权和界面恢复按以下归属协作：

| 环节 | 状态与处理 |
|---|---|
| 打开文件、选择目录 | `BrowserSessionState` 持有待处理文档、授权保存任务及未呈现结果，Activity 重建后仍归原会话／标签 |
| 恢复前台 | 复用空主页或创建标签，应用对应刷新与反馈；`BrowserSessionState.saveLocalHtmlDirectory` 成功后更新普通与无痕标签中同一 `LocalHtmlDocument.uri` 的所有实例（同步重映射 `tab.url` 并保留 query/fragment），对仍显示对应本地来源（`sameOrigin`）的标签设置 `reloadOnSelect`，后台页回到前台再加载新资源。路径变化时 `TabState.discardSnapshotsForNavigation` 清除旧历史快照与预览图，等待重载期间旧 WebView 不回写标签状态 |
| 连续请求、会话退出 | 各次打开分别保留结果；无痕退出使旧会话结果失效 |
| 目录访问与清理 | 目录查询在共享锁外执行；获取、保存读取授权与下载目录清理共用锁，清理保留显式授权的网页资源目录 |

## 开发工具编辑

### 采集与消息通道

`DevToolsSession` 的消息监听器随 WebView 在首个文档加载前安装，页面销毁时移除。
停止增强采集时，`DevToolsSession.disable` 结束 `NetworkDetailStore` 中尚未完成的详情采集。已取得的正文、既有记录与当前 DOM 访问器保留。停止采集不表示网页请求失败。
监听器在整个 WebView 生命周期中保持稳定，避免启停采集时重建其他页面通道、影响锁屏媒体消息。

`DevToolsSession`（`devtools/DevToolsCaptureSession.kt`）通过 `NetworkLogStore` 的记录 ID 关联列表与详情。切换文档时，`beginPage` 保留提前到达的新主请求，淘汰记录时由 `onEvicted` 移除对应详情。`storeDetail` 只为列表中仍存在的 ID 写入详情。

`NetworkLogStore`（`core/NetworkLogStore.kt`）在同一次 `buffer.edit` 中匹配并更新原生错误记录，返回的 ID 供详情使用。匹配字段是日志中的 URL、方法和 `isForMainFrame`。已拦截、已有状态码或错误码的记录及页面脚本记录不参与。WebView 回调未携带此日志 ID，同条件下选最近一条符合条件的记录。完全相同的并发请求或跨文档迟到的回调仍可能归到另一次请求（**已知例外**，受限于 WebView 原生回调未暴露请求 ID）。

### 编辑与界面状态

开发工具的编辑使用原有 `DevToolsSession` 和文档标识，提交前在主线程检查文档归属，页面内再次核对文档实例或存储 origin。
元素拾取共用原有通道；检查模式只高亮，返回节点身份，不按 CSS 选择器猜测节点。面板窗口隐藏期间保留路由与 Compose 状态。

`ConsoleLogStore` 按 WebView 分开保存日志。新文档开始时清空对应缓冲，释放页面时删除缓冲，切换普通与无痕模式时清空所有缓冲。命令回调按会话与 `capture.documentId` 归属判断，同文档地址变化保留已有输出。

开发工具根组件保留当前会话的 DOM／源码读取状态和当前文档的存储快照。页签 UI 的筛选、滚动位置通过现有 SaveableStateHolder 保留；完整导航更换文档时重新读取。
存储值编辑复用 `DevToolsEditDialog`；值超过 `DevToolsBudgets.LARGE_VALUE_EDIT_CHARS`（262,144 字符）时，对话框一次显示 `LARGE_VALUE_PAGE_CHARS`（32,768 字符）的一页，用「Previous／Next」和 `dev_text_page` 指示切换；`LargeTextEditSession` 仅修改当前片段，保留其他片段。提交时合并完整值。若编辑后长度降至 `LARGE_VALUE_EDIT_CHARS` 以内，立即合并并切回单页编辑。选区限于当前页，跨页选择不提供。完整读取由 `StorageTab.kt` 的文件级函数 `readAll` 按 `DevToolsBudgets.STORAGE_VALUE_READ_CHARS` 分页累积，复制与编辑共用同文件的文件级声明 `MAX_COPY_CHARS`（8×1024×1024 UTF-16 字符）上限。
详情沿用同一状态所有者，编辑后重读目标，删除后返回列表。
Cookie 属性优先通过 `CookieManagerCompat.getCookieInfo()` 读取；接口缺失时提供名称和值，缺少的属性保持未知。
DOM 节点在已缓存分支之间移动时，列表只显示一次该节点并提示刷新；刷新后重新读取实际层级，避免同一节点身份生成重复列表键。

DOM 强引用缓存最多 `MAX_NODES`（20,000）项，节点路径记录最多 `MAX_RECORDS`（40,000）项并按路径总量 `MAX_PATH_INDICES`（1,000,000）淘汰；详情响应预算为 `MAX_DETAIL_CHARS`（262,144）字符，超限返回可见错误，不截断可编辑属性。四个上限定义在 [devtools-capture.js](../app/src/main/assets/devtools-capture.js)。

DOM 源码沿用 `SourceReader` 的单次读取预算，`SourceViewerState` 按滚动需求追加高亮代码块，`LazyColumn` 仅布局可见块。刷新或导航使旧读取失效，追加前核对源码快照标识，避免拼接不同快照；导出在打开系统保存框前绑定文档和源码快照，返回后确认仍有效再逐块写入文件。

菜单站点过滤复用 `SiteSettingsRepository` 的普通／无痕共享显示偏好及保存错误处理，成功后通过既有站点应用与刷新流程更新网络、元素隐藏；全局开关仍由 `FilterController` 拥有。

## 用户脚本执行边界

`UserScriptRuntime` 在外层绑定已授权 API，在内层同一函数作用域执行 `@require` 与用户源码，允许脚本声明与 API 同名的局部变量并保留依赖共享作用域。GM 存储仍使用 JSON 值；异步 `GM.setValue` 将不可序列化值报告为 Promise 拒绝，旧同步接口记录警告，不返回虚假的保存成功。

`BrowserSessionState.scriptEditor` 在会话内存中保留源码、原稿、选区、滚动位置和首个待答复的 `ScriptEditorExit.Target`。窗口重建后由新窗口接管，确认放弃后才执行待处理目标，继续编辑则取消该目标。大源码与旧窗口回调均不写入 Activity Bundle。

`userscript-runtime.js` 的 `applyJournal` 将尚未确认的同键写入叠加在 `confirmed` 上，保证写后立即可读。`UserScriptStore` 每次原子提交分配单调递增的原生提交序号（`ValueChange.commitSeq`），变更广播与成功写回执携带同一 `commitSeq`；`settleJournal` 与 `notifyValue` 按各键最近确认的原生提交序号 `confirmedCommit` 忽略更旧的确认结果，同时用本地 `confirmedSeq` 只遮罩更旧的未确认本地写入（不把远端事件设为当前本地写入序号而吞掉尚未确认的本地写）。连续写入全部失败时回到最近确认值，原本不存在的键恢复为不存在。

文档消息入口在来源、令牌、脚本和大小校验通过后，只对 `set`、`delete`、`setMany`、`deleteMany` 四种写入检查 `UserScriptRuntime.MAX_PENDING_WRITES`（32）；JS 运行时同样只对这四类写入维护 `pendingWrites` 计数，达到 32 个未完成写入时第 33 个写入在本地以 `GM storage unavailable or busy` 拒绝（原生侧队列满时以 `Too many pending writes` 明确失败），队列满时菜单、剪贴板 RPC 及 `abort`、`leave` 等其他消息仍被分派，离开时回收 frame 及任务；文档离开时已受理但未完成的存储写入仍随所属作用域完成或取消并归还名额（JS 的 `pagehide` 清空 `pending` 时统一经 `dropPending` 回收写计数）。

`UserScriptServices.frame` 仅在 `hello` 时建立文档通道。`userscript-runtime.js` 在 `pagehide` 发送 `leave` 后停止接受新操作，前进后退缓存恢复时由 `pageshow` 重新握手。旧 WebView 不支持独立回复的子框架沿用原有存储确认路径。

`UserScriptServices` 按脚本、文档和原始 frame 持有网络 Job、菜单命令及临时连接许可。导航、脚本停用或替换、窗口销毁会释放所属任务与回复通道；无痕请求另核对捕获的 `PrivateSession`，旧请求不能操作后续会话。`UserScriptStore.changes` 将已提交的值变化发给同一脚本和同一会话中的运行实例，并区分本地与远端变化。

支持 `JS_INJECTION_IN_FRAME_AND_WORLD` 的 WebView 通过原 frame 的 reply proxy 调用文档开始时安装的接收器；`UserScriptServices` 向 `executeJavaScript` 传入非空回调以接收 WebView 异步执行结果。其他支持文档开始桥接的提供方为主文档建立 MessagePort，新增的网络、菜单、剪贴板和值监听能力只在主文档运行。敏感响应数据走各自回复通道，不通过页面通用消息事件广播；脚本仍运行在网页环境中，能力范围和隔离限制见[用户脚本说明](features.md#用户脚本)。

`UserScriptRequest` 使用 `BrowserNetwork` 发起可取消的 HTTP(S) 请求，每次跳转重新检查目标授权，并从发起页面所属普通或无痕 Profile 读取和更新 Cookie；匿名请求不携带或保存 Cookie。当前主机、脚本声明的 `@connect` 与当前文档临时许可共同决定访问范围，范围外目标通过 `UserScriptInteraction` 等待用户决定。连接许可只留在请求文档，界面持有待决定事项，取消任务同时移除对应提示；不写成全局网站授权。

## 证书确认与会话范围

`CertificateChallenge` 持有唯一待确认请求；导航、替换请求或销毁使旧弹窗回调失效。接受例外只记录发生错误的 HTTPS origin 和同一张证书，当前文档的危险状态独立保存，不能把子资源的 origin 写成主站授权。
普通环境和无痕环境分别拥有 `CertificateWarnings` 与 `MediaRequestAccess.Session`；无痕退出仅清除私密状态。清理网站数据时同步清理相应授权、认证和警告，单站范围跟随 WebView 数据删除能力：现代 API 按注册站点含子域，旧 API 按 origin。
WebView 仅提供整表 SSL 偏好清除，清理后保留范围外的显式证书记录，在后续同证书挑战时重新应用。没有独立私密 Profile 的旧提供方仍遵守无痕文档中的共享环境限制；网站清理分别传递网站存储和授权会话归属，私密清理及退出使用共享存储时仍只撤销私密的应用内授权。
`app/src/main/res/xml/network_security_config.xml` 显式写出平台默认的信任锚（仅系统）和明文允许；它的 `debug-overrides` 只在 `android:debuggable=true` 的构建里额外信任用户 CA，供 `validation/regressions/password-isolation-regression.py` 的本地 HTTPS 夹具使用。按 Android 语义 `debug-overrides` 在 Release 不生效，base-config 只保留系统信任锚与明文允许；Release 上的用户 CA 负向用例未单独实测。

## 构建资产

`rust/browser_native` 汇集 `adblock` 与 `url_utils` 的 JNI 导出，并通过 `adblock` 链接共享的 `site_identity`；Android 和宿主测试分别生成同名库。项目自行构建的 Rust 组件合并为 `libbrowser_native.so`，APK 还可包含依赖提供的原生库。`UrlUtils.nativeRegistrableDomain` 与 `nativeCanonicalHost` 共享 PSL/UTS #46 主机身份实现。枚举及函数导出仍属于原接口契约。
`scripts/build-assets.cjs` 从可读 assets 生成构建目录中的压缩版本；固定 Terser 版本，保留许可证、函数/类名，不做属性或全局名称改写。被 Kotlin 拼接调用的表达式脚本保持表达式形态。Node 回归默认读取 `app/src/main/assets` 源码；Gradle 的 `:app:testBrowserAssets` 通过 `PURE_TEST_ASSETS` 指向 `app/build/generated/browserAssets`，验证实际打包输入。非 JavaScript 资产原样复制，详细构建入口见构建指南。 `app/build.gradle.kts` 的 `packaging.resources.excludes` 排除 OkHttp 的 `META-INF/native-image/okhttp/okhttp/native-image.properties`，该配置只供 GraalVM 构建使用。

### 明文代理的消息边界

安全 DNS 的明文 HTTP 代理按请求与响应的 Content-Length、chunked／trailer 或 EOF 确定结束，
普通响应明确关闭客户端连接，后续请求不得进入该请求的上游。CONNECT 保持不透明隧道；
带 Upgrade 的请求只有收到匹配的 101 才进入双向流模式。共享 selector 读取缓冲，背压时才保存待写字节。
翻译的带凭据请求只跟随同源重定向，避免自定义 API Key 请求头或正文随跨源跳转发送。

### 冻结旧过渡清单与会话恢复

0.27.0 过渡包与 0.99.0 接收包已冻结于 `v0.27.0` 发行版，主分支已移除过渡包构建变体，仅保留 `release/bridge.py --verify-frozen` 校验冻结的旧更新清单。`scripts/build-assets.cjs` 负责打包静态资源，`scripts/androidhost.py` 解析本机 Android 工具。

`SettingsTransfer` 使用 `SettingsBackupCodec.prepareExport` 校验迁移分组，`EncryptedBackup` 验证文件后再交给解析器。恢复标签时 `TabManager.replaceMetadata` 更新写入代次，避免导入前排队的快照覆盖导入结果。主动退出的清理标记、限时标签写入与窗口结束归属见[页面、标签与导航](#页面标签与导航)；标记写入失败会反馈，快照超时仍可能恢复上一份成功写入的会话。
