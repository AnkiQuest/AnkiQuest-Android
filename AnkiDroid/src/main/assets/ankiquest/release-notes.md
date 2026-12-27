AnkiDroid with [AnkiQuest](https://github.com/AnkiQuest/AnkiQuest-Desktop): study, shared goals, and progress in one place.

**Sign in with Google, GitHub or GitLab.** On a server that offers it, Settings → AnkiQuest → Sign in has a button for each provider. It signs you in, or creates your account, in the browser, without a token to copy.

**Download companions.** Companion packs now come from [AnkiQuest.github.io](https://github.com/AnkiQuest/ankiquest.github.io/releases). quest-25 and older can no longer download them; this release can.

**RWKV models.** Settings → AnkiQuest → RWKV model files → Download offers every model of JSchoreels/anki-rwkv, Big, Small and Tiny, with the memory each needs for your collection and a recommendation. A guide in the RWKV settings explains the scheduler and the models. Rebuilding your review history keeps running with the app in the background or the screen off, with a progress notification.

**Companion moods.** Home, the widget and your companion's pose follow the same night and days-away rules as the desktop add-on.

**Shared wins.** A note a friend adds when sharing a win with you shows under the win in Friends → Activity → Inbox.

**Crash reports** go to AnkiQuest instead of AnkiDroid, and the report dialog says AnkiQuest.

**Fixes.** Rank notifications compare the right week after a restart or the weekly reset. The donation prompt setting is the same on all your devices.

**New app.** AnkiQuest now installs as `org.ankiquest.ankidroid`. Update the old app to [quest-24](https://github.com/AnkiQuest/AnkiQuest-Android/releases/tag/quest-24) first. On Android 9 and later, this app offers to move settings and sign-ins from it on first launch. On Android 7 and 8, sign in again here. If both apps use the shared `AnkiDroid` folder, force-stop the old AnkiQuest in Android settings before opening the same collection here. If the apps use separate folders, sync your collection with AnkiWeb or export it from the old app and import it here. Keep the old app until you can open your collection in the new one. Obtainium users can remove the old entry and add AnkiQuest again. Sync automations use `org.ankiquest.ankidroid.DO_SYNC`.

**AnkiQuest key.** Every APK is signed with the AnkiQuest key alone, on every Android version. Its fingerprints are under "Verify the APK" in the README.

**Smaller downloads.** Besides `AnkiQuest.apk`, which runs on every phone, each release has a smaller APK for each processor type: arm64-v8a, armeabi-v7a, x86_64 and x86. Releases also build an app bundle for Google Play.

**F-Droid.** Each release also builds the APK F-Droid's recipe reproduces, signed with the same key, so F-Droid and GitHub installs update each other. AnkiQuest is not in F-Droid yet.

**Optimize reminder.** When Optimize All Presets in deck options last ran at least 30 days and 1,000 reviews ago, a reminder offers Open deck options, Remind me in a week and Dismiss. For RWKV-Curve and RWKV-Instant presets it says that only their FSRS fallback is optimized and RWKV itself isn't trained. Turn it off with Settings → AnkiQuest → Remind me to optimize presets. A snooze, a dismissal and the switch apply on all your devices.

This release includes the latest AnkiDroid changes. Companion pictures come from [AnkiQuest.github.io](https://github.com/AnkiQuest/ankiquest.github.io).

Installs next to the official AnkiDroid as "AnkiQuest". Log in to AnkiWeb and sync to get your cards, then open Settings → AnkiQuest → Account → Sign in or create account. Later releases are offered inside the app.

Study uploads contain review history (card id, timestamp, previous interval, time taken, review type, the button pressed and your time-zone offset), never card content. Social actions send the invitation or message you choose to share.
