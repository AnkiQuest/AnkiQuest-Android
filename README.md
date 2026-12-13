> Anki is hard, free and effective.
>
> Duolingo is easy, commercial and ineffective.
>
> If you ask a random successful language learner what software to use they'll probably suggest Anki.
>
> —lsusr, [Invisible Choices, Made by Default](https://www.lesswrong.com/s/3xKXGh9RXaYTYZYgZ/p/k6nncsXAZD3bK6fe3)

<p align="center">
<img alt="" src="docs/graphics/logos/banner_readme.png"/>
</p>

<a href="https://github.com/AnkiQuest/AnkiQuest-Android/releases"><img src="https://img.shields.io/github/v/release/AnkiQuest/AnkiQuest-Android" alt="release"/></a>
<a href="https://github.com/AnkiQuest/AnkiQuest-Android/actions"><img src="https://img.shields.io/github/checks-status/AnkiQuest/AnkiQuest-Android/master?label=build" alt="build"/></a>
<a href="https://github.com/AnkiQuest/AnkiQuest-Android/commits/master"><img src="https://img.shields.io/github/commit-activity/m/AnkiQuest/AnkiQuest-Android" alt="commit-activity"/></a>
<a href="https://github.com/AnkiQuest/AnkiQuest-Android/graphs/contributors"><img src="https://img.shields.io/github/contributors/AnkiQuest/AnkiQuest-Android" alt="contributors"/></a>
<a href="https://github.com/AnkiQuest/AnkiQuest-Android/blob/master/COPYING"><img src="https://img.shields.io/github/license/AnkiQuest/AnkiQuest-Android" alt="license"/></a>

# AnkiQuest-Android

[AnkiDroid](https://github.com/ankidroid/Anki-Android), the Android port of the open source [Anki](https://apps.ankiweb.net/index.html) spaced repetition flashcard system, with AnkiQuest built in.

AnkiQuest leaves Anki's scheduling unchanged and adds streaks, friends and leaderboards to keep you studying.

AnkiQuest adds XP, streaks, daily quests, friends and leaderboards to Anki. Clients send review history without card content; sharing a conquered card label or a deck copy is an explicit choice. AnkiQuest has three repositories:

- [AnkiQuest-Server](https://github.com/AnkiQuest/AnkiQuest-Server): the server and its website.
- [AnkiQuest-Desktop](https://github.com/AnkiQuest/AnkiQuest-Desktop): the Anki desktop add-on.
- [AnkiQuest-Android](https://github.com/AnkiQuest/AnkiQuest-Android): the Android app, a fork of AnkiDroid.

<img src="docs/graphics/logos/ankidroid_logo.png" align="right" width="40%" height="100%"></img>

### Features

<div style="display:flex;">

- AnkiQuest: XP, streaks, quests, records and a leaderboard widget
- Night mode
- Whiteboard
- Progress widget
- Detailed statistics
- [Review heatmap beneath the deck list](docs/review-heatmap.md)
- Syncing with AnkiWeb
- Write answers (optional)
- Text-to-speech integration
- More than 10,000 premade decks
- Spaced repetition (AI-optimized [FSRS algorithm](https://github.com/open-spaced-repetition))
- Supported contents: text, images, sounds, MathJax
- Add cards by intent from other applications like dictionaries

</div>

## Install

<div style="display:flex;">

1. Create an account on an AnkiQuest server, such as [ankiquest.org](https://ankiquest.org). To run your own, see [AnkiQuest-Server](https://github.com/AnkiQuest/AnkiQuest-Server).
2. Download an APK from [Releases](https://github.com/AnkiQuest/AnkiQuest-Android/releases/latest): `AnkiQuest-arm64-v8a.apk` for most phones, or `AnkiQuest.apk`, which runs on every device, if unsure. `AnkiQuest-armeabi-v7a.apk` is for older 32-bit phones, `AnkiQuest-x86_64.apk` and `AnkiQuest-x86.apk` for emulators and Chromebooks. `AnkiQuest-slim.apk` runs on every device and is smaller: it downloads the companions on first start (or from **Settings → ankiquest → Study companion → Download companions**) and updates to the slim APK. `AnkiQuest.aab` is for Google Play and does not install. The app installs next to AnkiDroid as "AnkiQuest" (package `org.ankiquest.ankidroid`) and offers later releases itself, for the same device type. Sync your collection through AnkiWeb as usual.
3. Open **Settings → ankiquest → Account → Sign in or create account**.

<a href="http://apps.obtainium.imranr.dev/redirect.html?r=obtainium://add/https://github.com/AnkiQuest/AnkiQuest-Android">
    <img alt="Get it on Obtainium" height="80"
        src="https://github.com/user-attachments/assets/713d71c5-3dec-4ec4-a3f2-8d28d025a9c6"/></a>

In Obtainium, set "Filter APKs by regular expression" to `^AnkiQuest-arm64-v8a\.apk$` for most phones, or `^AnkiQuest\.apk$` for the universal APK.

</div>

### Moving from com.ichi2.anki.quest

AnkiQuest `org.ankiquest.ankidroid` installs alongside the old `com.ichi2.anki.quest` app. Like AnkiDroid, it keeps the collection in the public `AnkiDroid` folder where storage access allows, so all AnkiDroid apps on the device share one collection; only one of them can have it open at a time.

1. Update the old app to [its final release, quest-24](https://github.com/AnkiQuest/AnkiQuest-Android/releases/tag/quest-24).
2. Install the new app from [Releases](https://github.com/AnkiQuest/AnkiQuest-Android/releases/latest). On Android 9 and later, the official app offers to move settings, AnkiQuest sign-in and AnkiWeb sign-in on first launch.
3. If both apps use the public `AnkiDroid` folder, the new app opens the same collection. Force-stop the old AnkiQuest in Android settings before opening the collection in the new app. If the apps use separate folders, sync your collection with AnkiWeb or use **Export collection** (with scheduling and media) in the old app and import the file in the new one. On Android 7 and 8, and with builds signed outside the official releases, sign in again in the new app.
4. Uninstall the old app once your cards are in the new one.

Obtainium users can remove the old entry and add AnkiQuest again. Apps using the AnkiDroid API find the new package through `org.ankiquest:api` and the `org.ankiquest.ankidroid.flashcards` provider. Automations start a sync with `org.ankiquest.ankidroid.DO_SYNC`.

### Verify the APK

Signing certificate fingerprints of the AnkiQuest release key (`CN=AnkiQuest, O=float3`):

```
SHA-256: B3:97:A6:1E:CF:AF:0F:E3:54:DA:61:17:72:51:5E:68:3C:CB:6F:D0:E9:52:D4:77:B8:B3:BC:A4:9E:6C:49:0D
SHA-1:   74:A5:0A:AA:20:37:2D:88:B2:B7:42:64:66:34:7B:9F:7C:28:31:E9
```

Compare the fingerprint with one of:

- [AppVerifier](https://github.com/soupslurpr/AppVerifier) or [Obtainium](https://github.com/ImranR98/Obtainium), which show the installed app's signing certificate.
- `apksigner verify --print-certs AnkiQuest.apk`, from Android SDK build-tools. It shows one signer, `CN=AnkiQuest, O=float3`; compare its SHA-256 fingerprint with the one above.

Releases, nightlies and the F-Droid build of `org.ankiquest.ankidroid` are signed with this key alone, in [ankiquest_apk.yml](.github/workflows/ankiquest_apk.yml): every signature scheme, no other key and no key rotation lineage. The final `com.ichi2.anki.quest` release, quest-24, keeps the earlier signing lineage so it can update the existing app. Builds without the release key (forks, workflow runs without the signing secret) are signed with a public test key (`tools/fallback-release-keystore.jks`, `CN=Sahil Ahmad`) whose password is in this repository. Don't install them as AnkiQuest.

For everything Anki, AnkiDroid's [user manual](https://docs.ankidroid.org/), [wiki](https://github.com/ankidroid/Anki-Android/wiki) and community ([Discord](https://discord.gg/qjzcRTx), [Reddit](https://www.reddit.com/r/Anki), [Anki forums](https://forums.ankiweb.net/)) apply here too. Report AnkiQuest bugs and ideas in [Issues](https://github.com/AnkiQuest/AnkiQuest-Android/issues).

## AnkiQuest API

Apps that add notes or read cards through AnkiDroid's API library can use the AnkiQuest API instead and work with AnkiDroid, AnkiQuest and any other app offering AnkiDroid's flashcards provider. Same packages and classes; change one line:

```kotlin
implementation("org.ankiquest:api:2.0.0-ankiquest.1") // instead of com.ichi2.anki:api
```

See [docs/ankiquest-api.md](docs/ankiquest-api.md).

## Development

```sh
./gradlew ktlintCheck
./gradlew :AnkiDroid:testPlayDebugUnitTest --tests '…'
node --experimental-strip-types --test .github/tests/*.test.ts
```

Every build draws the companions from the AnkiQuest-Art release that `ankiquest-art.json` pins: it bundles that release's companion packs ([format](https://github.com/AnkiQuest/AnkiQuest-Art/blob/master/docs/packs.md)) and takes the launcher icons' pictures from its `android-drawables.zip`, each downloaded once, checked against the pin's SHA-256 and cached in `~/.gradle/caches/ankiquest-art` (or `-PankiquestArtCache=<dir>`). The app has no companion pictures of its own. `-PankiquestArt=download` builds the slim APK without the packs; it downloads them on first start and checks `packs.json` against the SHA-256 in its `assets/ankiquest/art.json`.
The GitHub release APK is built with:

```sh
SOURCE_DATE_EPOCH="$(git log -1 --format=%ct)" ./gradlew :AnkiDroid:assembleFullRelease \
  -Duniversal-apk=true -Pankiquest -PcustomName="AnkiQuest" -PankiquestUpdates=github
```

`-PankiquestUpdates=github` builds in the self-updater, which installs new releases from GitHub and requests `REQUEST_INSTALL_PACKAGES`. Without it (`none`, the default) the app neither checks for updates nor requests the permission: use that for store builds (F-Droid, Play), whose store updates them. Rebuilding the release APK for comparison takes `github`, as in `ankiquest_reproducible.yml`.

AnkiQuest code is in `AnkiDroid/src/main/java/com/ichi2/anki/ankiquest/` and the `ankiquest-core` and `ankiquest-ui` modules; [AGENTS.md](AGENTS.md) has the rules. Pull requests are welcome [here](https://github.com/AnkiQuest/AnkiQuest-Android/pulls). Changes that are not about AnkiQuest belong [upstream](https://github.com/ankidroid/Anki-Android); see AnkiDroid's [contribution guide](https://github.com/ankidroid/Anki-Android/wiki/Contributing).

## Credits
<!--- Do not rename this section. AnkiDroid contains a deep link to the section
header - see https://github.com/ankidroid/Anki-Android/pull/11803 --->

### Code Contributors

AnkiQuest for Android is built on the work of [AnkiDroid's contributors](https://github.com/ankidroid/Anki-Android/graphs/contributors). See also [this fork's contributors](https://github.com/AnkiQuest/AnkiQuest-Android/graphs/contributors).

### Art

Anki-tan (`anki_tan_*.webp`) is by [Shigeyuki](https://www.patreon.com/Shigeyuki), from the [Anki-tan asset pack](https://shigeyukey.github.io/shige-addons-wiki/Anki-tan.html), licensed [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). Derivatives of her art are CC BY-SA 4.0 too. See [docs/branding/anki-tan.md](docs/branding/anki-tan.md).

### [Translators](https://crowdin.com/project/ankidroid/activity-stream)

Thanks to our 1400 translators, for allowing us to be available, partially or totally, in 99 languages as of July 2022.

## License

* [GPL-3.0 License](https://github.com/AnkiQuest/AnkiQuest-Android/blob/master/COPYING) for AnkiDroid, including the AnkiDroid files this fork modifies
* [AGPL-3.0 License](https://github.com/AnkiQuest/AnkiQuest-Android/blob/master/LICENSES/AGPL-3.0-or-later.txt), version 3 or (at your option) any later version, for the AnkiQuest code: every file marked `SPDX-License-Identifier: AGPL-3.0-or-later`, plus `docs/branding/`, `docs/review-heatmap.md`, the `aki_*.png` artwork and `AnkiDroid/src/main/assets/ankiquest/release-notes.md`. As GPLv3 section 13 allows, the app combines both, and the AGPL's network-interaction terms apply to the combined work
* [AGPL-3.0 License](https://github.com/ankitects/anki/blob/main/LICENSE) for some part of the back-end
* [CC BY-SA 4.0 License](https://github.com/AnkiQuest/AnkiQuest-Android/blob/master/LICENSES/CC-BY-SA-4.0.txt) for the Anki-tan artwork (`anki_tan_*.webp`), by Shigeyuki
* [LGPL-3.0 License](https://github.com/AnkiQuest/AnkiQuest-Android/blob/master/api/COPYING.LESSER) for the AnkiDroid API
