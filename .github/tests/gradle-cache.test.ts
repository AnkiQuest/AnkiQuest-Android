// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");
const vm = require("node:vm");

const action = fs.readFileSync(path.join(__dirname, "../actions/gradle-cache/action.yml"), "utf8");

// Cache poisoning: nothing a pull request runs may reach a cache that master restores.
test("only master pushes save the cache", () => {
    const save = action.match(/- name: Save the Gradle cache\n((?: {6,}.*\n)*)/)[1];
    assert.match(save, /github\.event_name == 'push' && github\.ref == 'refs\/heads\/master'/);
    assert.match(save, /uses: actions\/cache\/save@/);
    assert.doesNotMatch(action, /uses: actions\/cache@/);
});

const hash = "a".repeat(64);
const unitKey = "gradle-v1-Linux-unit-" + hash;

// Evaluate the actual key expressions rather than maintaining a second cache-key format.
function context(group, ref, matchedKey = "", mode = "restore") {
    return {
        runner: { os: "Linux" },
        github: { ref },
        inputs: { group, mode },
        steps: { restore: { outputs: { "cache-matched-key": matchedKey } } },
        format: (pattern, ...args) => pattern.replace(/\{(\d+)\}/g, (_, i) => args[i]),
        hashFiles: (...paths) => {
            assert.deepEqual(paths, ["**/*.gradle.kts", "**/*.gradle", "gradle/libs.versions.toml", "gradle/wrapper/gradle-wrapper.properties"]);
            return hash;
        },
    };
}

function render(value, values) {
    return value.replace(/\$\{\{\s*(.*?)\s*\}\}/g, (_, expression) => vm.runInNewContext(expression, values));
}

function step(name) {
    return action.split("- name: " + name + "\n")[1]?.split("\n    - name: ")[0];
}

function cacheKeys(group, ref) {
    const restore = step("Restore the Gradle cache");
    const values = context(group, ref);
    return {
        primary: render(restore.match(/^ {8}key: (.*)$/m)[1], values),
        fallback: render(restore.match(/^ {8}restore-keys: (.*)$/m)[1], values),
    };
}

function fallbackKey(values) {
    const fallback = step("Restore current unit dependency cache");
    if (!fallback || !vm.runInNewContext(fallback.match(/^ {6}if: (.*)$/m)[1], values)) {
        return null;
    }
    assert.doesNotMatch(fallback, /restore-keys:/);
    return render(fallback.match(/^ {8}key: (.*)$/m)[1], values);
}

test("a screenshot miss can reuse only the current unit dependency cache", () => {
    for (const ref of ["refs/pull/42/merge", "refs/heads/gh-readonly-queue/master/pr-42"]) {
        assert.equal(fallbackKey(context("screenshot", ref)), unitKey);
        for (const match of ["gradle-v1-Linux-screenshot-" + hash, "gradle-v1-Linux-screenshot-older"]) {
            assert.equal(fallbackKey(context("screenshot", ref, match)), null);
        }
        assert.equal(fallbackKey(context("screenshot", ref, "", "save")), null);
    }
});

test("master never saves the unit dependencies in the screenshot cache", () => {
    assert.equal(fallbackKey(context("screenshot", "refs/heads/master")), null);
});

test("all groups retain their original primary and prefix lookup policy", () => {
    for (const group of ["screenshot", "unit", "lint", "emulator"]) {
        const prefix = "gradle-v1-Linux-" + group + "-";
        const primary = prefix + hash;
        assert.deepEqual(cacheKeys(group, "refs/pull/42/merge"), { primary, fallback: prefix });
        assert.deepEqual(cacheKeys(group, "refs/heads/master"), { primary, fallback: "" });
        if (group !== "screenshot") {
            assert.equal(fallbackKey(context(group, "refs/pull/42/merge")), null);
            assert.equal(fallbackKey(context(group, "refs/heads/master")), null);
        }
    }
});

test("a fallback hit never changes the writer's key, hit output, or dependency paths", () => {
    assert.match(action, /value: \$\{\{ steps\.restore\.outputs\.cache-primary-key \}\}/);
    assert.match(action, /value: \$\{\{ steps\.restore\.outputs\.cache-hit \}\}/);
    const save = step("Save the Gradle cache");
    assert.match(save, /inputs\.hit != 'true'/);
    assert.match(save, /key: \$\{\{ inputs\.key \}\}/);
    const paths = [...action.matchAll(/^ {8}path: \|\n((?: {10}.*\n)+)/gm)].map(match => match[1]);
    assert.equal(paths.length, 3);
    assert.ok(paths.every(value => value === paths[0]));
    assert.match(paths[0], /\/caches\/modules-2\n/);
    assert.match(paths[0], /\/wrapper\/dists\n/);
});

test("CodeQL retries transient dependency requests without introducing build-state caches", () => {
    const codeql = fs.readFileSync(path.join(__dirname, "../workflows/codeql.yml"), "utf8");
    const screenshots = fs.readFileSync(path.join(__dirname, "../workflows/screenshot_compare.yml"), "utf8");
    const retry = screenshots.match(/^ {2}GRADLE_OPTS: (.*)$/m)[1];
    assert.equal(codeql.match(/^ {2}GRADLE_OPTS: (.*)$/m)?.[1], retry);
    assert.doesNotMatch(codeql, /uses: (?:actions\/cache|gradle\/actions\/setup-gradle|\.\/\.github\/actions\/gradle-cache)/);
    assert.match(codeql, /\.\/gradlew assemblePlayRelease -x lintVitalPlayRelease/);
    assert.match(codeql, /\.\/gradlew --stop/);
});
