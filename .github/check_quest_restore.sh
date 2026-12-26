#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
# One fresh GitHub-hosted AVD. Never run this on a developer's device.
set -euo pipefail
[[ "${GITHUB_ACTIONS:-}" = true && "${RUNNER_ENVIRONMENT:-}" = github-hosted ]]
[[ "${GITHUB_HEAD_REF:-}" = diagnostic/local-restore-750 ]]
serial=$(adb get-serialno)
[[ "$serial" == emulator-* ]]
device() { adb -s "$serial" "$@"; }
[[ "$(device shell getprop ro.kernel.qemu)" = 1 ]]
[[ "$(device emu avd name | head -n 1 | tr -d '\r')" = quest-restore ]]
pkg=org.ankiquest.ankidroid.debug
# Fail closed if there was already an installation on this emulator.
installed=$(device shell pm list packages "$pkg")
[[ -z "$installed" ]]
root=AnkiDroid/build/outputs/apk/play/debug
meta=$root/output-metadata.json
[[ $(jq -r '.applicationId' "$meta") == "$pkg" ]]
name=$(jq -er '[.elements[] | select(any(.filters[]?; .value=="x86_64")) | .outputFile] + [.elements[] | select(.filters|length==0) | .outputFile] | first' "$meta")
[[ "$name" != */* && -f "$root/$name" ]]
device install -t "$root/$name"
device shell bmgr enable true
device shell bmgr transport com.android.localtransport/.LocalTransport | grep -F 'Selected transport'
device shell settings put secure backup_local_transport_parameters is_encrypted=true
device shell monkey -p "$pkg" -c android.intent.category.LAUNCHER 1
device shell input keyevent KEYCODE_HOME
device shell am kill "$pkg"

# Keep a positive control for each profile. The restored settings prove the
# transport did real work even when no session comes back.
device shell run-as "$pkg" mkdir -p shared_prefs no_backup/ankiquest-sessions
for profile in default p_Beta; do
    marker="shared_prefs/quest_restore_$profile.xml"
    session="no_backup/ankiquest-sessions/$profile"
    printf '<map><string name="marker">%s</string></map>\n' "$profile" | device shell -T "run-as $pkg sh -c 'cat > $marker'"
    printf 'synthetic-%s' "$profile" | device shell -T "run-as $pkg sh -c 'cat > $session'"
    device shell run-as "$pkg" cat "$marker" | grep -F ">$profile<"
    [[ "$(device shell run-as "$pkg" cat "$session")" = "synthetic-$profile" ]]
done
device shell bmgr backupnow "$pkg" | tee "$RUNNER_TEMP/quest-local-backup.txt"
grep -F "Package $pkg with result: Success" "$RUNNER_TEMP/quest-local-backup.txt"
device uninstall "$pkg"
device install -t "$root/$name"
for profile in default p_Beta; do
    marker="shared_prefs/quest_restore_$profile.xml"
    device shell run-as "$pkg" cat "$marker" | grep -F ">$profile<"
done
device shell run-as "$pkg" mkdir -p no_backup
files=$(device shell run-as "$pkg" ls -a no_backup)
[[ "$files" != *ankiquest-sessions* ]]
echo 'PASS: both profile settings restored without the device-only session directory'
