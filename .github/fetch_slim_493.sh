#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
set -euo pipefail

repo=AnkiQuest/AnkiQuest-Android
run=47357605145
commit=2bb06f8173cfbae3edc7d856cfa60b29c58187c8
certificate=b397a61ecfaf0fe354da611772515e683ccb6fd0e952d477b8b3bca49e6c490d
dest="$RUNNER_TEMP/apks"
mkdir -p "$dest"
cd "$dest"

gh api "repos/$repo/actions/runs/$run" | jq -e --arg sha "$commit" '
    .head_sha == $sha and .head_branch == "ankiquest-companion-packs-ui"
    and .event == "workflow_dispatch" and .path == ".github/workflows/ankiquest_apk.yml"
    and .status == "completed" and .conclusion == "success"'
artifact=$(gh api "repos/$repo/actions/runs/$run/artifacts" | jq -ce '
    [.artifacts[] | select(.name == "ankiquest" and .expired == false)]
    | select(length == 1) | first')
id=$(jq -er '.id | numbers' <<< "$artifact")
digest=$(jq -er '.digest | select(test("^sha256:[0-9a-f]{64}$")) | ltrimstr("sha256:")' <<< "$artifact")
gh api "repos/$repo/actions/artifacts/$id/zip" > signed.zip
printf '%s  signed.zip\n' "$digest" | sha256sum --check
unzip -q signed.zip AnkiQuest.apk AnkiQuest-slim.apk

build_tools=$(find "$ANDROID_HOME/build-tools" -type f -name apksigner | sort -V | tail -1)
for apk in AnkiQuest.apk AnkiQuest-slim.apk; do
    "$build_tools" verify --print-certs "$apk" > "$apk.certs"
    test "$(awk '/certificate SHA-256 digest:/ {print $NF}' "$apk.certs" | sort -u)" = "$certificate"
    sha256sum "$apk"
done
