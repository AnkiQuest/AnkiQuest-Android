# Workflows

GitHub Actions is used to automate parts of our development workflow.

See https://docs.github.com/en/actions for more information.

## Quality Checks

We run checks on all Pull Requests (PRs). We recommend that when appropriate, developers run the 
following scripts before submitting a PR.

Alternately, you may run the actions on your fork of `Anki-Android`.

| **Job**                                                                                                    | **Command**                                                          | **Comments**                                                                                                                                             |
|------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------|
| [Lint (Kotlin)](lint.yml)            | `./gradlew lintAll ktLintCheck lint-rules:test --daemon`             | Android lint rules, formatting and tests for lint rules                                                                                                  |
| [Lint (JavaScript)](lint.yml)        | See script                                                           | Prettier, lint & code formatting                                                                                                                         |
| [Build Logic](lint.yml)              | `./gradlew -p buildSrc test` and `tools/validate-version-code.sh`    | Version-code bump checks                                                                                                                                 |
| [Unit Tests](tests_unit.yml)         | `./gradlew :AnkiDroid:jacocoCiUnitTestReports --daemon`<br/>PRs also run `./gradlew :AnkiDroid:testPlayDebugUnitTest -PankiquestUpdates=github --tests 'org.ankiquest.AnkiquestUpdaterTest' --daemon` on Ubuntu | Unit tests for the Android Project                                                                                                                       |
| [Emulator Tests](tests_emulator.yml) | `TEST_RELEASE_BUILD=true ./gradlew jacocoAndroidTestReport --daemon` | Emulator tests for the Android Project.<br/>CI runs `bash .github/disable_art_metrics.sh` and `adb shell settings put global hide_error_dialogs 1` first.<br/>Then runs `ReleaseSmokeTest` from `:baselineprofile` with `TEST_RELEASE_BUILD=false` |
| [CodeQL](codeql.yml)                 | N/A                                                                  | GitHub-only check.<br/>[Docs](https://codeql.github.com/)                                                                                                |

Unit tests run for affected modules on pull requests and merge groups. Pushes, manual runs and
the weekly de-flake schedule run the full unit test suite.

## Other Workflows

`lint.yml`, `tests_unit.yml`, `tests_emulator.yml`, `publish.yml` and the three
`screenshot_*.yml` workflows are upstream's files with the fork's changes
(`master` branch, Ubuntu-only pull request runs, concurrency, Gradle retries,
manual screenshot baselines, AnkiQuest's releases). Upstream merges conflict on them; keep the
fork's lines and take upstream's other changes.

Every workflow that runs the unit tests first copies AnkiQuest-Server master's API
examples and shared fixtures into the test resources
([server data](../../docs/ankiquest-server-data.md)); `ankiquest_api_contract.yml`
runs the API contract test against them.

`ankiquest_labels.yml` runs AnkiQuest/Infra's shared labelling workflows; the
label set is `labels.json` there.

`ankiquest_store_screenshots.yml` records the store listing's screenshots
(`AnkiquestStoreScreenshots`, dark) for phones, 7-inch and 10-inch tablets and
foldables, and uploads them as the `store-screenshots` artifact, one folder per
screen. It fails when a screenshot has the wrong size or an alpha channel.

### Merge queue cancellation

GitHub can leave jobs running after their merge group has been removed.

`cancel_merge_queue_runs.yml` is triggered when a temporary merge queue branch is deleted.
The workflow cancels unfinished runs for unmerged groups.

### Publish

`publish.yml` builds and signs the app on every push to `master` that is not
documentation only, and publishes the result as the nightly. A `quest-<number>` tag
publishes that release on GitHub, with the APK F-Droid checks its own build against.
