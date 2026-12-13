# AnkiQuest server data

The unit tests run against AnkiQuest-Server `master`. They read its API
examples (`docs/api/examples/*.json`) from the test resources'
`ankiquest-api/` and its shared fixtures (`tests/fixtures/*.json`) from
`ankiquest/`. Neither is committed and nothing pins a server commit:

```sh
cargo install --locked --git https://github.com/AnkiQuest/AnkiQuest-Dev ankiquest-ci
ankiquest-ci server-data
```

copies them from a shallow, sparse clone of `master` and prints the server
commit. The pose list is the pinned
AnkiQuest-Art release's `poses.json`, which the same command downloads and
checks against the SHA-256 `ankiquest-art.json` pins before writing it next
to the server data. Every workflow that runs the unit tests (`tests_unit.yml`,
`ankiquest_api_contract.yml`, the `screenshot_*.yml` workflows and
`ankiquest_banner.yml`) runs it before Gradle. Server and Art files are read
as JSON data only; no server code runs.

The files live in `:ankiquest-core`'s test resources, which are not
published as test fixtures: both core's tests and the app's tests read
them from the classpath, the app through a `srcDir` in
`AnkiDroid/build.gradle.kts`, so one copy serves both and CI's fetch is
the only writer.

To test against a server change before it reaches `master`:

```sh
ankiquest-ci server-data --ref <branch, tag or full commit SHA>
ankiquest-ci server-data --from ../AnkiQuest-Server   # a local checkout
./gradlew :AnkiDroid:testFullDebugUnitTest --tests 'com.ichi2.anki.ankiquest.AnkiquestApiContractTest'
```

The API contract workflow takes the same ref as its optional `server_ref`
input on manual dispatch.

## Example catalog

`ankiquest-api/names.json` is committed. It assigns each example Android
knows to one group:

- `consumed`: exercised by the Android API consumer tests.
- `boards` and `challenges`: further consumed groups.
- `unused`: examples Android does not read.
- `not_yet`: examples for a future Android feature. Move them to a consumed
  group when its consumer assertions land.

An example the catalog doesn't list counts as `not_yet`, so a new server
example doesn't fail the tests. A name the server no longer has fails the
contract test until it leaves the catalog. The server's `android-contract`
check reads the consumed groups and rejects a server change that removes one
of those examples, a key path in it or a JSON type at that path.

## When the server changes

A server change that breaks these tests is fixed in the same change, or
Android is updated right after. CI on every pull request and on `master`
fetches `master` again, so a breaking server merge turns them red until
then. The screenshot tests and the README banner draw screens from the
examples: a server change to those values changes the pictures, and the
screenshot baseline is stored again.

Run the workflow helper tests with `node --experimental-strip-types --test .github/tests/*.test.ts`.
