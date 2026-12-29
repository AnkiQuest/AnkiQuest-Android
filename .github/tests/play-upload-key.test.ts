// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const { execFileSync, spawnSync } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");

const workflow = fs.readFileSync(path.join(__dirname, "../workflows/publish.yml"), "utf8").replaceAll("\r\n", "\n");
const STEP = "Sign the app bundle with the Play upload key";
const PLAY_UPLOAD_SHA1 = "EF:30:74:B5:B7:2C:D3:CD:A1:98:7F:8C:D9:E1:5B:6A:30:B1:83:9F";
const PASSWORD = "test-password";

// The body of one step, from its name to the next step.
function step(name) {
    const body = workflow.split(`      - name: ${name}\n`)[1]?.split("\n      - ")[0];
    assert.ok(body, `the build must have a "${name}" step`);
    return body;
}

// The step's run script, unindented.
function script(name) {
    const run = step(name).match(/        run: \|\n((?: {10}[^\n]*\n|\n)*)/);
    assert.ok(run, "Missing script for " + name);
    return run[1].split("\n").map(line => line.slice(10)).join("\n");
}

// A keystore with one RSA key under the alias, and its certificate's SHA-1.
function keystore(dir, name, alias) {
    const file = path.join(dir, name + ".jks");
    execFileSync("keytool", ["-genkeypair", "-keystore", file, "-storetype", "PKCS12", "-alias", alias,
        "-keyalg", "RSA", "-keysize", "2048", "-validity", "1", "-dname", "CN=" + name,
        "-storepass", PASSWORD, "-keypass", PASSWORD]);
    const listing = execFileSync("keytool", ["-list", "-v", "-keystore", file, "-alias", alias, "-storepass", PASSWORD], { encoding: "utf8" });
    return { file, sha1: listing.match(/^\s*SHA1: ([0-9A-F:]+)$/m)[1] };
}

// A bundle signed by the release key, as Gradle and the APK signing leave it, with a signature
// file of the app's own under base/root/META-INF/.
function bundle(t) {
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), "ankiquest-aab-"));
    t.after(() => fs.rmSync(dir, { recursive: true, force: true }));
    fs.mkdirSync(path.join(dir, "aab/base/manifest"), { recursive: true });
    fs.mkdirSync(path.join(dir, "aab/base/root/META-INF"), { recursive: true });
    fs.writeFileSync(path.join(dir, "aab/base/manifest/AndroidManifest.xml"), "manifest");
    fs.writeFileSync(path.join(dir, "aab/base/root/META-INF/APP.SF"), "the app's own");
    execFileSync("zip", ["-qr", "../AnkiQuest.aab", "base"], { cwd: path.join(dir, "aab") });
    const release = keystore(dir, "release", "ankiquest");
    execFileSync("jarsigner", ["-keystore", release.file, "-storepass", PASSWORD, "-keypass", PASSWORD,
        path.join(dir, "AnkiQuest.aab"), "ankiquest"], { stdio: "ignore" });
    return { dir, release };
}

// Runs the step in dir with the given upload key and expected fingerprint.
function sign(dir, keystoreFile, sha1) {
    return spawnSync("bash", ["-euo", "pipefail", "-c", script(STEP)], {
        cwd: dir,
        env: {
            ...process.env,
            RUNNER_TEMP: dir,
            PLAY_UPLOAD_KEYSTORE: keystoreFile ? fs.readFileSync(keystoreFile).toString("base64") : "",
            PLAY_UPLOAD_KEY_PASSWORD: keystoreFile ? PASSWORD : "",
            UPLOAD_CERTIFICATE_SHA1: sha1,
        },
        encoding: "utf8",
    });
}

function signers(file) {
    const printed = execFileSync("keytool", ["-printcert", "-jarfile", file], { encoding: "utf8" });
    return [...printed.matchAll(/^\s*SHA1: ([0-9A-F:]+)$/gm)].map(match => match[1]);
}

test("the release job signs the bundle with the Play upload key, after the APKs", () => {
    const body = step(STEP);
    assert.match(body, /if: steps\.sign\.outputs\.signed == 'true'\n/);
    assert.match(body, /PLAY_UPLOAD_KEYSTORE: \$\{\{ secrets\.PLAY_UPLOAD_KEYSTORE \}\}\n/);
    assert.match(body, /PLAY_UPLOAD_KEY_PASSWORD: \$\{\{ secrets\.PLAY_UPLOAD_KEY_PASSWORD \}\}\n/);
    assert.ok(body.includes(`UPLOAD_CERTIFICATE_SHA1: ${PLAY_UPLOAD_SHA1}\n`));
    assert.doesNotMatch(body, /ANKIQUEST_KEY/, "the AnkiQuest key never signs the bundle");
    assert.ok(workflow.indexOf("- name: Sign with the AnkiQuest release key") < workflow.indexOf(`- name: ${STEP}`));
    assert.ok(workflow.indexOf(`- name: ${STEP}`) < workflow.indexOf("uses: actions/upload-artifact"));
    const releaseJob = workflow.split("\n  release_app:\n")[1].split("\n  play:\n")[0];
    assert.match(releaseJob, /^ {4}environment: release$/m, "the upload key lives in the release environment");
});

test("the play job uploads the release job's bundle as it is", () => {
    const play = workflow.split("\n  play:\n")[1];
    assert.match(play, /releaseFiles: dist\/AnkiQuest\.aab\n/);
    assert.doesNotMatch(play, /jarsigner|PLAY_UPLOAD_KEY/);
});

test("the bundle ends up with the upload key's signature alone", (t) => {
    const { dir, release } = bundle(t);
    const upload = keystore(dir, "upload", "upload");
    assert.deepEqual(signers(path.join(dir, "AnkiQuest.aab")), [release.sha1]);
    const run = sign(dir, upload.file, upload.sha1);
    assert.equal(run.status, 0, run.stdout + run.stderr);
    assert.deepEqual(signers(path.join(dir, "AnkiQuest.aab")), [upload.sha1]);
    const entries = execFileSync("unzip", ["-Z1", path.join(dir, "AnkiQuest.aab")], { encoding: "utf8" });
    assert.match(entries, /^base\/root\/META-INF\/APP\.SF$/m, "the app's own META-INF stays");
    assert.match(entries, /^META-INF\/UPLOAD\.SF$/m);
    assert.doesNotMatch(entries, /^META-INF\/ANKIQUES\.SF$/m, "the release key's signature goes");
    assert.ok(!run.stdout.includes(PASSWORD) && !run.stderr.includes(PASSWORD));
});

test("a build without the upload key fails instead of publishing an unusable bundle", (t) => {
    const { dir } = bundle(t);
    const run = sign(dir, null, PLAY_UPLOAD_SHA1);
    assert.equal(run.status, 1);
    assert.match(run.stdout, /::error::PLAY_UPLOAD_KEYSTORE and PLAY_UPLOAD_KEY_PASSWORD must be set/);
});

test("a key other than Play's upload key fails", (t) => {
    const { dir } = bundle(t);
    const other = keystore(dir, "other", "upload");
    const run = sign(dir, other.file, PLAY_UPLOAD_SHA1);
    assert.equal(run.status, 1);
    assert.match(run.stdout, /::error::AnkiQuest\.aab must carry the upload key's signature alone/);
    assert.ok(run.stdout.includes(other.sha1));
});
