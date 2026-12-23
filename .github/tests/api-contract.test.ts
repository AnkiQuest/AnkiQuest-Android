// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const { execFileSync, spawnSync } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");

const root = path.join(__dirname, "../..");
const script = path.join(root, ".github/api_contract.py");
const contractClass = "com.ichi2.anki.ankiquest.AnkiquestApiContractTest";
const source = "AnkiDroid/src/test/java/com/ichi2/anki/ankiquest/AnkiquestApiContractTest.kt";
const resources = "ankiquest-core/src/test/resources";
const task = "testPlayDebugUnitTest";
const report = `AnkiDroid/build/test-results/${task}/TEST-${contractClass}.xml`;
const failure = '<failure message="expected">stack</failure>';

function workflow(name) {
    return fs.readFileSync(path.join(root, ".github/workflows", name + ".yml"), "utf8").replaceAll("\r\n", "\n");
}

function write(folder, name, text, mode = 0o644) {
    const file = path.join(folder, name);
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, text, { mode });
}

function inFolder(action) {
    const folder = fs.mkdtempSync(path.join(os.tmpdir(), "api-contract-"));
    try {
        return action(folder);
    } finally {
        fs.rmSync(folder, { recursive: true, force: true });
    }
}

// `results` is a list of [test name, child elements].
function xml(results, { tests = results.length, name = contractClass } = {}) {
    const count = tag => results.filter(([, child]) => child.includes(`<${tag}`)).length;
    const cases = results.map(([test, child]) => `<testcase name="${test}" classname="${name}" time="0.1">${child}</testcase>`);
    return (
        `<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="${name}" tests="${tests}" skipped="${count("skipped")}" ` +
        `failures="${count("failure")}" errors="${count("error")}">\n${cases.join("\n")}\n` +
        '<system-out><![CDATA[<testcase name="printed"><failure >]]></system-out>\n</testsuite>\n'
    );
}

const kotlin = names => `class AnkiquestApiContractTest {\n${names.map(name => `    @Test\n    fun \`${name}\`() =\n        runBlocking {}\n`).join("\n")}}\n`;
const passed = [
    ["signs in", ""],
    ["reads reminders", ""],
];

function check(text, code = kotlin(["signs in", "reads reminders"])) {
    return inFolder(folder => {
        write(folder, source, code);
        if (text !== null) {
            write(folder, report, text);
        }
        const result = spawnSync("python3", [script, "check", task], { cwd: folder, encoding: "utf8" });
        assert.ifError(result.error);
        assert.doesNotMatch(result.stderr, /Traceback/);
        return result;
    });
}

test("a complete report in which every contract test passed is accepted", () => {
    const { status, stdout } = check(xml(passed));
    assert.equal(stdout, "");
    assert.equal(status, 0);
});

const rejected = {
    "a missing report": [null, /No usable contract test results/],
    "an empty report": ["", /No usable contract test results/],
    "a report without tests": [xml([]), /did not run: signs in/],
    "a report cut off after its tests": [xml(passed).split("<system-out>")[0], /No usable contract test results/],
    "a skipped test": [xml([passed[0], ["reads reminders", "<skipped/>"]]), /skipped: reads reminders/],
    "a failed test": [xml([passed[0], ["reads reminders", failure]]), /failed: reads reminders/],
    "a test that did not run": [xml([passed[0]]), /did not run: reads reminders/],
    "a test the class does not have": [xml([...passed, ["reads moments", ""]]), /not in .*: reads moments/],
    "a test reported twice": [xml([...passed, passed[0]]), /more than once: signs in/],
    "fewer tests than declared": [xml(passed, { tests: 3 }), /declares/],
    "another class's report": [xml(passed, { name: "OtherTest" }), /not the contract test's/],
    "a test of another class": [xml(passed).replace(`classname="${contractClass}"`, 'classname="OtherTest"'), /not the contract test's: signs in/],
    "a test without a class": [xml(passed).replace(` classname="${contractClass}"`, ""), /not the contract test's: signs in/],
    "a test without a name": [xml([...passed, ["", ""]]), /without a name/],
    "tests inside the output": [
        xml(passed).replace(/<testcase[^]*<\/testcase>/, cases => `<system-out>${cases}</system-out>`),
        /declares/,
    ],
};
for (const [name, [text, message]] of Object.entries(rejected)) {
    test(`${name} is rejected`, () => {
        const { status, stdout } = check(text);
        assert.equal(status, 1);
        assert.match(stdout, /^::error /);
        assert.match(stdout, message);
    });
}

test("a test function whose name can't be read is rejected", () => {
    const { status, stdout } = check(xml(passed), kotlin(["signs in", "reads reminders"]) + "    @Test fun oneLine() {}\n");
    assert.equal(status, 1);
    assert.match(stdout, /could not read every test name/);
});

test("the names of the real contract tests can be read", () => {
    const code = fs.readFileSync(path.join(root, source), "utf8").replaceAll("\r\n", "\n");
    const names = [...code.matchAll(/^    fun `([^`]+)`\(/gm)].map(match => match[1]);
    assert.ok(names.length > 30);
    const escaped = names.map(name => [name.replaceAll("&", "&amp;").replaceAll('"', "&quot;"), ""]);
    assert.equal(check(xml(escaped), code).stdout, "");
});

// Stands in for Gradle on the base commit: copies the committed report and records the server data.
const GRADLE = `#!/usr/bin/env bash
mkdir -p "$(dirname "${report}")"
cp committed.xml "${report}"
cat ${resources}/ankiquest-api/profile.json ${resources}/ankiquest-api/names.json ${resources}/ankiquest/rule.json > "$RUNS"
exit 1
`;

test("the comparison names what also fails on the base with the same server data", () =>
    inFolder(folder => {
        const repo = path.join(folder, "repo");
        const git = (...args) =>
            execFileSync("git", ["-C", repo, "-c", "core.autocrlf=false", "-c", "user.name=test", "-c", "user.email=test@example.test", ...args]);
        write(repo, "gradlew", GRADLE, 0o755);
        write(repo, ".gitignore", `/${resources}/ankiquest/\n/${resources}/ankiquest-api/profile.json\nbuild/\n`);
        write(repo, `${resources}/ankiquest-api/names.json`, "base-catalog\n");
        write(repo, "committed.xml", xml([passed[0], ["reads reminders", failure]]));
        git("init", "--quiet");
        git("add", ".");
        git("update-index", "--chmod=+x", "gradlew");
        git("commit", "--quiet", "-m", "base");
        write(repo, `${resources}/ankiquest-api/names.json`, "new-catalog\n");
        git("commit", "--quiet", "-am", "change");
        write(repo, `${resources}/ankiquest-api/profile.json`, "fetched-example\n");
        write(repo, `${resources}/ankiquest/rule.json`, "fetched-rule\n");
        write(repo, report, xml([["signs in", failure], ["reads reminders", failure]]));

        const runs = path.join(folder, "runs");
        const result = spawnSync("python3", [script, "compare", task, "HEAD^1"], {
            cwd: repo,
            env: { ...process.env, RUNS: runs },
            encoding: "utf8",
        });
        assert.equal(result.status, 0, result.stderr);
        assert.match(result.stdout, /^::notice title=Also failing on the base commit::.*: reads reminders$/m);
        assert.match(result.stdout, /^::notice title=Failing only here::.*: signs in$/m);
        assert.equal(fs.readFileSync(runs, "utf8"), "fetched-example\nbase-catalog\nfetched-rule\n");
        assert.equal(git("worktree", "list").toString().trim().split("\n").length, 1, "the base checkout is removed");
    }));

test("the required unit test job runs the contract test with the others and checks its results", () => {
    const text = workflow("tests_unit");
    const unit = text.slice(text.indexOf("\n  unit:\n"));
    const run = unit.indexOf("run: ./gradlew :AnkiDroid:jacocoCiUnitTestReports --daemon");
    const checked = unit.indexOf(`run: python3 .github/api_contract.py check ${task}`);
    // The self-updating build's tests replace the reports.
    const replaced = unit.indexOf("- name: Test the self-updating build");
    assert.ok(run > 0 && run < checked && checked < replaced);
    assert.doesNotMatch(unit.slice(run, replaced), /continue-on-error|skipApiContract/);
    assert.doesNotMatch(fs.readFileSync(path.join(root, "AnkiDroid/build.gradle.kts"), "utf8"), /AnkiquestApiContractTest/);
});

test("the comparison can't turn a failed contract check green", () => {
    const text = workflow("ankiquest_api_contract");
    assert.doesNotMatch(text, /continue-on-error/);
    const step = text.split("- name: Compare with the base commit\n")[1].split("\n      - ")[0];
    assert.match(step, /if: failure\(\) && steps\.contract\.outcome == 'failure'/);
    assert.match(step, /api_contract\.py compare testFullDebugUnitTest HEAD\^1/);
    assert.match(text, /fetch-depth: 2/);
    assert.match(text, /ANKIQUEST_CHECK_SERVER_DEFAULTS: "true"\n        run: .*AnkiquestServerDefaultsTest/);
});
