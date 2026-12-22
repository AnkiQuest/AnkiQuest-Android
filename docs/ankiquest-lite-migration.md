# Moving from AnkiQuest Lite to the full app

**Preview for [#690](https://github.com/AnkiQuest/AnkiQuest-Android/issues/690).**
[Lite](https://github.com/AnkiQuest/AnkiQuest-Android/issues/422) is still in development.
The steps below describe the intended move and the checks needed before release.

## What changes

Lite lets you keep studying in AnkiDroid. It can count the cards you studied
and observe answers, but it cannot read the full review log. The full app
includes the reviewer. It can use the time spent on each answer, distinguish
repeat answers and calculate combos from the review log.

You can stay with Lite. Moving is optional.

## Bring your collection

1. Finish any pending study updates. Keep a backup of your collection with
   its scheduling history and media. Keep the original until you have checked
   the copy.
2. Pause Lite's uploads and reminders. Choose one route below. Complete the
   sync or export in AnkiDroid, then close it before opening the full app.
3. [Install the full app](../README.md#install). Leave AnkiQuest signed out
   until you have checked the collection. If both apps already see the same
   public folder, check that collection before importing or downloading
   anything.

| Route | Steps |
| --- | --- |
| AnkiWeb | Sync AnkiDroid first, including media. Sign in to the same AnkiWeb account in the full app and sync. If the full app is empty and AnkiWeb has your complete collection, download it. Stop if both copies have changes you need. |
| Collection file | Export the whole collection from AnkiDroid as a `.colpkg` with scheduling history and media. Import it into an empty collection in the full app. A collection import can replace existing data. Keep the file private. |

Check your decks, card counts, recent review history and a card with media.
If anything is missing, keep the original and resolve the difference before
syncing again.

## Keep your AnkiQuest account

Use **Settings → ankiquest → Account → Sign in or create account**.
Sign in to the same AnkiQuest server and username you used in Lite.
AnkiWeb sync moves the collection. Your AnkiQuest account holds your
friends, synced settings and progress.

Signing in lets the full app upload review history to that server.
The server replaces estimates for each card and study day as review rows
arrive. XP and streaks can change when actual study time replaces an estimate.
Wait for the first upload to finish before comparing progress. A day with
only partial history may still show observed study.

Check your friends, synced settings and recent study days. Leave reminders
and uploads active in just one app. If you go back to Lite, stop the full
app's uploads and reminders first. Keep both copies until the move is verified.

## Checks before release

- Offer this page on request. Declining or leaving it must never change Lite's
  features, schedule another prompt or start an upload.
- Check both migration routes with synthetic cards, review history and media.
  Test a fresh install and two apps sharing a public collection folder.
- Verify that pausing persists through restart and cancels queued uploads,
  scheduled reminders and retries. Keep Lite paused when the full app takes
  over. Exercise cancellation, offline recovery and switching back.
- Keep sign-in explicit. Never copy credentials between apps or infer consent
  to donate data or send reports from a migration. Check that another account
  cannot inherit cached settings or a pending upload.
- Compare a split upload with the same history uploaded once, including
  repeated answers, a retry and a late observation. Check time, XP, streak,
  friends and settings after the move. See the [server regression](https://github.com/AnkiQuest/AnkiQuest-Server/pull/281).
