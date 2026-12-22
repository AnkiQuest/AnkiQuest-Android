// SPDX-License-Identifier: AGPL-3.0-or-later
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

const compare = fs.readFileSync(path.join(__dirname, '../workflows/screenshot_compare.yml'), 'utf8').replaceAll('\r\n', '\n');

function step(name) {
  const start = compare.indexOf(`      - name: ${name}\n`);
  assert.notEqual(start, -1, `Missing workflow step: ${name}`);
  const end = compare.indexOf('\n      - ', start + 1);
  return compare.slice(start, end === -1 ? undefined : end);
}

test('a missing baseline cannot produce a successful comparison', () => {
  assert.match(step('Wait for matching base screenshots'), /ankiquest-ci" screenshot-baseline --artifact screenshot --minutes 55'$/m);
  const download = step('Download base branch screenshots');
  assert.doesNotMatch(download, /continue-on-error:\s*true/);
  assert.match(download, /if_no_artifact_found:\s*fail/);
  assert.match(download, /allow_forks:\s*false/);
  assert.match(download, /run_id: \$\{\{ steps\.source\.outputs\.run-id \}\}/);
  assert.doesNotMatch(download, /(?:branch|workflow|search_artifacts):/);
  assert.ok(compare.indexOf('Download base branch screenshots') < compare.indexOf('Compare screenshots'));
});

test('compare changes automatically and check master rendering on demand', () => {
  assert.match(compare, /^  pull_request:$/m);
  assert.match(compare, /^  merge_group:\n    types: \[checks_requested\]$/m);
  assert.doesNotMatch(compare, /^  push:/m);
  assert.match(compare, /^  workflow_dispatch:$/m);
  assert.match(compare, /^    if: github\.event_name != 'workflow_dispatch' \|\| github\.ref == 'refs\/heads\/master'$/m);
});
