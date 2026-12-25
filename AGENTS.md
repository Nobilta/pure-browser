# Project maintenance instructions

Read [the documentation index](docs/README.md) and follow the guides relevant to the task.
UI work follows [the design system](docs/design-system.md); session/storage work follows [the incognito contract](docs/incognito-policy.md).

- User instructions take precedence. Inspect Git status, preserve unrelated edits, and honor commit/push/publish limits.
- Unless the user explicitly prohibits it, use multiple sub-agents for independent review and implementation work.
  Assign clear ownership, verify findings before integrating fixes, and keep Gradle and each device's UI operations serial.
- Preserve product behavior: no fixed cap on resident background tabs. Incognito shares explicitly saved outputs/preferences,
  isolates session data, and preserves accepted downloads and their records after exit. Keep tests protecting these contracts.
- Follow [development principles](docs/testing.md#开发约定): reuse existing components and lifecycle owners,
  fix demonstrated failures and real external boundaries, and avoid speculative fallbacks, duplicate state or abstractions.
- Before building or testing, read [building](docs/building.md) and [testing](docs/testing.md).
  Run affected checks during iteration; once application changes stabilize, produce and verify the signed delivery APK.
  Documentation-only changes need content/link checks. Report actual coverage, failures and unverified environments.
- Keep Gradle serial per checkout. Use compatible, idle QA devices with matching APK ABI and `-no-window -no-audio`.
  Follow the build guide for reuse and cleanup, including failure/interruption: stop task-owned processes, delete task-created temporary AVDs,
  retain shared AVD definitions, clear task data, and preserve devices or processes still used by others.
- Follow [documentation ownership](docs/README.md#维护规则) and [script ownership](docs/testing.md#脚本归属与维护).
  Keep both READMEs in sync, retain meaningful regressions, and update callers/fixtures/source hashing when moving scripts.
  Keep generated evidence outside Git; do not add manual verification documents, session reports or old-plan copies.
- When explicitly asked to publish, follow [releasing](docs/releasing.md): local `master`, remote/CI `main`;
  add changelog entries only after official publication. Do not create backup/checkpoint branches or duplicate artifact backups.
- Never commit credentials, keystores, `local.properties`, generated output, APKs or test results.
  Keep only the current delivery APKs in the workspace — the signed release APK and, while the migration bridge is current, the bridge containing its dedicated receiver
  (both are named in [building](docs/building.md)) — and necessary validation records;
  remove superseded APKs, obsolete probes, unused fixtures and forwarding shells.
