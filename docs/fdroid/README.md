# F-Droid

How AnkiQuest gets into F-Droid's main repository. Nothing is submitted yet. The first build in `recipe.yml` is disabled until a matching release is tagged and reproduced. Do not submit the draft as it stands.

- [`recipe.yml`](recipe.yml): draft recipe for [fdroiddata](https://gitlab.com/fdroid/fdroiddata), stored there as `metadata/<applicationId>.yml`.
- [`srclibs/AnkiQuestServer.yml`](srclibs/AnkiQuestServer.yml): the source library the recipe builds the shared rules from, stored there as `srclibs/AnkiQuestServer.yml`.
- F-Droid reads the title, descriptions, changelog and dark phone screenshots from [`fastlane/metadata/android/en-US/`](../../fastlane/metadata/android/en-US). The screenshots show Today, the leaderboard, home-screen widgets, the profile, Decks and the reviewer. They are 1080x1920, which Google Play also takes. `AnkiquestStoreScreenshots` records them from sample data: run the `ankiquest store screenshots` workflow, or `./gradlew :AnkiDroid:recordRoborazziPlayDebug -Pscreenshot -PstoreListing -Ptheme=dark --tests '*AnkiquestStoreScreenshots*'`, and copy the PNGs from `AnkiDroid/build/outputs/roborazzi/AnkiquestStoreScreenshots/`. F-Droid uses the APK's launcher icon.

## What F-Droid checks

From the [inclusion policy](https://f-droid.org/docs/Inclusion_Policy/) and the [build metadata reference](https://f-droid.org/docs/Build_Metadata_Reference/):

| Requirement | AnkiQuest |
| --- | --- |
| Free licence, built from source with a free toolchain | AGPL-3.0-or-later and GPL-3.0; F-Droid builds the `full` flavour with Gradle and Debian's OpenJDK. |
| Prebuilt libraries only from trusted Maven repositories, freely licensed | **Not met.** The Rust backend (`org.ankiquest:ankiquest-backend-android` and `ankiquest-backend-core`, AGPL-3.0-or-later, built from AnkiQuest/Anki-Android-Backend and AnkiQuest-Anki) comes from that repository's GitHub releases, with its SHA-256 pinned in `gradle/verification-metadata.xml`. Before submission, publish the same files on Maven Central again, as upstream AnkiDroid does, or have F-Droid build the backend from source. Other repositories: Google, Maven Central, JitPack. |
| No Google Play Services, Firebase, Crashlytics or proprietary analytics | No Google Play Services, Firebase or Crashlytics. Upstream's opt-in Google Analytics library is removed; the app sends no usage statistics. Crash reports now go to AnkiQuest and ask first. |
| A fork has its own application ID, name and icon | `org.ankiquest.ankidroid`, outside AnkiDroid's `com.ichi2.anki` namespace; "AnkiQuest"; the AnkiQuest launcher icon. Visible strings that named AnkiDroid say AnkiQuest (separate PR). |
| No self-updates without opt-in consent | The GitHub build checks for updates every six hours. The F-Droid build passes `-PankiquestUpdates=none` (#484), which removes the check and the install permission. |
| Assets freely licensed | The launcher icons' pictures are committed: the Art licence, Anki-tan's CC BY-SA 4.0. The app downloads the companions' pictures at run time. |
| No binaries downloaded during the build | The shared rules library comes from AnkiQuest-Server's releases in other builds; the recipe builds it from source (see "Shared rules"). |
| Anti-features declared | `NonFreeNet`; see below. |

## Anti-features

The recipe declares the anti-features upstream AnkiDroid's `metadata/com.ichi2.anki.yml` declares, plus those AnkiQuest's additions need. Upstream's declares none. AnkiQuest's additions need one:

- `NonFreeNet`: a player can agree to donate review history to the RWKV campaign, which receives it through a Cloudflare Worker into a Dropbox file request. Dropbox is a proprietary service, and the app asks players to take part, so the recipe declares it even though the donation is optional and off by default. Dropping it would need an F-Droid build without `ankiquestDonationCampaign`, in the recipe and in the "F-Droid APK" step.

They need none of these:

- `NonFreeNet` for the AnkiQuest server: it is free software (AnkiQuest-Server, AGPL-3.0-or-later).
- `TetheredNet`: the server address is chosen at sign-in (default `https://ankiquest.org`), and AnkiQuest is optional; the app works without an account.
- `Tracking`: AnkiQuest uploads reviews after the player connects it to a server. The Sharing settings control profile visibility. Crash reports are sent to AnkiQuest only after the player agrees.
- `NonFreeAssets`: companion poses are under Art's licence (AGPL-3.0), Anki-tan's under CC BY-SA 4.0.
- `NonFreeDep`, `NonFreeAdd`: no Google Play Services, Firebase or proprietary libraries in the `full` flavour.

Revisit this list when a feature sends data to a new service or makes something public by default.

## Signing

F-Droid either signs its own build, or publishes ours when its rebuild matches ours byte for byte apart from the signature ([reproducible builds](https://f-droid.org/docs/Reproducible_Builds/)). AnkiQuest takes the second route: `Binaries` and `AllowedAPKSigningKeys` are set, so F-Droid installs and GitHub installs carry the same signer.

How a release reaches F-Droid:

1. A `quest-*` tag runs `publish.yml`. Its "F-Droid APK" step builds the universal APK with the recipe's Gradle inputs (`-Pankiquest`, `customName`, `-PankiquestUpdates=none`, `ankiquestDonationCampaign`, the release number, the upstream commit, `SOURCE_DATE_EPOCH` from the commit). The Package and Sign steps check and sign it together with the GitHub APKs, with the AnkiQuest key alone, and "Publish F-Droid APK" uploads it to the `fdroid` release as `AnkiQuest-<versionCode>.apk`. `Binaries` may only use `%v` (versionName, upstream's) and `%c` (versionCode), not the tag number, hence one release holding every version.
2. F-Droid builds the same commit from the recipe, copies our signature onto its build (`apksigcopier`) and publishes our APK only if that verifies against `AllowedAPKSigningKeys` (SHA-256 of the AnkiQuest certificate, `CN=AnkiQuest`, as in the repository README).

The F-Droid APK differs from `AnkiQuest.apk` on the release only in having no self-updater. Every APK of `org.ankiquest.ankidroid`, on GitHub and for F-Droid, is signed with the AnkiQuest key alone, with no test key and no rotation lineage, so fdroidserver accepts it (it rejects an APK whose signers differ) and F-Droid and GitHub installs update each other on every supported Android version.

What makes the rebuild match:

- Build time from the commit (`SOURCE_DATE_EPOCH`), as F-Droid's build server sets it.
- Native libraries packaged unchanged (`keepDebugSymbols` in `AnkiDroid/build.gradle.kts`), so the result does not depend on which NDK is installed.
- The same shared rules: the recipe builds them from the release the signed APK records (see "Shared rules"), and the build writes the same `rules-release.json`.
- The same JDK output: releases build with JetBrains Runtime 21, F-Droid with Debian's OpenJDK. `ankiquest_reproducible.yml` compares two GitHub runners, not these two JDKs; the first F-Droid build shows whether they match. If they do not, F-Droid reports the mismatch and publishes nothing for that version.

Signature copying itself works on our APKs: copying quest-23's signature onto the same APK with its signature removed gives the identical file with apksigcopier 1.1.1 on Python 3.11. On Python 3.13 it does not (Python drops the UTF-8 flag of the `META-INF` entries), a problem of apksigcopier, not of our APK.

## Shared rules

Other builds download the shared rules library (`libankiquest_rules.so` per ABI and its UniFFI Kotlin bindings) from the newest `rules-<N>` release of AnkiQuest-Server. F-Droid allows no binaries downloaded during the build, so the recipe builds them from source:

- The srclib `AnkiQuestServer` at the commit of the `rules-<N>` tag that `assets/ankiquest/rules-release.json` in the signed F-Droid APK records.
- Its `build` runs `crates/rules/build-android.sh`, which the rules release uses too: Rust 1.100.0 (`crates/rules/rust-toolchain.toml`), NDK r28c, cargo-ndk 4.1.2, no build ID, machine paths remapped. The Shared rules workflow checks that it builds the same bytes from two folders.
- `ankiquestRulesDir` points the build at that output and `ankiquestRulesTag` names the release, so the APK records the same tag and hashes. These go into `gradle.properties` in the recipe, not `gradleprops`: the "F-Droid APK" step takes the release's assets instead.

Not yet checked: that Debian's `rustup` with Google's NDK r28c builds the bytes of the release, which builds under Nix. Run `build-android.sh` in a Debian container at the release's tag and compare its `SHA256SUMS` with the release's.

The app source does not pin the rules release, so every new build of the recipe needs its srclib commit and `ankiquestRulesTag` set by hand; the bot's automatic builds copy the previous values and will not match whenever a newer rules release came out. Pinning the release in the source, as `ankiquest-art.json` pins art, would let the recipe read it.

## Recipe notes

- `UpdateCheckMode: Tags ^quest-[0-9]+$` with `UpdateCheckData` takes the release number from the tag and the versionName from `AnkiDroid/build.gradle.kts`; `VercodeOperation` turns the number into the version code `publish.yml` gives a release (`50000000 + n * 1000`).
- The F-Droid bot writes new builds with a commit hash, so the prebuild reads the release number with `git describe`.
- The upstream commit in the debug info needs a fetch of AnkiDroid's `main` during prebuild.
- The universal APK is the output; F-Droid removes our `signingConfig` before building.
- The recipe's static Gradle inputs and the "F-Droid APK" step must stay the same; `.github/tests/fdroid.test.ts` compares them, and the `Binaries` file name with the uploaded one. The submission recipe additionally records each release's observed shared rules tag after checking the signed APK.

## Submitting

Wait for the first tagged release after [#679](https://github.com/AnkiQuest/AnkiQuest-Android/pull/679) that uses runtime companion downloads (`quest-27` is the proposed first release). `quest-25` and `quest-26` both used the earlier bundled-art build, which the current recipe cannot reproduce.

1. Check that the signed F-Droid asset for the chosen tag exists. Read `versionName` from `AnkiDroid/build.gradle.kts` **at that tag** and verify `versionCode` against the published APK (`50000000 + release number * 1000`). Update both fields, the commit/tag and `CurrentVersion`/`CurrentVersionCode` in the recipe.
2. Read the shared rules tag from that APK with `unzip -p AnkiQuest-<versionCode>.apk assets/ankiquest/rules-release.json`. Put that tag in the `ankiquestRulesTag=` line of the build and its commit in the `AnkiQuestServer` srclib (`gh api repos/AnkiQuest/AnkiQuest-Server/git/refs/tags/rules-<N> --jq .object.sha`). Never use a later rules release to reproduce an older APK.
3. Resolve the remaining store and data-safety items in [#554](https://github.com/AnkiQuest/AnkiQuest-Android/issues/554). Remove the draft's `disable` reason only when ready to test the actual release.
4. Fork [fdroiddata](https://gitlab.com/fdroid/fdroiddata), add the recipe as `metadata/org.ankiquest.ankidroid.yml` and the srclib as `srclibs/AnkiQuestServer.yml`, run `fdroid readmeta`, `fdroid rewritemeta org.ankiquest.ankidroid`, `fdroid lint org.ankiquest.ankidroid` and `fdroid build -v -l org.ankiquest.ankidroid`. Check the rebuilt APK against the signed APK; do not claim a reproducible build until that passes.
5. Open a merge request with the "App inclusion" template. fdroiddata's template asks for six months of active public maintenance: AnkiQuest-Android has been public since 2026-09-18, so that is 2027-03-18; before then, ask for an exception in the merge request.
