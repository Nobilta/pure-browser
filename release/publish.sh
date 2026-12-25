#!/usr/bin/env bash
# Create one GitHub draft for either the one-time bridge or an ordinary release.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
release_python="${PYTHON:-python3}"
release_gh="${GH:-gh}"
# Native Windows commands print CRLF; command substitution keeps the trailing CR unless stripped.
export PYTHONUTF8=1
export PYTHONIOENCODING=utf-8
repo=Nobilta/pure-browser
bridge=0
if [[ "${1:-}" == --bridge ]]; then
    bridge=1
    shift
fi
if [[ ${1:-} == -* || $bridge == 1 && $# != 1 || $bridge == 0 && $# != 2 ]]; then
    echo 'Usage: publish.sh --bridge <signed-1.0.0.apk> | publish.sh <signed-release.apk> <notes.txt>' >&2
    exit 1
fi
apk=$1
git diff --quiet
git diff --cached --quiet
[[ -z "$(git ls-files --others --exclude-standard)" ]] || { echo "Commit the source before drafting a release" >&2; exit 1; }
commit="$(git rev-parse HEAD | tr -d '\r')"
remote="$( "$release_gh" api "repos/$repo/commits/main" --jq .sha | tr -d '\r')"
[[ "$remote" == "$commit" ]] || { echo "Push the validated commit to remote main first" >&2; exit 1; }
gate=(release/gate.py --repo "$repo" --commit "$commit" --apk "$apk")
if [[ $bridge == 1 ]]; then
    "$release_python" release/prepare.py --apk "$apk" --verify-prepared
    migration="$(dirname "$apk")/PureBrowser-v0.27.0-migration.apk"
    "$release_python" release/bridge.py --apk "$apk" --bridge "$migration"
    tag=v0.27.0
    dir=outputs/release/legacy
    body="$dir/release-notes.md"
    assets=("$migration" "$dir/update.json" "$dir/MIGRATION-SHA256SUMS")
    gate+=(--bridge)
else
    "$release_python" release/prepare.py --apk "$apk" --release-notes "$2"
    tag="$("$release_python" -c 'import json; print(json.load(open("outputs/release/package-info.json", encoding="utf-8"))["tag"])' | tr -d '\r')"
    body=outputs/release/release-notes.md
    canonical="$(mktemp -d)"
    trap 'rm -rf "$canonical"' EXIT
    # Copy the bytes actually published with the bridge, even many releases later.
    unpublished="$("$release_gh" release view v0.27.0 --repo "$repo" --json isDraft,isPrerelease --jq '.isDraft or .isPrerelease' | tr -d '\r')"
    [[ "$unpublished" == false ]] || {
        echo 'Publish the stable v0.27.0 bridge first' >&2; exit 1;
    }
    "$release_gh" release download v0.27.0 --repo "$repo" --dir "$canonical" --pattern update.json --pattern MIGRATION-SHA256SUMS
    "$release_python" release/bridge.py --verify-frozen "$canonical"
    assets=("$apk" outputs/release/SHA256SUMS "$canonical/update.json")
fi
"$release_python" "${gate[@]}"
"$release_gh" release create "$tag" "${assets[@]}" --repo "$repo" --target "$commit" \
    --title "Pure Browser $tag" --notes-file "$body" --draft
