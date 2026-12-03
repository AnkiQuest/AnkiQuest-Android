// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");

const action = fs.readFileSync(path.join(__dirname, "../actions/ankiquest-art-cache/action.yml"), "utf8");

// Nothing a pull request runs reaches a cache that master restores, as with gradle-cache.
test("only master pushes save the art cache", () => {
    const save = action.slice(action.indexOf("actions/cache/save"));
    const condition = action.slice(action.lastIndexOf("- name:", action.indexOf("actions/cache/save")), action.indexOf("actions/cache/save"));
    assert.match(condition, /github\.event_name == 'push' && github\.ref == 'refs\/heads\/master'/);
    assert.match(condition, /cache-hit != 'true'/);
    assert.match(save, /path: \.ankiquest-art-cache/);
});

test("a download is checked against the pin before it is cached", () => {
    assert.match(action, /does not have the pinned SHA-256/);
});
