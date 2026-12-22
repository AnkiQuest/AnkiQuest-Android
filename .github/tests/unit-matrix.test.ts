// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const workflow = fs.readFileSync(path.join(__dirname, "../workflows/tests_unit.yml"), "utf8").replaceAll("\r\n", "\n");
const unit = workflow.slice(workflow.indexOf("\n  unit:\n"));
const preparation = workflow.slice(workflow.indexOf("\n  matrix_prep:\n"), workflow.indexOf("\n  unit:\n"));
const script = preparation
    .match(/^ {10}script: \|\n((?: {12}.*\n|\n)+)/m)[1]
    .replace(/^ {12}/gm, " ");

function matrix(eventName, inputs = {}) {
    const result = vm.runInNewContext(`(function () { ${script} })()`, {
        context: { eventName },
        process: { env: { INPUTS: JSON.stringify(inputs) } },
        console: { log() {} },
    });
    return JSON.parse(JSON.stringify(result));
}

function expected(os, iteration) {
    return { os, include: os.map(os => ({ os, name: os.split("-")[0] })), iteration };
}

const platforms = ["ubuntu-latest", "windows-latest"];

function context(event, matrixResult = "skipped", matrixOutput = "", cancelled = false, code = "true") {
    return {
        github: { event_name: event },
        needs: {
            matrix_prep: { result: matrixResult, outputs: { matrix: matrixOutput } },
            changes: { result: code === "" ? "failure" : "success", outputs: { code } },
        },
        cancelled: () => cancelled,
        fromJSON: JSON.parse,
        fromJson: JSON.parse,
    };
}

// These workflow expressions use only string comparisons, boolean operators and JSON conversion.
// Their meaning for these operands is the same in JavaScript and GitHub Actions.
function condition(job, context) {
    const expression = job.match(/^ {4}if: \$\{\{ (.*?) \}\}$/m)?.[1];
    return expression === undefined || vm.runInNewContext(expression, context);
}

function expandedMatrix(context) {
    const yaml = unit.match(/^ {6}matrix: (.*)$/m)[1];
    const value = yaml === ">-"
        ? unit.match(/^ {6}matrix: >-\n((?: {8}.*\n)+)/m)[1].trim().replace(/\n +/g, " ")
        : yaml;
    return vm.runInNewContext(value.slice(3, -2).trim(), context);
}

test("only manual dispatch allocates the matrix preparation runner", () => {
    for (const event of ["pull_request", "merge_group", "push", "schedule"]) {
        assert.equal(condition(preparation, context(event)), false, event);
    }
    assert.equal(condition(preparation, context("workflow_dispatch")), true);
});

for (const event of ["pull_request", "merge_group"]) {
    test(`${event} keeps the required Ubuntu run 1 name and matrix`, () => {
        assert.match(unit, /^ {4}name: JUnit Tests \(\$\{\{ matrix\.name \}\} run \$\{\{ matrix\.iteration \}\}\)$/m);
        for (const code of ["true", "false", ""]) {
            const values = context(event, "skipped", "", false, code);
            assert.equal(condition(unit, values), true);
            assert.deepEqual(expandedMatrix(values), expected(["ubuntu-latest"], [1]));
        }
        assert.equal(condition(unit, context(event, "skipped", "", true)), false);
    });
}

for (const event of ["push", "schedule"]) {
    test(`${event} keeps Ubuntu and Windows`, () => {
        const values = context(event);
        assert.equal(condition(unit, values), true);
        assert.deepEqual(expandedMatrix(values), expected(platforms, [1]));
    });
}

test("manual choices match the supported runners", () => {
    const choices = [...workflow.matchAll(/^          - '(\[".*"\])'$/gm)].map(match => JSON.parse(match[1]));
    assert.deepEqual(choices, [platforms.slice().reverse(), ["windows-latest"], ["ubuntu-latest"]]);
    assert.doesNotMatch(workflow, /macos-latest/);
});

test("manual dispatch keeps the selected systems and repeats", () => {
    for (const os of [platforms.slice().reverse(), ...platforms.map(os => [os])]) {
        for (const iterations of [1, 5, 85]) {
            const actual = matrix("workflow_dispatch", {
                operatingSystems: JSON.stringify(os),
                iterations,
            });
            assert.deepEqual(actual, expected(os, Array.from({ length: iterations }, (_, i) => i + 1)));
            const values = context("workflow_dispatch", "success", JSON.stringify(actual));
            assert.equal(condition(unit, values), true);
            assert.deepEqual(expandedMatrix(values), actual);
        }
    }
});

test("failed preparation cannot run a dispatch using the default matrix", () => {
    for (const result of ["failure", "skipped", "cancelled"]) {
        assert.equal(condition(unit, context("workflow_dispatch", result)), false);
    }
    assert.equal(condition(unit, context("workflow_dispatch", "success")), false);
    assert.equal(condition(unit, context("workflow_dispatch", "success", "{}", true)), false);
});


test("manual dispatch rejects unsupported repeats before allocating the matrix", () => {
    for (const iterations of [0, -1, 1.5, 86]) {
        assert.throws(() => matrix("workflow_dispatch", {
            operatingSystems: JSON.stringify(["ubuntu-latest"]),
            iterations,
        }), /iterations/);
    }
});
