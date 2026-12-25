# Restoring settings without restoring a sign-in

Android copies preferences to phone backups and to new phones. AnkiQuest's
settings belong there; its device token doesn't. The token is therefore kept
in a file per profile in the app's
[no-backup directory](https://developer.android.com/identity/data/autobackup),
with the server and player it was made for (`AnkiquestDeviceSessions`). The
files are plain text in app-private storage. Encryption remains a separate
decision.

## Rules

- `AnkiquestSessions` is the one way to the token. It is used only while the
  preferences still name its server and player.
- The directory comes from the app's own context. A profile's context answers
  a folder that Android does back up.
- `AnkiquestSessionMigration` removes the tokens older versions kept in the
  preferences of every profile, before anything reads the account. It never
  signs anybody in with one, since the same preferences may come from a backup,
  and it doesn't revoke them on the server, since that would send one.
- Each profile that was signed in needs one new sign-in. Until then
  `AnkiquestEndedSession` keeps the player's private settings and queued
  replies, and the deck list, Home and the settings say why. Reviews done
  meanwhile are uploaded afterwards.
- Deleting a profile erases only its own file, also for Default.

## Tests

`AnkiquestSessionMigrationTest` and `AnkiquestSignInBackupTest` run with the
unit tests. `AnkiquestRestoreTest` runs on a device or emulator:

```sh
./gradlew -Pankiquest :AnkiDroid:connectedPlayDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=com.ichi2.anki.ankiquest.AnkiquestRestoreTest
```

They simulate a restore by keeping the preferences and starting with an empty
device directory. None of them invokes a backup transport, so the check below
stays open for [the Play checklist](https://github.com/AnkiQuest/AnkiQuest-Android/issues/554).

## Reinstall and restore acceptance test

Use only disposable test installations with synthetic accounts and a
controlled test transport. Record the build, API level and transport.
Run legacy Auto Backup on API 24 and 30, then cloud restore and
device-to-device migration separately on API 31 and a current API.
For each supported path, inspect the merged Quest manifest and confirm
that ordinary settings remain eligible for backup.

1. With the old debug build, create Default and two additional profiles.
   Leave one inactive. Give each distinct settings and a synthetic token.
   Take a legacy snapshot.
2. Upgrade in place to the new debug build. Interrupt cleanup and
   restart. Check that each profile needs a fresh sign-in and keeps its
   settings. Check the test server received no legacy token.
3. Reinstall on a clean emulator and restore the old snapshot. Repeat the
   checks before opening the inactive profile, including background sync.
4. Sign in again, replace a token for the same user and move one account
   to another test server. Confirm stale work stops. Sign out of one
   profile and remove Default. The remaining profile stays signed in.
5. Take a new snapshot. Inspect the controlled backup for the synthetic
   token markers and device records. Neither may be present. Restore to a
   fresh installation and confirm that settings return and sessions do
   not. Repeat with a fresh destination for device transfer.

Record presence or absence only. Keep credential values out of logs.
