#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-or-later

###
# Runs the API contract test against the server data already fetched
# (docs/ankiquest-server-data.md).
#
# Usage: test_api_contract.sh [<base commit>]
#
# With a base commit, a failing run is repeated there with the same server data. Tests that fail
# on both sides come from a server change: they are reported and don't fail this script. Anything
# that passes on the base and doesn't here does, as does a run without test results.
# Without a base commit, every failure counts.
###

set -euo pipefail

readonly TEST=com.ichi2.anki.ankiquest.AnkiquestApiContractTest
readonly RESULTS="AnkiDroid/build/test-results/testPlayDebugUnitTest/TEST-$TEST.xml"
readonly DATA=ankiquest-core/src/test/resources

commit="${1:-}"

run_test() {
  rm -f "$RESULTS"
  ./gradlew :AnkiDroid:testPlayDebugUnitTest --tests "$TEST" --daemon
}

# Lists the tests of $1 with result $2 (passed, failed or skipped), sorted.
tests() {
  if [ ! -f "$1" ]; then
    return
  fi
  # Test output comes after the last test case and could look like one.
  awk -v wanted="$2" '
    function finish() { if (name != "" && result == wanted) print name }
    /<system-out>/ { exit }
    /<testcase / {
      finish()
      name = $0
      sub(/.*<testcase name="/, "", name)
      sub(/".*/, "", name)
      result = "passed"
    }
    /<(failure|error)[ >]/ { result = "failed" }
    /<skipped/ { result = "skipped" }
    END { finish() }
  ' "$1" | LC_ALL=C sort -u
}

if run_test; then
  exit 0
fi

if [ -z "$commit" ]; then
  exit 1
fi

root="$PWD"
base="$(mktemp -d)/base"
git worktree add --quiet --detach "$base" "$commit"
trap 'git -C "$root" worktree remove --force "$base"' EXIT

# The same server data; the catalog (names.json) stays the base's own.
cp -R "$DATA/ankiquest" "$base/$DATA/"
find "$DATA/ankiquest-api" -name '*.json' ! -name names.json -exec cp {} "$base/$DATA/ankiquest-api/" \;

echo "The API contract test failed. Running it on the base commit $commit to compare."
(cd "$base" && run_test) || true

drift="$(LC_ALL=C comm -12 <(tests "$RESULTS" failed) <(tests "$base/$RESULTS" failed))"
new="$(LC_ALL=C comm -23 <(tests "$RESULTS" failed) <(tests "$base/$RESULTS" failed))"
# Also catches tests that didn't run here, such as after a crash.
lost="$(LC_ALL=C comm -13 <(tests "$RESULTS" passed) <(tests "$base/$RESULTS" passed))"
regressions="$(printf '%s\n%s\n' "$new" "$lost" | sed '/^$/d' | LC_ALL=C sort -u)"

if [ -n "$drift" ]; then
  echo "::warning title=AnkiQuest-Server changed::These API contract tests also fail on the base commit: ${drift//$'\n'/, }"
fi
if [ -n "$regressions" ]; then
  echo "::error title=API contract regressions::These API contract tests pass on the base commit or are new: ${regressions//$'\n'/, }"
  exit 1
fi
if [ -z "$drift" ]; then
  echo "::error title=API contract::The run failed without a failed test."
  exit 1
fi
