// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

const store = fs.readFileSync(path.join(__dirname, '../workflows/screenshot_store.yml'), 'utf8').replaceAll('\r\n', '\n');

// Once the stored baseline expires, a manual run is the only way to draw it again
// for the exact base commit.
test('expired baselines can be regenerated manually without a source change', () => {
  assert.match(store, /^  workflow_dispatch:/m);
});

test('failed, empty, or PR recordings cannot be published as branch baselines', () => {
  const start = store.indexOf('      - name: Upload screenshot baseline\n');
  assert.notEqual(start, -1);
  const end = store.indexOf('\n      - ', start + 1);
  const upload = store.slice(start, end === -1 ? undefined : end);
  assert.doesNotMatch(upload, /always\(\)/);
  assert.match(upload, /github\.event_name != 'pull_request'/);
  assert.match(upload, /if-no-files-found:\s*error/);
});

test('every master push records its own baseline', () => {
  assert.match(store, /^  push:\n    branches:\n      - master$/m);
  assert.doesNotMatch(store.split('\n  push:\n')[1].split(/\n  \w+:/)[0], /^    paths(-ignore)?:/m);
});
