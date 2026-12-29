// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");

// F-Droid publishes the APK the release workflow uploads only if its own build from the
// recipe matches it. Both must build with the same inputs and agree on the file name.
const root = path.join(__dirname, "../..");
const recipe = fs.readFileSync(path.join(root, "docs/fdroid/recipe.yml"), "utf8");
const workflow = fs.readFileSync(path.join(root, ".github/workflows/publish.yml"), "utf8");

// A step of the workflow, from its name to the next step.
function step(name) {
    const start = workflow.indexOf(`- name: ${name}\n`);
    assert.notEqual(start, -1, `publish.yml must have a "${name}" step`);
    const next = workflow.indexOf("\n      - ", start + 1);
    return workflow.slice(start, next === -1 ? undefined : next);
}

// The step that builds the F-Droid APK.
const fdroidStep = () => step("F-Droid APK");

// The entries of a top-level list in the last build of the recipe, e.g. gradleprops.
function lastBuildList(key) {
    const builds = recipe.split(/\n  - versionName: /);
    const lines = builds[builds.length - 1].split("\n");
    const start = lines.findIndex((line) => line.trim() === `${key}:`);
    assert.notEqual(start, -1, `the last build must have ${key}`);
    const items = [];
    for (const line of lines.slice(start + 1)) {
        // Comments between entries belong to the list.
        if (/^ {6}#/.test(line)) {
            continue;
        }
        const item = line.match(/^ {6}- (.*)$/);
        if (!item) {
            break;
        }
        items.push(item[1].trim());
    }
    return items;
}

test("the F-Droid APK step passes every gradle property of the recipe", () => {
    const step = fdroidStep();
    const props = lastBuildList("gradleprops");
    assert.ok(props.length > 0);
    for (const prop of props) {
        assert.ok(step.includes(`-P${prop}`), `missing -P${prop}`);
    }
    assert.ok(step.includes("-Duniversal-apk=true"), "the recipe builds the universal APK");
    assert.ok(recipe.includes('echo "systemProp.universal-apk=true"'));
});

test("the F-Droid APK step sets the release inputs the recipe's prebuild sets", () => {
    const step = fdroidStep();
    for (const prop of ["ankiquestRelease", "upstreamCommit"]) {
        assert.ok(recipe.includes(`echo "${prop}=`), `recipe sets ${prop}`);
        assert.ok(step.includes(`-P${prop}=`), `step sets ${prop}`);
    }
    assert.ok(step.includes("SOURCE_DATE_EPOCH"), "build time from the commit, as on F-Droid");
});

test("the F-Droid APK is checked and signed with the GitHub APKs, by the AnkiQuest key alone", () => {
    const build = workflow.indexOf("      - name: F-Droid APK\n");
    for (const name of ["Package", "Sign with the AnkiQuest release key"]) {
        assert.ok(build < workflow.indexOf(`      - name: ${name}\n`), `the F-Droid APK is built before ${name}`);
    }
    assert.match(step("Package"), /for apk in AnkiQuest\.apk AnkiQuest-\*\.apk fdroid\.apk; do/);

    assert.match(step("Sign with the AnkiQuest release key"), /^ {12}fdroid\*\.apk$/m);
    assert.ok(!fdroidStep().includes("apksigner"), "the F-Droid build leaves signing to the Sign step");
    assert.match(recipe, /^AllowedAPKSigningKeys: b397a61ecfaf0fe354da611772515e683ccb6fd0e952d477b8b3bca49e6c490d$/m);
});

test("Binaries names the file the step uploads", () => {
    const binaries = recipe.match(/^Binaries: (.*)$/m);
    assert.ok(binaries, "the recipe must set Binaries");
    assert.equal(
        binaries[1],
        "https://github.com/AnkiQuest/AnkiQuest-Android/releases/download/fdroid/AnkiQuest-%c.apk",
    );
    const publish = step("Publish F-Droid APK");
    assert.ok(publish.includes('gh release upload fdroid "AnkiQuest-$code.apk"'));
    for (const body of [fdroidStep(), publish]) {
        assert.ok(body.includes("startsWith(github.ref, 'refs/tags/quest-')"), "only releases go to F-Droid");
    }
});

test("the fdroid release never becomes the latest release the updater reads", () => {
    assert.ok(step("Publish F-Droid APK").includes("--latest=false"));
});

test("the release uses the full APK's rules release for Play and F-Droid", () => {
    const assemble = step("Assemble");
    const full = assemble.indexOf(":AnkiDroid:assembleFullRelease");
    const record = assemble.indexOf("unzip -p AnkiQuest.apk assets/ankiquest/rules-release.json");
    const pin = assemble.indexOf('export ANKIQUEST_RULES_TAG="$rules"');
    const persist = assemble.indexOf('echo "ANKIQUEST_RULES_TAG=$rules" >> "$GITHUB_ENV"');
    const play = assemble.indexOf(":AnkiDroid:bundlePlayRelease");
    assert.ok(full >= 0 && record > full, "read the rules release from the built full APK");
    assert.ok(pin > record && persist > pin && play > persist, "pin before Play and persist for F-Droid");
    assert.match(assemble, /\^rules-\[1-9\]\[0-9\]\*\$/);
    assert.ok(workflow.indexOf("- name: F-Droid APK") > workflow.indexOf("- name: Assemble"));
});

test("every published artifact's rules record is checked before signing", () => {
    const check = step("Check shared rules release");
    assert.match(check, /for apk in AnkiQuest-\*\.apk fdroid\.apk; do/);
    assert.ok(check.includes('unzip -p "$apk" assets/ankiquest/rules-release.json'));
    assert.ok(check.includes("unzip -p AnkiQuest.aab base/assets/ankiquest/rules-release.json"));
    assert.ok(check.includes('if [ "$record" != "$full_record" ]'));
    assert.ok(check.includes('if [ "$bundle_record" != "$full_record" ]'));
    assert.ok(workflow.indexOf("- name: F-Droid APK") < workflow.indexOf("- name: Check shared rules release"));
    assert.ok(workflow.indexOf("- name: Check shared rules release") < workflow.indexOf("- name: Sign with the AnkiQuest release key"));
});
