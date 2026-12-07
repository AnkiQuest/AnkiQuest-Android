// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");

const root = path.resolve(__dirname, "../..");

test("the app build unpacks the pinned drawables into generated resources", () => {
    const build = fs.readFileSync(path.join(root, "AnkiDroid/build.gradle.kts"), "utf8");
    assert.match(build, /tasks\.register<AnkiquestArtTask>/);
    assert.match(build, /variant\.sources\.res\?\.addGeneratedSourceDirectory\(art, AnkiquestArtTask::resDir\)/);
    assert.match(build, /gradleProperty\("ankiquestArtCache"\)/);
    assert.match(build, /environmentVariable\("ANKIQUEST_ART_CACHE"\)/);
});
