# Restoring settings without restoring a sign-in

The [credential migration proposal](https://github.com/AnkiQuest/AnkiQuest-Android/issues/545#issuecomment-7908488789)
is under review. This prototype lives only in the instrumentation APK.
The installed app still reads tokens from preferences. Keep
[the Play checklist](https://github.com/AnkiQuest/AnkiQuest-Android/issues/554) open.

## What the test covers

Default and two other profiles each have a preferences file. The legacy
token shares that file with ordinary settings. File exclusions would lose
those settings. The prototype removes only the legacy token and requires
a new sign-in. It stores a complete session per profile in the package's
[no-backup directory](https://developer.android.com/identity/data/autobackup).
It uses the package context because a profile wrapper can redirect that
directory into ordinary profile storage. The records are plaintext in
app-private storage. Encryption remains a separate decision.

On a disposable emulator with synthetic data, run

```sh
./gradlew -Pankiquest :AnkiDroid:connectedPlayDebugAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=org.ankiquest.credentials.DeviceCredentialsTest
```

The test checks the installed app's backup flag, uses isolated preferences
and simulates a restore by keeping settings and starting with an empty
device directory. It also checks interrupted cleanup, failed writes,
replacement, deletion and malformed records. It does not invoke a backup
transport.

## Before integration

- Resolve the sign-in policy in #545. Keep all legacy tokens unusable
  during startup and after restoring an older snapshot.
- Inventory every profile preference file, including inactive profiles
  and files missing from the profile index. Retry interrupted cleanup
  before workers run. Never use a legacy token as a fallback.
- Route account reads, sign-in, manual entry, server moves, sign-out,
  fingerprints and change listeners through one store. Preserve tokenless
  previews and remembered connection text. Invalidate queued account work.
- Scope deletion to one profile. Default's existing cleanup can clear the
  whole no-backup directory, including other profiles' records.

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
2. Upgrade in place to the integrated debug build. Interrupt cleanup and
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
