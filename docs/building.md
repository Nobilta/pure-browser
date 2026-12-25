# macOS / Linux / Windows 构建与模拟器

所有命令从仓库根目录运行。Windows 使用 Git for Windows 自带的 **Git Bash**；本项目不要求 WSL。
运行检查见[测试指南](testing.md)，正式密钥与发布见[发布流程](releasing.md)。

## 环境与版本来源

| 工具 | 当前要求 | 维护来源 |
|---|---|---|
| JDK | 21 | [CI 配置](../.github/workflows/ci.yml) |
| Node.js / npm | Node 22 | CI 配置、[validation/package-lock.json](../validation/package-lock.json) |
| Python | 3.12（CI 的 `PYTHON_VERSION`） | CI 配置；主机验证依赖见 [`validation/requirements.txt`](../validation/requirements.txt)，截图配色脚本另需 Pillow |
| Rust | 1.98.0，rustfmt、clippy | CI 配置、[Cargo.lock](../rust/Cargo.lock) |
| Android SDK | Platform 37.1、Build Tools 37.0.0、Platform Tools、Command-line Tools；设备测试另需 Emulator | Platform 37.1：[版本目录](../gradle/libs.versions.toml) 的 `compileSdk`／`compileSdkMinor` 与 CI 配置的 `ANDROID_PLATFORM`；Build Tools 37.0.0：仅 CI 配置的 `BUILD_TOOLS` |
| Android NDK | 27.2.12479018 | CI 配置、[NDK 解析脚本](../rust/resolve-android-ndk.sh) |

`compileSdk`、`targetSdk` 和 `minSdk` 分别决定编译 API、平台兼容行为及最低安装版本，以版本目录为准；测试设备的 API 单独选择。
版本目录与 `app/build.gradle.kts` 都不设置 `buildToolsVersion`，仓库内只有 CI 的 `BUILD_TOOLS` 固定 Build Tools 37.0.0，本地构建使用的 Build Tools 版本没有在仓库内固定（已知例外）。
Gradle 与 Rust 锁文件、依赖校验文件固定构建依赖，Gradle 通过仓库的 `gradlew` 运行。
托管 CI 在 `ci.yml` 的 `Configure hosted build tools` 步骤生成 `central-mirror.gradle`，Gradle 与 Robolectric 通过 Google 托管的 Maven Central 镜像下载依赖。本地构建使用仓库默认地址。
更新 Gradle 依赖或插件版本后，需同步刷新锁文件与校验清单并重新跑自动化验证：

```bash
./gradlew dependencies --write-locks
./gradlew --write-verification-metadata sha256 help
```

Rust 公共后缀表快照位于 `rust/site_identity/data/rules.txt`（来源与版本见同目录 `NOTICE` 及 `rust/site_identity/Cargo.toml` 的 `psl` 开发依赖），对照测试位于 `rust/site_identity/src/suffix.rs` 的 `every_pinned_rule_and_its_neighbours_match_the_reference`（对固定规则及其相邻探测域名与参考实现比对）。
Gradle 自动按 `validation/package-lock.json` 安装脚本工具，并将可读 `app/src/main/assets` 生成到对应构建目录的 `generated/browserAssets`。生成目录不提交；直接 Gradle 构建同样需要 Node/npm。Rust 最终只打包 `libbrowser_native.so`，普通包与过渡包使用相同内容。

请在有效的 Git 工作区内构建。JDK、Node、Python、Rust、Git 和 adb 应在当前 shell 的 PATH 中可用。运行迁移和备份主机夹具前，先安装 `validation/requirements.txt` 中的 Python 依赖，例如 `python3 -m pip install -r validation/requirements.txt`。用 `java -version`、
`node --version`、`python3 --version`（Windows 用 `python --version`）、`rustc --version`、`git --version` 和 `adb version` 确认。
运行下文的模拟器和临时设备清理命令时，还需将 SDK 的 `emulator` 和 `cmdline-tools/<版本>/bin` 加入 PATH，用 `emulator -list-avds` 与 `avdmanager list avd` 检查。
macOS 的 `JAVA_HOME` 可指向本机 JDK 21；Windows 将它设置为本机 JDK 安装目录。

通过 Android Studio 管理 SDK，在根目录 `local.properties` 设置 `sdk.dir`，或使用 `ANDROID_HOME`。
`ANDROID_SDK_ROOT`、`ANDROID_HOME` 与 `sdk.dir` 若同时配置，应指向同一个 SDK；模拟器镜像也安装在这里。
Windows 推荐让 Android Studio 生成 Java properties 转义路径，或使用正斜杠，例如 `sdk.dir=C:/Android/Sdk`。
Windows 下 `build-and-test.sh` 将 `PURE_BASH` 默认设为当前 Git Bash 的 `/usr/bin/bash.exe` 的 Windows 路径，供 Python 测试和 Gradle 使用。可显式设置 `PURE_BASH`，仅覆盖 Gradle 时可用 `-Pmybrowser.bash=...`。
NDK 可用 `ANDROID_NDK_HOME` 或 `ANDROID_NDK_ROOT` 指定，否则 `rust/resolve-android-ndk.sh` 读取 `local.properties`、`ANDROID_SDK_ROOT`／`ANDROID_HOME`，并检查 Windows 的 `LOCALAPPDATA/Android/Sdk`、macOS 的 `$HOME/Library/Android/sdk`、Linux 的 `$HOME/Android/Sdk` 和 Homebrew 的 `/opt/homebrew/share/android-commandlinetools`，优先选上表固定的版本；该版本未安装时回退到已安装的最高版本并在标准错误提示此时构建可能与 CI 不同。显式指定且存在的 NDK 优先采用，其目录名不是上表固定版本时同样在标准错误提示，但不会中断构建。签名配置与本机路径均不提交。

## 宿主、设备和 APK 架构

| 环境 | 模拟器镜像 / APK ABI | Gradle 参数 |
|---|---|---|
| Apple Silicon Mac | `arm64-v8a` | 默认值，可显式 `-Pmybrowser.abi=arm64-v8a` |
| Intel Mac、常见 Intel/AMD Windows、x86_64 Linux | `x86_64` | `-Pmybrowser.abi=x86_64` |
| ARM64 Android 实体设备 / 正式交付 | `arm64-v8a` | 默认值 |

其他宿主可用 `python -c "import platform; print(platform.machine())"` 核对架构，再结合已安装模拟器能力选择镜像。
安装包 ABI 与模拟器一致才能正常安装；架构不匹配属于环境问题。

为对应的 APK 安装 Rust target（需要同时构建两种包时安装两项）：

```bash
rustup target add aarch64-linux-android x86_64-linux-android
```

## 编译与安装

修改期间按[测试指南](testing.md#按改动选择检查)运行相关检查，使用下面的 Debug 增量构建与覆盖安装。
完整检查与签名留到交付阶段；同一批修改的每次调试无需先运行 `--quick`，通常也无需 `clean`。

macOS：

```bash
./gradlew :app:assembleDebug --console=plain
# Intel Mac 的模拟器改用：
# ./gradlew -Pmybrowser.abi=x86_64 :app:assembleDebug --console=plain
adb -s emulator-5554 install -r app/build/outputs/apk/debug/app-debug.apk
adb -s emulator-5554 shell am start -W -n com.purebrowser.debug/com.purebrowser.MainActivity
```

Windows Git Bash（x86_64 模拟器）：

```bash
./gradlew -Pmybrowser.abi=x86_64 :app:assembleDebug --console=plain
adb -s emulator-5554 install -r app/build/outputs/apk/debug/app-debug.apk
adb -s emulator-5554 shell am start -W -n com.purebrowser.debug/com.purebrowser.MainActivity
```

APK 只保留应用支持的英文、简体中文和繁体中文资源，依赖库的其他翻译在打包时过滤；过滤订阅只预设地址，不打包离线规则。固定规则夹具位于 `validation/fixtures/filter-lists/`，只供宿主回归和独立 instrumentation APK 使用。
`rust/Cargo.toml` 的 `[profile.release]` 设置了 `strip = true`，Cargo 构建时已剥离符号。`rust/build.sh` 将生成的 `libbrowser_native.so` 复制到打包目录，再对副本执行目标 NDK 的 `llvm-strip --strip-unneeded`，保留 JNI 动态导出和运行段。

`generateReleaseIdentity` 为 Debug 和三种发行包生成 `assets/build-source.json`。其中 `sourceSha256` 由 `release/source.py` 的 `fingerprint` 计算，`abi` 来自 `mybrowser.abi`。设备验收另核对整包 SHA-256，相同源码的不同变体不能互换。

Debug 包名为 `com.purebrowser.debug`，可与正式版共存。`app/build.gradle.kts` 的 `migrationPermission` 在调试包中为 `com.purebrowser.debug.permission.MIGRATE`，过渡包和接收包使用 `com.purebrowser.permission.MIGRATE`。回归总控检查 `com.purebrowser`，需要已签名的 Release 测试包；
单独脚本的默认包名并不统一：部分脚本（如 `page-tools-regression.py`、`reader-screen-regression.py`）默认 `com.purebrowser.debug`，
其余默认 `com.purebrowser`，用 `--package` 或 `--debug` 切换前先读它的 `--help`。

应用标识和 Kotlin 命名空间均为 `com.purebrowser`；主源码、单测和设备测试位于各自的 `java/com/purebrowser/` 目录。
旧包 `com.mybrowser` 与新包独立安装，数据迁移见[备份与迁移](features.md#浏览器备份与迁移)。

正式交付在任一宿主都使用默认 ARM64：

```bash
./build-and-test.sh --release
# Windows Git Bash：PYTHON=python ./build-and-test.sh --release
```

需要向旧包用户提供迁移时，完成上述新版签名构建后运行：

```bash
python3 release/bridge.py --apk PureBrowser-v1.0.0-release.apk
```

首发使用同一份源码与签名构建三个版本。[迁移接收范围](features.md#浏览器备份与迁移)由 `app/build.gradle.kts` 的源集和清单控制。

| 版本 | 包名 | Gradle 参数与输出 |
|---|---|---|
| 正式版 `newVersionName` 1.0.0（`newVersionCode` 116） | `com.purebrowser` | 默认使用 `src/regular`，交付 `PureBrowser-v1.0.0-release.apk` |
| 接收版 `receiverVersionName` 0.99.0（`receiverVersionCode` 115） | `com.purebrowser` | `-Ppure.migrationReceiver=true`，输出到 `app/build/migrationReceiver`，仅内置 |
| 过渡版 0.27.0（`versionCode` 115） | `com.mybrowser` | `-Ppure.migrationApk` 指定接收版，输出到 `app/build/migrationBridge`，交付 `PureBrowser-v0.27.0-migration.apk` |

过渡版、接收版与 Debug 同时编译 `src/migration/java` 并合并[迁移清单](../app/src/migration/AndroidManifest.xml)。普通版只用主清单和 `src/regular/java` 的启动逻辑。脚本逐字节比对 `assets/new-browser.apk` 与签名接收版，核对三包的身份、入口、签名、源码摘要、对齐和 ARM64 JNI 库，生成旧更新入口清单。正式版没有 `PackageMigrationActivity` 和启动探测。

正式交付使用已有签名，unsigned APK 仅是中间构建产物。脚本包含完整自动检查、lint、
R8、签名和对齐验证，按源码版本生成根目录交付 APK 与 `outputs/release/` 元数据。
交付前通过 SDK 自带的 AAPT2 合并资源名称、去重相同资源值，再用 `zipalign -z` 无损重压缩并以同一密钥签名。应用资源使用数字 ID，资源 ID、三语配置和实际值保留。桌面网站快捷方式的默认图标 `mipmap/ic_launcher` 由 Android 按名称持久化，并在应用更新后重新解析，因此优化脚本通过 `no_collapse` 保留它的名称。只取 AAPT2 生成的资源表，保留原归档的条目顺序和压缩方式，避免连带改变其他文件；DEX、原生库及其他文件逐字节核对，另验证签名身份和 16 KiB 对齐。此步骤增加构建时间，不改变 UI、运行时代码或过滤规则。Debug 保留完整资源名称；以后若引入其他按应用资源名称查找或由系统持久化的资源，也需保留对应名称。
`assembleRelease` 保留常规构建产物；`:app:optimizeReleaseApk` 生成 `app/build/outputs/apk/optimized/release/app-release.apk`，正式交付入口自动调用它。
本地测试包使用相同构建入口，生成的说明只有版本标题；正式发布时补充公开变化正文，日志归档见[发布指南](releasing.md)。

x86_64 模拟器的 Release 测试包同样读取 `keystore.properties` 并绑定 `app/build.gradle.kts` 的 `release` signingConfig；仓库没有按 ABI 独立的 signingConfig。需要独立测试签名时，在专用测试环境提供测试签名材料，勿与正式交付密钥混用。构建方式为：

```bash
./gradlew -Pmybrowser.abi=x86_64 :app:assembleRelease --console=plain
adb -s emulator-5554 install -r app/build/outputs/apk/release/app-release.apk
```

此包仅用于宿主对应的测试，保留在构建输出目录；根目录交付物与发布准备脚本使用 ARM64。
这里安装的以及下方 `scripts/install-apk.sh` 示例使用的是 `assembleRelease` 产物 `app/build/outputs/apk/release/app-release.apk`；[测试指南](testing.md#设备回归流程)的设备回归安装并传入的是 `:app:optimizeReleaseApk` 生成的 `app/build/outputs/apk/optimized/release/app-release.apk`，总控核对设备上已安装包的 SHA-256 与 `--apk` 文件一致（`validation/run-regressions.py`），所以安装的文件要与传给总控的是同一个。
覆盖安装要求签名一致。签名冲突时先核对被测包与设备，保留用户真实安装和正式密钥，在专用测试环境解决冲突。

已有签名 APK 可用安装工具安装并启动；它不执行回归测试：

```bash
ANDROID_SERIAL=emulator-5554 bash scripts/install-apk.sh app/build/outputs/apk/release/app-release.apk
ANDROID_SERIAL=emulator-5554 bash scripts/diagnose-device.sh
# 构建后直接安装：ANDROID_SERIAL=emulator-5554 INSTALL=1 ./build-and-test.sh --release
```

两个工具都沿用 adb 的 `ANDROID_SERIAL` 选择设备；只有一个已连接设备时可省略。
诊断工具导出 Logcat 并搜索异常关键词，日志可能包含其他应用，需核对进程。诊断结果用于定位，回归验证由测试入口完成。
正式包的 R8 规则见 `app/proguard-rules.pro`。`-assumenosideeffects class android.util.Log` 将 `d`、`v`、`i`、`w`、`e` 标为无副作用，R8 可移除返回值未使用的调用。规则按被调用方法匹配，参与优化的应用和依赖库代码都在范围内。`println`、`isLoggable`、`getStackTraceString`、`wtf` 等入口不在这条规则中。`scripts/diagnose-device.sh` 搜索的 `FATAL EXCEPTION`、`UnsatisfiedLinkError`、`SIGSEGV` 来自系统与运行时输出。需要应用日志时使用 Debug 包。

## 无窗口模拟器

1. 先运行 `adb devices` 和 `emulator -list-avds`，优先复用配置匹配且未被其他任务占用的专用测试设备；同一设备一次只运行一套 UI 脚本。
2. 镜像选择 `google_apis`，完整测试需可 `adb root`，不要使用 Play Store 镜像。总控接受 API 30+，三语专项需 API 33+；最低支持版本/API 分支另按场景补测。
3. 日常验证默认复用一个专用 AVD，不按任务或日期重复创建。只有没有合适设备、需要不同 API／ABI 或并行隔离测试时才新建临时 AVD；记录本次创建的设备和启动的进程，结束后关闭并删除临时设备。`create` 不覆盖同名 AVD。

启动已有设备，示例名称替换为实际可复用的 AVD：

```bash
python3 validation/tools/manage-avd.py start PureBrowser_QA --serial emulator-5554
```

确需新建临时设备时：

```bash
python3 validation/tools/manage-avd.py image
python3 validation/tools/manage-avd.py create PureBrowser_QA_Temp
python3 validation/tools/manage-avd.py start PureBrowser_QA_Temp --serial emulator-5554
# Windows 把 python3 换成 python；可通过 create/image 的 --api 明确选择其他版本。
```

`--serial emulator-5554` 对应启动端口 `5554`，端口已被连接设备占用时拒绝启动。
启动入口固定传入 `-no-window -no-audio`，SDK 路径沿用构建配置。手动启动时也必须保持这两个参数，例如：

```bash
emulator -avd PureBrowser_QA -port 5554 -no-window -no-audio -no-snapshot-save
```

手动命令在独立终端运行。自动化启动时记录自己创建的进程，结束后只清理这些进程。
Windows 需先配置 Android Emulator 可用的硬件加速；用 `emulator -accel-check` 检查，失败时记录环境问题及因此未执行的设备验证。

安装后记录设备与 WebView 信息：

```bash
adb -s emulator-5554 shell getprop ro.product.cpu.abi
adb -s emulator-5554 shell getprop ro.build.version.sdk
adb -s emulator-5554 shell dumpsys webviewupdate
python3 validation/tools/setup-ui-probe.py emulator-5554
```

测试结束、失败或中断后，关闭本次启动且已无人使用的模拟器，释放内存：

```bash
adb -s emulator-5554 emu kill
```

如果它是本次新建的临时 AVD，确认进程退出后还必须删除设备及其磁盘数据，释放硬盘空间：

```bash
avdmanager delete avd --name PureBrowser_QA_Temp
```

QA 服务在所属终端用 Ctrl+C 停止；后台启动的服务按记录的 PID 停止。最后检查 `adb devices` 和任务服务进程。
同时检查 `emulator -list-avds`，确认临时 AVD 已删除。清理按本次记录的设备名称和 PID 定位，保留其他任务仍在使用的设备与进程；调试环境变量限定在当前命令或终端中。

长期复用的专用 AVD 保留配置，测试结束清除测试应用、文件和辅助进程。旧数据积累导致磁盘镜像膨胀时，
确认其中只有可丢弃的测试数据，再在停机状态下使用 `-wipe-data` 启动重置；它会删除设备内全部应用和设置。
AVD 数据与 SDK 系统镜像分别占用空间，删除 AVD 不会删除共享系统镜像。

### 后缀数据与依赖资产

`rust/site_identity/data/rules.txt` 固定为 psl 2.1.232 的完整 ICANN／PRIVATE 数据。构建脚本生成按反向标签查找的紧凑表，
更新数据时同步固定版本的测试依赖，并通过全部规则、通配和例外的等价测试。
OkHttp 的 `PublicSuffixDatabase.list` 不打包：`BrowserNetwork.cancellableClient`、`secureDnsClient()` 与 `RendererHttp.client` 都不配置 cookie jar，沿用 OkHttp 默认的 `CookieJar.NO_COOKIES`，DoH 同时解析公有与私有域名。
若将来启用 OkHttp CookieJar 或限制 DoH 公有／私有域名，必须恢复该依赖资产或同步替换其查询路径。
