// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const { spawnSync } = require("node:child_process");
const {
    mkdtemp,
    mkdir,
    readFile,
    readdir,
    rm,
    writeFile,
} = require("node:fs/promises");
const { tmpdir } = require("node:os");
const path = require("node:path");
const { test } = require("node:test");
const {
    TextReader,
    Uint8ArrayWriter,
    ZipReader,
    ZipWriter,
} = require("@zip.js/zip.js");
const { extractZip } = require("../dist/download");

async function workspace(t) {
    const dir = await mkdtemp(path.join(tmpdir(), "crowdin-test-"));
    t.after(() => rm(dir, { recursive: true, force: true }));
    return dir;
}

async function writeBundle(file, entries) {
    const archive = new ZipWriter(new Uint8ArrayWriter());
    for (const [name, text] of entries) {
        await archive.add(name, new TextReader(text));
    }
    await writeFile(file, await archive.close());
}

test("stages the configured Crowdin files and preserves their bytes", async (t) => {
    const dir = await workspace(t);
    const source = path.join(dir, "ankidroid.zip");
    const target = path.join(dir, "temp_dir");
    const xml = "<resources>Grüße 📚</resources>\r\n";
    const description = "Descrição\n";
    await writeBundle(source, [
        ["de/01-core.xml", xml],
        ["pt-BR/14-marketdescription.txt", description],
        ["de/notes.txt", "a project note"],
        ["unlisted/01-core.xml", "unlisted language"],
        ["README.txt", "export information"],
    ]);

    await extractZip(source, target);
    assert.deepEqual((await readdir(target)).sort(), ["de", "pt-BR"]);
    assert.deepEqual(await readdir(path.join(target, "de")), ["01-core.xml"]);
    assert.equal(await readFile(path.join(target, "de", "01-core.xml"), "utf8"), xml);
    assert.equal(
        await readFile(path.join(target, "pt-BR", "14-marketdescription.txt"), "utf8"),
        description,
    );

    await writeBundle(source, [["de/01-core.xml", "Aktualisiert"]]);
    await extractZip(source, target);
    assert.equal(
        await readFile(path.join(target, "de", "01-core.xml"), "utf8"),
        "Aktualisiert",
    );
});

test("an unreadable export fails and leaves the previous translation available", async (t) => {
    const dir = await workspace(t);
    const source = path.join(dir, "ankidroid.zip");
    const target = path.join(dir, "temp_dir");
    await mkdir(path.join(target, "de"), { recursive: true });
    const previous = path.join(target, "de", "01-core.xml");
    await writeFile(previous, "previous export");
    await writeFile(source, "download incomplete");
    await assert.rejects(extractZip(source, target));
    assert.equal(await readFile(previous, "utf8"), "previous export");

    const cli = spawnSync(
        process.execPath,
        [require.resolve("../dist/index"), "extract"],
        {
            cwd: dir,
            encoding: "utf8",
        },
    );
    assert.ifError(cli.error);
    assert.equal(cli.status, 1, cli.stderr);
});

test("refuses a translation marked as a link before reading its content", async (t) => {
    const dir = await workspace(t);
    const source = path.join(dir, "ankidroid.zip");
    const target = path.join(dir, "temp_dir");
    await writeBundle(source, [["de/01-core.xml", "Dokument"]]);
    // Exercise the metadata check without creating any filesystem links.
    t.mock.method(ZipReader.prototype, "getEntries", async () => [
        {
            filename: "de/01-core.xml",
            symlink: true,
            getData: () => assert.fail("Link content should not be read"),
        },
    ]);
    await assert.rejects(extractZip(source, target), /Expected a regular translation/);
    assert.deepEqual(await readdir(target), []);
});

test("checks all language directories before replacing a previous translation", async (t) => {
    const dir = await workspace(t);
    const source = path.join(dir, "ankidroid.zip");
    const target = path.join(dir, "temp_dir");
    await mkdir(path.join(target, "de"), { recursive: true });
    const previous = path.join(target, "de", "01-core.xml");
    await writeFile(previous, "previous export");
    await writeFile(path.join(target, "pt-BR"), "a file occupies this directory");
    await writeBundle(source, [
        ["de/01-core.xml", "Aktualisiert"],
        ["pt-BR/14-marketdescription.txt", "Descrição"],
    ]);

    await assert.rejects(extractZip(source, target));
    assert.equal(await readFile(previous, "utf8"), "previous export");
    assert.deepEqual((await readdir(target)).sort(), ["de", "pt-BR"]);
});
