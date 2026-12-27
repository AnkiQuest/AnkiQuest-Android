// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const test = require("node:test");

// Release builds name the RWKV campaign's broker. Without the address the app sends the
// campaign nothing and does not mention it, which no other check of a release would notice.
const CAMPAIGN = "https://anki-rwkv-donations.jonathan-schoreels.workers.dev";

const read = (file) => fs.readFileSync(path.join(__dirname, "../..", file), "utf8");
const publish = read(".github/workflows/publish.yml");
const reproducible = read(".github/workflows/ankiquest_reproducible.yml");
const recipe = read("docs/fdroid/recipe.yml");

// Every Gradle call that builds something to ship, with its continuation lines and
// the shared "quest" properties it expands.
function releaseBuilds(workflow) {
    const quest = workflow.match(/^ *quest=\(([^)]*)\)$/m)?.[1] ?? "";
    const calls = workflow.match(/^ *\.\/gradlew (?:.*\\\n)*.*$/gm) ?? [];
    return calls
        .filter((call) => /:(assemble|bundle)\w*Release\b/.test(call))
        .map((call) => call.replace('"${quest[@]}"', () => quest));
}

const addresses = (text) => [...text.matchAll(/ankiquestDonationCampaign=(\S+)/g)].map((match) => match[1]);

test("every release build names the campaign's address once", () => {
    for (const [name, workflow, count] of [["publish.yml", publish, 3], ["ankiquest_reproducible.yml", reproducible, 2]]) {
        const builds = releaseBuilds(workflow);
        assert.equal(builds.length, count, `release builds in ${name}`);
        for (const build of builds) {
            assert.deepEqual(addresses(build), [CAMPAIGN], `${name}: ${build.trim()}`);
        }
    }
    assert.deepEqual(addresses(recipe), [CAMPAIGN], "F-Droid's rebuild must match the APK we sign");
});

test("the address is the broker's origin, to which the app adds the path", () => {
    assert.equal(new URL(CAMPAIGN).origin, CAMPAIGN);
    const donation = read("AnkiDroid/src/main/java/org/ankiquest/AnkiquestDonation.kt");
    assert.match(donation, /BuildConfig\.ANKIQUEST_DONATION_CAMPAIGN\.toHttpUrlOrNull\(\)/);
    assert.match(donation, /\.addPathSegments\("v1\/upload-link"\)/);
});

test("a build that does not name the address has none", () => {
    // Debug builds and tests must never reach the real campaign by default.
    const gradle = read("AnkiDroid/build.gradle.kts");
    assert.match(gradle, /"ANKIQUEST_DONATION_CAMPAIGN", "\\"\$\{project\.findProperty\("ankiquestDonationCampaign"\) \?: ""\}\\""/);
    assert.doesNotMatch(gradle, /workers\.dev/);
    assert.doesNotMatch(read("gradle.properties"), /ankiquestDonationCampaign/);
});
