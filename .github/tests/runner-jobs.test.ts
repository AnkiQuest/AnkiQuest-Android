// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

function workflow(name) {
    return fs.readFileSync(path.join(__dirname, "../workflows", name + ".yml"), "utf8").replaceAll("\r\n", "\n");
}

function job(text, id) {
    return text.split("\n  " + id + ":\n")[1].split(/\n  \w+:/)[0];
}

// These conditions only compare event names, job results and string outputs.
function enabled(job, context) {
    const condition = job.match(/^    if: \$\{\{ (.+) \}\}$/m)?.[1];
    return !condition || vm.runInNewContext(condition, context);
}

const changes = ["pull_request", "merge_group", "push"];
const full = ["workflow_dispatch", "schedule"];
for (const name of ["lint", "tests_unit", "tests_emulator"]) {
    test(name + " only allocates a change detector for events with a diff", () => {
        const detector = job(workflow(name), "changes");
        for (const event of [...changes, ...full]) {
            assert.equal(enabled(detector, { github: { event_name: event } }), changes.includes(event), event);
        }
    });
}

const emulator = workflow("tests_emulator");
const preparation = job(emulator, "matrix_prep");
const tests = job(emulator, "emulator_test");

function context(event, code, result = "skipped", matrix = "") {
    return {
        github: { event_name: event },
        needs: { changes: { outputs: { code } }, matrix_prep: { result, outputs: { matrix } } },
        cancelled: () => false,
        fromJSON: JSON.parse,
        fromJson: JSON.parse,
    };
}

function selectedMatrix(values) {
    const expression = tests.match(/^      matrix: \$\{\{ *(.+?) *\}\}$/m)[1];
    return vm.runInNewContext(expression, values);
}

test("per-change runs keep the API 36 phone and skip matrix preparation", () => {
    for (const event of changes) {
        const values = context(event, "true");
        assert.equal(enabled(preparation, values), false);
        assert.equal(enabled(tests, values), true);
        assert.equal(enabled(tests, context(event, "false")), false);
        assert.equal(enabled(tests, context(event, "")), true);
        assert.equal(enabled(tests, { ...values, cancelled: () => true }), false);
        assert.deepEqual(selectedMatrix(values), {
            iteration: [0], "api-level": [36], arch: ["x86_64"], target: ["google_apis"],
            "first-boot-delay": [600], device: ["phone"],
        });
    }
});

function fullMatrix(event, iterations) {
    const script = preparation.match(/^          script: \|\n((?: {12}.*\n|\n)+)/m)[1];
    return vm.runInNewContext("(function () {" + script + "})()", {
        context: { eventName: event },
        process: { env: { INPUTS: JSON.stringify({ iterations }) } },
    });
}

test("scheduled and manual runs require a successful full matrix", () => {
    for (const event of full) {
        const values = context(event, "", "success", JSON.stringify(fullMatrix(event, 2)));
        assert.equal(enabled(preparation, values), true);
        assert.equal(enabled(tests, values), true);
        const matrix = selectedMatrix(values);
        assert.deepEqual(matrix.iteration, event === "schedule" ? [0] : [0, 1]);
        assert.deepEqual(matrix["api-level"], [36, "37.0"]);
        assert.deepEqual(matrix.target, ["google_apis", "google_apis_ps16k"]);
        assert.deepEqual(matrix.include.map(row => row.device), matrix.iteration.map(() => "tablet"));
        for (const result of ["failure", "skipped", "cancelled", "success"]) {
            assert.equal(enabled(tests, context(event, "", result)), false, result);
        }
    }
});

test("each repeat must fit four phones and a tablet within the matrix limit", () => {
    const matrix = fullMatrix("workflow_dispatch", 51);
    assert.equal(matrix.iteration.length * matrix["api-level"].length * matrix.target.length + matrix.include.length, 255);
    for (const count of [0, -1, 1.5, 52, 256]) {
        assert.throws(() => fullMatrix("workflow_dispatch", count), /iterations/);
    }
});
