// SPDX-License-Identifier: AGPL-3.0-or-later
// TODO(quest-29): remove all but the widget providers and launcher icons; quest-26 compatibility
// quest-25 (492995ef88) and quest-26 (1815c50843) registered AnkiQuest's components under the package its code had then. Placed
// widgets, launcher icons, shown notifications and queued replies name them, so every one of them
// still resolves after the package move. AnkiquestQuest25UpgradeTest checks the same on Android.
const assert = require("node:assert/strict");
const { execFileSync } = require("node:child_process");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");

const root = path.join(__dirname, "../..");
const read = (file) => fs.readFileSync(path.join(root, file), "utf8");

// Joined, so tools/ankiquest-packages does not rewrite the names this test is about.
const OLD = ["com", "ichi2", "anki", "ankiquest"].join(".");
const NEW = "org.ankiquest";
// The old-name releases an install can update from: the tags and the activities quest-26 had dropped.
const RELEASES = [
    { tag: "quest-25", retired: true },
    { tag: "quest-26", retired: false },
];
const SHIMS = `AnkiDroid/src/main/java/${OLD.replaceAll(".", "/")}/AnkiquestQuest25.kt`;

// Every AnkiQuest component quest-25's main and quest manifests declare, by kind.
const QUEST25 = {
    activities: [
        "AnkiquestHomeActivity",
        "AnkiquestFriendsActivity",
        "AnkiquestChallengesActivity",
        "AnkiquestGalleryActivity",
        "AnkiquestShareActivity",
        "AnkiquestProfileActivity",
        "AnkiquestCalendarActivity",
        "AnkiquestConquestActivity",
        "AnkiquestChangelogActivity",
        "AnkiquestCountdownsActivity",
        "AnkiquestWidgetConfig",
        "AnkiquestLauncher",
    ],
    // Declared by quest-25, removed since: they only opened notifications quest-22 posted.
    retiredActivities: [
        "AnkiquestFeedActivity",
        "AnkiquestRecordsActivity",
        "AnkiquestHistoryActivity",
        "AnkiquestLeaderboardActivity",
    ],
    receivers: [
        "AnkiquestReplyReceiver",
        "AnkiquestWidget",
        "AnkiquestWidgetRefreshReceiver",
        "AnkiquestTransparentWidget",
        "AnkiquestStreakWidget",
        "AnkiquestClearStreakWidget",
    ],
    launcherAliases: [
        "AnkiquestIconDefault",
        "AnkiquestIconHappy",
        "AnkiquestIconWorried",
        "AnkiquestIconFrozen",
        "AnkiquestIconSleepy",
        "AnkiquestIconAnkiTanDefault",
        "AnkiquestIconAnkiTanHappy",
        "AnkiquestIconAnkiTanWorried",
        "AnkiquestIconAnkiTanSleepy",
        "AnkiquestIconAnkilopeDefault",
        "AnkiquestIconBlumaDefault",
        "AnkiquestIconPlain",
    ],
    // Stored by WorkManager with each queued request.
    workers: ["AnkiquestReplyWorker", "AnkiquestPollWorker"],
    // Carried by PendingIntents of notifications already shown.
    actions: ["REPLY_CUSTOM", "CHEER", "STOP_DECK_ALERTS"],
};

// The <tag ...> elements of a manifest, with their attributes.
function elements(text) {
    return [...text.matchAll(/<(activity-alias|activity|receiver)\b([^>]*)>/g)].map(([, kind, attributes]) => ({
        kind,
        name: attributes.match(/android:name="([^"]+)"/)?.[1],
        target: attributes.match(/android:targetActivity="([^"]+)"/)?.[1],
    }));
}

const main = elements(read("AnkiDroid/src/main/AndroidManifest.xml"));
const quest = elements(read("AnkiDroid/src/quest/AndroidManifest.xml"));
const declared = (kind, name, list = main) => list.find((element) => element.kind === kind && element.name === name);

for (const { tag, retired } of RELEASES) test(`the names match the ${tag} tag`, (t) => {
    let tagged;
    try {
        tagged = ["main", "quest"].map((set) =>
            execFileSync("git", ["show", `${tag}:AnkiDroid/src/${set}/AndroidManifest.xml`], { cwd: root, encoding: "utf8", stdio: ["ignore", "pipe", "ignore"] }),
        );
    } catch {
        // CI fetches the tags; without them there it would check nothing.
        assert.ok(!process.env.CI, `${tag} is not fetched`);
        t.skip(`${tag} is not fetched`);
        return;
    }
    const names = (kinds) =>
        tagged
            .flatMap(elements)
            .filter((element) => kinds.includes(element.kind) && element.name?.startsWith(OLD + "."))
            .map((element) => element.name.slice(OLD.length + 1))
            .sort();
    assert.deepEqual(names(["receiver"]), [...QUEST25.receivers].sort());
    assert.deepEqual(names(["activity", "activity-alias"]), [...QUEST25.activities, ...(retired ? QUEST25.retiredActivities : []), ...QUEST25.launcherAliases].sort());

    // Every worker class is stored by name with the work it was queued for.
    const workers = execFileSync("git", ["grep", "-hoE", "^class \\w+Worker\\(", tag, "--", `AnkiDroid/src/main/java/${OLD.replaceAll(".", "/")}`], { cwd: root, encoding: "utf8" })
        .trim()
        .split("\n")
        .map((line) => line.replace(/^class (\w+)\($/, "$1"));
    assert.deepEqual(workers.sort(), [...QUEST25.workers].sort());
});

test("quest-25's widget providers and receivers are still declared under their names", () => {
    for (const name of QUEST25.receivers) {
        assert.ok(declared("receiver", `${OLD}.${name}`), name);
        // A provider declared twice would show twice in the widget picker.
        if (name.endsWith("Widget")) {
            assert.ok(!declared("receiver", `${NEW}.${name}`), `${name} must not be offered twice`);
        }
    }
});

test("quest-25's activities resolve through aliases of the same name", () => {
    for (const name of QUEST25.activities) {
        // The launcher activity and its aliases come with the AnkiQuest build's own manifest.
        const list = name === "AnkiquestLauncher" ? quest : main;
        const alias = declared("activity-alias", `${OLD}.${name}`, list);
        assert.ok(alias, name);
        assert.equal(alias.target, `${NEW}.${name}`, name);
        assert.ok(declared("activity", `${NEW}.${name}`, list), `${name} is the alias's target`);
    }
});

test("quest-25's retired activities are declared under neither name", () => {
    for (const name of QUEST25.retiredActivities) {
        for (const kind of ["activity", "activity-alias"]) {
            assert.ok(!declared(kind, `${OLD}.${name}`), name);
            assert.ok(!declared(kind, `${NEW}.${name}`), name);
        }
    }
});

test("quest-25's launcher icons keep their names", () => {
    for (const name of QUEST25.launcherAliases) {
        const alias = declared("activity-alias", `${OLD}.${name}`, quest);
        assert.ok(alias, name);
        assert.equal(alias.target, `${NEW}.AnkiquestLauncher`, name);
    }
});

test("quest-25's receivers and workers exist as classes under their names", () => {
    const shims = fs.existsSync(path.join(root, SHIMS)) ? read(SHIMS) : "";
    for (const name of [...QUEST25.receivers, ...QUEST25.workers]) {
        assert.match(shims, new RegExp(`^class ${name}\\b[^{}]*?: ${NEW.replaceAll(".", "\\.")}\\.${name}\\(`, "m"), name);
    }
});

test("quest-25's notification actions are still accepted", () => {
    const file = "ankiquest-ui/src/main/java/org/ankiquest/AnkiquestQuest25.kt";
    const quest25 = fs.existsSync(path.join(root, file)) ? read(file) : "";
    for (const action of ["CHEER", "STOP_DECK_ALERTS"]) {
        assert.match(quest25, new RegExp(`const val ACTION_${action} = "\\$PACKAGE\\.${action}"`), action);
    }

    // The reply receiver takes a reply whatever its action, REPLY_CUSTOM included.
    assert.ok(QUEST25.actions.includes("REPLY_CUSTOM"));
    assert.doesNotMatch(read("ankiquest-ui/src/main/java/org/ankiquest/AnkiquestReply.kt"), /[!=]= ACTION_REPLY_CUSTOM|ACTION_REPLY_CUSTOM ->/);
    assert.match(read("ankiquest-ui/src/main/java/org/ankiquest/AnkiquestReply.kt"), /AnkiquestQuest25\.ACTION_CHEER/);
    assert.match(read("ankiquest-ui/src/main/java/org/ankiquest/AnkiquestDeckAlerts.kt"), /AnkiquestQuest25\.ACTION_STOP_DECK_ALERTS/);
});
