# 发布指南

发布由维护者在本机签名。GitHub 保留源码及正式发行版；Gitee 仅用于旧包迁移入口，CNB 用于国内发行附件。客户端先检查 CNB 公开清单，失败或清单没有新版时继续检查 GitHub；仓库初始化和首个清单发布前会自动走后备来源。
开发环境见[构建指南](building.md#环境与版本来源)，设备回归见[测试指南](testing.md)。

## CI 与本地分工

[CI](../.github/workflows/ci.yml) 在 `pull_request` 时先通过 `detect` 作业判断改动范围，纯文档 PR 仅执行 `docs-only` 快速校验；在 `main` 推送与手动触发时跳过范围检测，始终在 `ubuntu-24.04` 上执行完整发布门禁（快速检查、统计 Worker 测试、x86_64 Debug/androidTest 包、lint、clippy、未签名 Release 构建及 DEX / Rust JNI 库与源码指纹校验），并由 `release/gate.py` 强制校验。[跨平台 CI](../.github/workflows/cross-platform.yml) 独立在 `macos-15`（Apple Silicon，仅跑快速检查并跳过 NDK 下载）和 `windows-latest`（快速检查与 ARM64 Debug 包）上运行，于 `main` 非纯文档推送、涉及构建/脚本/工具链的 PR 或手动触发时执行，不阻塞正式版发布。报告和未签名 APK 附件保留 14 天，执行日志见对应 Actions 运行。

0.27.0 过渡包与 0.99.0 接收包已完成发布并冻结于 `v0.27.0` 发行版，主分支不再构建过渡包或接收包。Linux CI 仅对当前正式版 `app-release-unsigned.apk` 执行 `verify_public_entry`、`require_source` 与 `verify_apk_libraries`，对照当前提交的构建输入摘要，检查包名版本、DEX、16 KiB ELF 对齐与 `lib/arm64-v8a/libbrowser_native.so`。`release/bridge.py` 仅保留 `--verify-frozen` 用于在普通正式版发布时核验从 `v0.27.0` 拉取的原样 `update.json`。
`require_source` 同时核对最终 APK 的全部 `assets/` 条目：除来源资产外，公共生成例外只有 `build-source.json`、AGP 的 `dexopt/baseline.prof` 与 `dexopt/baseline.profm`。复制资产和计算工作区源码摘要时都需要有效的 Git 工作区。若 `git check-ignore` 返回 0（有匹配）或 1（无匹配）以外的状态，或 `app/src/main/assets` 下有被忽略的未跟踪文件，构建会中止。

本地 `./build-and-test.sh --release` 运行 `:app:lintRelease` 与 `:app:optimizeReleaseApk`。`release/prepare.py --deliver-to` 在目标文件系统上校验临时副本的签名、对齐、源码、原生库、DEX、入口与版本，全部通过后原子替换交付 APK，并用这次结果生成本地附件。正式签名和设备回归在本地完成。CI 不持有签名密钥，也不自动发布正式版本。
快速检查包含发布工具的 Python 单元测试；推送标签不会触发当前 CI，也不会自动生成 Release。
本地维护分支为 `master`，远程发布分支和 CI 监听分支为 `main`。
发布说明随发行流程维护：先在 Git 外准备公开变化正文，由 `release/prepare.py` 添加 APK 版本标题并生成附件，发布成功后归入[更新日志](changelog.md)。这样日志对应已经可下载的正式版本。
实际验证结果保留在生成报告与日志中，交付时说明设备、覆盖范围和未通过项；证据要求见[测试指南](testing.md#证据失败与性能)。
历史版本从 [GitHub Releases](https://github.com/Nobilta/pure-browser/releases)查阅。

## 统计服务部署

[统计 Worker](../cloudflare/telemetry) 与 APK 独立部署。协议字段变化先通过[本地验证](testing.md#匿名崩溃与版本统计)，再由服务维护者更新 Worker，核对后分发匹配的 APK。仅构建或测试 Android 应用无需 Cloudflare 凭据。

1. 在 `cloudflare/telemetry/` 使用 Wrangler 4。核对 [wrangler.toml](../cloudflare/telemetry/wrangler.toml) 的账号所辖域名、`DB` 绑定、D1 名称及 ID。独立部署需换成自己的数据库与域名，并同步 `TelemetryManager.DEFAULT_ENDPOINT` 和三语 `telemetry_details_body`。先用 `wrangler d1 execute DB --local --file=schema.sql`、`wrangler d1 migrations apply DB --local` 与 `wrangler deploy --dry-run` 在本地检查。
2. 首次部署由维护者创建 D1 并填写绑定。新库与旧库均在部署 Worker **之前**执行 `wrangler d1 execute DB --remote --file=schema.sql`，初始化 `telemetry_row_counts` 与触发器。确认 `daily`、`crash` 两行分别对应 `daily_stats` 和 `crash_groups` 的实际行数。缺少整个计数表时新版 Worker 无法写入。`schema.sql` 可重复执行，不改变已有主键。
3. 执行 `wrangler deploy` 部署可同时处理两种主键的 Worker。首次配置或轮换管理凭据时运行 `wrangler secret put ADMIN_TOKEN` 并在提示处输入。该操作会立即发布新版本。凭据不写入配置、仓库、命令参数或 APK。未设置凭据时汇总接口拒绝访问。
4. 已有旧主键的数据库须等旧 Worker 停止处理请求，用 `wrangler d1 migrations list DB --remote` 核对待执行的迁移，再用 `wrangler d1 migrations apply DB --remote` 应用 [0001_version_identity.sql](../cloudflare/telemetry/migrations/0001_version_identity.sql)。该迁移保留数据并重建主键、索引与触发器，版本名加入统计桶和异常组主键。旧库在迁移前对同码异名冲突返回 503。迁移完成后使用显式旧主键的 Worker 无法再写入，回退时须保留新版兼容写法。新库由 `schema.sql` 直接建立新版主键，无需为本次升级重建表。
5. 核对目标域名的 `/health`，确认未认证的 `/admin/api/summary` 返回 401，再从 `/admin` 登录，检查汇总查询和 UTC 定时清理配置。用匹配候选包协议的测试数据各写入一次 `/v1/ping` 和 `/v1/crash`，核对 D1 增量，再清理本次测试数据。健康检查本身不访问数据库。旧文本协议请求会被拒绝，旧文本样本不展示。核查存量样本并按保留要求清理，勿把请求原文、IP 或管理凭据写入日志。

命令参数参见 [D1 CLI](https://developers.cloudflare.com/d1/cli-commands/)、[Wrangler 部署命令](https://developers.cloudflare.com/workers/wrangler/commands/workers/)与 [Workers Secrets](https://developers.cloudflare.com/workers/configuration/secrets/)。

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
python3 release/cnb.py prepare --apk PureBrowser-v<版本>-release.apk --release-notes outputs/release/changes.txt
python3 release/prepare.py --apk PureBrowser-v<版本>-release.apk --verify-prepared
```

`--verify-prepared` 校验正式包和配套元数据。另对照 `release-notes.md`、`cnb/latest.json` 和 `cnb/upload-plan.json` 的正文及附件信息。历史迁移与冻结清单核验见[发布步骤](#发布步骤)。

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

### IzzyOnDroid / F-Droid 元数据准备

`app/build.gradle.kts` 的 `android.dependenciesInfo` 将 `includeInApk` 与 `includeInBundle` 设为 `false`，直接分发的 APK 不携带 Play 加密依赖清单块。

Fastlane 商店元数据位于 `fastlane/metadata/android/` 的 `en-US/` 与 `zh-CN/`：`title.txt`、`short_description.txt`、`full_description.txt`、`changelogs/<newVersionCode>.txt`（当前版本对应 `118.txt`）、`images/icon.png`（432×432 PNG，按自适应图标前景／背景 VectorDrawable 图层离线绘制）与 `images/phoneScreenshots/`（复用 `docs/screenshots/en/` 与 `docs/screenshots/zh/` 的 8 张 PNG）。后续每次发版同步更新 `<newVersionCode>.txt` 变更说明与界面大改后的截图；该目录不随 Release 自动化脚本上传 GitHub，由 IzzyOnDroid 直接索引仓库或上架人员同步读取。`QUERY_ALL_PACKAGES` 权限在本仓库清单注释中有明确用途说明，上架该渠道时需按其审核要求单独核对政策。

## 发布步骤

### 常规普通版发布

0.27.0 过渡版与 1.0.0 首发均已公开；后续日常发版只需构建与发布普通版，并复用 GitHub 上已公开的 `v0.27.0` 冻结过渡清单：

1. 在 `app/build.gradle.kts` 递增 `newVersionName`（二段或三段数字）和 `newVersionCode`。
2. 运行 `./build-and-test.sh --release` 构建签名普通包并完成受影响设备回归，按[配置 CNB 发行仓库](#配置-cnb-发行仓库)写入 `outputs/release/changes.txt` 并执行 `release/cnb.py prepare` 与 `release/prepare.py --verify-prepared`。
3. 从本地 `master` 提交并推送到远程 `main`，等待该提交通过 CI。用 `gh auth login` 或 `GH_TOKEN` 完成 GitHub CLI 认证；发布门禁要求工作区已提交、`HEAD` 等于远程 `main`、最新 `main` CI 成功，并核对 APK 内签名保护的 `build-source.json` 摘要、版本递增与签名一致（文档变化不影响摘要，应用源码、资源、依赖锁与构建脚本变化必须重新构建）。
4. 创建 GitHub **普通版草稿**：

   ```bash
   bash release/publish.sh PureBrowser-v<版本>-release.apk outputs/release/changes.txt
   ```

   脚本自动从 GitHub 已公开的 `v0.27.0` Release 下载冻结的 `update.json` 与 `MIGRATION-SHA256SUMS`，经 `release/bridge.py --verify-frozen` 核验后，在发布门禁通过后、创建草稿前再次核对远程 `main` 与本次提交。若分支已前进则停止，否则将当次 APK、`SHA256SUMS` 与原始过渡 `update.json` 一并加入草稿。核对目标提交、标签、正文和附件后，在 GitHub 点击 **Publish release** 并设为 **latest**。
5. 按 `release/cnb.py prepare` 生成的上传计划，在 CNB 创建具体版本草稿并上传同一普通 APK、校验文件和说明；验证匿名下载成功后，更新固定 `update-channel/latest.json`。不向原 Gitee 仓库上传普通新版，保持其最新稳定版永久为 `v0.27.0`。

### 已完成的 0.27.0 / 1.0.0 首发迁移归档

首发三包（普通版 `1.0.0/116`、内嵌接收版 `0.99.0/115`、过渡版 `0.27.0/115`，首发时由历史版 `release/bridge.py` 校验构建来源、签名和 ARM64 原生库一致）已完成公开发布。若需复核或补同步已冻结的 `v0.27.0` 材料：

先下载冻结清单和校验文件，在本地验证两者一致。

```bash
gh release download v0.27.0 --repo Nobilta/pure-browser --dir outputs/release/legacy --pattern update.json --pattern MIGRATION-SHA256SUMS
python3 release/bridge.py --verify-frozen outputs/release/legacy
```

如需额外核对历史 APK 的长度和摘要，使用同一发行版的原始文件。

```bash
gh release download v0.27.0 --repo Nobilta/pure-browser --dir outputs/release/legacy --pattern PureBrowser-v0.27.0-migration.apk
python3 release/bridge.py --verify-frozen outputs/release/legacy --bridge outputs/release/legacy/PureBrowser-v0.27.0-migration.apk
```

- 过渡版同步原 Gitee 仓库（仅限已公开且非草稿/非预发布的 `v0.27.0` 标签，需设置具备 `projects` 权限的 `GITEE_TOKEN`）：`bash release/sync-gitee.sh --bridge`（脚本拒绝普通版的 Gitee 同步，重复同步仅补传缺失附件并对同名附件逐字节核对）。

发布脚本支持 `PYTHON` 和 `GH` 指定可执行文件。

## 发布后

确认正式 Release 已公开后，把实际发布的正文写入 [更新日志](changelog.md)，标题为 `## 版本号 - 发布日期`。
该文档更新单独提交，已发布 APK 和标签保持原样；临时说明随对应生成附件管理。

用同签名的较旧测试包检查真实下载、来源授权、覆盖安装和数据保留。
验收覆盖实际安装完成和原有数据保留；仅观察到提示或安装器时，按实际完成环节报告范围。临时包仅用于本地验证。

安装包、更新附件和原始日志留在 Git 外。本地只保留当前签名正式版交付 APK 和必要验证记录。临时下载的历史过渡包在核验后移除。
