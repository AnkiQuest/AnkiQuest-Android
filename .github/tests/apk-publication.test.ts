// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const { execFileSync } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");

const workflow = fs.readFileSync(path.join(__dirname, "../workflows/publish.yml"), "utf8").replaceAll("\r\n", "\n");
const legacyApk = "AnkiDroid-Quest.apk";

// Run the actual publication steps against fake signed files and a local gh recorder.
function stepScript(name) {
    const start = workflow.indexOf("      - name: " + name + "\n");
    assert.notEqual(start, -1, name);
    const end = workflow.indexOf("\n      - ", start + 1);
    const step = workflow.slice(start, end < 0 ? undefined : end);
    const script = step.match(/        run: \|\n((?: {10}[^\n]*\n|\n)*)/);
    assert.ok(script, "Missing script for " + name);
    return script[1].split("\n").map(line => line.slice(10)).join("\n");
}

// The record of the shared rules release the APK was built with.
const rulesRecord = '{\n  "tag": "rules-7",\n  "assets": {}\n}\n';

// A temporary directory with synthetic signed outputs and a gh stand-in that records its arguments.
function fakeBuild(t) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "ankiquest-apk-"));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    const bin = path.join(dir, "bin");
    fs.mkdirSync(bin);
    fs.writeFileSync(path.join(bin, "gh"), "#!/bin/sh\nprintf '%s\\0' \"$@\" >> \"$GH_CAPTURE\"\n", { mode: 0o755 });
    // The universal APK is a zip with the shared rules record, as the build writes it.
    const apk = path.join(dir, "apk");
    fs.mkdirSync(path.join(apk, "assets/ankiquest"), { recursive: true });
    fs.writeFileSync(path.join(apk, "assets/ankiquest/rules-release.json"), rulesRecord);
    execFileSync("zip", ["-qr", "../AnkiQuest.apk", "assets"], { cwd: apk });
    fs.rmSync(apk, { recursive: true });
    for (const abi of ["arm64-v8a", "armeabi-v7a", "x86_64", "x86"]) {
        fs.writeFileSync(path.join(dir, "AnkiQuest-" + abi + ".apk"), "synthetic signed ABI APK");
    }
    fs.writeFileSync(path.join(dir, "AnkiQuest.aab"), "synthetic app bundle");
    const notes = path.join(dir, "AnkiDroid/src/main/assets/ankiquest");
    fs.mkdirSync(notes, { recursive: true });
    fs.writeFileSync(path.join(notes, "release-notes.md"), "Test release notes\n");
    return { dir };
}

// The new package's download names. AnkiDroid-Quest.apk stays with the old package's final
// release, quest-24.
const names = ["AnkiQuest-arm64-v8a.apk", "AnkiQuest.apk", "AnkiQuest-armeabi-v7a.apk", "AnkiQuest-x86_64.apk", "AnkiQuest-x86.apk", "AnkiQuest.aab"];

// Runs the Assets step and returns its files output, as the nightly action receives it.
function runAssets(t) {
    const { dir } = fakeBuild(t);
    const bin = path.join(dir, "bin");
    const output = path.join(dir, "github-output");
    fs.writeFileSync(output, "");
    const options = {
        cwd: dir,
        env: {
            ...process.env,
            PATH: bin + path.delimiter + process.env.PATH,
            GH_CAPTURE: path.join(dir, "published"),
            GITHUB_OUTPUT: output,
            GITHUB_REF_NAME: "quest-25",
            GITHUB_SHA: "synthetic-commit",
            RELEASE: "25",
            NIGHTLY: "3",
            VERSION_CODE: "50025003",
        },
        encoding: "utf8",
    };
    execFileSync("bash", ["-euo", "pipefail", "-c", stepScript("Assets")], options);
    const assets = JSON.parse(fs.readFileSync(path.join(dir, "assets.json"), "utf8"));
    assert.deepEqual(assets.map(asset => asset.name), names);
    assert.ok(!fs.existsSync(path.join(dir, legacyApk)), legacyApk + " belongs to the old package");
    const files = fs.readFileSync(output, "utf8").match(/^files<<EOF\n([\s\S]*?)EOF\n/m);
    assert.ok(files, "Assets must output the file list");
    return { dir, options, files: files[1].split("\n").filter(Boolean) };
}

test("release publishes the new download names and the rules record without the legacy alias", (t) => {
    const { dir, options } = runAssets(t);
    const publish = stepScript("Publish release");
    execFileSync("bash", ["-euo", "pipefail", "-c", publish], options);
    const args = fs.readFileSync(path.join(dir, "published"), "utf8").split("\0");
    const create = args.lastIndexOf("create");
    assert.ok(create >= 0, "A release must be created");
    for (const name of names) {
        assert.ok(args.slice(create).includes(name), name + " must be attached to the release");
    }
    assert.ok(!args.slice(create).includes(legacyApk), legacyApk + " must not be attached");

    // The F-Droid build reads the rules tag from the record (docs/ankiquest-server-data.md, "F-Droid").
    assert.ok(args.slice(create).includes("rules-release.json"), "rules-release.json must be attached");
    assert.equal(fs.readFileSync(path.join(dir, "rules-release.json"), "utf8"), rulesRecord);
});

test("nightly publishes the new download names without the legacy alias", (t) => {
    const { dir, options, files } = runAssets(t);
    assert.deepEqual(files, names);

    // The manifest step writes nightly.json and the notes the action publishes.
    execFileSync("bash", ["-euo", "pipefail", "-c", stepScript("Nightly manifest")], options);
    const manifest = JSON.parse(fs.readFileSync(path.join(dir, "nightly.json"), "utf8"));
    assert.deepEqual(manifest.assets.map(asset => asset.name), names);
    assert.match(fs.readFileSync(path.join(dir, "notes.md"), "utf8"), /## Downloads/);

    // The action gets the Assets list and nightly.json, nothing else.
    const start = workflow.indexOf("      - name: Publish nightly\n");
    assert.notEqual(start, -1, "Publish nightly");
    const end = workflow.indexOf("\n      - ", start + 1);
    const step = workflow.slice(start, end < 0 ? undefined : end);
    assert.match(step, /uses: AnkiQuest\/Infra\/\.github\/actions\/nightly-release@master/);
    assert.match(step, /notes-file: notes\.md/);
    assert.match(step, /files: \|\n {12}\$\{\{ steps\.assets\.outputs\.files \}\}\n {12}nightly\.json\n/);
    assert.doesNotMatch(step, new RegExp(legacyApk.replace(".", "\\.")));
});

// Runs the Version code step against APKs and a bundle whose manifests carry the given codes,
// read by an aapt2 stand-in that prints them the way aapt2 does.
function runVersionCode(t, bundleCode) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "ankiquest-version-"));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    const tools = path.join(dir, "sdk/build-tools/37.0.0");
    fs.mkdirSync(tools, { recursive: true });
    fs.writeFileSync(path.join(tools, "aapt2"), [
        "#!/bin/sh",
        'if [ "$2" = badging ]; then echo "package: name=\'org.ankiquest.ankidroid\' versionCode=\'$(cat "$3")\'"; exit; fi',
        'code=$(unzip -p "$5" "$4")',
        'echo "    A: http://schemas.android.com/apk/res/android:versionCode(0x0101021b)=$code (Raw: \\"$code\\")"',
        "",
    ].join("\n"), { mode: 0o755 });
    const base = 50026114;
    fs.writeFileSync(path.join(dir, "AnkiQuest.apk"), String(base));
    const digits = { "armeabi-v7a": 1, "x86": 2, "arm64-v8a": 3, "x86_64": 4 };
    for (const [abi, digit] of Object.entries(digits)) {
        fs.writeFileSync(path.join(dir, "AnkiQuest-" + abi + ".apk"), String(digit * 100000000 + base));
    }
    const bundle = path.join(dir, "bundle");
    fs.mkdirSync(path.join(bundle, "base/manifest"), { recursive: true });
    fs.writeFileSync(path.join(bundle, "base/manifest/AndroidManifest.xml"), String(bundleCode));
    execFileSync("zip", ["-qr", "../AnkiQuest.aab", "base"], { cwd: bundle });
    const output = path.join(dir, "github-output");
    fs.writeFileSync(output, "");
    const env = { ...process.env, ANDROID_HOME: path.join(dir, "sdk"), GITHUB_OUTPUT: output, RELEASE: "26", NIGHTLY: "114", ABIS: Object.keys(digits).join(" ") };
    const run = () => execFileSync("bash", ["-euo", "pipefail", "-c", stepScript("Version code")], { cwd: dir, env, encoding: "utf8" });
    return { run, output };
}

test("the Play bundle's version code is above every APK's", (t) => {
    const { run, output } = runVersionCode(t, 950026114);
    run();
    assert.match(fs.readFileSync(output, "utf8"), /^code=50026114$/m);
});

test("a Play bundle with an ABI APK's version code fails", (t) => {
    // nightly 114's bundle: the armeabi-v7a code, which GitHub's armeabi-v7a APK also has.
    const { run } = runVersionCode(t, 150026114);
    assert.throws(run, (error) => /AnkiQuest\.aab has versionCode 150026114, expected 9 \* 10\^8 \+ 50026114/.test(error.stdout));
});
