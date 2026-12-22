# Store release checks

Use this with [the store tracker](https://github.com/AnkiQuest/AnkiQuest-Android/issues/554).
The baseline is [Android d6590a1](https://github.com/AnkiQuest/AnkiQuest-Android/tree/d6590a1f9433d47d8f7d77fe49a0db8c1ea73c16).
Check each candidate again at its tagged revision. Neither store is ready for submission.

## What the repository already provides

| Area | Evidence on the baseline | What remains to verify |
| --- | --- | --- |
| Identity | [AnkiDroid/build.gradle.kts](../AnkiDroid/build.gradle.kts) sets `org.ankiquest.ankidroid`. The [version catalog](../gradle/libs.versions.toml) sets minimum 24, target 36 and compile 37. | Inspect the actual bundle manifest and confirm the [target requirement](https://support.google.com/googleplay/android-developer/answer/11926878) at submission. |
| Play build | [Publication](../.github/workflows/publish.yml) builds `bundlePlayRelease` with updates disabled. [Play](../AnkiDroid/src/play/AndroidManifest.xml) removes broad storage access and the battery exemption. The [install permission](../AnkiDroid/src/githubUpdates/AndroidManifest.xml) belongs to GitHub updates. | Dump the merged Play manifest and verify all three permissions are absent. Test the final split APKs and all native libraries on a [16 KB device](https://developer.android.com/guide/practices/page-sizes). |
| Listing | The [English listing](../fastlane/metadata/android/en-US/) names AnkiQuest, links to privacy and contains seven phone screenshots. | Review the screenshots against the actual candidate, check store-specific graphics and remove stale claims or misleading upstream branding. |
| Crash reports | [AnkiquestCrashReports](../AnkiDroid/src/main/java/org/ankiquest/AnkiquestCrashReports.kt) points at the default AnkiQuest server. | Test consent, cancellation and the destination on a custom server. Include actual transmitted fields in disclosures. |
| Account deletion | [Account settings](../AnkiDroid/src/main/java/org/ankiquest/AnkiquestAccountSettings.kt) can request deletion. The [server](https://github.com/AnkiQuest/AnkiQuest-Server/blob/master/src/privacy.rs) exposes deletion and export. | Test both in-app and [web deletion](https://support.google.com/googleplay/android-developer/answer/13327111) end to end using disposable accounts. Confirm the public link explains deletion and retention, including for self-hosted accounts. |

## Before closed Play testing

- [ ] Verify the [user content controls](https://support.google.com/googleplay/android-developer/answer/9876937) with two accounts. Require acceptance of a policy defining prohibited conduct before posting. Check reporting of both content and users, blocking for direct interactions, and how moderators act on the reports. [Muting](https://github.com/AnkiQuest/AnkiQuest-Server/blob/master/src/messages.rs) withholds messages. Verify blocking across every social surface. Disabled drafts do not satisfy these checks.
- [ ] Remove Google Analytics ([#730](https://github.com/AnkiQuest/AnkiQuest-Android/pull/730)). The baseline still links `google-analytics-kt`. Verify that the candidate doesn't link it and sends no usage data, also after an update from a build with the opt-in on.
- [ ] Check the [server address rules](../ankiquest-core/src/main/java/org/ankiquest/AnkiquestApi.kt). The baseline allows HTTP to private addresses and `.local` hosts. #730 limits store builds to HTTPS, except to the device itself. Verify all flows on the candidate before claiming encryption in transit. [HomeAccount](../ankiquest-core/src/main/java/org/ankiquest/HomeAccount.kt) reads a token preference. The [main manifest](../AnkiDroid/src/main/AndroidManifest.xml) allows backups. Verify cloud and device-transfer exclusions on the merged build and confirm a restored device cannot reuse the token.
- [ ] Complete the [Data safety form](https://support.google.com/googleplay/android-developer/answer/10787469) using the release data flows. Reconcile accounts, study data, messages, profiles, crash reports, analytics and third-party services with the privacy notice. Keep donations and reporting disabled until separately reviewed.
- [ ] Confirm signing continuity, account verification, test access and the first manual bundle upload in Play Console. The existing tag workflow can upload later releases to the closed track when configured. Production access is separate. For [personal accounts created after 13 November 2023](https://support.google.com/googleplay/android-developer/answer/14151465), document at least 12 testers continuously opted in for 14 days before applying.

## Before F-Droid submission

1. Keep the [recipe](fdroid/recipe.yml) disabled. The signed files for quest-25 and quest-26 used bundled artwork. The current recipe expects runtime downloads. Treat quest-27 and 50027000 as placeholders until the actual tag is available. Re-read the version name at that tag, especially after upstream version changes.
2. Follow the [build instructions](fdroid/README.md). Pin the rules version recorded in the signed universal APK. Check the release code, upstream revision, signing certificate and that updates are disabled. Verify the pinned backend and every dependency against the [inclusion policy](https://f-droid.org/en/docs/Inclusion_Policy/). Inspect tracking and other anti-features independently of the upstream listing.
3. In a separate fdroiddata checkout, run metadata validation, formatting, lint and the build for `org.ankiquest.ankidroid`. Verify the [rebuild against the signed APK](https://f-droid.org/en/docs/Reproducible_Builds/). The [workflow tests](../.github/tests/fdroid.test.ts) compare recipe inputs and signing steps. Only an independent rebuild can demonstrate reproducibility across the two toolchains.
