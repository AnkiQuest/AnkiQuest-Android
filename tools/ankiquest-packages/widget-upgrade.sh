#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# Run only on a fresh CI emulator. Both debug APKs use the runner's temporary debug key.
set -euo pipefail

app=org.ankiquest.ankidroid.debug
test_class=org.ankiquest.AnkiquestWidgetUpgradeTest
runner=com.ichi2.anki.tests/com.ichi2.testutils.NewCollectionPathTestRunner

# Prefer the universal APK when the build also produced per-ABI splits.
apk() {
    local dir=$1
    local files=("$dir"/*.apk)
    if (( ${#files[@]} > 1 )); then files=("$dir"/*universal*.apk); fi
    [[ ${#files[@]} == 1 && -f ${files[0]} ]] || { echo "Expected one APK in $dir" >&2; return 1; }
    printf '%s\n' "${files[0]}"
}

check_widgets() {
    # am instrument can exit zero on assertion failure. Require the JUnit success count too.
    adb shell am instrument -w -e class "$test_class" -e quest25Widgets "$1" -e quest25Host true "$runner" |
        tr -d '\r' | tee "$RUNNER_TEMP/quest25-$1.log"
    grep -Eq '^OK \(1 test\)[[:space:]]*$' "$RUNNER_TEMP/quest25-$1.log"
}

[[ ${GITHUB_ACTIONS:-} == true && $(adb shell getprop ro.kernel.qemu | tr -d '\r') == 1 ]]
old=$(apk .quest-25/AnkiDroid/build/outputs/apk/play/debug)
new=$(apk AnkiDroid/build/outputs/apk/play/debug)
tests=$(apk AnkiDroid/build/outputs/apk/androidTest/play/debug)

adb install -t "$old"
adb install -t "$tests"
adb shell appwidget grantbind --package "$app" --user 0
trap 'adb shell appwidget revokebind --package "$app" --user 0' EXIT
version() {
    adb shell dumpsys package "$app" | sed -n 's/.*versionCode=\([0-9][0-9]*\).*/\1/p' | sed -n '1p'
}

before=$(version)
[[ -n "$before" ]]
check_widgets record
adb install -r -t "$new"
after=$(version)
[[ -n "$after" && "$after" -gt "$before" ]]
echo "Checking $app from $before to $after"
check_widgets verify
