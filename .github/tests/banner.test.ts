// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");

const workflow = fs.readFileSync(path.join(__dirname, "../workflows/ankiquest_banner.yml"), "utf8").replaceAll("\r\n", "\n");

// The propose job, from its "  propose:" line to the end. Pull requests skip it,
// so no pull request run shows which token it uses.
const propose = workflow.slice(workflow.indexOf("\n  propose:\n"));

test("banner pull requests are pushed and opened with the sync token so their CI runs", () => {
    assert.ok(propose.length > 1);
    assert.doesNotMatch(propose, /secrets\.GITHUB_TOKEN/);
    assert.match(propose, /token: \$\{\{ secrets\.UPSTREAM_SYNC_TOKEN \}\}/);
    assert.match(propose, /GH_TOKEN: \$\{\{ secrets\.UPSTREAM_SYNC_TOKEN \}\}/);
});
