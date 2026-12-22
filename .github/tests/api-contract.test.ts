// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const { execFileSync, spawnSync } = require("node:child_process");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");
const test = require("node:test");

const root = path.join(__dirname, "../..");
const script = path.join(root, ".github/test_api_contract.sh");
const workflow = fs.readFileSync(path.join(root, ".github/workflows/tests_unit.yml"), "utf8").replaceAll("\r\n", "\n");
const resources = "ankiquest-core/src/test/resources";

// Stands in for Gradle: writes the checkout's results.txt ("<test>=<result>" lines) as a JUnit
// report, or none if it is empty, and records the server data it was given.
const GRADLE = `#!/usr/bin/env bash
report=AnkiDroid/build/test-results/testPlayDebugUnitTest
mkdir -p "$report"
echo "$PWD $(cat ${resources}/ankiquest-api/profile.json ${resources}/ankiquest-api/names.json ${resources}/ankiquest/rule.json | tr '\\n' ' ')" >> "$RUNS"
if [ ! -s results.txt ]; then exit 1; fi
{
  echo '<testsuite name="contract">'
  while IFS='=' read -r name result; do
    echo "  <testcase name=\\"$name\\" classname=\\"contract\\" time=\\"0.1\\">"
    case "$result" in
      failed) echo '    <failure message="expected">stack</failure>' ;;
      skipped) echo '    <skipped/>' ;;
    esac
    echo '  </testcase>'
  done < results.txt
  echo '  <system-out><![CDATA[<testcase name="printed"><failure >]]></system-out>'
  echo '</testsuite>'
} > "$report/TEST-com.ichi2.anki.ankiquest.AnkiquestApiContractTest.xml"
if [ -e broken ] || grep -q '=failed' results.txt; then exit 1; fi
`;

function write(folder, name, text, mode = 0o644) {
    const file = path.join(folder, name);
    fs.mkdirSync(path.dirname(file), { recursive: true });
    fs.writeFileSync(file, text, { mode });
}

const lines = results => Object.entries(results).map(([name, result]) => `${name}=${result}\n`).join("");

// Runs the script on a change whose tests end as `change`, on a base whose tests end as `base`.
function run({ change, base = {}, compare = true, broken = false }) {
    const folder = fs.mkdtempSync(path.join(os.tmpdir(), "api-contract-"));
    const repo = path.join(folder, "repo");
    const git = (...args) =>
        execFileSync("git", ["-C", repo, "-c", "core.autocrlf=false", "-c", "user.name=test", "-c", "user.email=test@example.test", ...args]);
    try {
        write(repo, "gradlew", GRADLE, 0o755);
        write(repo, ".gitignore", `/${resources}/ankiquest/\n/${resources}/ankiquest-api/profile.json\nbuild/\n`);
        write(repo, `${resources}/ankiquest-api/names.json`, "base-catalog\n");
        write(repo, "results.txt", lines(base));
        git("init", "--quiet");
        git("add", ".");
        git("update-index", "--chmod=+x", "gradlew");
        git("commit", "--quiet", "-m", "base");
        write(repo, `${resources}/ankiquest-api/names.json`, "new-catalog\n");
        write(repo, "results.txt", lines(change));
        if (broken) {
            write(repo, "broken", "");
        }
        git("add", ".");
        git("commit", "--quiet", "-m", "change");
        write(repo, `${resources}/ankiquest-api/profile.json`, "fetched-example\n");
        write(repo, `${resources}/ankiquest/rule.json`, "fetched-rule\n");

        const runs = path.join(folder, "runs");
        const result = spawnSync("bash", [script, ...(compare ? ["HEAD^1"] : [""])], {
            cwd: repo,
            env: { ...process.env, RUNS: runs },
            encoding: "utf8",
        });
        assert.ifError(result.error);
        assert.equal(git("worktree", "list").toString().trim().split("\n").length, 1, "the base checkout is removed");
        return {
            status: result.status,
            output: result.stdout,
            runs: fs.readFileSync(runs, "utf8").trim().split("\n").map(line => line.split(" ").slice(1).join(" ").trim()),
        };
    } finally {
        fs.rmSync(folder, { recursive: true, force: true });
    }
}

test("a passing contract test doesn't run the base", () => {
    const { status, runs } = run({ change: { "signs in": "passed" } });
    assert.equal(status, 0);
    assert.equal(runs.length, 1);
});

test("a server change that also fails the base only warns", () => {
    const results = { "signs in": "passed", "reads reminders": "failed" };
    const { status, output, runs } = run({ change: results, base: results });
    assert.equal(status, 0);
    assert.match(output, /^::warning .*: reads reminders$/m);
    assert.doesNotMatch(output, /::error/);
    assert.deepEqual(runs, [
        "fetched-example new-catalog fetched-rule",
        "fetched-example base-catalog fetched-rule",
    ]);
});

test("a regression fails, also next to a server change", () => {
    const base = { "signs in": "passed", "reads reminders": "failed" };
    for (const change of [
        { "signs in": "failed", "reads reminders": "passed" },
        { "signs in": "failed", "reads reminders": "failed" },
        { "signs in": "skipped", "reads reminders": "failed" },
    ]) {
        const { status, output } = run({ change, base });
        assert.equal(status, 1);
        assert.match(output, /^::error .*: signs in$/m);
    }
});

test("a new test that fails is a regression", () => {
    const { status, output } = run({
        change: { "signs in": "passed", "reads moments": "failed" },
        base: { "signs in": "passed" },
    });
    assert.equal(status, 1);
    assert.match(output, /^::error .*: reads moments$/m);
});

test("a run that couldn't finish never passes", () => {
    const passed = { "signs in": "passed" };
    const drift = { "signs in": "passed", "reads reminders": "failed" };
    // No results here, none on the base, a crash after some tests, and a failure outside the tests.
    assert.equal(run({ change: {}, base: passed }).status, 1);
    assert.equal(run({ change: {}, base: {} }).status, 1);
    assert.equal(run({ change: drift, base: {} }).status, 1);
    assert.equal(run({ change: { "reads reminders": "failed" }, base: drift }).status, 1);
    assert.equal(run({ change: passed, base: passed, broken: true }).status, 1);
});

test("without a base commit every failure counts", () => {
    const results = { "reads reminders": "failed" };
    const { status, runs } = run({ change: results, base: results, compare: false });
    assert.equal(status, 1);
    assert.equal(runs.length, 1);
});

test("the required unit test job runs the contract test it leaves out of the other tests", () => {
    const unit = workflow.slice(workflow.indexOf("\n  unit:\n"));
    const step = unit.split("- name: Test the API contract\n")[1]?.split("\n      - ")[0];
    assert.match(unit, /ORG_GRADLE_PROJECT_skipApiContract: "true"/);
    assert.match(step, /run: \.github\/test_api_contract\.sh "\$BASE"/);
    assert.match(step, /github\.event\.merge_group\.base_sha/);
    assert.match(step, /github\.event_name == 'pull_request' && 'HEAD\^1'/);
    assert.doesNotMatch(step, /continue-on-error/);
});
