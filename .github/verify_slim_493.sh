#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-or-later
set -euo pipefail
package=org.ankiquest.ankidroid
activity=com.ichi2.anki.ankiquest.AnkiquestIconDefault
packs=/data/user/0/$package/files/ankiquest/packs/downloaded
scratch=$(mktemp -d "$RUNNER_TEMP/slim-493.XXXXXX")
apk="$RUNNER_TEMP/apks"
expected=a102670ee87ea8a2273880641e980762f484755826d7b84470a4b3556bb07d86

unzip -p "$apk/AnkiQuest-slim.apk" assets/ankiquest/art.json | jq -e --arg sha "$expected" '.apk == "slim" and .tag == "art-22" and .packs_sha256 == $sha'
unzip -Z1 "$apk/AnkiQuest-slim.apk" > "$scratch/slim-files"
if grep -q '^assets/ankiquest/packs/' "$scratch/slim-files"; then
    echo 'The slim APK already contains packs'; exit 1
fi
unzip -q "$apk/AnkiQuest.apk" 'assets/ankiquest/packs/*' -d "$scratch/full"
reference="$scratch/full/assets/ankiquest/packs"
echo "$expected  $reference/packs.json" | sha256sum --check
test "$(find "$reference" -type f | wc -l)" -eq 168

adb root
adb wait-for-device
adb shell cmd wifi set-wifi-enabled enabled
adb shell cmd wifi connect-network AndroidWifi open || true
for _ in $(seq 1 36); do
    if adb shell ping -c 1 -W 1 github.com 2>&1 | grep -q '^PING github.com ('; then break; fi
    sleep 3
done
adb shell ping -c 1 -W 1 github.com > "$scratch/dns" 2>&1 || true
grep -q '^PING github.com (' "$scratch/dns"
if adb shell pm list packages | tr -d '\r' | grep -Fxq "package:$package"; then
    echo 'The emulator already contains the app'; exit 1
fi
adb install "$apk/AnkiQuest-slim.apk"
adb shell am start -W -n "$package/$activity"
for _ in $(seq 1 60); do
    if adb shell test -f "$packs/packs.json"; then break; fi
    sleep 4
done
adb shell test -f "$packs/packs.json"
adb exec-out tar cf - -C "$packs" . > "$scratch/installed.tar"
mkdir "$scratch/installed"
tar -xf "$scratch/installed.tar" -C "$scratch/installed"
diff -qr "$reference" "$scratch/installed"
echo 'All 167 pack members and the release index match the full APK byte for byte after first launch.'

adb shell cmd connectivity airplane-mode enable
adb shell svc wifi disable
adb shell am force-stop "$package"
adb shell am start -W -n "$package/$activity"
actual=$(adb shell sha256sum "$packs/packs.json" | cut -d' ' -f1)
test "$actual" = "$expected"
adb shell pidof "$package"
mkdir "$scratch/offline"
adb exec-out tar cf - -C "$packs" . | tar -xf - -C "$scratch/offline"
diff -qr "$reference" "$scratch/offline"
adb shell cmd connectivity airplane-mode disable
echo 'A cold offline restart opened the app with all four verified art-22 packs.'
