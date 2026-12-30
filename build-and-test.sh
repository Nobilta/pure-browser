#!/usr/bin/env bash
# Reproducible local validation and Release build for Pure 浏览器.
#
# The script is intentionally rooted at its own directory. It does not edit a shell
# profile or ~/.cargo/config.toml; the Gradle/Rust build resolves the local NDK itself.

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

build_mode="${1:---quick}"
case "$build_mode" in
    --quick|--release) ;;
    --help|-h)
        echo "Usage: ./build-and-test.sh [--quick|--release]"
        echo "  --quick (default): localization, release tooling, Node, Rust and Android unit tests"
        echo "  --release: also run clippy, lint, signing checks and generate release assets"
        exit 0 ;;
    *) echo "Unknown build mode: $build_mode" >&2; exit 1 ;;
esac
[[ $# -le 1 ]] || { echo "Use one build mode" >&2; exit 1; }
BUILD_TASKS=(:app:testBrowserAssets :app:testDebugUnitTestFast)
if [[ "$build_mode" == "--release" ]]; then
    BUILD_TASKS+=(:app:lintRelease :app:optimizeReleaseApk)
elif [[ "${INSTALL:-0}" == "1" ]]; then
    echo "INSTALL=1 requires --release" >&2
    exit 1
fi

require_command() {
    if ! command -v "$1" >/dev/null 2>&1; then
        echo "缺少必需工具：$1" >&2
        exit 1
    fi
}

# Windows installs the interpreter as python or through the py launcher; POSIX hosts use python3.
PYTHON="${PYTHON:-}"
if [[ -z "$PYTHON" ]]; then
    for candidate in python3 python; do
        if command -v "$candidate" >/dev/null 2>&1; then
            PYTHON="$candidate"
            break
        fi
    done
fi
if [[ -z "$PYTHON" ]]; then
    echo "缺少必需工具：python3" >&2
    exit 1
fi
export PYTHON
# Native Windows process lookup can resolve System32's WSL launcher before Git Bash.
if [[ -z "${PURE_BASH:-}" ]] && command -v cygpath >/dev/null; then
    PURE_BASH="$(cygpath -m /usr/bin/bash.exe)"
    export PURE_BASH
fi
# The validation harness reads and writes UTF-8 artifacts (device dumps, JSON with Chinese
# labels). Without this, Windows falls back to a legacy code page and can fail to encode them.
export PYTHONUTF8=1
export PYTHONIOENCODING=utf-8

require_command java
require_command cargo
require_command rustup
require_command node
require_command npm

echo "检查中英文提示资源..."
"$PYTHON" validation/check-localization.py

java_version="$(java -version 2>&1 | sed -n '1s/.*version \"\([^\"]*\)\".*/\1/p' | tr -d '\r')"
echo "Java: ${java_version:-unknown}"
echo "Rust: $(rustc --version)"

if [[ "$build_mode" == "--release" ]]; then
    ndk_path="$(bash "$SCRIPT_DIR/rust/resolve-android-ndk.sh" "$SCRIPT_DIR" | tr -d '\r')"
    export ANDROID_NDK_HOME="$ndk_path"
    echo "NDK: $ANDROID_NDK_HOME"

    if [[ "${SKIP_RUST_TARGET_CHECK:-0}" != "1" ]] && ! rustup target list --installed | tr -d '\r' | grep -qx 'aarch64-linux-android'; then
        rustup target add aarch64-linux-android
    fi
fi

# Run independent Python host suites and Rust checks concurrently while keeping ordered logs.
# POSIX shells ignore SIGINT in background jobs. Group the slower independent fixtures
# there and keep the runner's interrupt tests (and unclassified modules) in the foreground.
tools_background=()
tools_foreground=()
for path in validation/tools/test_*.py; do
    module="${path##*/}"
    case "$module" in
        test_avd_and_server.py|test_settings_media_regressions.py|test_validation_tools.py)
            tools_background+=("$module") ;;
        *) tools_foreground+=("$module") ;;
    esac
done
tmp_logs="$(mktemp -d "${TMPDIR:-/tmp}/pure-check-XXXXXX")"
pid_release=""
pid_rust=""
pid_tools_background=""
kill_tree() {
    local target="$1"
    local child
    for child in $(ps -o pid= -o ppid= 2>/dev/null | awk -v p="$target" '$2 == p { print $1 }'); do
        kill_tree "$child"
    done
    if command -v taskkill >/dev/null 2>&1 && [[ -r "/proc/$target/winpid" ]]; then
        local winpid
        winpid="$(tr -d '\r\n' < "/proc/$target/winpid" 2>/dev/null || true)"
        [[ -n "$winpid" ]] && taskkill //PID "$winpid" //T //F >/dev/null 2>&1 || true
    fi
    kill "$target" 2>/dev/null || true
}
cleanup_parallel() {
    for pid in "$pid_release" "$pid_rust" "$pid_tools_background"; do
        if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
            kill_tree "$pid"
            wait "$pid" 2>/dev/null || true
        fi
    done
    rm -rf "$tmp_logs" 2>/dev/null || true
}
trap cleanup_parallel EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

echo "并行运行 Python 宿主测试与 Rust 格式/测试/clippy..."
("$PYTHON" -m unittest discover -s release -p 'test_*.py' >"$tmp_logs/release.log" 2>&1) & pid_release=$!
(
    cd "$SCRIPT_DIR/validation/tools" && "$PYTHON" -m unittest "${tools_background[@]}"
) >"$tmp_logs/tools-background.log" 2>&1 & pid_tools_background=$!
(
    (cd "$SCRIPT_DIR/rust" && cargo fmt --all -- --check) &&
    cargo test --locked --manifest-path "$SCRIPT_DIR/rust/Cargo.toml" --all &&
    if [[ "$build_mode" == "--release" ]]; then
        cargo clippy --locked --manifest-path "$SCRIPT_DIR/rust/Cargo.toml" --workspace --all-targets -- -D warnings
    fi
) >"$tmp_logs/rust.log" 2>&1 & pid_rust=$!

failed=0
echo "--- scripts tests ---"
"$PYTHON" -m unittest discover -s scripts -p 'test_*.py' || { failed=1; echo "FAIL: scripts tests" >&2; }
echo "--- validation/tools tests ---"
(
    cd "$SCRIPT_DIR/validation/tools" && "$PYTHON" -m unittest "${tools_foreground[@]}"
) || { failed=1; echo "FAIL: validation/tools tests" >&2; }

wait "$pid_tools_background" || { failed=1; echo "FAIL: validation/tools (background)" >&2; }
pid_tools_background=""
wait "$pid_release" || { failed=1; echo "FAIL: release tests" >&2; }
pid_release=""
wait "$pid_rust" || { failed=1; echo "FAIL: rust checks" >&2; }
pid_rust=""

echo "--- validation/tools (background) ---"
cat "$tmp_logs/tools-background.log"
echo "--- release tests ---"
cat "$tmp_logs/release.log"
echo "--- rust checks ---"
cat "$tmp_logs/rust.log"
[[ "$failed" -eq 0 ]] || exit 1

echo "运行 Android 检查（${build_mode}）..."
gradle_extra=()
if [[ -n "${GRADLE_ARGS:-}" ]]; then
    read -r -a gradle_extra <<< "$GRADLE_ARGS"
fi
if [[ "${#gradle_extra[@]}" -gt 0 ]]; then
    ./gradlew "${gradle_extra[@]}" "${BUILD_TASKS[@]}" --console=plain
else
    ./gradlew "${BUILD_TASKS[@]}" --console=plain
fi
if [[ "$build_mode" == "--quick" ]]; then
    echo "快速检查完成。交付前运行 ./build-and-test.sh --release。"
    exit 0
fi

apk="$SCRIPT_DIR/app/build/outputs/apk/optimized/release/app-release.apk"
if [[ ! -f "$apk" ]]; then
    echo "未找到构建产物：$apk" >&2
    exit 1
fi

version="$("$PYTHON" -c 'import json,sys; print(json.load(open(sys.argv[1], encoding="utf-8"))["elements"][0]["versionName"])' "$SCRIPT_DIR/app/build/outputs/apk/release/output-metadata.json" | tr -d '\r')"
delivery="$SCRIPT_DIR/PureBrowser-v${version}-release.apk"
# Verify the staged bytes once before replacing the last usable delivery.
"$PYTHON" release/prepare.py --apk "$apk" --deliver-to "$delivery"

if [[ "${INSTALL:-0}" == "1" ]]; then
    bash "$SCRIPT_DIR/scripts/install-apk.sh" "$delivery"
fi

echo "验证完成。设置 INSTALL=1 可在已连接设备上安装并启动。"
