// SPDX-License-Identifier: AGPL-3.0-or-later
const crypto = require("node:crypto");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");

const root = path.resolve(__dirname, "../..");
const resources = path.join(root, "ankiquest-core/src/test/resources");
const data = require("../ankiquest_server_data.cjs");

function fixture(t) {
    const folder = fs.mkdtempSync(path.join(os.tmpdir(), "aq-server-data-"));
    t.after(() => fs.rmSync(folder, { recursive: true, force: true }));
    const app = path.join(folder, "app");
    const server = path.join(folder, "server");
    const res = path.join(app, "ankiquest-core/src/test/resources");
    for (const directory of [
        path.join(server, "docs/api/examples"),
        path.join(server, "tests/fixtures"),
        path.join(res, "ankiquest"),
        path.join(res, "ankiquest-api"),
    ]) {
        fs.mkdirSync(directory, { recursive: true });
    }
    fs.writeFileSync(path.join(server, "docs/api/examples/profile.json"), '{"xp": 5}\n');
    fs.writeFileSync(path.join(server, "docs/api/examples/README.md"), "notes\n");
    fs.writeFileSync(path.join(server, "tests/fixtures/clients.json"), '{"days": []}\n');
    fs.writeFileSync(path.join(res, "ankiquest-api/names.json"), '{"consumed":["profile"]}\n');
    return { app, server, res };
}

test("copy takes the exact bytes and keeps the catalog", t => {
    const { app, server, res } = fixture(t);
    data.copy(app, server);
    assert.equal(fs.readFileSync(path.join(res, "ankiquest-api/profile.json"), "utf8"), '{"xp": 5}\n');
    assert.equal(fs.readFileSync(path.join(res, "ankiquest/clients.json"), "utf8"), '{"days": []}\n');
    assert.equal(
        fs.readFileSync(path.join(res, "ankiquest-api/names.json"), "utf8"),
        '{"consumed":["profile"]}\n',
    );
    assert.ok(!fs.existsSync(path.join(res, "ankiquest-api/README.md")));
});

test("the server's companion poses are not copied; Art's are pinned instead", t => {
    const { app, server, res } = fixture(t);
    fs.writeFileSync(path.join(server, "tests/fixtures/companion_poses.json"), '{"core": ["face"]}\n');
    fs.writeFileSync(path.join(res, "ankiquest/companion_poses.json"), '{"core": ["stale"]}\n');
    data.copy(app, server);
    assert.ok(!fs.existsSync(path.join(res, "ankiquest/companion_poses.json")));
});

test("the art poses are downloaded from the pinned release and checked", async t => {
    const { app, res } = fixture(t);
    const poses = '{"core": ["face", "asleep"]}\n';
    const sha = crypto.createHash("sha256").update(poses).digest("hex");
    const pin = path.join(app, "ankiquest-art.json");
    fs.writeFileSync(pin, JSON.stringify({ "tag": "art-11", "assets": { "poses.json": sha } }));
    const downloads = [];
    const fetched = url => {
        downloads.push(url);
        return poses;
    };
    await data.pinnedPoses(app, fetched);
    assert.deepEqual(downloads, ["https://github.com/AnkiQuest/AnkiQuest-Art/releases/download/art-11/poses.json"]);
    assert.equal(fs.readFileSync(path.join(res, "ankiquest-art/poses.json"), "utf8"), poses);

    fs.writeFileSync(pin, JSON.stringify({ "tag": "art-11", "assets": { "poses.json": "0".repeat(64) } }));
    fs.unlinkSync(path.join(res, "ankiquest-art/poses.json"));
    await assert.rejects(() => data.pinnedPoses(app, fetched), /SHA-256/);
    assert.ok(!fs.existsSync(path.join(res, "ankiquest-art/poses.json")));

    fs.writeFileSync(pin, JSON.stringify({ "tag": null, "assets": {} }));
    await assert.rejects(() => data.pinnedPoses(app, fetched), /AnkiQuest-Art release/);

    // A pin that names a release but no poses.json entry names nothing to download.
    fs.writeFileSync(pin, JSON.stringify({ "tag": "art-11", "assets": {} }));
    await assert.rejects(() => data.pinnedPoses(app, fetched), /pins no SHA-256/);
});

test("the pose list retries a timeout, rate limit or server failure at the same URL", async t => {
    const { app, res } = fixture(t);
    const poses = '{"core": ["face", "asleep"]}\n';
    const sha = crypto.createHash("sha256").update(poses).digest("hex");
    fs.writeFileSync(path.join(app, "ankiquest-art.json"), JSON.stringify({ "tag": "art-11", "assets": { "poses.json": sha } }));
    for (const status of [408, 429, 503]) {
        const urls = [];
        const requestTimes = [];
        const fetch = t.mock.method(globalThis, "fetch", async url => {
            urls.push(String(url));
            requestTimes.push(performance.now());
            return urls.length === 1 ? new Response("busy", { status }) : new Response(poses);
        });
        assert.equal(await data.pinnedPoses(app), "art-11");
        assert.equal(urls.length, 2);
        assert.equal(urls[0], urls[1]);
        assert.ok(requestTimes[1] - requestTimes[0] >= 900, `HTTP ${status} was retried too soon`);
        const target = path.join(res, "ankiquest-art/poses.json");
        assert.equal(fs.readFileSync(target, "utf8"), poses);
        fs.unlinkSync(target);
        fetch.mock.restore();
    }
});

test("the download deadline covers the response body and a dropped transfer is retried once", async t => {
    const { app, res } = fixture(t);
    const poses = '{"core":["face"]}';
    const sha = crypto.createHash("sha256").update(poses).digest("hex");
    fs.writeFileSync(path.join(app, "ankiquest-art.json"), JSON.stringify({ tag: "art-11", assets: { "poses.json": sha } }));
    const signals = [];
    t.mock.method(globalThis, "fetch", async (_url, options) => {
        signals.push(options?.signal);
        if (signals.length === 1) {
            return new Response(new ReadableStream({ start(controller) { controller.error(new Error("transfer interrupted")); } }));
        }
        return new Response(poses);
    });
    await data.pinnedPoses(app);
    assert.equal(signals.length, 2);
    assert.ok(signals.every(signal => signal instanceof AbortSignal));
    assert.notEqual(signals[0], signals[1]);
    assert.equal(fs.readFileSync(path.join(res, "ankiquest-art/poses.json"), "utf8"), poses);
});

test("an expired asset redirect is renewed from the release URL and the checksum is verified", async t => {
    const { app, res } = fixture(t);
    const poses = '{"core": ["face"]}\n';
    const sha = crypto.createHash("sha256").update(poses).digest("hex");
    const pin = path.join(app, "ankiquest-art.json");
    const target = path.join(res, "ankiquest-art/poses.json");
    const url = "https://github.com/AnkiQuest/AnkiQuest-Art/releases/download/art-11/poses.json";
    const requests = [];
    t.mock.method(globalThis, "fetch", async request => {
        requests.push(String(request));
        return String(request) === url ? { ok: false, status: 618 } : new Response(poses);
    });

    fs.writeFileSync(pin, JSON.stringify({ tag: "art-11", assets: { "poses.json": "0".repeat(64) } }));
    await assert.rejects(() => data.pinnedPoses(app), /SHA-256/);
    assert.ok(!fs.existsSync(target));

    fs.writeFileSync(pin, JSON.stringify({ tag: "art-11", assets: { "poses.json": sha } }));
    assert.equal(await data.pinnedPoses(app), "art-11");
    assert.equal(fs.readFileSync(target, "utf8"), poses);
    assert.deepEqual([requests[0], requests[2]], [url, url]);
    assert.equal(requests.length, 4);
    for (const refreshed of [requests[1], requests[3]]) {
        const fresh = new URL(refreshed);
        assert.ok(fresh.search);
        fresh.search = "";
        assert.equal(fresh.href, url);
    }
    assert.notEqual(requests[1], requests[3]);
});

test("repeated expired redirects stop without writing the pose list", async t => {
    const { app, res } = fixture(t);
    fs.writeFileSync(path.join(app, "ankiquest-art.json"), JSON.stringify({ tag: "art-11", assets: { "poses.json": "0".repeat(64) } }));
    const mocked = t.mock.method(globalThis, "fetch", async () => ({ ok: false, status: 618 }));
    await assert.rejects(() => data.pinnedPoses(app), /HTTP 618/);
    assert.equal(mocked.mock.callCount(), 2);
    assert.ok(!fs.existsSync(path.join(res, "ankiquest-art/poses.json")));
});

test("the pose list writer refuses symlinks at its new resource path", { skip: process.platform === "win32" }, async t => {
    const { app, res } = fixture(t);
    const poses = '{"core": ["face"]}\n';
    const sha = crypto.createHash("sha256").update(poses).digest("hex");
    fs.writeFileSync(path.join(app, "ankiquest-art.json"), JSON.stringify({ tag: "art-11", assets: { "poses.json": sha } }));

    const art = path.join(res, "ankiquest-art");
    const fixtureFolder = fs.mkdtempSync(path.join(app, "test-art-"));
    const unchanged = path.join(fixtureFolder, "poses.json");
    fs.writeFileSync(unchanged, "{}\n");

    fs.symlinkSync(fixtureFolder, art, "dir");
    await assert.rejects(() => data.pinnedPoses(app, async () => poses), /cannot be symlinks/);
    fs.unlinkSync(art);
    fs.mkdirSync(art);
    fs.symlinkSync(unchanged, path.join(art, "poses.json"));
    await assert.rejects(() => data.pinnedPoses(app, async () => poses), /cannot be symlinks/);
    assert.equal(fs.readFileSync(unchanged, "utf8"), "{}\n");
});

test("a wrong pin fails the download at once", async t => {
    const { app, res } = fixture(t);
    const sha = crypto.createHash("sha256").update("x").digest("hex");
    fs.writeFileSync(path.join(app, "ankiquest-art.json"), JSON.stringify({ "tag": "art-11", "assets": { "poses.json": sha } }));
    const downloaded = globalThis.fetch;
    t.after(() => { globalThis.fetch = downloaded; });
    let calls = 0;
    globalThis.fetch = async () => {
        calls++;
        return new Response("gone", { status: 404 });
    };
    await assert.rejects(() => data.pinnedPoses(app), /HTTP 404/);
    assert.equal(calls, 1);
    assert.ok(!fs.existsSync(path.join(res, "ankiquest-art/poses.json")));
});

test("a second copy removes examples the server dropped and adds new ones", t => {
    const { app, server, res } = fixture(t);
    data.copy(app, server);
    fs.writeFileSync(path.join(server, "docs/api/examples/new_feature.json"), "{}\n");
    fs.unlinkSync(path.join(server, "docs/api/examples/profile.json"));
    data.copy(app, server);
    assert.deepEqual(fs.readdirSync(path.join(res, "ankiquest-api")).sort(), ["names.json", "new_feature.json"]);
});

test("bad or empty server data changes nothing", t => {
    const { app, server, res } = fixture(t);
    data.copy(app, server);
    fs.writeFileSync(path.join(server, "docs/api/examples/profile.json"), '{"xp": 8}\n');
    fs.writeFileSync(path.join(server, "tests/fixtures/clients.json"), "not json");
    assert.throws(() => data.copy(app, server));
    assert.equal(fs.readFileSync(path.join(res, "ankiquest-api/profile.json"), "utf8"), '{"xp": 5}\n');
    fs.writeFileSync(path.join(server, "tests/fixtures/clients.json"), "{}");
    fs.unlinkSync(path.join(server, "docs/api/examples/profile.json"));
    assert.throws(() => data.copy(app, server), /No JSON data/);
    fs.writeFileSync(path.join(server, "docs/api/examples/names.json"), "{}");
    assert.throws(() => data.copy(app, server), /must not replace/);
});

test("refs and arguments are checked", () => {
    assert.equal(data.serverRef(), "master");
    assert.equal(data.serverRef("feature/coordinated-change"), "feature/coordinated-change");
    assert.throws(() => data.serverRef("--upload-pack=x"), /Invalid server ref/);
    assert.throws(() => data.serverRef("master\nref=other"), /Invalid server ref/);
    assert.deepEqual(data.parse([]), { ref: "master", server: undefined });
    assert.deepEqual(data.parse(["--ref", "topic", "../server"]), { ref: "topic", server: "../server" });
    assert.throws(() => data.parse(["a", "b"]), /Use fetch/);
});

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
        const fetch = workflow.indexOf("node .github/ankiquest_server_data.cjs fetch");
        assert.ok(fetch > 0, `${name} does not fetch server data`);
        assert.ok(fetch < workflow.indexOf("./gradlew"), `${name} runs Gradle before fetching server data`);
    }
});
