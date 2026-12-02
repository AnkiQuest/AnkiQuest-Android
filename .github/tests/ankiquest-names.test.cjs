// SPDX-License-Identifier: AGPL-3.0-or-later
// AnkiQuest-Android produces nothing named com.ichi2.anki: no application id (every build is
// org.ankiquest.ankidroid), provider authority, declared permission, Maven group, intent
// action or meta-data the app declares, and no package of AnkiQuest's own code.
// Upstream AnkiDroid's packages and the api/ library (AnkiDroid's code, which other apps compile
// against) keep their names (#461). tools/ankiquest-packages does the package move.
const assert = require("node:assert/strict");
const { execFileSync } = require("node:child_process");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");

const root = path.join(__dirname, "../..");
const read = (file) => fs.readFileSync(path.join(root, file), "utf8");

// Joined, so tools/ankiquest-packages does not rewrite the name it guards against.
const OLD_PACKAGE = ["com", "ichi2", "anki", "ankiquest"].join(".");
const OLD_DIRECTORY = OLD_PACKAGE.replaceAll(".", "/");
const UPSTREAM = /com\.ichi2\.anki/;
const KEEP_MARKER = "ankiquest-packages: keep";
const KEEP_BEGIN = "ankiquest-packages: keep-begin";
const KEEP_END = "ankiquest-packages: keep-end";

// TODO(quest-28): remove; quest-25 compatibility, kept for quest-26 and quest-27
// The old names that still resolve for installs updated from quest-25 (quest25-upgrade.test.cjs):
// its components, workers and notification actions, plus the poll worker's stored name and the
// quest-24 bridge path. Nothing else may name the old package, and only the shim file may live in it.
const QUEST25_SHIMS = `AnkiDroid/src/main/java/${OLD_DIRECTORY}/AnkiquestQuest25.kt`;
const ALLOWED_NAMES = new Set([
    ...[
        "AnkiquestHomeActivity", "AnkiquestFriendsActivity", "AnkiquestFeedActivity", "AnkiquestChallengesActivity",
        "AnkiquestRecordsActivity", "AnkiquestHistoryActivity", "AnkiquestGalleryActivity", "AnkiquestShareActivity",
        "AnkiquestLeaderboardActivity", "AnkiquestProfileActivity", "AnkiquestCalendarActivity", "AnkiquestConquestActivity",
        "AnkiquestChangelogActivity", "AnkiquestCountdownsActivity", "AnkiquestWidgetConfig", "AnkiquestLauncher",
        "AnkiquestReplyReceiver", "AnkiquestWidget", "AnkiquestWidgetRefreshReceiver", "AnkiquestTransparentWidget",
        "AnkiquestStreakWidget", "AnkiquestClearStreakWidget",
        "AnkiquestIconDefault", "AnkiquestIconHappy", "AnkiquestIconWorried", "AnkiquestIconFrozen", "AnkiquestIconSleepy",
        "AnkiquestIconAnkiTanDefault", "AnkiquestIconAnkiTanHappy", "AnkiquestIconAnkiTanWorried", "AnkiquestIconAnkiTanSleepy",
        "AnkiquestIconAnkilopeDefault", "AnkiquestIconBlumaDefault", "AnkiquestIconPlain",
        "AnkiquestReplyWorker", "AnkiquestPollWorker",
    ].map((name) => `${OLD_PACKAGE}.${name}`),
    // The package itself: the shim file's package line, the AnkiquestQuest25 prefix and ProGuard's keep.
    OLD_PACKAGE,
    `${OLD_PACKAGE}.**`,
    // The quest-24 tag's source folder, read by the release guard.
    `AnkiDroid/src/main/java/${OLD_DIRECTORY}`,
]);

// Names of the old com.ichi2.anki.quest app that the new app needs to take over its settings
// (#432). Remove them when the move from com.ichi2.anki.quest is retired.
const MOVE_PERMISSION = "com.ichi2.anki.quest.permission.ANKIQUEST_MOVE";

// Not ours: AnkiDroid's library, the generated instructions and the rename tool itself.
const SKIPPED = [/^api\//, /^AGENTS\.md$/, /^CLAUDE\.md$/, /^tools\/ankiquest-packages\//];

const tracked = execFileSync("git", ["ls-files", "-z"], { cwd: root, encoding: "utf8" })
    .split("\0")
    .filter((file) => file && !SKIPPED.some((pattern) => pattern.test(file)))
    .filter((file) => fs.existsSync(path.join(root, file)));
const byName = (pattern) => tracked.filter((file) => pattern.test(file));

const gradleFiles = byName(/(^|\/)build\.gradle\.kts$/);
const manifests = byName(/(^|\/)AndroidManifest\.xml$/).filter((file) => !/\/src\/(test|androidTest)\//.test(file));
const sources = byName(/\.(kt|java)$/);

test("no build's application id starts with com.ichi2.anki", () => {
    for (const file of gradleFiles) {
        assert.doesNotMatch(read(file), /\bapplicationId\s*=\s*"com\.ichi2\.anki/, file);
    }
});

test("no Maven group starts with com.ichi2.anki", () => {
    for (const file of [...gradleFiles, "api/build.gradle.kts"]) {
        const text = read(file);
        assert.doesNotMatch(text, /^\s*group\s*=\s*"com\.ichi2\.anki/m, file);
        assert.doesNotMatch(text, /\bgroupId\s*=\s*"com\.ichi2\.anki/, file);
        assert.doesNotMatch(text, /coordinates\(\s*"com\.ichi2\.anki/, file);
    }
});

test("no provider authority or declared permission starts with com.ichi2.anki", () => {
    for (const file of manifests) {
        const text = read(file);
        for (const [, authorities] of text.matchAll(/android:authorities="([^"]*)"/g)) {
            assert.doesNotMatch(authorities, UPSTREAM, `${file}: ${authorities}`);
        }
        for (const [, name] of text.matchAll(/<permission\b[^>]*?android:name="([^"]*)"/g)) {
            if (name === MOVE_PERMISSION) {
                continue;
            }
            assert.doesNotMatch(name, UPSTREAM, `${file}: ${name}`);
        }
    }
});

// They are AnkiDroid's API contracts (#461).
test("the app declares none of AnkiDroid's intent actions or meta-data", () => {
    for (const file of manifests) {
        const text = read(file).replace(/<queries>[\s\S]*?<\/queries>/g, "");
        for (const [, name] of text.matchAll(/<(?:action|meta-data)\b[^>]*?android:name="([^"]*)"/g)) {
            assert.doesNotMatch(name, UPSTREAM, `${file}: ${name}`);
        }
    }
});

test("AnkiQuest code is in org.ankiquest", () => {
    for (const file of sources) {
        const declared = read(file).match(/^package\s+([\w.]+)/m)?.[1] ?? "";
        if (file === QUEST25_SHIMS) {
            continue;
        }
        assert.ok(!declared.startsWith(OLD_PACKAGE), `${file}: package ${declared}`);
        assert.ok(!file.includes(`/${OLD_DIRECTORY}/`), file);

        // Modules of AnkiQuest's own (ankiquest-core, ankiquest-ui) hold only org.ankiquest code.
        if (/^ankiquest-[^/]+\/src\//.test(file)) {
            assert.match(declared, /^org\.ankiquest(\.|$)/, file);
        }
    }
});

test("nothing names the old AnkiQuest package except the names kept for installed apps", () => {
    const text = byName(/\.(kt|kts|java|xml|pro|cjs|js|yml|yaml|md)$|META-INF\/services\//);
    // A name in the old package (a class, `.**` or the package alone) or the old source folder.
    const escaped = (text) => text.replace(/[.*+?^${}()|[\]\\/]/g, "\\$&");
    const spelled = new RegExp(`${escaped(OLD_PACKAGE)}(?:\\.\\w+|\\.\\*\\*)?|AnkiDroid/src/main/java/${escaped(OLD_DIRECTORY)}|${escaped(OLD_DIRECTORY)}`, "g");
    for (const file of text) {
        let kept = false;
        read(file)
            .split("\n")
            .forEach((line, index) => {
                if (line.includes(KEEP_BEGIN)) {
                    kept = true;
                }
                // Without backslashes, regex spellings such as com\\.ichi2 count too.
                const plain = line.replaceAll("\\", "");
                const names = plain.match(spelled) ?? [];
                if (names.length) {
                    const where = `${file}:${index + 1}: ${line.trim()}`;
                    assert.ok(kept || line.includes(KEEP_MARKER) || file === QUEST25_SHIMS, where);
                    for (const name of names) {
                        assert.ok(ALLOWED_NAMES.has(name), `${where}: ${name} is not a kept name`);
                    }
                }
                if (line.includes(KEEP_END)) {
                    kept = false;
                }
            });
    }
});
