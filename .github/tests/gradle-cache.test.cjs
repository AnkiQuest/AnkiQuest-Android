// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");

const action = fs.readFileSync(path.join(__dirname, "../actions/gradle-cache/action.yml"), "utf8");

// Cache poisoning: nothing a pull request runs may reach a cache that master restores.
test("only master pushes save the cache", () => {
    const save = action.match(/- name: Save the Gradle cache\n((?: {6,}.*\n)*)/)[1];
    assert.match(save, /github\.event_name == 'push' && github\.ref == 'refs\/heads\/master'/);
    assert.match(save, /uses: actions\/cache\/save@/);
    assert.doesNotMatch(action, /uses: actions\/cache@/);
});
