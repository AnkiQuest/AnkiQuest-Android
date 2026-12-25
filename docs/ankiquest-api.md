# AnkiQuest API

AnkiQuest API is AnkiDroid's API library (the `api` module) published as `org.ankiquest:api`. Apps that use it work with AnkiDroid, AnkiQuest and any other app offering AnkiDroid's flashcards provider ([`FlashCardsContract`](../api/src/main/java/com/ichi2/anki/FlashCardsContract.kt)).

## Switching from AnkiDroid's library

The packages and classes are AnkiDroid's (`com.ichi2.anki.api.AddContentApi`, `com.ichi2.anki.FlashCardsContract`), so an app switches by changing its dependency:

```kotlin
dependencies {
    implementation("org.ankiquest:api:2.0.0-ankiquest.2") // instead of com.ichi2.anki:api
}
```

Maven Central is the repository (`mavenCentral()`). Versions are `<AnkiDroid's api version>-ankiquest.<n>`.

## Which provider the API talks to

- Candidates are the installed apps whose provider declares the intent action `FlashCardsContract.ACTION_FLASHCARDS_PROVIDER` (`com.ichi2.anki.action.FLASHCARDS_PROVIDER`) or AnkiQuest's `org.ankiquest.action.FLASHCARDS_PROVIDER`, plus AnkiDroid and AnkiQuest by their authority for releases without it. The spec version is read from the provider's `com.ichi2.anki.provider.spec` meta-data, or AnkiQuest's `org.ankiquest.provider.spec`.
- AnkiDroid (`com.ichi2.anki`) and AnkiQuest (`org.ankiquest.ankidroid`, and `com.ichi2.anki.quest` up to quest-24) count only when signed with their release keys (AnkiDroid: Google Play/GitHub and F-Droid). A debuggable client also accepts self-built ones. No other package may hold their authority.
- Android grants only permissions the client declares, so an app whose permission the client does not declare is not a candidate. The library declares AnkiDroid's and AnkiQuest's. For another app, declare its permission, `<package>.permission.READ_WRITE_DATABASE`, in the client's manifest.
- One candidate: the API uses it once the client holds its permission. Request it as before; Android's dialog names the app.
- Several candidates: the library opens a chooser once per process. The user picks an app and grants its permission; the choice is pinned to the app's package, authority and SHA-256 signing certificate. If that app is uninstalled, its certificate changes or another package holds its authority, the choice is dropped and the user is asked again.

## New API

All additive; existing calls behave as before with AnkiDroid as the only provider.

- `AddContentApi.getProvider(context)`: the provider in use (`packageName`, `authority`, `permission`), or null. Request its `permission` instead of `FlashCardsContract.READ_WRITE_PERMISSION` to support other providers.
- `AddContentApi.getProviders(context)`: the candidates.
- `AddContentApi.chooseProvider(context)`: opens the chooser.
- `FlashCardsContract.ACTION_FLASHCARDS_PROVIDER`: the intent action providers declare.

Apps that build content URIs from `FlashCardsContract` directly should use `FlashCardsContract.getAuthorityUri(getProvider(context).authority)` instead of `AUTHORITY_URI`.

## Publishing

A pull request that changes the library must raise `version` in `api/build.gradle.kts`. Maven Central versions are immutable.

On a push to `master` that touches `api/` or the [workflow](../.github/workflows/ankiquest_api_publish.yml), and on a manual run, the workflow checks for the tag `api-v<version>` and the POM on Maven Central. If both are absent, it runs the API tests with read-only permissions.

The repository variable `ANKIQUEST_PUBLICATION_ENABLED` must be `true` for publication. Leave it unset or false to hold releases. Only a qualifying push to `master` or a manual run on `master` can publish after the tests pass. Changing the variable alone does not start a run.

Runs for the same version wait for each other. The publisher checks the tag and POM again before signing, uploading to Maven Central and pushing the tag. It needs `MAVEN_CENTRAL_USERNAME` and `MAVEN_CENTRAL_PASSWORD` (a Central Portal token for `org.ankiquest`), `SIGNING_PRIVATE_KEY` and `SIGNING_PASSWORD`.
