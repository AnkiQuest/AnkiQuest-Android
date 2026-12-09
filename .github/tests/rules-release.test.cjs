// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");

// The F-Droid build reads the shared rules tag a quest-<n> APK was built with from the
// rules-release.json of the GitHub release (docs/ankiquest-server-data.md, "F-Droid"). The
// release step that uploads it is checked in apk-publication.test.cjs.

test("the F-Droid recipe reads the record from the release of its tag", () => {
    const docs = fs.readFileSync(path.join(__dirname, "../../docs/ankiquest-server-data.md"), "utf8");
    assert.match(
        docs,
        /releases\/download\/\$\(git describe --tags --exact-match --match 'quest-\[0-9\]\*'\)\/rules-release\.json/,
    );
    assert.match(docs, /- ankiquestRulesDir=ankiquest-rules\n/);
});
