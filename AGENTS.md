# Project maintenance instructions

Read [the documentation index](docs/README.md) and review the guides relevant to the task before implementation.
UI work references [the design system](docs/design-system.md); session/storage work references [the incognito contract](docs/incognito-policy.md).
Do not follow specs blindly: if a spec looks wrong or a change intentionally deviates from it, state the reason explicitly; get user confirmation before modifying specification docs when a doc itself is inaccurate.

- User instructions take precedence. Inspect Git status, preserve unrelated edits, leave changes uncommitted in the working tree by default, and never commit, push, or publish unless explicitly asked.
- When the active release has a handoff beside the checkout (`../pure-browser-<version>-handoff.md`), update that same file alongside subsequent changes with what changed, what was verified, and what remains open.
- Preserve product behavior: no fixed cap on resident background tabs. Incognito shares explicitly saved outputs/preferences,
  isolates session data, and preserves accepted downloads and their records after exit. Keep tests protecting these contracts.
- Follow [development principles](docs/testing.md#开发约定): reuse existing components and lifecycle owners,
  fix demonstrated failures and real external boundaries, search and verify uncertain external component or platform API behavior against official docs and source, and avoid speculative fallbacks, duplicate state or abstractions.
- Before building or testing, read [building](docs/building.md) and [testing](docs/testing.md).
  Run affected checks during iteration; once application changes stabilize, produce and verify the signed delivery APK.
  Documentation-only changes need content/link checks. Explicitly call out all UI and behavior changes in the final summary, and report actual coverage, failures and unverified environments.
- Keep Gradle serial per checkout. Use compatible, idle QA devices with matching APK ABI and `-no-window -no-audio`.
  Follow the build guide for reuse and cleanup, including failure/interruption: stop task-owned processes, delete task-created temporary AVDs,
  retain shared AVD definitions, clear task data, and preserve devices or processes still used by others.
- Follow [documentation ownership](docs/README.md#维护规则) and [script ownership](docs/testing.md#脚本归属与维护).
  Before editing `README*.md` or `docs/*.md`, read `docs/README.md#维护规则` (keep README user-facing and internal symbols in `docs/`, define same-scope facts once, use stable symbols, mark gaps as `已知例外`).
  Keep both READMEs in sync, retain meaningful regressions, and update callers/fixtures/source hashing when moving scripts.
  Keep generated evidence outside Git; do not add manual verification documents, session reports or old-plan copies.
- When explicitly asked to publish, follow [releasing](docs/releasing.md): local `master`, remote/CI `main`;
  add changelog entries only after official publication. Do not create backup/checkpoint branches or duplicate artifact backups.
- Never commit credentials, keystores, `local.properties`, generated output, APKs or test results.
  Keep only the current signed release APK and necessary validation records. The migration bridge is frozen
  (see [releasing](docs/releasing.md)). Remove superseded APKs, obsolete probes, unused fixtures and forwarding shells.
