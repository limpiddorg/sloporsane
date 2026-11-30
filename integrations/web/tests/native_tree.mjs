import assert from 'node:assert/strict';
import { changeRows, compactDirectoryLabel } from '../frontend/src/lib/changes.ts';

const changes = { snapshot: 'fixture', initial_directories: ['', 'src/engine/search'],
  ancestors: ['src', 'src/engine', 'src/engine/search'],
  files: [{ path: 'src/engine/search/results.py', added: true, removed: true, target: { step: 1, substep: 1, diff: 2 } }] };
const loaded = {
  '': { path: '', entries: [{ name: 'src', directory: true }, { name: 'README.md', directory: false }], hidden: 0 },
  'src/engine/search': { path: 'src/engine/search', entries: [{ name: 'results.py', directory: false }, { name: 'unchanged.py', directory: false }], hidden: 3 },
};
const opened = new Set(changes.ancestors);
const compact = changeRows(changes, loaded, opened, false, '');
assert.equal(compact[0].label, 'src/engine/search');
assert.equal(compact[0].compacted, true);
assert.equal(compact.find(row => row.changed).changed.target.diff, 2);
assert.equal(compact.find(row => row.hidden).hidden, 3);
assert.equal(compact.find(row => row.changed).label, 'results.py');
const full = changeRows(changes, loaded, opened, true, '');
assert.deepEqual(full.filter(row => row.directory).map(row => row.label), ['src', 'engine', 'search']);
const kept = changeRows(changes, loaded, opened, false, 'src/engine');
assert.equal(kept[0].label, 'src/engine');
assert.equal(kept[1].label, 'search');
assert.ok(compactDirectoryLabel('very-long-directory-name/'.repeat(3)).includes('…'));
assert.equal(compactDirectoryLabel('src'), 'src');
console.log('Changes structural projection: 9 assertions passed');
