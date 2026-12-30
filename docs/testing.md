# 开发与测试

先按[构建指南](building.md)准备 macOS / Linux / Windows 环境。本文维护检查方法；实际结果保留在 Git 外的测试报告与日志中，交付时说明结果及未覆盖范围。

## 开发约定

开发以保持产品行为、减少维护成本和提供可核实结果为目标。先沿调用链确认问题，再选择能解决它的最小改动。

- **实现依据。** 正式实现前先参考项目已有规范：UI 与界面文案参考[设计规范](design-system.md)，会话与存储参考[无痕契约](incognito-policy.md)。并非必须机械遵循既有规范——若发现规范本身有误，或本次实现确需偏离规范，必须明确指出并说明原因；规范文档本身需要修正时，须在用户同意后再修改并同步文档。重构和优化保持已有能力、兼容性、正常行为及失败反馈；产品取舍由用户明确决定后更新契约与测试。
- **复用与边界。** 优先复用现有模块、协程和状态所有者，新增抽象应有具体复用需求。错误处理针对可复现问题和真实的系统、网络、文件边界；取消保持取消语义。假设性兜底、重复校验或重试、状态副本与默认成功会增加维护成本，不作为通用加固手段。
- **核实与验证。** 审查意见先与代码和实际场景核对，再决定修复；涉及不确定的外部组件或平台 API 行为时，可联网查阅官方文档并结合源码或依赖签名核实，不凭记忆猜测。实现偏离契约时修正实现，已有测试继续保护原有行为；测试假设有误时说明依据并修正，不能放宽业务断言掩盖回归。性能、内存和包体积优化以相同条件的前后对照为依据。
- **工作区与交付。** 修改前检查 Git 状态，保留无关工作；默认将改动留在工作区，未经用户明确要求不自动提交、推送或发布。向远程 `main` 提交 PR 时说明问题、结果及实际验证；任务结束时的最终总结必须明确列出所有 UI 与行为变化。涉及规范变更时同步对应文档，归属见[文档中心](README.md)。
- **维护一致性。** 界面文字同步英文、简体和繁体并运行资源检查；Kotlin/Rust JNI 契约同步维护，Rust fmt/clippy 保持通过。脚本优先使用标准库，截图配色检查使用具备 Pillow 的 Python 环境。签名密钥、本机路径配置、生成产物和测试日志留在 Git 外。

## 按改动选择检查

| 改动 | 检查 |
|---|---|
| 只改说明文档 | 本地链接、命令参数和源码一致性；无需重建 APK |
| 发布/验证脚本 | 对应单元检查、语法及实际入口验证；无需因工具路径调整重跑应用全量测试 |
| 应用逻辑调试 | 相关 JVM／Node／Rust 用例；需要设备时增量构建 Debug，运行受影响场景；缺陷增加能复现原错误的必要测试 |
| 签名交付 | 直接 `./build-and-test.sh --release`，已包含 quick；再用同一 APK 检查受影响设备路径 |

低影响可逆修改不强制新增镜像实现的单测。检查通过后，只有新改动、失败或未解决疑点才扩大或重复验证。

| 阶段 | 检查范围 |
|---|---|
| 修改前 | 根据调用关系确定受影响组件、页面与已有失败场景 |
| 修改中 | 定向自动检查；界面改动用 Debug 验证实际操作和截图，失败时单独复跑该场景 |
| 修复稳定后 | 检查直接相邻功能；共享组件、断点、导航或生命周期变化才扩大对应覆盖 |
| 准备交付 | 完整自动检查、签名构建，再用最终 APK 检查关键路径；构建后如再改应用源码，重新构建并复验受影响路径 |

`--quick` 是跨语言的综合自动检查，不是每次小修改的前置步骤。完整签名构建以稳定后一次为目标；
Debug 结果用于定位问题，交付包仍需自己的设备证据。完整设备套件用于广泛改动或明确的全面验收，
局部修改按场景选择，不因准备交付就自动运行全部设备阶段。

同一任务内复用已经启动的专用模拟器和夹具服务，按相同尺寸、字号、主题连续检查相关页面；
场景自行建立必要状态，持久化和生命周期用例保留真实重启。读取一份稳定 UI 树可核对多个条件，
交互或布局改变后重新读取；条件等待要等到下一步可操作，截图前还要确认布局稳定。结束时按构建指南清理。

同一工作区 Gradle 串行执行，同一模拟器 UI 脚本串行执行。
AndroidX FileProvider 使用 Unix 路径匹配规则；依赖真实 URI 往返的 Robolectric 用例在 Windows 跳过，
由 Linux、macOS 和 Android 设备验证。下载失败与缓存清理等不依赖该路径的用例仍在 Windows 运行。

```bash
# 需要综合自动检查时：
./build-and-test.sh --quick
# 有签名配置、需要交付时改用：
./build-and-test.sh --release
# 单独检查 scripts 下的 Python 工具：
python3 -m unittest discover -s scripts -p 'test_*.py'
# 单独检查发布工具：
python3 -m unittest discover -s release -p 'test_*.py'
# 单独检查设备回归脚本的场景选择、失败恢复和等待逻辑（无需设备）：
python3 -m unittest discover -s validation/tools -p 'test_*.py'
# 定向 JVM 示例：
./gradlew :app:testDebugUnitTest --tests 'com.purebrowser.download.*' --console=plain
# 全量 JVM 并行加速入口（build-and-test.sh 默认使用；保持单一 plain Robolectric 沙箱并行、其余用例串行）：
./gradlew :app:testDebugUnitTestFast --console=plain
```

Windows Git Bash 中 Python 命令用 `python`，构建入口可设置 `PYTHON=python`。
quick 包含三语资源、发布及验证工具、Node、Rust fmt/test 和 JVM；release 另含 clippy、lint、R8、无损重压缩、签名、zipalign 和附件准备。
入口将 `validation/tools/test_*.py` 按模块分成两组并行运行。验证进程中断的用例在前台接收真实信号，新模块也默认在前台运行。
要在 quick 中同时生成 Debug 和 instrumentation 两个 APK，可把 `:app:assembleDebug :app:assembleDebugAndroidTest` 加入 `GRADLE_ARGS`，与测试共用一次 Gradle 调用。各 CI 环境使用的 ABI 见[发布流程](releasing.md#ci-与本地分工)。
Node 测试默认读取源码。运行 `./gradlew :app:testBrowserAssets` 可验证打包用的压缩脚本，该任务把生成目录传给 `PURE_TEST_ASSETS`；综合检查复用此任务。用户脚本包装测试执行 Kotlin 生成的实际函数。
需要验证最终 APK 中实际交付的脚本时，先把 APK 解包到不入 Git 的结果目录，再把其中的 `assets` 显式传给同一测试入口；不要只验证构建目录就宣称覆盖了最终包：

```bash
final_apk="PureBrowser-v<版本>-release.apk"
unpacked="validation/results/final-apk-unpacked"
python3 -m zipfile -e "$final_apk" "$unpacked"
PURE_TEST_ASSETS="$unpacked/assets" node --test validation/node/*.test.cjs
```

具体任务由 [build-and-test.sh](../build-and-test.sh) 维护，不在其他文档重复测试数量。
过滤列表统计可用 `cargo run --release --manifest-path rust/Cargo.toml -p adblock --example benchmark -- 15 stats` 测量五份基础订阅夹具的校验时间和计数；省略 `stats` 继续测量网络规则加载与匹配。性能比较须使用相同规则与轮次，宿主结果不代表真机耗时。 后缀查询对照使用 `cargo run --release --manifest-path rust/Cargo.toml -p site_identity --example site_identity_benchmark`，包含原固定版本实现与紧凑表的交替测量。
维护已精简的历史规则夹具时，可用 `cargo run --release --manifest-path rust/Cargo.toml -p adblock --example compact_list -- 原始文件 输出文件` 移除当前网络解析器明确不支持的行。工具复用实际解析器，保留隐藏规则和放行例外，并核对加载计数；同步来源声明中的原始与夹具摘要。应用在线下载保留完整上游内容，不经过该工具；新解析能力应使用包含对应语法的夹具验证。

## 脚本归属与维护

| 位置 | 职责 |
|---|---|
| 根目录 `build-and-test.sh`、Gradle Wrapper | 构建与自动检查入口 |
| `scripts/` | 构建脚本资产、共用 SDK 工具定位（`androidhost.py`）、安装 APK、设备诊断；设备选择沿用 `ANDROID_SERIAL` |
| `release/` | 发布校验、附件准备、GitHub / Gitee 操作、CNB 只读准备及其测试 |
| `rust/`、`rust/tools/` | 原生库构建、NDK 定位与字符表生成 |
| `validation/run-regressions.py`、`check-localization.py` | 设备回归总控、三语资源检查 |
| `validation/regressions/` | 按功能维护的设备回归，保留独立入口 |
| `validation/tools/` | 共用 ADB/UI 操作、模拟器管理、UI 探针、`backup-crypto.py` 的加密备份夹具读写（依赖 Python 的 `cryptography`）、`fixture_server.py` 的回环服务与一次性自签名证书 |
| `validation/node/` | 应用 JavaScript 的 Node 测试；依赖仍由 `validation/package*.json` 管理 |
| `validation/fixtures/` | 被测试使用的网页、媒体、用户脚本、服务及大媒体生成工具 |
| `validation/benchmarks/` | 启动、内存及 Rust 规则查询性能测量 |
| `validation/results/` | 生成报告、截图及临时夹具，不入 Git |

全部七份过滤订阅的固定夹具位于 `validation/fixtures/filter-lists/`，供 Rust 与 JVM 回归验证下载、导入和组合加载。JNI 基准从独立 instrumentation APK 的 assets 读取同一目录；浏览器 APK 不打包这些文件。订阅用例覆盖总开关关闭时不下载、首次规则逐份生效、镜像错误页回退、HTTP 条件头的来源归属及失败保留。设备过滤场景需显式开启总开关，公共订阅首次下载需要联网。

可复用脚本在现有总入口或本指南提供调用方式，同职责工具优先合并维护。一次性探针、闲置演示和旧入口转发壳在用途结束后移除，保留有实际覆盖价值的回归。
移动或删除脚本时同步调用方、夹具路径、源码摘要范围和文档链接，保持原测试覆盖。目录组织沿用现有总控；独立入口的包名、设备和网络要求见下文。

## 设备回归流程

需要暂改设备偏好的回归使用 `emulator-ux.py` 的 `snapshot_device_file` 和 `restore_device_file`。`adb shell -T` 读取原始字节并检查设备端退出码。只有确认原文件不存在时才在收尾时删除，原文件为空时还原零字节，检查或读取失败时在改写前停止。

按[构建指南](building.md#无窗口模拟器)优先复用已有的专用、无窗口、无音频 AVD；确需新建的临时设备在测试结束、失败或中断后关闭并删除。脚本会写入测试书签、下载和设置。
总控需要包名 `com.purebrowser` 的签名 Release，x86_64 宿主需构建对应 ABI 的测试包，不能直接装 ARM64 交付包。
下面的 `test_apk` 使用本次实际构建路径，便于把设备结果与交付产物对应。

```bash
test_apk="app/build/outputs/apk/optimized/release/app-release.apk"
adb -s emulator-5554 install -r "$test_apk"
python3 validation/tools/setup-ui-probe.py emulator-5554
python3 validation/fixtures/qa-server.py --apk "$test_apk"
```

QA 服务在这个终端前台运行。另一个终端从仓库根目录执行：

```bash
test_apk="app/build/outputs/apk/optimized/release/app-release.apk"
python3 validation/run-regressions.py --serial emulator-5554 --apk "$test_apk" \
  --label current-smoke --profile smoke
```

QA 默认使用 8875/8876，部分夹具使用其他本地端口，按脚本配置 ADB reverse。
本机代理干扰回环地址时设置 `NO_PROXY=127.0.0.1,localhost` 和 `no_proxy`，不修改应用网络策略。
修改 FastUiDump 后先重跑 setup-ui-probe。所有用完的模拟器和 QA/夹具进程在成功、失败或中断时均须停止。

文件选择器用例通过 `emulator-ux.py` 的 `push_download_document` 准备书签、脚本和快捷方式图片。该函数写入 `/sdcard/Download/`，用 `touch` 更新夹具时间并请求系统索引。`choose_download_document` 在 `item_root` 行中按文件名选择，排除搜索历史中的同名文字。

`block-element-regression.py` 的 `Regression.page` 每次使用独立的 `visit` 作为遥测查询的 `case`，避免旧文档的临时隐藏结果被计为重载结果。`video-regression.py` 为每个重复打开的弹窗标签分配独立的 `popup_case`，其余场景使用当前 `case`，包括按尺寸和倍速切换的夹具。网页候选按钮和全屏投屏入口分别核对。播放 `blob:` 来源时，即使网页候选列表非空，全屏也不显示直接投屏操作。

`navigation-recovery-regression.py` 在失败页重试成功后向 `/recover` 的 `draft` 输入框填写临时内容，打开 `/other` 后从标签列表返回，同时核对输入值和按钮文字，区分保留文档与重新载入。
`validation/run-regressions.py` 的 `run_stage(timeout=…)` 给 `menu-navigation`、`settings-back`、`settings` 每阶段 900 秒，覆盖连续返回、窗口重建和旋转。其他阶段每阶段 600 秒。该值只限制整个阶段的运行时间，单项交互与页面加载按各脚本自身的等待条件判定。

在 macOS / Linux 上，`validation/run-regressions.py` 的 `run_stage` 为每个阶段创建独立进程组。阶段运行中超时、按 Ctrl+C、总控收到 `SIGTERM`／`SIGHUP` 或等待出错时，总控先向阶段主进程发送 `SIGINT`，给它最多 15 秒执行 `finally`（`cleanup_timeout`），再用 `SIGKILL` 清理该组剩余进程。若阶段主进程已因信号退出，总控直接清理其进程组，此时应核查设备设置是否恢复。独立启动的 QA 服务仍由启动者停止。
Windows 保留原有阶段超时终止方式，不保证执行阶段清理；中断后须检查并停止该阶段的夹具进程、恢复设备设置。

| 总控参数 | 用途 |
|---|---|
| `--profile fast` | 地址栏、标签驻留、设置导航与搜索／主题持久化；不连带真实限速下载或设置布局矩阵 |
| `--profile smoke` | 基础浏览与网页对话框等快速设备检查 |
| `--profile tabs` | 标签、普通/无痕媒体生命周期、锁屏和弹窗 |
| `--profile full` | 当前 API 支持的全部已注册阶段，包括 `site-filter`、`userscript-services`、`address-chrome`、`cosmetic-flash` 和 `bookmark-drag`，不含仅提供独立脚本的专项 |
| `--stages 名称…` | 选择实际受影响阶段，覆盖 profile |
| `--keep-going` | 保留所有阶段失败，继续其他独立阶段 |
| `--resume` | 仅复用已通过的阶段。APK、AVD、Android API 与系统版本、WebView 包名和版本、测试源码、所选阶段和相应循环次数均须相同，上次运行结束时须成功核对安装包摘要。报告用当前设备序列号更新 `serial`，将上次的序列号和环境保存在 `previousEnvironments` |
| `--cycles N` / `--shard N/M` | 显式压力或分片；每个分片需至少含一个阶段，并使用独立设备，不能共享有全局状态的夹具服务 |

总控用 `testSourcesSha256` 判断测试定义是否变化。它只取 `validation/`、`validation/regressions/`、`validation/tools/`、`validation/fixtures/` 和 `validation/fixtures/filter-lists/` 各层直接包含的 `.py`、`.java`、`.html`、`.js`、`.css`、`.png`、`.mp4`、`.mpd`、`.m3u8`、`.txt`，另计 `validation/fixtures/` 直属的 `.json`。这些文件排序后再追加 `scripts/androidhost.py`，逐项拼接仓库相对路径、NUL 和文件原始字节计算 SHA-256。它不递归扫描其他子目录，也不包含 npm 清单、锁文件或运行结果。APK 摘要另行校验。

阶段是否存在、API 限制及前置条件以 [run-regressions.py](../validation/run-regressions.py) 为准。
`compact-ui` 自行准备一份小图片下载，不自动运行 FTP/HLS；协议检查仍由独立的 `ftp-hls` 阶段负责。
`settings` 保留完整设置检查，`settings-navigation` 仅运行导航场景；full 使用前者，避免重复。
过滤订阅阶段会更改 QA 服务状态，不能与其他分片共用该服务。

## 按功能选择

以下入口按功能组织。先选择受影响的范围，再确认包名、夹具和设备前置条件；总控阶段通过 `--stages` 选择，独立脚本使用各自参数。

| 范围 | 入口与说明 |
|---|---|
| 壳层、返回与动效 | [UI 与导航](#ui-与导航)；主题、尺寸选择见 [UI 验收](#ui-regression) |
| 阅读、保存与分享 | [阅读与分享](#阅读与分享) |
| 下载与续传 | [下载](#下载) |
| 视频、投屏与相机 | [媒体与设备能力](#媒体与设备能力) |
| 会话隔离与清理 | [无痕与标签](#无痕与标签) |
| 密码、欢迎与配置恢复 | [密码与迁移](#密码与迁移) |
| 安全 DNS | [DoH 测试](#安全-dns) |
| 本地文档与开发工具 | [文件与开发工具](#文件与开发工具) |
| 书签、历史与设置 | [个人数据与设置](#个人数据与设置) |
| 更新、翻译及平台接口 | [更新与安装](#更新与安装)、[翻译](#翻译)、[平台契约](#平台契约) |

### UI 与导航

入口：`compact-ui`、`site`、`settings-back`、`motion-gesture`、`motion-interruption`。`address-chrome` 覆盖地址栏位置、滚动稳定性、加载进度与尺寸组合，可通过总控 `--stages address-chrome` 单跑。

覆盖：操作可达、表单不误关、返回正确、动画中断后不残留遮挡。
`site` 在 `SiteSettingsSheet` 表单上下边缘反复滑动，比对标题、底栏和连续帧。过滤验证与 `developer-tools-network` 共用 `validation/tools/filter_fixture.py` 的 `local_filter_list`，启用测试应用过滤并添加 QA 服务的 `/__filter-list`，按 `127.0.0.1` 的两个端口核对站点作用域，退出时删除本次订阅并恢复全局开关。
设置检查还包括 DoH、脚本与过滤订阅开关保存时的文字稳定性，密码/脚本/过滤子页逐级返回，增强播放关闭后的手势选项，以及固定顶栏与地址栏进度位置。标签预览在高密度屏、横屏和大字号下检查比例及清晰度；`TabPreviewTest` 保护裁切与采样几何，`BrowserPreferencesTest` 和备份编解码用例保护固定顶栏的保存与恢复。`TabManagerTest.pinnedStateRoundTripsAndLocalFileReferenceStaysOutOfBackupAndMigration` 核对固定顺序、普通会话本机文件引用及其备份／迁移边界；`IncognitoSwitchTest.privatePinsSurviveRecreationButNeverEnterNormalStorageOrExport` 核对无痕固定状态经 Activity 重建后仍隔离。

`settings-regression.py --section navigation` 还验证下拉刷新：设置搜索可达、开启或关闭时不重载当前页、关闭后顶部下拉不再刷新、重启保持，以及 `validation/fixtures/pull-refresh-fixture.html` 上的主文档加载计数（默认关闭由 `BrowserPreferencesTest` 覆盖；脚本开头会先把开关置为 off）。夹具把 `load`、`innerTop`、`frameTop`、`railLeft`、`scrollY` 和 `historyLength` 写到 QA 服务的 `/__state?case=`；`loads` 以 `localStorage` 的 `pure-pull-refresh:<case>` 累计，`?delay=N` 让主文档延迟 N 秒响应。脚本覆盖短拉、拉过阈值再拉回、`input motionevent CANCEL` 取消、先下拖再转横向后取消、页面中部滑到顶后重新按下、顶部有效下拉一次且不新增历史条目、慢响应期间再次下拉、横向滚动，以及主页面到顶时 `overflow:auto` 内层列表与 `?frame=1` 可滚动 iframe 优先消费拖动；另验暗色 + 底栏地址栏。拖动、取消与横向转折后的指示器截图在 `validation/results/api<sdk>-settings-pull-*.png`，其中 `sdk` 取自设备 API 级别。脚本还在新 case 上执行「有效下拉后不等待、紧接横滑」的连续手势与随后两次有效下拉，核对刷新目标不被替换、控件不卡死且每次有效下拉只加 1；在 `?delay=4` 页面点停止后再次下拉；在失败覆盖页下拖不刷新；在视频全屏（左半屏下拖不退出全屏、同一视频元素）与浏览器全屏下验证下拉；退出视频全屏后若模拟器把 `user_rotation` 留在横屏，脚本写回竖屏并等待显示尺寸恢复后再继续。长按选字、双指缩放（`visualViewport.scale != 1` 时并入"留给网页"分支，未单测）、Sheet 下拉关闭与底栏滑动切换不由该脚本自动化，按既有手势／媒体入口或人工复核。

`CompactUiTest.toolbarSwipeGivesFeedbackOnlyAfterASuccessfulSwitch` 对独立底栏、单排及双排地址栏发送横拖事件，检查短滑、取消、首尾边界和双向切换的回调顺序；`CompactUiTest.editingDockDisablesToolbarSwipe` 验证编辑态禁用横滑；`AccessibleUiTest.largeTextTwoRowDockDisablesActionsDuringEditTransition` 验证大字号双排底栏在编辑过渡态屏蔽动作语义并平滑恢复。测试替换了 `LocalHapticFeedback`，覆盖应用发出的振动请求，实际触感取决于设备与系统设置。`TabManagerTest`、`BrowserMigrationTest.pinnedTabsSurviveBackupAndInvalidPinnedTypeIsRejected`、`CompactUiTest.pinnedTabCardSwapsCloseForUnpinAndClearsFallbackMonogramSemantics` 与 `AccessibleUiTest.openTabsSheetRendersDelayedFaviconOnSelectedCardWithoutMonogramSemantics` 覆盖固定标签页排序、关闭保护、跳过清空、会话与加密备份恢复、卡片长按切换、首字母语义清除，以及打开面板后延迟到达的选中卡片图标刷新。

`IncognitoSwitchTest` 覆盖无痕固定标签重建、退出及普通会话导出，并在同一个 Compose 帧内切走再清空未固定标签，核对原 WebView 的重新挂载和下载确认归属。`LocalHtmlResourcesTest` 覆盖文件读取期间重建窗口，`PageNavigatorTest` 覆盖恢复期间收到外链或主动导航。设备上再用启用「恢复上次会话」的普通模式固定本地文件，分别核对冷启动读取成功、授权失效时在原标签重选，以及取消固定后不再恢复文件。

弹层中断与提示条拖动连续性使用生产组件夹具：安装 Debug 应用和 instrumentation 后运行
`adb -s emulator-5554 shell am instrument -w -e suite motion -e animation-scale 1 com.purebrowser.debug.test/com.purebrowser.validation.NativeFilterInstrumentation`。
它先检查底部地址栏在编辑展开途中反向、两端留白及弹簧收敛尾段，再复用生产弹层宿主，在观测到 Sheet 入场/退出的中间位置后触发反向操作，按绘制位置逐帧检查跳变、窗口保留和最终关闭；提示条使用真实触控检查短拖回弹、越过阈值后取消仍保留操作，以及关闭不跳回中央。
忙碌夹具读取 Android 无障碍节点，核对页面标题的关闭动作禁用且没有点击动作，并确认遮罩在禁止关闭时不再暴露关闭动作。这些语义检查不替代实体设备上的 TalkBack 操作验收。
默认正常倍率 1；需要定位时可传 `-e animation-scale 4` 慢放。逐帧位置、速度及时间戳写入应用私有目录 `files/motion-validation/report-倍率.json`，结束时恢复原动画设置。报告中的动画状态与截图不代表屏幕实际呈现帧率；性能验证使用同一构建、相同场景的帧耗时记录，明确模拟器与真机范围。
`MotionInstrumentation` 的地址栏位移上限按 `elapsed / 16_666_667f` 换算，左右边界分别以 20dp 和 35dp 为一帧基准；两帧共用同一时间戳时没有可约束的行程，直接跳过。面板反向位移依据实测 `sheetHeight`、采样间隔与反向前实测速度计算，方向也参与判定（`withinLimit`）：与继承动量同向的位移上限是「|继承速度| × 间隔 + `sheetHeight` 单帧份额」，逆向位移只有该份额。内置失败对照覆盖静止瞬移、保留动量的瞬移、逆动量位移与提前脱离，同时要求记录到的正常反向仍然通过。位移检查使用动画帧时间，不使用可能延迟到达的回调执行时间；超过 34ms 的采样间隔记为 `samplingGaps` 并记录到 `undersampledStages`，不能据此宣称区间内连续或跳变。`follow` 从反向前最后一对有效位置与时间继续检查首帧位移，并在 `阶段-reverse` 与 `阶段-first-frame` 样本中记录前后时间、px 与 dp 坐标、`sheetHeight`、`open`、密度、继承速度、窗口是否重建与当前目的地；`top()` 消失时除预期结束外，还要求面板已到达隐藏锚点（`closeEndpointReached`，失败对照由实际阈值生成，不依赖屏幕高度），并记录脱离前最后一个样本到脱离的间隔；`clear()` 会同步清空路由，因此路由状态不能当作完成信号。停在端点且位置不再变化的等待单独累计到 `endpointWaitNanos`，不计入运动缺口；底栏编辑器阶段的缺口写入 `undersampledStages` 的 `dock-editor`。逐帧样本先写入扁平缓冲、采样结束后再构造 JSON；`samplingCost` 记录每个阶段的帧数、墙钟耗时与 `endpointWaitNanos`——耗时包含等待与动画本身，不能单独说明采样开销是否造成丢帧。`until` 与 `follow` 的超时按 `animation-scale` 倍率缩放，超时时记录位置、附着状态、静止帧数与目的地。`passed` 表示已执行的行为断言通过，`fullySampled` 还要求没有此类缺口。
`BrowserSheetNavigationTest` 覆盖三层返回方向，并保护“返回提交后落在推出该子页的那个父页 presentation 上”这一身份约定（比较 `route.key`），以及旧页面释放后不能再移除新回调。子页返回是 `BrowserSheetNavigation` 里的 `BackHandler` 提交动作，没有手势预览，单测不涉及手势进度。Sheet 自身的入场、退场、拖动与回弹现在属于 Material 3 `ModalBottomSheet`，没有可由帧时钟单测的 app 侧实现，只能由上面的 instrumentation 与设备轨迹验收。参数测试不替代设备轨迹验收。
全屏预测性返回使用 `python3 validation/regressions/predictive-back-regression.py --serial emulator-5554 --package com.purebrowser.debug --output validation/results/predictive-back`。先启动 QA 服务、部署 UI 探针，并使用开启手势导航的 API 34+ 专用模拟器。脚本注入真实左右边缘手势，在手指停留时记录位移与画面，检查取消、阅读退出、设置分类与三级管理页返回、书签文件夹与多选、输入法优先级和关闭动画；这不代表逐帧流畅度或厂商系统兼容已验证。OPPO、vivo、小米和荣耀需记录具体机型、系统版本及回调表现，在同条件复现后再判断是否需要兼容补丁。
`AccessibleUiTest` 驱动生产提示条和下载面板，覆盖普通／重要结果的系统推荐时长、短窗口大字号下空请求日志的状态标签排版（`NetworkLogTab(emptyList())`：最多两行、不省略、位于禁用的清除动作之上），以及通知定位到指定下载条目（12 条已完成任务中的 `file-10.bin`）。**已知例外**：拦截请求列表的滚动可达性不在这些单测内，由设备回归覆盖。密码设备回归同时区分空库与搜索无匹配，并验证清空搜索后记录恢复显示。
`motion-interruption-regression.py` 与 `gesture-dismiss-regression.py` 支持 `--package com.purebrowser.debug` 单独验证测试包；前者检查完整关闭后的重复打开、独立面板各关闭入口保留退出动画及关闭系统动画的情况，不将助手函数等待结束后的重开算作动画中断。完整视觉验收项见[设计规范 §6.4](design-system.md#64-验收清单)。

高频菜单用最终签名包、动画倍率 1 测量，分别保留冷启动与预热后的记录；采样期间不并行构建或录屏。操作前执行 `adb -s emulator-5554 shell dumpsys gfxinfo com.purebrowser reset`，操作后用 `adb -s emulator-5554 shell dumpsys gfxinfo com.purebrowser framestats` 保存系统统计与帧明细。窗口尚未关闭时另取一次明细，避免只保留底层 Activity 的环形缓冲区。记录场景、次数、设备、APK 摘要、P50/P95 与系统报告的慢帧比例；不能把渲染耗时直接称为点击延迟。字段含义见 [Android dumpsys 文档](https://developer.android.com/tools/dumpsys#gfxinfo)。
模拟器另记录 `dumpsys SurfaceFlinger` 中的 GLES 渲染器；SwiftShader 等软件渲染结果只代表该测试环境。宿主支持时可用 `-gpu host` 启动同一 AVD 做对照，保留 `-no-window -no-audio`；硬件加速模拟器仍不能替代真机。
标签切换和驻留测量使用[性能基准入口](#证据失败与性能)，测试应用起始应仅有首页标签。
图标回归使用 `SiteIconsTest` 与 `HomeRepositoryTest` 检查共享网站图标、旧首页副本迁移、备份与自定义图标保护；设备上访问带图标的已保存页面后检查书签和首页同步变化，并确认仅打开这两个界面不发起图标请求。下载确认覆盖单次目录切换、取消系统选择器、授权失败、旋转与默认目录不变。 `SiteIcons.write` 通过 `AtomicFile.writeChecked` 检查覆盖结果，更新同一网址时不额外占用缓存名额。

自适应布局入口：

```bash
python3 validation/regressions/organization-regression.py --serial emulator-5554 \
  --package com.purebrowser.debug --layout-only --output validation/results/adaptive-ui
```

在普通模式下运行，需 QA 服务与 UI probe。检查分为三组：

- 输入与导航：顶部／底部地址输入、清空后真实键盘、顶部地址与底部操作分离，以及阅读退出。`page_input_check` 另在两种地址栏位置各点一次网页输入框（`resident-fixture.html` 的 `#draft`），核对键盘弹出时导航行收起、输入框不被键盘遮挡、键盘收起后导航恢复。常规手机底部单行验证三个导航按钮、地址同行且不显示前进与主页；独立阅读验证地址栏和浏览器导航隐藏；宽屏、双排和顶部模式验证后退回首页再前进。
  地址栏布局与站点浮层也可独立运行 `python3 validation/regressions/address-chrome-regression.py --serial emulator-5554 --package com.purebrowser --output validation/results/address-chrome`。Debug 使用 `--package com.purebrowser.debug`。使用英文应用语言，脚本自带本地 HTTP 夹具。覆盖 360／390／412dp 的三按钮单行、窄屏与大字号双排、600dp 宽屏边界、编辑框 18dp 留白、全宽建议面板、填入与提交、网页地址的搜索替代项、关键词及非网页输入不重复搜索、历史建议不展示访问次数，以及无协议回环访问、上下入口的网站设置、100%／110% 菜单摘要与窄屏大字号。
  网站设置使用 `python3 validation/regressions/site-settings-regression.py --serial emulator-5554 --package com.purebrowser.debug --output validation/results/site-settings`；脚本自带 HTTP 夹具，从英文应用语言开始，自动切到顶部地址栏验证独立站点入口，并在成功或失败后恢复原地址栏位置。覆盖五种 UA 的请求头与网页标识、默认／自定义切换、字号、权限持久化，以及三语和 320dp／200% 字号的横向控件布局。清除本站数据后，从地址栏打开的设置回到网页，从菜单打开的设置回到菜单。
  菜单摘要专项使用 `python3 validation/regressions/menu-summary-regression.py --serial emulator-5554 --output validation/results/menu-summary`，Debug 加 `--package com.purebrowser.debug`；自带 HTTP 夹具，需要 UI probe。对照长短 host 与长短标题，覆盖 320／360／390／412dp、100%／110%／200% 字号及深色，检查标题与 host 各自单行省略、操作同排且热区完整。`AccessibleUiTest` 另检查实际文本行数、热区、翻译开启/恢复的底色和字重、按钮语义及投屏样式不变。
地址栏专项用 `python3 validation/regressions/omnibar-regression.py --serial emulator-5554 --output validation/results/omnibar`，需本地 QA 服务与英文 QWERTY 输入法；Debug 加 `--package com.purebrowser.debug`。包含首页搜索入口、上下地址栏键盘输入、建议补全和旋转保持。加 `--section home-qr` 只检查两种地址栏位置的首页，验证搜索和扫码点击区分开、扫码按钮使用独立读屏名称，一次点击即可进入，返回恢复首页。扫码入口用例按需临时授予相机权限，完成后恢复原授权状态。
- 响应式布局由 `adaptive_layout` 覆盖 320、360、411、720、1024dp，另测 840×600dp 在 240 和 320dpi 的双栏边界、保持设置页打开时在 1200dp 平板和 411dp 手机间往返、键盘与搜索焦点、短横屏单栏、200% 无痕标签及浅／深外观。对照相同 dp 的不同密度时，`viewport` 按 `dpi / 160` 换算物理像素。
- 系统边界：横屏三键导航和刘海安全区。

结束后恢复窗口尺寸、密度、字号、系统夜间模式、旋转和测试用系统覆盖配置。三语切换由 `privacy-settings-regression.py` 及 `run-regressions.py` 的 `locale` 阶段（API 33 及以上）检查。

### 阅读与分享

入口：`reader-sharing`、`reader-popup`、`image-search`。

总控在 API 33 及以上注册 `image-search`。单独运行时使用已装正式包 `com.purebrowser` 的专用模拟器，预留回环端口 8881。

```bash
python3 validation/regressions/image-search-regression.py --serial emulator-5554 --output validation/results/image-search
```

默认用本地图片和查询服务，检查图片搜索分组的 Bing 初始选中状态、自定义引擎重启后收到的图片 URL、网页默认引擎不变，删除已选自定义项后再次核对图片分组内 Bing 的选中状态。脚本还检查五类文件下载。默认流程不验证公网识图结果，另加 `--live` 才会访问 Wikimedia 与 Bing。

覆盖：字体/配色、文章末尾、返回来源页面、跨文章复用排版偏好及当前会话 Cookie。独立阅读专项 `reader-screen-regression.py`（`--serial`、`--package`、`--output`）可运行 Debug 或签名包，验证翻译后提取原文、输入与 iframe 草稿、滚动位置、划词翻译、阅读菜单及大字号布局。阅读字号按钮用 `clearAndSetSemantics` 把读屏名称换成带前缀的拼接串（`A+ `＋`reader_font_larger`、`A− `＋`reader_font_smaller`，减号为 U+2212），脚本用 `ux.expect_prefixed` 与 `ux.prefixed_labels` 按资源名匹配，不改产品标签。朗读迷你控制栏的测量取包含 `HorizontalDivider` 的完整容器（`ReaderSpeechBar` 的外层 `Column`），继续严格断言网页底边等于容器顶边；网页高度按实测边界换算成 CSS 高度后与页面上报值比较，只在这一处允许 0.5 以内的取整差，停止朗读后的原始高度、宽度、页面身份、输入、iframe 草稿与滚动位置仍精确核对。`--section layout` 单独检查三语大字号，`--section network` 检查深色界面、失败留页、当前会话图片与过滤；完整运行省略 `--section`。

MHTML 保存运行 `page-tools-regression.py --serial emulator-5554 --output validation/results/page-tools`（位于 `validation/regressions/`）。需要 Debug 包和 UI probe，使用专用模拟器并清空测试包数据；脚本自带网页服务，验证取消保存、断网后的正文、图片、样式和脚本禁用，以及阅读模式和无痕中主动保存的网页。

#### 语音朗读

`ReaderSpeechTextTest` 覆盖正文语言、旧式语言代码、ColorOS 音色兼容、离线优先、显式选择及 Unicode 分句；中文正文缺少或误标网页语言时验证正文提示，同时保护日语、韩语和英文中的少量汉字不被误判。`ReaderSpeechControllerTest` 覆盖暂停与迟到回调、换引擎、初始化超时和私密正文清理，并验证未知语言文章从系统设置返回后保留有效手选音色、引擎变化或音色移除后重新选择、选择不跨未知语言文章复用，以及连续语速的应用与持久化。`ReaderSpeechLifecycleTest` 区分关闭阅读视图与结束来源文档；`BrowserMediaSessionTest` 覆盖网页／朗读切换、暂停确认、段落控制和私密通知。 `ReaderSpeechControllerTest.synthesisTimeoutStopsAndRemovesItsFile` 在所有宿主检查超时后关闭音频句柄。Android 与 POSIX 宿主在合成开始时移除路径，Windows 上的 Robolectric 无法删除仍打开的文件，由测试在验证句柄关闭后清理。
朗读专项使用 `python3 validation/regressions/reader-speech-regression.py --serial emulator-5554 --package com.purebrowser --output validation/results/reader-speech`，可用 `--package com.purebrowser.debug` 检查 Debug 包，需要 QA 服务和已安装的英文离线音色。覆盖普通网页入口、收起／重开控制、退出阅读继续播放、段落高亮、音色搜索与系统设置返回，以及导航、切页、停止、无痕、锁屏和后台的边界；速度操作读取实际显示值，断言并保留非 0.25 档的选择。三语普通／200% 字号检查面板、列表、控制栏和真实键盘。无音频模拟器只验证合成、播放状态与进度，听感和厂商语音引擎需真机复核。

中文场景使用 `reader-fixture.html?content=zh&lang=` 与 `content=zh&lang=en`，分别验证缺少和错误声明语言时的自动匹配。当前引擎有离线中文音色时检查实际选择与播放；没有时记录合成跳过，仍检查识别为中文且不会改用英文或在线音色。跳过记录不代表中文合成已在该设备验证。

加 `--smoke` 可只复验普通网页／阅读切换、地址编辑时隐藏迷你栏，以及全屏下的控制与停止清理。阅读专项另核对迷你栏的实际占位，并确认停止后原页面视口完整恢复。完整朗读脚本会暂时禁用专用测试设备的语音引擎，结束时恢复引擎、应用语言、网络和窗口配置。滚动后进入音色选择仍从搜索框开始，返回保留播放面板位置。

### 下载

入口：`download-management`、`ftp-hls`、`blob-download`、`download-opening`。

**外部下载器**
`ExternalDownloaderIntentBuilderTest` 覆盖 URI、VIEW 和 SEND 顺序、选择器的备用 Intent、包名与组件定向、候选排序、文件名和两种请求头格式、无痕及临时选择器过滤、允许外发的协议和回落条件。`ExternalDownloaderIntegrationTest` 覆盖设置及备份往返、接收方授权、内联响应释放、连续两次外发失败后保留文件名与目录，以及再次外发成功。`DownloadConfirmDirectoryTest` 在 192dp 可用高度下检查输入焦点、编辑、滚动及三个操作按钮的可见高度和点击。`DownloadDedupTest` 检查直拉共用每文档预算、按接收方同页去重、选择器同步返回、冷启动恢复、切换标签及已有下载提示。

使用同一版本的 Debug APK、androidTest APK 和 UI 探针，在专用模拟器上运行 [external-downloader-regression.py](../validation/regressions/external-downloader-regression.py)。**启动和退出时都会清空 `com.purebrowser.debug` 的应用数据**。预留宿主机回环端口 8895。脚本复用已有的同端口 `adb reverse` 映射，只删除自己创建的映射。

```bash
./gradlew :app:installDebug :app:installDebugAndroidTest
python3 validation/tools/setup-ui-probe.py emulator-5554
python3 validation/regressions/external-downloader-regression.py --serial emulator-5554 --package com.purebrowser.debug
```

测试包内的 `MockDownloadActivity` 向 `127.0.0.1:8895/__external-download` 回传收到的 action、MIME、URI 与 extras。脚本从页面点击下载链接，核对 VIEW 纯 URI、Referer、User-Agent、Cookie 开关和 `headers` 数组。回到浏览器后再次点击同一链接，检查出现手动确认并且没有再次自动外发。另一个链接不匹配测试包的 VIEW 过滤器，用来验证 `text/plain` SEND 回落。无痕用例在点击外发前检查未自动启动，确认后核对两种格式均不含 Cookie 和 Referer。脚本还检查 Blob 使用内置确认、指定应用缺失时以外发失败提示结束本次请求，并以每次操作前单独写入的日志标记核对临时入口与系统选择模式各自启动了 `ACTION_CHOOSER`。

设备自动化有两项**已知例外**。选择器可能立即转交给默认应用，启动记录只能证明请求已送达系统。选择器的备用 SEND 由 JVM 测试核对。测试接收器能验证传参格式，API 37 已用 Download Navi 1.6.2 接收网页下载并逐字节核对落盘文件，用户提供的 ADM 14.0.45（140045）Mod 已通过普通页面手动外发与落盘校验。指定该接收组件并预置授权状态后，ADM 的普通下载请求在授权时携带 Cookie 和来源页，撤销后仅携带来源页；无痕下载经外发确认后，两项均为空。三种状态下落盘文件均与源文件一致。官方 ADM 安装包与 1DM 仍待实测。

设备检查覆盖文件字节与摘要、确认、目录、多选、取消与恢复。
`DownloadHandlerTest.failedCompletionCommitDoesNotRestartPublishedDownload` 和 `PageFileDownloadTest.failedCompletionCommitKeepsPublishedRecordAndReleasesParts` 模拟首次完成记录提交失败，在关闭处理器前重新读取记录。普通下载不进入 `interruptedIds`，两者都会释放分片并恢复为 `COMPLETED`。 `DownloadHandlerTest.exportRecordsRunsLegacyQueryOutsideTaskLock` 只阻塞导出线程的系统查询，检查并发取消能完成且导出仍保留取消前的快照。

**下载换链**

入口：[download-link-regression.py](../validation/regressions/download-link-regression.py) `--serial emulator-5554 --package com.purebrowser.debug --output validation/results/download-link`。

脚本自带本地服务，覆盖以下行为：

- 入口与反馈：来源失效提示、首次 403 且无断点时不提供换链、弹窗布局。
- 原数据保留：内容不匹配、不支持 Range、换链后续传遇到 429 时保留断点并报告原因。
- 传输完整性：校验中暂停、原任务续传完成后的文件摘要。

### 媒体与设备能力

**媒体**

入口：`media-lockscreen`、`media-lifecycle`、`system-media`、`video-*`。
`system-media-regression.py` 为每个 `page()` 分配独立的 `case`，收到本次播放器的非全屏状态并看到菜单后再操作。首次使用测试设备时先完成 Android 的全屏手势教学，避免系统窗口接走播放器手势。

覆盖：同一媒体元素、进度、暂停次数、全屏/PiP 和服务归属。

**来源与网络边界**

入口：[media-fallback-regression.py](../validation/regressions/media-fallback-regression.py)、[media-network-regression.py](../validation/regressions/media-network-regression.py)、[cast-referrer-regression.py](../validation/regressions/cast-referrer-regression.py)、[cast-media-failure-regression.py](../validation/regressions/cast-media-failure-regression.py)。

覆盖：重定向、认证、一次性响应、Cookie/Referer、不完整响应与播放失败反馈。媒体网络与投屏失败用例通过宿主 OpenSSL 生成本次运行的自签名证书，分别监听本机 8882 和 8877 端口，结束后释放监听。投屏仍使用通用 QA 服务提供 HTTP 页面。媒体网络专项先运行 `python3 validation/fixtures/create-large-media-fixtures.py` 准备媒体样本。

`media-network-regression.py` 的 `range` 场景在 `fail_from` 之后暂缓发送媒体样本，跳转播放位置时返回 HTTP 403。`check_failed_seek` 只接受响应后同一文档、同一 `case` 和 `sample` 的媒体错误或停止状态，再核对未出现整页错误。WebView 会重试范围请求，等待上限为 `RANGE_ERROR_TIMEOUT`（60 秒）。只停在缓冲中不计通过。

同一脚本的 `cookies` 场景分别走普通导航和媒体入口，核对中间站未收到来源 Cookie、返回来源站后两条路径均响应 HTTP 200，且页面显示夹具正文 `Cookie returned`。`RequestOwnershipTest.redirectedMediaResponseStaysReadableOnlyForTheSameActiveLoad` 覆盖交接后的读取、切换标签、同地址重载和取消。

投屏来源检查使用专用模拟器，先安装正式包和 UI 探针，启动 QA 服务并保留 8875、8876 端口。Debug 应用需另加 `--debug`。默认 `direct,redirect,private` 使用仓库自带样本。只有下面第二轮的 `large,boundary,over-limit` 需要先生成大媒体样本。

```bash
python3 validation/regressions/cast-referrer-regression.py --serial emulator-5554
python3 validation/fixtures/create-large-media-fixtures.py
python3 validation/regressions/cast-referrer-regression.py --serial emulator-5554 --cases large,boundary,over-limit
```

同一设备复跑会覆盖 `validation/results/cast-referrer-<serial>.json`，需要两轮证据时先另存第一轮。

**投屏、摄像头**

宿主 `RendererHttpTest` 使用本机局域网接口模拟接收器，验证描述重定向、DNS/数字回环拒绝和私有/链路本地地址保留；没有可绑定的局域网接口时明确跳过网络夹具。真实设备发现与播放仍按下面的设备入口验证。

入口：[cast-play-regression.py](../validation/regressions/cast-play-regression.py)、[realtime-camera-regression.py](../validation/regressions/realtime-camera-regression.py)、[capture-regression.py](../validation/regressions/capture-regression.py)。

覆盖：入口和选择器之外，还需真实接收器、预览/方向、上传结果。

倍速与拖动进度专项：

```bash
python3 validation/regressions/video-seek-regression.py --serial emulator-5554 --output validation/results/video-seek
```

`video-boost-regression.py --serial emulator-5554 --output validation/results/video-boost` 比较长按临时 2x 与网页 2x 在已缓冲／限速视频中的实际倍速、等待事件和原元素／来源；需要 QA 服务，可用 `--package` 选择 Debug 包。
`video-seek` 比较网页与增强滑动条在完整缓冲和限速加载下的 seek 事件与完成时间，保留原视频元素和来源。

当前视频偏好专项：`python3 validation/regressions/video-preferences-regression.py --serial emulator-5554 --package com.purebrowser --output validation/results/video-preferences`。需要 QA 服务与 UI probe，Debug 包使用 `--package com.purebrowser.debug`。验证同一视频退出／重入全屏后保留速度、镜像和比例，同一 HTML 视频元素换来源后媒体标识变化且恢复默认。除界面选中状态外，读取探针标识、实际 `playbackRate` 和计算后的 CSS，核对画面镜像及比例已生效，避免仅验证按钮状态。

标题优先级专项：`python3 validation/regressions/video-title-regression.py --serial emulator-5554 --output validation/results/video-title`。
需要 QA 服务与 UI probe，可用 `--package com.purebrowser.debug`。覆盖长媒体名、MediaSession、网页标题与空标题，检查实际全屏标题与高度。WebView 不提供 MediaSession 时明确记录该分支未获设备覆盖，验证网页标题回退；Node 用例覆盖 MediaSession 可用及多播放器不混用名称。

### 无痕与标签

大标签快照与恢复偏好使用 `python3 validation/regressions/session-state-regression.py --serial emulator-5554 --package com.purebrowser.debug --output validation/results/session-state`。需要专用可 root 模拟器与英文应用语言；脚本自带本地页面并在结束时恢复测试偏好。覆盖 32 条标签的大会话快照后台保存（每条网址填满 `TabManager.MAX_TAB_URL_LENGTH`，标题和分组填满 `MAX_TAB_TITLE_LENGTH`、`MAX_TAB_GROUP_LENGTH` 并带需转义的字符）、配置重建、启用／关闭恢复后的进程重启；标签数量不设上限，32 只是这份夹具的规模。无痕重建继续使用下方生命周期回归。

`TabManagerTest.queuedWritesAndCleanupDoNotWaitForAnImportOrOverwriteItsReplacement` 在导入持锁时提交保存并清理窗口，核对旧快照无法覆盖替换结果。`explicitExitWaitsForItsOwnSaveBeforeFinishing` 验证主动退出的等待点。
`PrivacyCleanupBarrierTest` 覆盖清理期间导航等待、页面重建不丢请求、重复重试只启动一次队列、失败保留队列与修复后继续；`PrivacyMode.retryCleanup` 每次尝试都会推进 `cleanupAttempt` 并清空旧原因，`ui/shell/PrivacyCleanupRecovery.kt` 按 attempt 重置范围选择与修复确认的子对话框，使同步再次失败时文案和操作对应最新原因。


入口：`private-lifecycle`、`resident`、`tab-preview`、`profiles`（支持的 API）。`resident` 按工具栏的标签数确认新标签已打开，兼容导航首页和固定网址主页。它在服务端确认资源请求后切走，分别在后台和提前回选后放行响应，记录原文档 `window.load` 时的可见性并比对切换前后的 JavaScript 标识。平台契约测试另检验 `TRIM_MEMORY_BACKGROUND` 后缩略图、原 WebView 和历史仍可复用。 `platform-contracts` 还在真实 WebView 中编辑表单，向后台页投递两次渲染进程退出回调，检查前台仍是原输入框、光标与焦点保持、同一输入连接可继续输入，并核对界面和待显示队列都没有新增恢复提示。

标签面板回归覆盖修改页面后直接切换、后台延迟导航完成和 14 个标签下连续打开面板的定位。标签缩略图可单独运行 `python3 validation/regressions/tab-preview-regression.py --serial emulator-5554 --package com.purebrowser.debug --output validation/results/tab-preview`。使用 QA 夹具服务、UI probe 和 Pillow。脚本打开两个配色不同的网页，在同一页改变颜色后直接打开标签网格，随后连续用快捷键往返切换。它按卡片标题定位，同时比对实时网页和每张缩略图左右两侧的截图像素。各状态的截图、预期颜色及采样值保存在输出目录。

覆盖：环境与生命周期；全局清理只影响普通模式、仅 Cookie 保留其他网站存储、退出无痕自动清理。期望见[无痕验收](#incognito-regression-contract)。

清理回归从设置和更多工具读写同一组选项，会改写历史、网站数据与应用偏好。使用可清空数据的专用模拟器，启动 QA 服务并安装 UI 探针。总控在 API 37 及以上注册 `profiles`，退出恢复场景还需 root shell 和设备端 `sqlite3`。

```bash
python3 validation/regressions/profile-cleanup-regression.py --serial emulator-5554 --output validation/results/profile-cleanup
python3 validation/regressions/profile-cleanup-regression.py --serial emulator-5554 --package com.purebrowser --exit-only --output validation/results/profile-exit
python3 validation/regressions/privacy-settings-regression.py --serial emulator-5554 --output validation/results/privacy-settings
```

`privacy-settings` 会清空专用测试应用数据，再检查真实跨站 iframe Cookie 与三语选择；不要用于个人设备。
`profile-cleanup` 默认执行全部场景。`--exit-only` 检查退出开关默认关闭、开启后的主动退出、后台／锁屏不清理和中断后的冷启动恢复。`--global-only` 只检查普通／无痕数据隔离与手动全局清理。

中断场景直接写入偏好文件，保留仅有 `pending` 的旧版全清用例，再写入 `scope` 和 Long 类型的 `requested_at`，分别核对仅 Cookie、Cookie 加最近一小时历史、仅最近一小时历史。历史删除区间是闭区间 `[requested_at - 1h, requested_at]`，两端外各 1 毫秒的记录应保留。每轮等夹具以新序号发布 Cookie、localStorage、IndexedDB 和 CacheStorage 的完整读取结果，并检查待清理标记已消除。这些用例模拟持久化后的中断，未在真实关机时打断写入。

### 密码与迁移

**首次使用与整机配置迁移**

入口：[migration-regression.py](../validation/regressions/migration-regression.py) `--serial emulator-5554`。

该回归使用专用测试包、QA 服务及 Python `cryptography`。`--section all` 和 `--section onboarding` 会清空测试包数据。`--section all` 在全屏视频退出后先恢复进入时的 `user_rotation`，以免横屏输入法遮住系统文件选择器的保存按钮。`migration-regression.py` 填完 `SecretDialog` 的密码直接点 `ui_ok`，避免收键盘时按钮移动。

| 场景 | 覆盖 |
|---|---|
| 首次使用 | 外部唤起、欢迎及可选设置、翻译／视频单次提示、320dp／200% 字号 |
| 文件迁移 | 真实 SAF 导出、恢复与再导出，非法目录拒绝、Unicode 书签导入、脚本与普通数据一致性 |
| 下载归属 | 恢复为不可续传记录；清理被替换任务并保留完成文件 |
| 取消与失败 | 取消主密码解锁或备份密码输入后删除空导出文件；目标不可写时关闭失效对话框并报告失败。`created_resource_cleanup` 在移除临时目录失败后核对父目录可访问且目标已不存在，其余错误写入 `cleanupErrors` |
| 部分备份 | `validation/regressions/partial-backup-regression.py`（仅 Debug，命令见下文）当前自动化覆盖：全选成功的 schema 3 对照（无 `missingGroups`）；所选 `webSearch` 损坏后的预检名称、取消并删除空文件；再取消勾选 `passwords` 后确认部分导出，结果只把 `webSearch` 列为失败，未选组不算失败，schema 4 的 `missingGroups` 同时包含两者；恢复预览的不会恢复／将恢复及取消；目标不可写时的备份失败。`migration-regression.py` 未包含该流程；**已知例外**：全部不可读的 UI 与关闭失败尚未自动化，需手动或单测补核 |

部分备份专项独立于正式包总控。准备当前源码构建的 Debug APK、Android SDK 的 `aapt2`、Python `cryptography`、UI 探针和英文专用模拟器。脚本先验证包名、Debug 标记与 APK 内 `assets/build-source.json` 的源码摘要，执行覆盖安装后再核对版本、安装包 SHA-256 和 `run-as`。通过后会清空 `com.purebrowser.debug` 数据，截图与 `result.json` 写入同一输出目录。

```bash
python3 validation/regressions/partial-backup-regression.py --serial emulator-5554 --package com.purebrowser.debug \
  --apk app/build/outputs/apk/debug/app-debug.apk --output validation/results/partial-backup
```

`migration-regression.py` 用 `validation/tools/backup-crypto.py` 解密并比较实际 SAF 文件；加密信封的错误密码、截断、格式头／salt／iv 篡改和两次读取之间等长替换由 `BackupBoundaryTest` 覆盖（`encryptedBackupRejectsWrongPasswordTruncationAndHeaderTampering`、`authenticationPrecedesJsonAndSecondReadMustMatchTheFirst`）。`PartialBackupTest` 覆盖 schema 4 的 `missingGroups` 往返、子搜索组缺失、未声明缺失、清单冲突、未知或重复 ID、旧完整文件兼容、显式空组与全部缺失；`BrowserMigrationTest` 的 `partialManualBackupRestoresPresentGroupsAndKeepsLocalPasswords` 用真实密码库核对缺少密码组时本机密码不变，`completeBackupRefusesUnreadableGroupsByName` 保留自动迁移的完整数据要求。`BrowserMigrationTest.completeBackupReportsFifteenGroupsAndMissingPasswordsReportsFourteen` 核对完整恢复的 15 组和缺密码时的 14 组。`SettingsTransferTest` 覆盖恢复结果只列实际写入失败的分组和写入失败时的回滚，以及 `displayApplied`／`displayFailed` 按搜索半组展开（仅网页／仅图片半组、搜索写入失败）。`SettingsBackupCodecTest`／`PartialBackupTest`／`BackupBoundaryTest` 覆盖顶层已知字段重复、`speechRate` 缺组、搜索半组校验失败归因、未知扩展字段兼容与 `SettingsBackupCodec.decode` 复用预检 schema（两遍之间 schema 不一致直接拒绝）。`SettingsDocumentsTest` 覆盖离开窗口时取消进行中的导入读取与明文格式 4 在预览前被拒绝。
加 `--section onboarding` 可单独复验外部首次唤起、直接展开的快速设置、取消配置选择／默认浏览器请求后继续引导、加密配置恢复、语言切换后保留引导，以及 320dp／200% 主密码步骤跳过。

**密码管理**

```bash
python3 validation/regressions/password-regression.py --serial emulator-5554 \
  --package com.purebrowser.debug --output validation/results/passwords
```

需要 QA 服务及 UI probe，会清空专用测试包数据。覆盖分为四组：

- 设置与引导：下一步创建、整体跳过、无主密码使用、主密码启停及后台锁定。
- 表单归属：真实填写、多账号、填写用户名时同步切换焦点仍填入原表单；不提交表单的「下一步」在页内切换或同源导航后保留账号，包含无 form 登录区前有搜索框的页面。
- 操作与布局：全屏浏览中的填充、生成和无痕主动保存，窄屏、大字号与真实键盘。
- Node 补充：表单语义、同表单内无关输入框、旧文档请求拒绝。

真实 Keystore 持久化、原子文件恢复及本机保护切换使用 `passwords` instrumentation suite；安装方法见[平台契约](#平台契约)，运行：

```bash
adb -s emulator-5554 shell am instrument -w -e suite passwords com.purebrowser.debug.test/com.purebrowser.validation.NativeFilterInstrumentation
```

P1 的 HTTPS 端到端入口单独运行：

```bash
python3 validation/regressions/password-isolation-regression.py --serial emulator-5554 \
  --package com.purebrowser.debug --output validation/results/passwords-isolation
```

它使用 `validation/tools/fixture_server.py` 的 `localhost_ca_certificate()` 生成一次性测试 CA 和 `127.0.0.1`／`localhost` 叶证书，把 CA 以 `<subject_hash_old>.0` 写入模拟器的 `/data/misc/user/0/cacerts-added/`；仅在 `emulator-*` 且 `ro.kernel.qemu == 1` 的专用调试模拟器运行，写入前拒绝覆盖同名证书，记录原有的 adbd root 状态、反向端口映射与证书目录，结束时仅删除本次创建的资源并恢复 adbd 状态，清理步骤彼此独立（单项失败不跳过其余步骤），失败时保留主错误并报告清理失败，前后状态写入 `result.json`。需要 `adb root`、UI probe 与同次构建的 debug 测试 APK（`frameReplies` 取自 `userscripts` instrumentation）。`app/src/main/res/xml/network_security_config.xml` 的 `debug-overrides` 按 Android 语义只在 debuggable 构建额外信任用户 CA；base-config 保留系统信任锚和明文允许，证书链与主机名校验照常执行。脚本在真实 HTTPS 表单保存唯一合成账号，分别首次点击账号框与密码框，记录直接填写还是出现账号选择；另验页面脚本自动聚焦、无关点击和 HTTPS 密码条目的来源确认。顶层 `passed` 表示本轮适用检查与资源清理成功。判定 P1 要单独读取 `result.json` 的 `evidence["p1"]`，其中 `isolation` 记录 `frameReplies`，`directFill` 记录用户名与密码各自的直填结果。仅 `JS_INJECTION_IN_FRAME_AND_WORLD` 可用且两个字段均单击直填时，`verdict` 才为 `passed`。设备不支持时需保留确认，能力不支持或读数缺失均按 `device-untested` 记录原因。`PasswordSuggestionTest` 覆盖自动填写分支，`password-forms.test.cjs` 覆盖表单侧的自动填写与编辑保护。

### 安全 DNS

| 层次 | 入口与覆盖 |
|---|---|
| JVM | `com.purebrowser.network.*`：代理、DoH 数据与配置边界、域名规范化和两种分流模式；偏好／备份测试覆盖范围与名单迁移；`SecureDnsControllerTest` 用可注入的平台回调模拟正常、永不回调、超时后迟到、连改设置、重试与关闭代理，核对 `PROXY_CALLBACK_TIMEOUT_MS` 后的失败状态和页面加载限制 |
| Android 本地夹具 | `secure-dns` instrumentation suite：真实 WebView 跨域子资源、重定向、POST、WebSocket、DNS 失败、HTTPS 证书拒绝、生产开关与原生网络入口 |
| 公共服务与设置 | `secure-dns-regression.py`：服务选择、真实查询耗时、自定义 URL／引导 IP 保存、重启恢复与开关关闭 |

安装同次 Debug 应用和 instrumentation 后运行本地夹具：

```bash
adb -s emulator-5554 shell am instrument -w -e suite secure-dns com.purebrowser.debug.test/com.purebrowser.validation.NativeFilterInstrumentation
```

这个 suite 可再加 `-e skip-network true`，但它只跳过 `networkDomainRoutingContracts` 对 `example.com` 的系统 DNS／HTTPS 探测和四个公共 DoH 服务的 `example.com` 查询。代理契约、代理替换、本地域名分流、生产开关及回环 HTTP 夹具仍执行；其他 suite 和独立公共服务脚本不读取此参数，因此它不是整套回归的离线开关。

公共服务与设置入口：

```bash
python3 validation/regressions/secure-dns-regression.py --serial emulator-5554 \
  --package com.purebrowser.debug --output validation/results/secure-dns
```

脚本结束时关闭 DoH。加 `--section choices` 检查内置服务与查询耗时，`--section custom` 复验自定义配置，`--section routing` 检查范围选择、名单校验与重启恢复，`--section layout` 检查自定义服务及域名名单表单和真实键盘；布局尺寸与字号由调用方设置。
四个公共服务的可达性分别报告，本地夹具验证的是应用协议行为。当前界面测速包含冷连接与 TLS 握手；如评估连接复用收益，另需记录协商协议、连接复用情况和后续查询耗时。

### 文件与开发工具

#### 开发工具交互

入口：`developer-tools`。

覆盖：控制台、网络详情、DOM/源码与存储的实际内容；直接启停、复制与切页阅读位置、竖屏筛选与键盘不重叠、横屏键盘、320dp／200% 深色布局。

在专用模拟器上，`local-html-resources-regression.py` 验证缺资源非阻断提示（不自动弹出选择器）、取消后刷新不重复提示、从「更多工具」手动选择与重建恢复、同目录与重启复用授权、源码换行和返回。Android 11 及以上还通过 UI 探针直接读取选中标签卡的无障碍状态，核对其中没有本地文件合成域名。`local-html-devtools-regression.py` 还检查 Console、DOM 及 Web Storage，渲染进程恢复用例需要支持 `adb root` 的测试镜像。

另用系统文件管理器冷启动、热启动浏览器。授权可核验时直接渲染本地 HTML。授权无法核验且符合 `canReselectHtml` 时，用 `localHtmlFileLauncher` 重新选择同一文件，并验证取消后保留原页面。对照单文件与包含相对路径的网页，分别核对文件和资源目录授权。记录 Android 版本和文件管理器，直接发送测试 Intent 无法覆盖系统转交路径。

```bash
python3 validation/regressions/local-html-resources-regression.py --serial emulator-5554 --debug-webview --output validation/results/local-html
python3 validation/regressions/local-html-devtools-regression.py --serial emulator-5554 --package com.purebrowser.debug
```

`developer-tools-regression.py` 使用 QA 服务，支持 `--package` 指定 Debug 包。按本次改动选择一个定向参数：

| 参数 | 范围 |
|---|---|
| `--layout-only` | 320dp／200% 深色布局、横屏工具栏滚动 |
| `--network-only` | 请求与响应分组、长请求头和双向正文、状态筛选及被拦截请求的规则与订阅来源 |
| `--storage-only` | 在支持 Cookie 属性的 WebView 上，从列表长按并取消或确认删除，核对 Cookie 清空后其他路径的数据，以及跨 64 KiB 的完整值编辑和剪贴板粘贴 |
| `--search-only` | 320dp／200% 搜索框真实键盘、输入保持、裁切与结果位置 |
| `--dom-move-only` | 节点移到另一已缓存分支后列表无重复或闪退，刷新后显示实际结构 |
| `--source-export-only` | 经系统保存框正常导出源码；保存框等待期间导航则失败，文件不写入新文档 |
| `--lock-cycles 24` | 关闭面板后锁屏／解锁，轮换未采集、采集中、停止采集和键盘关闭；核对进程、原网页恢复、再次采集与命令执行，记录 Logcat 和系统退出原因 |

主机用例 `DevToolsCaptureStopTest` 覆盖同 URL 的并发原生请求，以及切页后旧请求已移除、新请求尚未发出时的迟到回调。检查列表与详情的记录 ID、状态码和错误码。新页已发出完全相同请求时的归属限制见[采集与消息通道](architecture.md#采集与消息通道)。

总控 `full` 保留 `developer-tools` 的功能与布局检查，另由 `developer-tools-network` 运行网络专项。可先在独占的 QA 服务上单独执行以下命令。

```bash
python3 validation/regressions/developer-tools-regression.py --serial emulator-5554 --package com.purebrowser --network-only
```

网络专项通过本地 POST／GET 检查详情，临时启用过滤并添加测试订阅，核对拦截原因直接显示且标记脚本未到达服务端。结束时删除临时订阅并恢复过滤总开关。单独运行此参数不覆盖布局、存储编辑或锁屏压力。

完整运行 `local-html-devtools-regression.py` 前在专用模拟器执行 `adb -s emulator-5554 root` 和 `adb -s emulator-5554 wait-for-device`。恢复用例仅终止测试应用的渲染进程，`--boundaries-only` 不涉及该操作。测试 Debug 包时可加 `--debug-webview` 读取网页正文，避免 WebView 无障碍树暂缺时把已渲染内容误判为丢失；界面操作仍由 UI 探针执行。
`local-html-devtools-regression.py --boundaries-only` 定向检查页面篡改 DOM 响应后的失败与恢复、存储键名预算及编辑／移除、查找栏语义和本地元素拦截入口；不要求运行整套文件与开发工具操作。

#### 本地文件预览

入口：[local-text-preview-regression.py](../validation/regressions/local-text-preview-regression.py) `--serial emulator-5554`。

覆盖 Markdown、JSON、XML、CSV／TSV（含密集表格回退）、配置文件高亮和原文；HTML 原文返回保留状态；查找计数、前后跳转、显示切换后重查，以及深色和 320dp／200% 字号。脚本核对查看器不提供独立复制按钮。长按选取后粘贴的内容和格式由 WebView 与目标应用决定，需单独验证。

本地文件预览与 HTML 编辑闭环使用专用模拟器和 UI 探针，通过 Documents URI 授权本地 GB18030 夹具，结束时删除夹具。两者均支持 `--package com.purebrowser.debug`，未指定时使用正式版包名。

Android 10 的 shell 无法代授 Documents URI。本地文本入口需安装[平台契约](#平台契约)中的测试 APK，
加 `--provider-package com.purebrowser.debug.test`，由独立 UID 的只读 Provider 和前台发送 Activity 提供真实授权。
配合 `--boundary-only` 检查合法 VIEW／SEND、内部文本转发，以及 EXTRA_STREAM 不在已授权 data／ClipData 中时的拒绝行为。
该模式需可 root 的专用模拟器准备夹具，也适用于较新系统；每次发送清除测试发送器的旧任务，避免复跑返回旧文档。
`--find-only` 定向验证查找、原文切换及大字号重建。`--provider-package` 与无权限发送方检查的 `--sender-package` 分开运行。大字号查找同时检查键盘打开时的正文视口和重建后的匹配计数，不能只确认输入框仍在。

#### HTML 资源与隔离

```bash
python3 validation/regressions/local-html-resources-regression.py --serial emulator-5554 \
  --package com.purebrowser.debug --output validation/results/html-resources
python3 validation/regressions/local-html-isolation-regression.py --serial emulator-5554 \
  --package com.purebrowser.debug --output validation/results/html-isolation
```

| 入口 | 覆盖 |
|---|---|
| `local-html-resources` | 真实目录授权、取消、选择期间重建、CSS／JS／图片、子目录、编码路径和越界请求；重启复用及窄屏／横屏 200% 字号 |
| `local-html-resources` 的来源边界 | 本地下载／图片分享拒绝且不创建联网任务；无标题文件与长按菜单隐藏内部地址；远程下载／分享不携带本地来源；外部 HTML 打开时关闭旧独立面板 |
| `local-html-isolation` | 已知虚拟地址下，远程顶层页、弹出页、后台打开者和远程 iframe 无法加载本地脚本／图片；后退、本地子标签和无标题文件的标签名正确 |
| `LocalHtmlResourcesTest` | 阻塞提供器下的初次打开／授权保存期间重建、连续打开结果保留、无痕退出丢弃结果、慢查询不阻塞下载清理、清理保留资源授权；更换目录只保留仍在使用的授权，系统撤权清理过期树和文件映射，提供方暂时不可用不当作撤权；`../` 上级目录深度校验与虚拟路径重映射、非 Document MediaStore URI 指纹定位与相对目录持久化、大小写不敏感资源回退匹配 |

资源脚本在 Debug 包可加 `--debug-webview` 读取渲染正文。隔离脚本自带 HTTPS 服务，在界面中允许该测试证书，应用信任配置保持原样。

#### 自动检查与设备观察的分工

| 自动检查 | 覆盖 |
|---|---|
| `LocalHtmlDocumentTest` | HTML 字节与会话元数据 |
| `validation/node/devtools-dom.test.cjs`、`element-picker.test.cjs` | DOM 编辑与拾取 |
| `DevToolsMutationTest` | 旧文档写入的主线程边界 |
| `DomTreeStateTest` | 切页取消后的 DOM 分批读取与源码接续；刷新丢弃旧块，阻止不同源码快照拼接 |

设备检查补充实际呈现和交互：

- 文档：HTML 渲染、文件授权、同文件新标签打开、原文返回、标签切换与无痕。
- 导航：拾取直接进入详情，标题返回和系统返回回到原列表；刷新 DOM 后搜索重新定位，切换页签保留树与源码位置。
- 编辑：日志级别保留命令结果，编辑存储值后留在详情，从列表长按后确认删除。
- 布局：受影响页面的窄屏、大字号与真实键盘。

### 匿名崩溃与版本统计

从根目录运行 `./gradlew :app:testDebugUnitTest --tests 'com.purebrowser.telemetry.*'`。覆盖结构化帧、正式版本号、脚本导入面板打开和关闭后的报告页面、首次激活、普通前台跨 UTC 日、首报失败、无痕暂停、退出归属、后台标签回收、旧队列、可调试包及设置备份。使用回环服务，避免向实际看板写入测试数据。

Linux 发布门禁运行 `node --test cloudflare/telemetry/test/worker.test.mjs`。本地可用带有内置 `node:sqlite` 的 Node 运行同一命令，使用内存 SQLite 和实际的 [schema.sql](../cloudflare/telemetry/schema.sql) 核对字段拒收、体积上限、旧库迁移、版本分组、缺少计数行、满额回执与释放空间后的重传、限流、鉴权、看板渲染与转义、历史异常分页、UTC 跨月和定时清理。已知例外为本地 SQLite 不覆盖已部署的 D1 绑定、域名和定时触发器，线上核对见[统计服务部署](releasing.md#统计服务部署)。

设备上核对首次引导与「设置 → 隐私与数据 → 诊断与统计」的同一开关及详情弹窗，覆盖三语、窄屏、大字号、滚动和返回。新安装停留在引导或从外部链接启动时不应产生报告。另测关闭后重启、无痕冷启动、普通与无痕来回切换、导入相反设置后回到前台。可调试包默认不向线上发送报告，不能以线上计数不变作为设备测试通过依据。

### 个人数据与设置

脚本管理的页面状态需同时核对菜单与列表：准备当前页生效、已启用但不匹配、已停用的脚本，确认菜单行尾数量与列表分组顺序一致。同组保留安装顺序；启用后刷新前不增加本页数量，刷新后再更新；从菜单和设置进入均使用同一规则。

脚本输入专项使用 `python3 validation/regressions/features-regression.py --serial emulator-5554 --section script_input`，Debug 包加 `--package com.purebrowser.debug`。先启动 QA 服务并在 API 33+ 专用设备安装 UI probe；此入口切换三语与普通／200% 字号，实际输入代码并打开键盘，检查预览返回和错误提示下按钮在键盘上方是否可操作。截图和报告写入 `validation/results/`。安装与更新流程继续由 `--section scripts`、`--section imports` 覆盖。

完整源码编辑专项：`python3 validation/regressions/userscript-editor-regression.py --serial emulator-5554 --output validation/results/script-editor`；Debug 包同样支持 `--package com.purebrowser.debug`。入口自带 HTTP 夹具，需要可 root 的专用模拟器与 UI probe，检查超过原预览范围的源码、高亮刷新期间的双向触控滚动、只读时相同距离的快划与慢拖、只读页的顶部返回、编辑预览与返回源码、停用状态和更新地址保留，以及大于 1 MiB、超过 49,152 行的脚本末尾编辑与重启后的逐字节一致性。滚动用例在当前可见行插入临时标记核对阅读位置，避免把无障碍树返回全文误判为已滚动；标记不会保存到安装的脚本。高亮的跨行词法上下文、超过旧解析边界的尾部与取消检查由 `SourceHighlighterTest` 验证。

**源码退出验收。** `features-regression.py` 的 `script_input` 核对粘贴代码从预览返回、放弃修改后重开为空白。`userscript-editor-regression.py` 核对系统返回和下载通知都触发未保存确认，继续编辑时输入仍在、保存前安装内容不变，从下载通知放弃修改后进入下载面板。`incoming_script` 还让同一个网页延迟触发 `.user.js` 下载。在网页导入的源码上明确放弃后才进入下一份预览，从设置页选择继续编辑后，下载通知仍需再次确认。API 33 及以上的总控阶段为 `userscript-editor` 与 `features-script_input`。前者用 `mark_top_line` 核对继续编辑后的滚动位置。`recreate_pending` 用系统深色模式切换并核对 Activity 实例，覆盖[外部链接和本地 HTML 唤起](features.md#用户脚本)、下载通知和网页脚本下载，验证后来的下载请求不替换先到的文档。手动补测校验中连续离开、面板销毁、旋转与分屏，以及重建后的选区。

`features-regression.py` 的 `--section large_scripts` 自带本地服务，验证 2 MiB 网址及 SAF 文件导入、超过 1 MiB UTF-8 的源码输入，检查源码尾部实际执行和进程重启后的恢复。源码输入通过 UI probe 分块粘贴 360,000 个汉字，避免 Android Binder 单次传输限制；无障碍树只回传前 100,000 字符，因此由脚本运行时验证完整字符串的长度与内容。入口清理本次安装的脚本、设备文件及端口转发；`--output` 指定 JSON 报告和截图目录。脚本库总容量及备份往返由 JVM 用例覆盖。

如果设备的剪贴板与无障碍接口无法可靠同步大文本输入，可显式传入 `--skip-large-editor`，继续验证网址、SAF 和重启；报告会记录跳过原因，不代表源码输入通过。默认仍检查源码输入的实际完整性。

```bash
python3 validation/tools/setup-ui-probe.py emulator-5554
python3 validation/regressions/features-regression.py --serial emulator-5554 \
  --section large_scripts --output validation/results/large-scripts
```

原生脚本服务专项使用 `python3 validation/regressions/userscript-services-regression.py --serial emulator-5554 --package com.purebrowser --output validation/results/userscript-services`。需要 QA 服务和 UI probe，支持 Debug 与最终签名包；通过真实安装、授权对话框、标签切换、菜单及剪贴板粘贴验证 XHR、重定向 Cookie、取消、跨页面值监听和导航清理。独立测试 APK 另提供 `-e suite userscripts` instrumentation，覆盖真实 WebView 回复通道、页面原型修改和无痕值隔离。

设备验收记录 WebView 提供方、版本和 `WebViewFeature.JS_INJECTION_IN_FRAME_AND_WORLD` 的实际值。在曾出现崩溃的 WebView 159 上，分别加载匹配的 `@grant none` 和使用 GM 存储的脚本。确认握手后脚本生效、切换标签后可继续读写且进程未重启。检查 `UserScriptServices.frameReplies` 为真时的 `executeJavaScript` 回调。缺少该能力的设备只覆盖兼容路径。

**首页引擎切换与无障碍语义**
`PureBrowser12SemanticsTest` 通过 Robolectric Compose `SemanticsNode` 断言检查首页引擎切换按钮的读屏文案与选择回调、320dp／200%／深色布局边界、同名标签区分语义、倍速滑条和投屏时间进度的 `stateDescription`，以及 `PageRecovery` 展示时 WebView 的 `importantForAccessibility`。在已安装 Debug APK 与 UI 探针的专用模拟器上运行 [home-engine-switch-regression.py](../validation/regressions/home-engine-switch-regression.py)。**启动和退出时都会清空 `com.purebrowser.debug` 的应用数据**。

```bash
python3 validation/regressions/home-engine-switch-regression.py --serial emulator-5554 --package com.purebrowser.debug
```

截图与 `result.json` 默认写入 `validation/results/api<sdk>-home-engine-switch`。检查普通模式切换 DuckDuckGo 后的持久化、菜单内置选项和返回关闭、320dp 宽度与 200% 字号下切换百度，以及横屏深色模式切换 Google。用截图尺寸核对窄屏与横屏是否生效。退出时恢复原字体缩放、尺寸和密度覆盖值、夜间模式、屏幕旋转与自动旋转设置。

**WebDAV 云备份与书签同步**
JVM 与宿主用例：`WebDavClientTest`（三种 XML 命名空间 `d:`／`D:`／默认、集合判定、`<href>` 跨源与 `..`／`%2e%2e`／`%2f`／子目录穿透过滤、401／404／405／409、跨源 302 不带凭据拒绝、同源相对重定向、HTTP 强制确认开关、流式 PUT／GET 与体积上限及临时文件清理）；`FloccusAndXbelTest`（夹具密文由 Floccus 上游 `src/lib/Crypto.ts` 在 Node WebCrypto 执行生成，嵌入测试常量而不依赖外部路径，覆盖现代 XBEL／HTML 信封、旧版裸 Base64、错误口令、密文字节篡改、缺少口令、内部实体子集／SYSTEM DOCTYPE 拒绝、metadata 子树书签忽略与文件夹层级顺序；`FloccusInteropReviewTest` 额外使用上游 `createXBEL` 原生 PUBLIC DOCTYPE＋`highestId` 注释格式经上游 `Crypto.ts` 加密的信封与明文做 AUTO／XBEL 解析，并覆盖带 `sub/` 子目录相对 salt 的旧版裸 Base64 解密与 PUBLIC 白名单之外的 DOCTYPE 拒绝）；`CloudSecretAndSettingsTest`（Keystore 加密封存与明文不落盘、部分更新与显式清空、坏密文隔离与清除、永久失效判定、快照滚动清理与路径安全）；`CloudPullAndSecretReviewTest`（注入伪 `CloudKeyProvider` 与 `sealer` 模拟密钥永久失效、轮换后配置保存失败和连续重建，验证保留字段和读取错误状态、快照文件名取自 URL basename 而非误导性 `displayname`、启动镜像策略下载前跳过且不推进 ETag、空 XBEL 在镜像拉取下不清除本地既有书签、带 Floccus DOCTYPE 的 XBEL 经本地 HTTP 服务拉取合并）、`WebDavRedirectReviewTest`（`MKCOL` 301 不误判已存在、同源 307 重定向到同 base 内新路径时按最终集合解析相对路径并可继续 GET）与 `CloudSnapshotPolicy` 保留策略、`SettingsTransfer`／`SettingsBackupCodec` 往返用例一并覆盖。Python WebDAV 内存夹具为 [webdav_server.py](../validation/fixtures/webdav_server.py)（只存 RAM，不写明文到磁盘，支持 `d`／`D`／`default` 命名空间前缀与可切换 Basic 认证），由 `validation/tools/test_webdav_fixture.py` 在 `--quick` 的 `validation/tools` 单测中自动运行。

设备端到端脚本：[webdav-sync-regression.py](../validation/regressions/webdav-sync-regression.py)（依赖 Python `cryptography` 生成 Floccus 信封与 `adb reverse` 随机回环端口，仅用于专用模拟器 Debug 包，会清空被测包数据）：

```bash
./gradlew :app:installDebug
python3 validation/tools/setup-ui-probe.py emulator-5554
python3 validation/regressions/webdav-sync-regression.py --serial emulator-5554 --package com.purebrowser.debug
```

设备脚本检查连接确认、快照目录经同源 307 重定向且返回弱 ETag 时按修改时间条件清理最旧快照并保留用户文件、清空应用数据后恢复、明文与加密 XBEL 导入、锁文件礼让和未变 ETag 跳过下载。双向阶段解开 Android 回写的密文并检查网址及 ID，模拟桌面改名，通过 JobScheduler 触发周期同步和备份，再检查关闭备份后移除保存的密码。脚本证据输出至 `validation/results/api<sdk>-webdav-sync`。

`BookmarkMergeTest`、`TwoWaySyncTest` 和 `BookmarkFolderIdentityTest` 覆盖三方合并、冲突两端的标题和网址、增删与排序并发、分隔符随目录上移与排序、条件写入、上传期间仅导入主题和替换整个书签库的不同结果、恢复后拒绝旧草稿、快照删除条件、撤销时保留根目录副本及升级迁移。`FloccusAndXbelTest` 覆盖本地 HTML 临时网址的导入过滤、整库备份校验和远端保留。`TwoWaySyncTest` 还覆盖从已知明文关联迁移至加密、拒绝加密关联退回明文，以及明文模式忽略保存在本机的旧口令。它验证自动同步只接受目标账号的密码，并在本地服务器暂缓返回 `MKCOL` 时关闭自动备份，检查服务端收到的快照 `PUT` 次数为零。

**已知例外**（1.2 自动化未覆盖环境）：未连接真实公网坚果云／Nextcloud／Alist 账号做在线互操作，设备脚本中的桌面编辑由夹具生成；独立互通验证覆盖 Chrome 159／Floccus 5.15.0、Firefox 162.0.2／Floccus 5.14.0 对 Android 加密 XBEL 的读取和回写，Android API 37 已读回 Firefox 新增的书签；Android Keystore 硬件密钥被系统物理擦除的真实事件在模拟器无法注入，由单测覆盖其重建／降级分支。`LocalDnsProxyTest` 测试服务端统一用 `newOriginServer()`（`ServerSocket(0, 128)`）显式调大 backlog，避免 Windows 默认 50 在 64 并发回环突发时偶发 `ConnectException`。

**书签**

入口：[bookmark-drag-regression.py](../validation/regressions/bookmark-drag-regression.py)。

覆盖：多选、分页边缘排序、取消和持久化。

书签导出重建可单独运行 `capabilities-regression.py --serial emulator-5554 --package com.purebrowser.debug --section bookmarks`，需 QA 服务。

**历史与设置搜索**

入口：[capabilities-regression.py](../validation/regressions/capabilities-regression.py) `--serial emulator-5554 --package com.purebrowser.debug --section history`。

覆盖：长按多选、全选当前结果、取消与确认删除、返回退出选择及搜索切换；设置搜索无结果反馈；需 QA 服务。

**设置/规则**

`python3 validation/regressions/site-filter-regression.py --serial emulator-5554 --package com.purebrowser.debug --output validation/results/site-filter`
使用 QA 服务与独立测试应用，关闭公共订阅、添加本地规则，验证菜单只改当前来源、网络与元素隐藏同步、重启保留、另一来源不受影响、全局关闭路由，以及大字号订阅操作。脚本要求原站点开始时已开启过滤。在第二个站点中途失败时，`restore_origin_filter` 先回到原站点，重新开启并验证过滤。清理会移除本次新增的订阅，恢复全局及测试涉及的预设订阅开关、`font_scale`、`wm size` 和 `wm density`，只撤销本次创建的 `adb reverse`。不清空应用数据。清理错误写入 `report.json` 的 `cleanupErrors` 并令 `passed` 为 `false`。主机复测用 `python3 -B -m unittest validation.tools.test_resource_cleanup.SiteFilterCleanupTests`。

入口：`desktop-mode`、`site-storage`、`features-filters`、`features-imports`。

覆盖：站点偏好与恢复、导入持久化、真实规则隐藏及失败保留。

**后台页面异步归属**

入口：[async-page-ownership-regression.py](../validation/regressions/async-page-ownership-regression.py) `--serial emulator-5554 --package com.purebrowser.debug`。

覆盖：普通／无痕后台 opener GM 写入与隔离；迟到 Blob 不进入新标签确认，返回来源后正常保存并校验字节；脚本自带服务。

**元素隐藏闪烁**

入口：[cosmetic-flash-regression.py](../validation/regressions/cosmetic-flash-regression.py)。

覆盖：逐帧检查首次加载和动态节点，脚本自带本地服务。

### 更新与安装

入口：`update-launch`；[update-sources-regression.py](../validation/regressions/update-sources-regression.py)。

覆盖：启动提示归属（需已发布版本高于被测安装包）；真实下载/覆盖安装另行验证。

`update-launch` 通过真实更新源触发提示，发行信息直接从网络读取。没有高于被测包的已发布版本时，
该阶段报告前置条件不足；提示生命周期需在实际触发后验证。来源回归覆盖默认来源顺序、CNB 限流后的 GitHub 后备及两源均限流。CNB 首个公开清单尚未上线时，默认顺序成功只证明后备可用，不能当作 CNB 下载通过。请求次数与换源顺序由 `UpdateRepositoryTransferTest` 覆盖。
更新面板 Markdown 可在安装同次 Debug 应用及[平台契约](#平台契约)中的 instrumentation 后运行
`adb -s emulator-5554 shell am instrument -w -e suite update-panel com.purebrowser.debug.test/com.purebrowser.validation.NativeFilterInstrumentation`。
该夹具直接显示实际更新面板，检查日志排版、滚动到末尾与关闭，不请求新版或下载 APK；截图保存在测试应用的 `files/update-panel-validation/`，可配合深色、320dp／200% 系统字号重跑。

### 翻译

入口：[translation-regression.py](../validation/regressions/translation-regression.py)。

覆盖：真实 WebView 对接本地翻译服务、动态内容和切换标签；修改设置只作用于新任务，当前页先恢复原文再改参数。Debug 包使用 `run-as`；签名包传入 `--package com.purebrowser`，需先在专用模拟器执行 `adb root`，脚本恢复测试前的翻译配置。该专项独立于 Release 总控。

在普通 HTTP(S) 网页和阅读模式中，分别长按选中文字、调整选区并展开系统工具栏的「⋮」。选择浏览器的「翻译选中文本」（`translate_selection`），用测试翻译服务的请求和应用内结果核对选区。系统「翻译」调起其他应用不计为通过。记录系统版本、WebView 版本与菜单重建后入口是否保留。

设备 UI 验收另检查已翻译网页仍可进入独立阅读，阅读内无整页翻译入口、返回保留原网页状态，以及 320dp／200% 字号下翻译浮条与投屏按钮互不遮挡、各自点击触发正确操作。
菜单翻译入口在开启时高亮并显示状态，恢复原文后撤去；开启期间再次点击只打开面板，不停止翻译。

### 平台契约

GM 数据边界的 Node 回归同时覆盖数组索引 setter、属性描述对象的继承 get/set 钩子，以及写入失败后的回滚；签名交付时使用最终 APK 提取的脚本再验证。

Android 平台契约检查复用现有 instrumentation 入口，覆盖公共/私有后缀域名身份、书签分页、下载快照、DLNA 描述解析、JNI 规则解释和真实 WebView 的 GM 数据边界：

```bash
./gradlew :app:assembleDebug :app:assembleDebugAndroidTest --console=plain
adb -s emulator-5554 install -r app/build/outputs/apk/debug/app-debug.apk
adb -s emulator-5554 install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s emulator-5554 shell pm path com.purebrowser.debug
adb -s emulator-5554 shell pm path com.purebrowser.debug.test
adb -s emulator-5554 shell am instrument -w -e suite platform-contracts com.purebrowser.debug.test/com.purebrowser.validation.NativeFilterInstrumentation
```

生命周期用例会在替换迁移写入标签后重建旧窗口，再打开新任务，检查恢复标记和导入标签由新会话接收。

同一入口的 `-e suite storage` 检查真实 WebView 的 Cookie 新增、修改、单条删除、同名不同域名／路径、HttpOnly、Secure、分区 Cookie、失效文档与普通／无痕 Profile 隔离；每轮创建的 `cookie-validation-…` 测试 Profile 在销毁使用它的 WebView 之后、于主线程调用 `ProfileStore.deleteProfile` 清理，并核对 `allProfileNames`。结果的 `profile` 记录本轮名称、复查前后的名称列表、`deleteResult` 与 `outcome`（`absent-before`／`deleted`／`in-use`／`failed`），`retries` 记录运行端交回名称的同名字段；`cleanupErrors` 保留各步失败，功能异常仍单独记录在 `error`。名称在复查前已不在名单时直接记为 `absent-before` 且不再尝试删除；只有平台明确的占用拒绝（`IllegalStateException` 且信息含 in-use）才记为 `in-use`，其余异常保留原文并让清理失败可见（`outcome=failed` 或 `unexpected=true` 都进入 `cleanupErrors`，删除成功后抛出的意外异常同样保留）。WebView 拒绝删除本进程已加载的 Profile 时由运行端把该确切名称用 `-e retry-profile` 交给下一个测试进程复查（`-e retry-only` 只做这一步）；测试只处理明确交回的名称，不按前缀批量清理。`-e simulate-abort` 在私有 Profile 写入 Cookie 后中止功能断言，用于确认异常轮次仍执行清理；`-e verify-cleanup` 用可控的 Profile 操作替身核对「只删除交回名称、同前缀对照记录保留」、缺失名称不重试、占用与意外异常的区分，以及删除后抛出异常仍可见。

运行时停止其他设备 UI 回归。上面两次 `pm path` 应分别返回 Debug 浏览器和测试 APK 的安装路径。完成全部平台契约与文档授权检查后再卸载测试 APK。
独立 Profile 挂载失败和未创建存储时的退出清理场景只在 WebView 支持该能力时执行；旧提供方在结果的 `skipped` 中记录原因，其余平台检查继续运行，不将跳过项记为通过。

文档授权检查用 `--package` 指定接收文档的浏览器，省略时会选择正式包。`--sender-package` 只指定独立 UID、无文档权限的发送者。以下发送者用例适用于 API 30 及以上。

```bash
python3 validation/regressions/local-text-preview-regression.py --serial emulator-5554 --package com.purebrowser.debug \
  --boundary-only --sender-package com.purebrowser.debug.test
```

检查合法 URI 授权、浏览器已有权限但新发送方无权访问时的文本与 HTML 入口，以及无关 ClipData 授权诱导打开 EXTRA_STREAM 的情况。伪造应用自有 Provider 的检查需要可 root 模拟器。API 35 及以上另检查实际初始调用方和 `onNewIntent` 调用方。

API 29 的 shell 无法代授文档权限，改用下列独立 Provider 授权路径。准备夹具时需在专用模拟器启用 root，确认 `id -u` 输出为 `0`。它检查合法授权与 EXTRA_STREAM 不在已授权 data／ClipData 中时的拒绝行为，不覆盖无权限发送方借用授权。两个参数互斥。

```bash
adb -s emulator-5554 root
adb -s emulator-5554 wait-for-device
adb -s emulator-5554 shell id -u
python3 validation/regressions/local-text-preview-regression.py --serial emulator-5554 --package com.purebrowser.debug \
  --boundary-only --provider-package com.purebrowser.debug.test
```

### 站点与证书

入口：`python3 validation/regressions/security-regression.py --serial emulator-5554 --package com.purebrowser --output validation/results/security`。使用英文应用语言，脚本自带本地 TLS 服务和临时自签名证书，不修改应用信任配置。

覆盖：首次错误证书需明确确认，放行后的警告在刷新和跨路径访问中保留；普通与无痕决定隔离，清理站点数据后重新确认。站点浮层只展示证书与网站设置入口，详情中的 SHA-256 指纹、完整 PEM 公钥与独立 OpenSSL 输出核对，并检查具体错误原因仍可见、没有重复网站设置或通用提示。

无证书 HTTP 的上下入口由地址栏回归覆盖；正常可信 HTTPS 另在设备上检查证书入口、详情及返回。长指纹和公钥按 [UI 验收](#ui-regression) 抽查三语、深色与大字号，确认可选择并滚动查看完整内容。`SecurityCheckerTest` 使用固定 X.509 夹具核对摘要与公钥，并覆盖缺少底层 X.509 数据的旧字段证书。

### 独立脚本的环境

独立入口的参数与夹具要求以各自 `--help` 和文件头为准。网络夹具的本地账号只用于测试。
TLS 用例在运行时生成一次性自签名证书并启动本机 HTTPS 服务，结束时释放端口。应用按正常的证书校验流程处理请求。
大媒体测试使用 [create-large-media-fixtures.py](../validation/fixtures/create-large-media-fixtures.py) 的稀疏文件，验证大偏移定位；持续高码率播放需另用真实媒体负载测量。

<a id="incognito-regression-contract"></a>

## 无痕验收

以下入口对应[无痕契约](incognito-policy.md)的行为要求，实际执行状态记录在本次测试报告中。

| 边界 | 检查入口与期望 |
|---|---|
| 已接受下载 | `DownloadHandlerTest.resumabilityFollowsTheRunningPrivateSession`、`DownloadPrivateScopeTest`：退出保留记录及传输，旧记录的 `canResume` 由 `DownloadIdentity.canResumeIn(sessionIdentity)` 得出为 false；新会话不能恢复旧任务 |
| 凭据与记录 | `DownloadMetadataStoreTest`：来源/Cookie 不持久化，管理字段与页面文件标记保留 |
| 共享偏好 | `SiteSettingsTest`：无痕期间导入新设置后，单项旧版站点字段更新仍保留最新字号/JavaScript；两种权限不互相覆盖。旧镜像字段的存储兼容不代表播放器继续按站点保存画面选择 |
| 页面与脚本 | `private-lifecycle`、`UserScriptStoreTest`：Cookie、网站存储和 GM 值隔离；重建保持会话，退出不泄漏到普通或新会话 |
| 普通功能 | 下载、书签、分享、阅读、脚本、后台播放等保持可用，不能以禁用功能替代隔离 |
| 补充设备断言 | 会话内存历史不写入数据库（`PrivateHistoryStoreTest`、`PrivateHistorySessionTest`）、真实权限隔离、无痕锁屏分别验证；不能由普通模式或 JVM 结果推断 |

<a id="ui-regression"></a>

## UI 与媒体验收

UI 按 [design-system](design-system.md) 验收，100% 字号是主要视觉检查，200% 字号是可用性检查。
按改动选择对应主题、语言、尺寸和字号，覆盖表中的受影响分支：

| 改动 | 设备覆盖 |
|---|---|
| 颜色、图标 | 受影响页面与相关浅／深外观 |
| 文案、行高、输入框、按钮排列 | 普通字号，加受影响页面的一组窄屏大字号；涉及输入时使用真实键盘 |
| 公共布局、响应式断点 | 相关窄屏、宽屏、大字号和低高度横屏分支；必要时完整尺寸矩阵 |
| 主题、国际化 | 受影响的主题、语言和长文案；不自动连带下载或媒体协议测试 |

大字号允许换行、分行和滚动，标准见设计规范 §6.3。静态 UI 树文字完整不代表屏幕没有裁切，关键截图仍需查看。
下面的入口支持 `--package com.purebrowser.debug`，复用已启动的 QA 服务与 UI probe；不带 `--package` 时使用 Release 包。

| 脚本 | 调试时选择 | 完整覆盖 |
|---|---|---|
| `settings-regression.py` | `--section navigation` 导航、搜索／主题持久化与下拉刷新真实手势；`downloads` 下载偏好持久化；`layout` 媒体设置字号与横屏；`rate-limit` 真实 6 MiB 限速传输及字节校验 | 默认 `--section all`，包含以上全部 |
| `compact-ui-regression.py` | `--section downloads` 只查下载多选栏；`--section player` 只查播放器；`--matrix representative` 使用 360dp／100%、320dp／200%、720dp／100%；`--case 400:2` 只复跑一组，可重复传入 | 默认 `--section all --matrix full`，播放器保留原七组尺寸／字号及菜单开关检查 |
| `developer-tools-regression.py` | 定向参数与覆盖见[开发工具交互](#开发工具交互) | 默认运行功能与布局流程；锁屏压力单独选择 |

`compact-ui` 的 `--matrix`／`--case` 只控制播放器；下载多选栏固定检查 320dp／200%。
代表矩阵用于日常抽验，不包含 400dp／200% 的后台播放菜单开关检查；涉及该菜单时选 `--case 400:2`。
下载布局默认生成并清理本次小图片记录和文件；传入 `--download-name` 可复用已有完成记录，不会删除它。
设置下载场景自行准备并验证偏好，结束时恢复不限速和并发 3；专用测试包中的其他测试偏好仍可能改变。
部分场景通过只代表该范围通过，结果会记录所选场景、尺寸与耗时，不等同于完整套件通过。

```bash
# 只复验播放器的一个失败尺寸；改为 --matrix representative 可检查三组代表条件。
python3 validation/regressions/compact-ui-regression.py --serial emulator-5554 \
  --package com.purebrowser.debug --section player --case 320:2 --output validation/results/player-focused
# 设置导航无需等待真实限速下载。
python3 validation/regressions/settings-regression.py --serial emulator-5554 \
  --package com.purebrowser.debug --section navigation
# 搜索框与键盘回归无需运行完整开发工具流程。
python3 validation/regressions/developer-tools-regression.py --serial emulator-5554 \
  --package com.purebrowser.debug --search-only
```

根据改动覆盖长标题、错误文案、IME、换行操作、触控热区与唯一可访问目标。实际 TalkBack 试听不能由 XML 语义树替代。
控制台新结果随键盘视口变化的定向回归：`python3 validation/regressions/developer-tools-regression.py --serial emulator-5554 --console-viewport-only`。

本地文本回归在 Debug 包可加 `--debug-webview`，通过调试协议读取渲染后的正文，避开服务反复连接时 WebView 无障碍节点缺失造成的误报；按钮仍走系统 UI，截图仍保留。该模式不代替独立的 TalkBack 检查。
面板退出分别检查标题按钮、遮罩、系统返回、下拉与取消手势，覆盖独立面板及其选择器；入场中返回不能残留遮罩。多选时返回只退出选择，遮罩/下拉关闭面板。普通弹窗检查文字按钮自动换行和键盘展开后正文及操作可达；操作反馈核对实际结果、前后台切换和文件选择器返回。
阅读末尾需滚到最终表格/内容行，并确认其完整位于独立正文视口内、未被排版工具栏覆盖。

媒体后台播放开启时，全屏锁屏期间进度继续且 pauseCount 不增；解锁保持同一元素/来源和增强全屏。
显式暂停不能被自动恢复覆盖；关闭后台播放则按既有策略暂停。另测 Home/PiP、转屏、切标签、退出无痕和系统媒体旧 token。
模拟器运行无音频，不能证明实体设备声音连续；API 31 前后 PiP 分支、最低支持 API 和不同 WebView 需实际补测。

## 证据、失败与性能

- **结果身份。** 总控在开始和结束核对 APK SHA-256；Git 外的 `validation/results/` 保存设备、WebView、测试源码哈希及阶段状态。版本号和签名用于兼容判断，哈希用于确定被测产物。
- **复测来源。** 应用源码变化后重新构建并验证受影响行为，测试变化后使用新 suite。各产物分别记录首次失败及复测结果，便于追踪修复是否生效；必要时用原缺陷做负向对照。
- **覆盖范围。** 报告包含跳过原因及未验证项。公共服务可达性、实体设备音频和投屏、真实覆盖安装各自保留对应环境的证据。
- **交互可信度。** 控制台命令使用无障碍 setText 并读回校验，避免逐字符输入截断 shell 字符。长按遵循设备超时，布局坐标在实际动作时重新取得。
- **性能比较。** 使用同一设备和负载进行前后对照。SwiftShader 模拟器结果仅说明该模拟环境的表现；真机帧率、耗电与音频连续性需在实体设备上测量。缓存或状态层的引入以测量结果为依据。

启动基准 `benchmark-startup.py` 要求已安装测试包的专用模拟器。先运行 `adb -s emulator-5554 root`，待设备重新连接后用 `adb -s emulator-5554 shell id -u` 确认输出为 `0`。脚本会临时修改启动偏好，结束时恢复。默认包含的页面启动测试还需先运行 QA 服务。

```bash
python3 validation/benchmarks/benchmark-startup.py --serial emulator-5554 --output validation/results/startup.json
python3 validation/benchmarks/benchmark-tabs.py --serial emulator-5554 --package com.purebrowser.debug --tabs 10 --output validation/results/tabs.json
cargo run --locked --release --manifest-path rust/Cargo.toml -p adblock --example benchmark -- 10
python3 validation/benchmarks/cosmetic-benchmark.py
```

标签基准使用 QA 服务与默认主页启动偏好，测量切换后两帧可见回报和 1／5／10 标签的应用、渲染进程 PSS，核对文档没有重载。回报延迟包含 ADB 与本地遥测，不作为真机帧率；性能比较使用同一设备、相同测试包类型和负载。
启动基准在主机负载高时可能收到 `am start -W` 的 `Status: timeout`；此时脚本从 `ActivityTaskManager` 的 `Displayed … +NsNms` 读取同一次启动的首次显示耗时，并在结果中记 `displaySource` 与 `amStartTimeouts`。`displayed_from_log` 兼容短/完整组件名及 `+450ms`、`+1s210ms` 等写法，只匹配所选包名的 `MainActivity`；无匹配样本记为 `displaySource: "missing"` 与 `displayMs: null` 并计入 `missingDisplaySamples`，不当作 0 参与中位数。记录样本数、中位数、最小／最大值和采样方式，不能把该回退与 `TotalTime` 混为同一分布。

### 备份与迁移回归

0.27.0 过渡包已冻结发布，主分支已移除 `package-migration-regression.py`；当前备份导出/恢复、部分分组备份与旧版格式 1 兼容由 `validation/regressions/partial-backup-regression.py` 以及 JVM 单测（`SettingsBackupCodecTest`、`SettingsTransferTest`、`PartialBackupTest`、`BackupBoundaryTest`）和 `PlatformContractsInstrumentation` 覆盖。

`BackupBoundaryTest.encryptedBackupsReadExactBase64ChunksInBothFieldOrders` 在 Robolectric API 29、34 下覆盖两种字段顺序、Base64 分块边界及带填充的密文长度（`padded` 中的 16,385、40,961 字节及相邻长度）。旧系统解码器另由 `PlatformContractsInstrumentation`（`androidTest/.../validation/PlatformContractsInstrumentation.kt`）在 Android 设备上检查 16,385 字节密文的两种字段顺序。

**大文件验收。** 手动备份用有效数据生成明文超过 64 MiB 的完整备份，记录导出、导入的内存峰值，对照源库、解密内容、恢复后及重启后的数据。64 MiB 是回归样本的历史边界。旧格式导入另用符合各组业务限制的样本验证。

大库备份的计时与 PSS/RSS 采样由 `app/src/androidTest/java/com/purebrowser/validation/LargeBackupInstrumentation.kt` 提供：`adb -s emulator-5554 shell am instrument -w -e suite backup-large com.purebrowser.debug.test/com.purebrowser.validation.NativeFilterInstrumentation`。它在 app 进程内写入 20,000 书签（含嵌套目录）与 100,000 历史以及标签夹具（不经过 5,000/20,000 的 schema-1 上限），调用真实的 `collectMigration` / `EncryptedBackup.encode` / `decode` / `preview` / `apply`，校验恢复后计数、摘要及标签一致，每 50 ms 采样 app PSS 与 VmRSS 并写 JSON 结果；单次测量结果存放于仓库外或 `validation/results/backup-large/`。`LibrarySnapshotTest` 与 `SnapshotWriterTest` 覆盖流式快照校验、UTF-8 跨块转义和加密流式导出，`BackupInterruptionTest` 覆盖导出流中断后源数据保持完整。

`HistorySearchInstrumentation`（suite `history-search`）只可在允许清空全部浏览历史的专用测试环境运行。`seed` 先清空 `history` 表，再写入 100,000 条历史，记录中文／英文标题、URL 中段、无结果查询、联想 `suggestions()` 和快速改词的耗时，并校验非空性、最新匹配 ID 和零结果。分页另检查两页各 10 条、按访问时间降序且 ID 不重叠，大请求另核对返回条数等于 `SqlLike.MAX_RESULTS`。分页与上限检查不计时。联想夹具用 35 条主机前缀命中验证首轮 30 条已满时直接走快路径、不再做包含扫描，另用 2 条前缀加 3 条仅包含匹配的样本验证回退去重及顺序。无论成功或失败，`finally` 都会调用 `app.history.clearAll()` 清空全部历史，原有记录不会恢复。清理失败写入 `cleanupErrors` 并使 suite 失败，保留原功能异常。核心 JVM 单测入口另包括 `P1ImprovementsTest`、`PrivacyCleanupRecoveryTest`、`PrivacyModeRetryTest`、`PrivacyModeMultiProfileCleanupTest`、`WebsitePermissionsTest`、`MediaPlaybackTrackerTest`、`LargeTextEditFieldTest`、`DevToolsT9RegressionTest` 与 `SecureDnsSummaryTest`。
