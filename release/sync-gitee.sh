#!/usr/bin/env bash
# Publish only the frozen legacy bridge. Ordinary releases belong on GitHub and CNB.
# GITEE_TOKEN: personal token with projects scope; supplied only in the publishing shell.
set -euo pipefail
RELEASE_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$RELEASE_ROOT"
release_python="${PYTHON:-python3}"
export PYTHONUTF8=1
export PYTHONIOENCODING=utf-8

: "${GITEE_TOKEN:?Set GITEE_TOKEN to a Gitee personal access token with projects scope}"
[[ "$#:${1:-}" == 1:--bridge ]] || { echo 'Usage: sync-gitee.sh --bridge' >&2; exit 1; }
GITEE_REPO=Nobilta/pure-browser
API="https://gitee.com/api/v5/repos/$GITEE_REPO"
umask 077
STATE_DIR="$(mktemp -d)"
trap 'rm -rf "$STATE_DIR"' EXIT
printf %s "$GITEE_TOKEN" > "$STATE_DIR/token"
unset GITEE_TOKEN
release_gh="${GH:-gh}"
TAG=v0.27.0
unpublished="$("$release_gh" release view "$TAG" --repo "$GITEE_REPO" --json isDraft,isPrerelease --jq '.isDraft or .isPrerelease' | tr -d '\r')"
[[ "$unpublished" == false ]] || {
    echo "Publish the stable $TAG bridge on GitHub first" >&2
    exit 1
}
dir="$STATE_DIR"
migration="$dir/PureBrowser-v0.27.0-migration.apk"
"$release_gh" release download "$TAG" --repo "$GITEE_REPO" --dir "$dir" \
    --pattern PureBrowser-v0.27.0-migration.apk --pattern update.json --pattern MIGRATION-SHA256SUMS
"$release_python" release/bridge.py --verify-frozen "$dir" --bridge "$migration"
NOTES="$dir/release-notes.md"
"$release_python" -c 'import json,sys; print(json.load(open(sys.argv[1], encoding="utf-8"))["releaseNotes"])' "$dir/update.json" > "$NOTES"
assets=("$migration" "$dir/update.json" "$dir/MIGRATION-SHA256SUMS")

CURL_OPTS=(--proto =https --connect-timeout 20 --max-time 600)

lookup_code="$(curl "${CURL_OPTS[@]}" -sS -o "$STATE_DIR/release.json" -w '%{http_code}' \
    -G "$API/releases/tags/$TAG" --data-urlencode "access_token@$STATE_DIR/token" | tr -d '\r')"

# Gitee returns HTTP 200 with JSON null when the tag has no release.
if [[ "$lookup_code" == 200 ]]; then
    lookup_missing="$("$release_python" -c 'import json,sys; print(json.load(open(sys.argv[1], encoding="utf-8")) is None)' "$STATE_DIR/release.json" | tr -d '\r')"
    [[ "$lookup_missing" != True ]] || lookup_code=404
fi

if [[ "$lookup_code" == 200 ]]; then
    echo "Gitee release $TAG already exists"
elif [[ "$lookup_code" == 404 ]]; then
    create_code="$(curl "${CURL_OPTS[@]}" -sS -o "$STATE_DIR/release.json" -w '%{http_code}' \
        -X POST "$API/releases" \
        --data-urlencode "access_token@$STATE_DIR/token" \
        --data-urlencode "tag_name=$TAG" \
        --data-urlencode "name=Pure Browser $TAG" \
        --data-urlencode "body@$NOTES" \
        --data-urlencode "target_commitish=main" \
        --data-urlencode "prerelease=false" | tr -d '\r')"
    [[ "$create_code" == 201 ]] || { echo "Gitee release creation failed: HTTP $create_code" >&2; exit 1; }
    echo "Gitee release $TAG created"
else
    echo "Gitee release lookup failed: HTTP $lookup_code" >&2
    exit 1
fi

release_metadata_ok="$("$release_python" -c 'import json,sys; r=json.load(open(sys.argv[1], encoding="utf-8")); print(isinstance(r, dict) and r.get("tag_name") == sys.argv[2] and r.get("prerelease") is False)' \
    "$STATE_DIR/release.json" "$TAG" | tr -d '\r')"
[[ "$release_metadata_ok" == True ]] || {
    echo "Gitee release metadata conflicts: expected tag_name=$TAG and prerelease=false" >&2
    exit 1
}

release_id="$("$release_python" -c 'import json,sys; print(json.load(open(sys.argv[1], encoding="utf-8"))["id"])' "$STATE_DIR/release.json" | tr -d '\r')"

curl "${CURL_OPTS[@]}" -fsS -o "$STATE_DIR/release.json" -G "$API/releases/$release_id" \
    --data-urlencode "access_token@$STATE_DIR/token"
"$release_python" -c 'import json,sys; [print(a["name"]) for a in (json.load(open(sys.argv[1], encoding="utf-8")).get("assets") or [])]' \
    "$STATE_DIR/release.json" | tr -d '\r' > "$STATE_DIR/assets.txt"

verify_existing() {
    local file="$1" name
    name="$(basename "$file")"
    if grep -qxF "$name" "$STATE_DIR/assets.txt"; then
        curl "${CURL_OPTS[@]}" -fsSL "https://gitee.com/$GITEE_REPO/releases/download/$TAG/$name" -o "$STATE_DIR/existing"
        cmp "$file" "$STATE_DIR/existing" || { echo "Existing attachment differs: $name" >&2; exit 1; }
        echo "verified $name (already uploaded)"
    fi
}

upload() {
    local file="$1" name code
    name="$(basename "$file")"
    if grep -qxF "$name" "$STATE_DIR/assets.txt"; then
        return
    fi
    code="$(curl "${CURL_OPTS[@]}" -sS -o "$STATE_DIR/attach.json" -w '%{http_code}' \
        -X POST "$API/releases/$release_id/attach_files" \
        -F "access_token=<$STATE_DIR/token" -F "file=@$file" | tr -d '\r')"
    [[ "$code" == 201 ]] || { echo "Upload failed for $name: HTTP $code" >&2; exit 1; }
    echo "uploaded $name"
}

for asset in "${assets[@]}"; do verify_existing "$asset"; done

for asset in "${assets[@]}"; do upload "$asset"; done
echo "Gitee release: https://gitee.com/$GITEE_REPO/releases/tag/$TAG"
