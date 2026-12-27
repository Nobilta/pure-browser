#!/usr/bin/env bash
# Create one GitHub draft for an ordinary release, carrying the frozen v0.27.0 update.json.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
release_python="${PYTHON:-python3}"
release_gh="${GH:-gh}"
# Native Windows commands print CRLF; command substitution keeps the trailing CR unless stripped.
export PYTHONUTF8=1
export PYTHONIOENCODING=utf-8
repo=Nobilta/pure-browser
if [[ ${1:-} == -* || $# != 2 ]]; then
    echo 'Usage: publish.sh <signed-release.apk> <notes.txt>' >&2
    exit 1
fi
apk=$1
git diff --quiet
git diff --cached --quiet
[[ -z "$(git ls-files --others --exclude-standard)" ]] || { echo "Commit the source before drafting a release" >&2; exit 1; }
commit="$(git rev-parse HEAD | tr -d '\r')"
require_remote_main() {
    local remote
    remote="$("$release_gh" api "repos/$repo/commits/main" --jq .sha | tr -d '\r')"
    [[ "$remote" == "$commit" ]] || { echo "Push the validated commit to remote main first" >&2; exit 1; }
}
require_remote_main
"$release_python" release/prepare.py --apk "$apk" --release-notes "$2"
tag="$("$release_python" -c 'import json; print(json.load(open("outputs/release/package-info.json", encoding="utf-8"))["tag"])' | tr -d '\r')"
body=outputs/release/release-notes.md
canonical="$(mktemp -d)"
trap 'rm -rf "$canonical"' EXIT
# Copy the bytes actually published with the frozen v0.27.0 bridge, even many releases later.
unpublished="$("$release_gh" release view v0.27.0 --repo "$repo" --json isDraft,isPrerelease --jq '.isDraft or .isPrerelease' | tr -d '\r')"
[[ "$unpublished" == false ]] || {
    echo 'Publish the stable v0.27.0 bridge first' >&2; exit 1;
}
"$release_gh" release download v0.27.0 --repo "$repo" --dir "$canonical" --pattern update.json --pattern MIGRATION-SHA256SUMS
"$release_python" release/bridge.py --verify-frozen "$canonical"
assets=("$apk" outputs/release/SHA256SUMS "$canonical/update.json")
"$release_python" release/gate.py --repo "$repo" --commit "$commit" --apk "$apk"
require_remote_main
"$release_gh" release create "$tag" "${assets[@]}" --repo "$repo" --target "$commit" \
    --title "Pure Browser $tag" --notes-file "$body" --draft
