// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const { execFile } = require("node:child_process");
const { createHash } = require("node:crypto");
const fs = require("node:fs");
const http = require("node:http");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");
const { promisify } = require("node:util");

const workflows = path.join(__dirname, "../workflows");
const action = fs.readFileSync(path.join(__dirname, "../actions/ankiquest-art-cache/action.yml"), "utf8");
const read = name => fs.readFileSync(path.join(workflows, name), "utf8");

// The workflows with a Gradle dependency cache (gradle-cache.test.cjs) build the app, so each
// unpacks the pinned companion drawables and keeps android-drawables.zip cached too.
const CACHED = [
    "ankiquest_api_contract.yml",
    "lint.yml",
    "screenshot_compare.yml",
    "screenshot_store.yml",
    "tests_emulator.yml",
    "tests_unit.yml",
];

test("every cached workflow restores the art cache once, before Gradle runs", () => {
    for (const name of CACHED) {
        const text = read(name);
        const uses = text.match(/uses: \.\/\.github\/actions\/ankiquest-art-cache/g) ?? [];
        assert.equal(uses.length, 1, name);
        const art = text.indexOf("uses: ./.github/actions/ankiquest-art-cache");
        const gradle = text.indexOf("uses: ./.github/actions/gradle-cache");
        assert.ok(gradle >= 0 && art > gradle, `${name}: the art cache follows the gradle-cache restore`);
        assert.ok(!/\.\/gradlew/.test(text.slice(gradle, art)), `${name}: Gradle runs before the art cache`);
    }
});

test("the art cache is keyed by the pinned SHA-256 of android-drawables.zip", () => {
    assert.match(action, /assets\['android-drawables\.zip'\]/);
    assert.match(action, /key: ankiquest-art-v1-\$\{\{ steps\.pin\.outputs\.sha \}\}/);
});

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

test("a cache miss renews an expired redirect and caches only the pinned bytes", async t => {
    const root = fs.mkdtempSync(path.join(os.tmpdir(), "aq-cache-download-"));
    t.after(() => fs.rmSync(root, { recursive: true, force: true }));
    fs.symlinkSync(path.resolve(__dirname, ".."), path.join(root, ".github"), "junction");
    const bytes = Buffer.from("pinned companion bundle");
    const hash = createHash("sha256").update(bytes).digest("hex");
    const release = "/AnkiQuest/AnkiQuest-Art/releases/download/art-11/android-drawables.zip";
    const calls = [];
    const statuses = [];
    const server = http.createServer((request, response) => {
        const url = new URL(request.url, "http://localhost");
        calls.push(url);
        if (statuses.length) {
            const status = statuses.shift();
            response.writeHead(status).end(status === 200 ? bytes : undefined);
            return;
        }
        if (url.pathname === release) {
            response.writeHead(302, { location: url.searchParams.has("refresh") ? "/fresh" : "/expired" });
        } else if (url.pathname === "/expired") {
            response.writeHead(618);
        }
        response.end(url.pathname === "/fresh" ? bytes : undefined);
    });
    await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
    t.after(() => new Promise(resolve => server.close(resolve)));

    // Run the action's actual cache-miss step against a local release with a short-lived redirect.
    const download = action.replaceAll("\r", "").split("    - name: Download the pinned art\n")[1]
        .split("\n    - name:")[0].split("      run: |\n")[1].replace(/^ {8}/gm, "")
        .replace("https://github.com", `http://127.0.0.1:${server.address().port}`);
    const run = sha => promisify(execFile)("bash", ["-ec", download], {
        cwd: root, env: { ...process.env, TAG: "art-11", SHA: sha },
    });
    await run(hash);
    assert.deepEqual(fs.readFileSync(path.join(root, ".ankiquest-art-cache", hash)), bytes);
    assert.deepEqual(calls.map(url => url.pathname), [release, "/expired", release, "/fresh"]);
    assert.equal(calls[0].search, "");
    assert.ok(calls[2].searchParams.get("refresh"));

    const wrongHash = "0".repeat(64);
    await assert.rejects(run(wrongHash), /does not have the pinned SHA-256/);
    assert.equal(fs.existsSync(path.join(root, ".ankiquest-art-cache", wrongHash)), false);

    // Keep the action's existing timeout and rate-limit retries within the same two attempts.
    for (const status of [408, 429]) {
        statuses.push(status, 200);
        const before = calls.length;
        await run(hash);
        assert.deepEqual(calls.slice(before).map(url => url.pathname + url.search), [release, release]);
    }
});

test("the build reads the cache folder the action fills", () => {
    assert.match(action, /ANKIQUEST_ART_CACHE=\.ankiquest-art-cache/);
    assert.match(fs.readFileSync(path.join(__dirname, "../../.gitignore"), "utf8"), /^\/\.ankiquest-art-cache\/$/m);
});
