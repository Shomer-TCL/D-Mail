#!/usr/bin/env bash
# Run only after all four verified current-run unsigned artifacts have been downloaded.
set -euo pipefail
[[ $# == 1 ]]
directory=$1
api="https://api.github.com/repos/$GITHUB_REPOSITORY"
marker="<!-- dmail-ci-run:$GITHUB_RUN_ID -->"
body="Being signed."$'\n\n'"$marker"

# Prevent duplicate drafts on retries of the final aggregation job. Only resume a
# draft that we can prove belongs to the same exact run and candidate SHA.
releases=$(gh api --paginate --slurp "/repos/$GITHUB_REPOSITORY/releases?per_page=100")
matches=$(jq -c --arg t "$TAG" '[.[][] | select(.tag_name == $t)]' <<<"$releases")
count=$(jq 'length' <<<"$matches")
if [[ "$count" == 0 ]]; then
  request=$(jq -n --arg t "$TAG" --arg n "$TITLE" --arg c "$GITHUB_SHA" --arg b "$body" \
    '{tag_name: $t, name: $n, target_commitish: $c, body: $b, draft: true, prerelease: false}')
  release=$(curl -fsS -X POST -H "Authorization: Bearer $GH_TOKEN" -H "Accept: application/vnd.github+json" \
    -H "Content-Type: application/json" "$api/releases" -d "$request")
elif [[ "$count" == 1 ]]; then
  release=$(jq -c '.[0]' <<<"$matches")
else
  echo "Multiple releases already use $TAG; refusing to create another draft." >&2
  exit 1
fi
jq -e --arg t "$TAG" --arg n "$TITLE" --arg c "$GITHUB_SHA" --arg b "$body" \
  '.draft == true and .prerelease == false and .tag_name == $t and .name == $n and
   .target_commitish == $c and .body == $b and (.id | type == "number")' <<<"$release" >/dev/null || {
    echo "Existing release does not belong to this exact unsigned CI run; refusing to change it." >&2
    exit 1
  }
id=$(jq -r '.id' <<<"$release")

# Before any asset upload, ensure every already-present asset is a verified
# expected one from this exact run. Never delete or replace existing assets.
expected=$(jq -s 'map({name:.apk,size:.size,digest:("sha256:"+.sha256)})' \
  "$directory"/dmail-unsigned-{kosher,plus,pro,gefilte}/manifest.json)
verify_assets() {
  jq -e --argjson expected "$expected" '
    [.assets[] | {name,size,digest}] as $a |
    ($a|length) == ($a|map(.name)|unique|length) and
    all($a[]; . as $v | any($expected[]; . == $v))' <<<"$1" >/dev/null
}
verify_assets "$release" || { echo "Unexpected or damaged draft assets; no upload attempted." >&2; exit 1; }

for flavor in kosher plus pro gefilte; do
  file="$directory/dmail-unsigned-$flavor/app-$flavor-release-unsigned.apk"
  name=$(basename "$file")
  if jq -e --arg n "$name" '.assets | any(.name == $n)' <<<"$release" >/dev/null; then
    echo "Verified existing asset $name"
    continue
  fi
  uploaded=$(curl -fsS -X POST -H "Authorization: Bearer $GH_TOKEN" -H "Content-Type: application/vnd.android.package-archive" \
    --data-binary @"$file" "https://uploads.github.com/repos/$GITHUB_REPOSITORY/releases/$id/assets?name=$name")
  jq -e --arg n "$name" --argjson expected "$expected" \
    '{name,size,digest} as $a | $a.name == $n and any($expected[]; . == $a)' <<<"$uploaded" >/dev/null
done

final=$(curl -fsS -H "Authorization: Bearer $GH_TOKEN" -H "Accept: application/vnd.github+json" "$api/releases/$id")
verify_assets "$final"
jq -e --arg c "$GITHUB_SHA" '.draft == true and .target_commitish == $c and (.assets|length) == 4' <<<"$final" >/dev/null
echo "Draft release $id for $GITHUB_SHA has all four exact unsigned APKs."
