AnkiDroid with [AnkiQuest](https://github.com/AnkiQuest/AnkiQuest-Desktop): study, shared goals, and progress in one place.

**Sign in once more.** AnkiQuest now keeps your sign-in on this phone only, so phone backups no longer contain it. After this update, sign in again in each profile. Your settings stay, and reviews you do before that upload afterwards.

**Sign in with Google, GitHub or GitLab.** On a server that offers it, Settings → AnkiQuest → Sign in has a button for each provider. It signs you in, or creates your account, in the browser, without a token to copy.

**Download companions.** Companion packs now come from [AnkiQuest.github.io](https://github.com/AnkiQuest/ankiquest.github.io/releases). quest-25 and older can no longer download them; this release can.

**Rest days.** Pick up to two weekdays off on your own profile. Missing one keeps your streak and uses no freeze.

**Streaks and goals.** The day after a streak ends, your companion is hurt until you study again. Today's goal leaves out cards that are buried until tomorrow. Turning streak protection off removes freezes from your whole history; turning it on brings them back.

**Your name.** Settings → AnkiQuest → Account lets you set a display name and change your username, once every 30 days. Links to your old username stop working.

**Everyone you know.** This new leaderboard ranks you with your friends and the people in your groups. The leaderboard widget no longer lists other players without XP in its period.

**Companions.** Companion pictures now download when you first open the app, about 20 MB, also on mobile data. Later updates wait for Wi-Fi. In Settings → AnkiQuest → Study companion you can also import a companion pack and show an imported companion to your friends. They can report it.

**Companion apps.** Settings → AnkiQuest → Companion apps lists apps that work with AnkiQuest: an e-book reader, quick reviews from a notification, an app blocker, Wear OS and Garmin watches, AnkiConnect and AI assistants. Reviews made in them reach your streak within seconds.

**Sync in the background.** A sync you start keeps running when you leave the app or turn the screen off.

**RWKV.** The reviewer shows how many reviews RWKV is holding back to space them apart, and says so when only those are left.

**Block and report.** If your server offers it, you can block a player in Friends or on their profile. Neither of you can see or contact the other, a friendship ends, and they are not told. You can also report players to the server, and it may ask you to accept its terms of use.

**Donate review data.** If your server offers it, you can choose to donate review history and scheduling data. No card text is sent. AnkiQuest does not publish its copy. Where Jonathan Schoreels’ RWKV campaign also receives donations, it can publish new uploads from this device only if you tick a separate box. Published copies cannot be recalled. You can stop donations to either recipient in Settings → AnkiQuest. You can also donate without an account. Then save the campaign ID and retraction code the app shows: if you lose your phone, you need both to stop donating.

**Privacy.** The app no longer contains Google Analytics. Builds for app stores connect to AnkiQuest servers only over HTTPS.

**Fixes.** The deck list and the study screen show the same card counts. Links to the leaderboard or activity open Friends at the right place. If the server misses your profile choice at sign-up, the app says so, and tries again if you chose private.

If you run your own AnkiQuest server, update it before you install this release.

Still on the old app, `com.ichi2.anki.quest` (quest-24 or older)? This release no longer moves its settings and sign-ins. Follow [the steps in the README](https://github.com/AnkiQuest/AnkiQuest-Android#moving-from-comichi2ankiquest), and keep the old app until your cards are in the new one.

This release includes the latest AnkiDroid changes. Companion pictures come from [AnkiQuest.github.io](https://github.com/AnkiQuest/ankiquest.github.io).

Installs next to the official AnkiDroid as "AnkiQuest". Log in to AnkiWeb and sync to get your cards, then open Settings → AnkiQuest → Account → Sign in or create account. Later releases are offered inside the app, or by the store you installed it from.

Study uploads contain review history (card id, timestamp, previous interval, time taken, review type, the button pressed and your time-zone offset), never card content. Social actions send the invitation or message you choose to share.
