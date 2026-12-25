# 发布指南

发布由维护者在本机签名。GitHub 保留源码及正式发行版；Gitee 仅用于旧包迁移入口，CNB 用于国内发行附件。客户端先检查 CNB 公开清单，失败或清单没有新版时继续检查 GitHub；仓库初始化和首个清单发布前会自动走后备来源。
开发环境见[构建指南](building.md#环境与版本来源)，设备回归见[测试指南](testing.md)。

## CI 与本地分工

[CI](../.github/workflows/ci.yml) 在 `main` 推送、PR 和手动触发时执行快速检查、lint、clippy、
未签名 Release 构建及 DEX / Rust JNI 库检查。
三个宿主都执行快速检查。Windows 验证 ARM64 Debug 包，Linux 验证 x86_64 Debug 包和 ARM64 Release 包，macOS 当前只运行快速检查。报告和未签名 APK 附件保留 14 天，执行日志见对应 Actions 运行。

Linux 对普通版、接收版和过渡版分别执行 `:app:assembleRelease` 和 `:app:lintRelease`。CI 将 `-Ppure.migrationReceiver=true` 构建的未签名接收版单独暂存为 `new-browser.apk`，通过 `-Ppure.migrationApk` 传给过渡版，再逐字节比对 `assets/new-browser.apk` 与接收版。

[verify_entry](../release/bridge.py) 核对三个包的包名、版本和清单。普通版版本取自 `app/build.gradle.kts` 的 `newVersionName` 和 `newVersionCode`，接收版固定为 0.99.0（115），过渡版固定为 0.27.0（115）。只有接收版和过渡版声明 `PackageMigrationActivity` 和 `com.purebrowser.permission.MIGRATE`。Linux CI 对正式版、接收版和过渡版逐一执行 `verify_entry`、`require_source` 与 `verify_apk_libraries`，对照当前提交的构建输入摘要，检查 DEX、16 KiB ELF 对齐及原生库，并逐字节比较三包的 `lib/arm64-v8a/libbrowser_native.so`。
`require_source` 同时核对最终 APK 的全部 `assets/` 条目：除来源资产外，公共生成例外只有 `build-source.json`、AGP 的 `dexopt/baseline.prof` 与 `dexopt/baseline.profm`，仅过渡包另含 `new-browser.apk`。复制资产和计算工作区源码摘要时都需要有效的 Git 工作区。若 `git check-ignore` 返回 0（有匹配）或 1（无匹配）以外的状态，或 `app/src/main/assets` 下有被忽略的未跟踪文件，构建会中止。

本地 `./build-and-test.sh --release` 运行普通版 `:app:lintDebug` 和 `:app:lintRelease`，`release/bridge.py` 对接收版和过渡版运行 `:app:lintRelease` 并核验三包签名。正式签名和设备回归在本地完成。CI 不持有签名密钥，也不自动发布正式版本。
快速检查包含发布工具的 Python 单元测试；推送标签不会触发当前 CI，也不会自动生成 Release。
本地维护分支为 `master`，远程发布分支和 CI 监听分支为 `main`。
发布说明随发行流程维护：先在 Git 外准备公开变化正文，由 `release/prepare.py` 添加 APK 版本标题并生成附件，发布成功后归入[更新日志](changelog.md)。这样日志对应已经可下载的正式版本。
实际验证结果保留在生成报告与日志中，交付时说明设备、覆盖范围和未通过项；证据要求见[测试指南](testing.md#证据失败与性能)。
历史版本从 [GitHub Releases](https://github.com/Nobilta/pure-browser/releases)查阅。

## 配置签名

在根目录创建 `keystore.properties`，填写已有正式密钥的信息：

```properties
storeFile=/absolute/path/to/release.jks
storePassword=填写密钥库密码
keyAlias=填写别名
keyPassword=填写私钥密码
```

密钥和配置不提交 Git，也不上传 CI。当前更新流程要求包名与签名一致，不支持密钥轮换。
自己的测试密钥用于独立测试安装，不能覆盖官方版本。

## 平台职责与切换准备

| 平台 | 保留内容 | 配置与操作 |
| --- | --- | --- |
| GitHub `Nobilta/pure-browser` | 唯一源码仓库、Issue、PR、CI、普通版与固定过渡版 Release | 继续使用 `main`；本地签名后上传 APK 与 `SHA256SUMS`，普通版附带原样的过渡版 `update.json` |
| 原 Gitee `Nobilta/pure-browser` | 固定 `v0.27.0` 过渡 Release 与迁移说明 | 保持原地址和公开访问，旧客户端写死此入口；过渡版发布并验证后停止源码同步，清理旧发行版和多余标签 |
| CNB `pure-browser/pure-browser-release` | README、发行标签、普通 APK、校验文件和固定更新清单 | 公开发行仓库，只分发附件；不镜像 GitHub 源码，不用 Git/LFS 保存 APK |

0.27.0 与 1.0.0 已经公开发布。旧版更新器继续使用 Gitee 的固定 0.27.0 入口，新版更新检查使用 CNB 清单并以后备 GitHub Release 提供正式包。先保留 Gitee 仓库和固定地址，不能删除原仓库或改变其地址，因为删除仓库也会丢失依附于它的 Release。

### 配置 CNB 发行仓库

仓库地址固定为 [pure-browser/pure-browser-release](https://cnb.cool/pure-browser/pure-browser-release)。

1. 保持仓库公开；空仓库先用 README 初始化分支。README 说明仅分发安装包，链接 GitHub 源码、Issue 和备用下载。准备工具会生成可直接使用的中英说明；不要执行 `git push --mirror`。
2. 网页发布只需具有仓库 Release 管理权限。脚本鉴权需要限定到该发行仓库的 `repo-release:rw`；只有通过 Git 初始化 README 或标签时才需要 `repo-code:rw`。API 查询仓库基本信息另需 `repo-basic-info:r`。不上传签名密钥，也不把令牌放入 APK、命令参数、源码或生成材料。
3. 版本 Release 上传与 GitHub **字节一致**的 APK 和 `SHA256SUMS`，正文使用相同的 `release-notes.md`。选择永久保留，上传后核对 API 的 `expired_at` 为空；同版本附件不覆盖。
4. 使用独立标签 `update-channel` 保存 `latest.json`，保持它为预发布、非 latest。先完成具体版本附件并验证匿名下载，再覆盖固定清单。CNB OpenAPI 支持同名附件覆盖，但不将其视为跨附件事务；清单更新失败时保留旧版本入口并重试检查。

固定清单地址为 `https://cnb.cool/pure-browser/pure-browser-release/-/releases/download/update-channel/latest.json`。
具体版本附件位于 `/-/releases/download/v版本号/PureBrowser-v版本号-release.apk`。
清单由签名 APK 提取的版本、包名、最低系统版本、ABI、长度和 SHA-256 生成；下载 URL 由客户端固定仓库、合法版本与文件名构造，不接受清单指定任意域名。

普通版的公开正文放在 Git 忽略的 `outputs/release/changes.txt`，版本标题由 `release/prepare.py` 的 `compose_notes` 添加。`./build-and-test.sh --release` 最后调用 `prepare.py` 时没有传入正文，生成的 `release-notes.md` 只有标题。完成候选包构建后，用下列本地命令写入已核对的正文并检查附件。每次替换 APK 或修改正文后重新准备。

```bash
python3 release/cnb.py prepare --apk PureBrowser-v1.0.0-release.apk --release-notes outputs/release/changes.txt
python3 release/prepare.py --apk PureBrowser-v1.0.0-release.apk --verify-prepared
```

`--verify-prepared` 校验正式包和配套元数据。另对照 `release-notes.md`、`cnb/latest.json` 和 `cnb/upload-plan.json` 的正文及附件信息。首次迁移的三包与冻结材料检查见[发布步骤](#发布步骤)。

以下命令访问 CNB，仅查询发布条件。

```bash
python3 release/cnb.py check
# 未传 --token-prompt 时会读取环境变量 CNB_TOKEN；传入 --token-prompt 时隐藏输入优先
python3 release/cnb.py check --token-prompt
```

生成文件在 `outputs/release/cnb/`：`README.md`、`latest.json` 和 `upload-plan.json`。
计划列出草稿字段、附件摘要、上传 API 和严格顺序；工具本身没有远端写操作。
令牌自省确认 scope 与资源范围；具备 `repo-basic-info:r` 时另外查询仓库角色、公开状态与冻结状态，具备 `group-resource:r` 时查询组织当月对象存储额度及用量（包含 Release 附件）。缺少查询权限时明确记录未检查，不要求发行令牌为查询额度而扩大权限，可由组织负责人在网页核对。上述只读检查不预留空间，真实上传仍以发布时服务端结果为准。
公开附件与 OpenAPI 鉴权不同：客户端不调用需要令牌的 latest API。
API 上传需依次获取预签名 URL、PUT 文件、调用返回的确认地址；预签名上传不附加 API Bearer 令牌。
详见 [CNB OpenAPI](https://docs.cnb.cool/zh/develops/openapi.html) 和[公开仓库权限](https://docs.cnb.cool/zh/guide/role-permissions.html)。

### 国内与海外更新验收

`update/UpdateRepository.kt` 的 `UpdateRepository.check` 对各来源分别计时。CNB 镜像最多等待 6 秒（`MIRROR_TIMEOUT_MS`），GitHub 最多等待 20 秒（`GITHUB_TIMEOUT_MS`）。用户取消会中止请求。
CNB 超时、限流、404、非法清单、设备不兼容或没有新版时核对 GitHub，避免滞后清单隐藏已发布更新。
下载网络失败可切到另一来源的同版同摘要附件，从头写入；本地文件错误、取消、摘要或签名错误不换源。
下载后继续验证包名、版本、签名与 ABI，CNB 清单还核对实际 versionCode。

发布后在未登录的国内与海外网络分别执行以下命令，验证固定清单和具体版本 APK、校验文件全部匹配；应用内同时验证更新、取消和覆盖安装。

```bash
python3 release/cnb.py verify-public
```

关于页与更新对话框都提供 CNB、GitHub 下载入口。单一机器或第三方仓库附件的可访问结果不能替代目标仓库、两地网络的真实验收。

### Gitee 源码清理边界

保留原公开仓库及 `v0.27.0` 标签、过渡 APK、`update.json`、`MIGRATION-SHA256SUMS`。默认分支可改成只含迁移说明的页面，并停止 GitHub → Gitee 源码同步。
普通删除源码文件仅改变当前目录，历史提交、旧标签及 Release 自动生成的源码归档仍可能包含源码。若要求历史源码也不再公开，需要另外准备说明专用的提交历史和标签，再核对平台的 Release/标签关联；清理前后都必须验证旧客户端的 latest API、固定标签及附件地址。不要把删除文件当成已经清除全部历史，也不要删除整个仓库来实现“仅留 Release”。

## 更新来源与附件

| 用户及来源 | 读取的内容 |
| --- | --- |
| 旧包名，原 Gitee 仓库 | 最新稳定版永久固定为 `v0.27.0`；标签与 `update.json` 版本一致 |
| 旧包名，原 GitHub 仓库 | 每个新版 Release 附带原样的过渡版 `update.json`，指向固定 `v0.27.0` 下载 |
| 新包名，CNB 优先 | 公开固定 `latest.json` 与具体版本 APK |
| 新包名，GitHub 后备 | 最新稳定 Release、该版本 APK 和 `SHA256SUMS` |

## 发布步骤

**首发三包校验。** [verify_packages](../release/bridge.py) 只接受普通版 `com.purebrowser 1.0.0/116`、接收版 `com.purebrowser 0.99.0/115`、过渡版 `com.mybrowser 0.27.0/115`。三包的构建来源、签名和 ARM64 原生库须一致。后续单独更新普通版时，使用 `release/prepare.py` 校验当期版本，旧更新入口沿用 `release/bridge.py --verify-frozen` 校验冻结材料。

**首发构建。** 过渡版内置 `receiverVersionName` 0.99.0（`receiverVersionCode` 115），接收版不单独发布。独立 1.0.0 不含接收入口或启动探测。首发前按[包名迁移](testing.md#包名迁移)验证从接收版覆盖升级、先装正式版后手动恢复和全新安装。

1. 在 `app/build.gradle.kts` 更新 `newVersionName` 和 `newVersionCode`。普通版本使用二段或三段数字，两个版本值均须递增。首次分别为过渡版 0.27.0（115）、新版 1.0.0（116）。
2. 运行 `./build-and-test.sh --release` 构建签名普通包并做相关设备回归。仅在准备首次过渡版时，继续运行 `python3 release/bridge.py --apk PureBrowser-v1.0.0-release.apk`。它比较签名和内置 APK 的全部字节，并在 `outputs/release/legacy/` 生成旧版清单和专用的迁移说明。按[配置 CNB 发行仓库](#配置-cnb-发行仓库)准备正式版正文与附件。首发时再运行 `python3 release/bridge.py --verify-frozen outputs/release/legacy --bridge PureBrowser-v0.27.0-migration.apk`，核验旧版清单与过渡版的摘要和长度。该命令不检查内嵌接收版与正式版的构建来源。
3. 从本地 `master` 提交并推送到远程 `main`，等待该提交通过 CI。用 `gh auth login` 或环境变量 `GH_TOKEN` 完成 GitHub CLI 认证。草稿脚本需要读取提交、CI 记录和已发布附件，并能创建 Release。脚本要求工作区已提交、源码 HEAD 等于远程 main、最新 main CI 成功，并核对 APK 版本递增和签名一致。APK 内签名保护的 `build-source.json` 保存构建输入摘要，门禁会对比选定提交，防止同版本旧包借用新提交的 CI 结果。文档变化不影响摘要，应用源码、资源、依赖锁与构建脚本变化必须重新构建。
4. 首次发布先创建 GitHub **过渡版草稿**。

   ```bash
   bash release/publish.sh --bridge PureBrowser-v1.0.0-release.apk
   ```

   核对附件和说明，在 GitHub 将 `v0.27.0` 发布为稳定版并永久保留。同步环境中的 `gh` 也需认证并能读取 GitHub Release 和附件。另设置具有 `projects` 权限的 `GITEE_TOKEN`，将这一版同步到原 Gitee 仓库，保持它为该仓库最新的稳定版。

   ```bash
   bash release/sync-gitee.sh --bridge
   ```

   同步脚本要求 GitHub 的 `isDraft` 和 `isPrerelease` 均为 `false`，直接下载该标签的 `PureBrowser-v0.27.0-migration.apk`、`update.json` 和 `MIGRATION-SHA256SUMS`。`bridge.py --verify-frozen` 校验清单、校验文件和 APK 的实际长度与 SHA-256。新建 Gitee Release 时正文取自清单的 `releaseNotes`。已有 Release 会在任何附件上传前核对 `tag_name` 为 `v0.27.0` 且 `prerelease` 为 `false`，冲突即停止，不修改远端。重复同步时只补传缺失的附件，同名附件下载后逐字节比较，内容不同即停止。

5. 复核本地准备时使用的 `outputs/release/changes.txt`，然后创建 **普通版草稿**。首发正文说明迁移完成后还需将内置接收版 `0.99.0` 更新至正式版 `1.0.0`。首次将下面的版本号替换为 1.0.0，以后每次用当次版本。

   ```bash
   bash release/publish.sh PureBrowser-v版本号-release.apk outputs/release/changes.txt
   ```

   普通版草稿包含当次 APK、`SHA256SUMS` 和固定过渡版的原始 `update.json`。GitHub 的普通版正文来自当次公开变化。过渡版正文和旧客户端内的提示只说明迁移。核对目标提交、标签、正文和附件，然后在 GitHub 点击 **Publish release** 并设为 **latest**。
6. 按 `release/cnb.py prepare` 生成的上传计划，在 CNB 创建具体版本草稿并上传同一普通 APK、校验文件和说明；公开版本、匿名附件验证成功后，最后更新固定版本清单。当前不要把普通新版上传原 Gitee，保持其最新稳定版为过渡版。

发布脚本支持 `PYTHON` 和 `GH` 指定可执行文件。Gitee 只在首发迁移时使用 `sync-gitee.sh --bridge`；脚本拒绝普通版的 Gitee 同步。首发以后的普通发布复用 GitHub 上已经公开的过渡清单，无需构建过渡包。

## 发布后

确认正式 Release 已公开后，把实际发布的正文写入 [更新日志](changelog.md)，标题为 `## 版本号 - 发布日期`。
该文档更新单独提交，已发布 APK 和标签保持原样；临时说明随对应生成附件管理。

用同签名的较旧测试包检查真实下载、来源授权、覆盖安装和数据保留。
验收覆盖实际安装完成和原有数据保留；仅观察到提示或安装器时，按实际完成环节报告范围。临时包仅用于本地验证。

安装包、更新附件和原始日志留在 Git 外。本地只保留最新新版与过渡版交付 APK 和必要验证记录。
