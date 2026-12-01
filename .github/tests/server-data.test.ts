// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");

const root = path.resolve(__dirname, "../..");
const resources = path.join(root, "AnkiDroid/src/test/resources");

test("server data is not committed; Android's catalog is", () => {
    const ignore = fs.readFileSync(path.join(resources, ".gitignore"), "utf8");
    assert.match(ignore, /^\/ankiquest\/$/m);
    assert.match(ignore, /^\/ankiquest-api\/\*\.json$/m);
    assert.match(ignore, /^!\/ankiquest-api\/names\.json$/m);
    assert.ok(!fs.existsSync(path.join(resources, "ankiquest-server.sha")));
    const names = JSON.parse(fs.readFileSync(path.join(resources, "ankiquest-api/names.json"), "utf8"));
    assert.deepEqual(Object.keys(names).sort(), ["boards", "challenges", "consumed", "not_yet", "unused"]);
});

test("every workflow that runs the unit tests fetches server data first", () => {
    for (const name of [
        "ankiquest_api_contract.yml",
        "ankiquest_banner.yml",
        "screenshot_compare.yml",
        "screenshot_store.yml",
        "tests_unit.yml",
    ]) {
        const workflow = fs.readFileSync(path.join(root, ".github/workflows", name), "utf8");
        const fetch = workflow.search(/ankiquest-ci@master\n +with:\n +args: server-data/);
        assert.ok(fetch > 0, `${name} does not fetch server data`);
        assert.ok(fetch < workflow.indexOf("./gradlew"), `${name} runs Gradle before fetching server data`);
    }
});
