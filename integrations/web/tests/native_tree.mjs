import assert from 'node:assert/strict';
import { changeRows, compactDirectoryLabel, liveChanges, relativeDirectory, repositoryPath } from '../frontend/src/lib/changes.ts';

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

const diffs = [
  { path: '/saved/project/src/engine/search/results.py', patch: '--- a/file\n+++ b/file\n-old\n+new' },
  { path: 'tests/test_search.py', patch: 'new file mode 100644\n+test' },
  { path: 'removed.txt', patch: 'deleted file mode 100644\n-old' },
  { path: 'binary.png', patch: 'Binary files differ' },
];
const built = { repository_root: '/saved/project', repository_tree: 'historical-tree', whole: { complete: true, diffs },
  substeps: [{ complete: true, diffs: [diffs[0]] }, { complete: true, diffs }] };
const live = liveChanges(built, 3);
assert.equal(live.snapshot, 'historical-tree');
assert.deepEqual(live.initial_directories, ['', 'src/engine/search', 'tests']);
assert.deepEqual(new Set(live.ancestors), new Set(['src', 'src/engine', 'src/engine/search', 'tests']));
assert.deepEqual(live.files.map(file => [file.path, file.added, file.removed]), [
  ['src/engine/search/results.py', true, true], ['tests/test_search.py', true, false],
  ['removed.txt', false, true], ['binary.png', true, true],
]);
assert.deepEqual(live.files[0].target, { step: 3, substep: 0, diff: 0 });
assert.deepEqual(liveChanges(built, 3, 1).files[0].target, { step: 3, substep: 1, diff: 0 });
assert.equal(liveChanges(built, 3, 0).files.length, 1);
assert.deepEqual(liveChanges(built, 3, 2), live, 'Human validation uses the whole-step scope');
assert.ok(liveChanges({ ...built, whole: { diffs, complete: false } }, 3).files.every(file => !file.target));
const unavailable = liveChanges({ ...built, repository_tree: '' }, 3);
assert.equal(unavailable.snapshot, null);
assert.deepEqual(unavailable.initial_directories, []);
assert.deepEqual(unavailable.files, live.files, 'Missing trees do not hide preserved changes');
assert.deepEqual(liveChanges(undefined, 0), { snapshot: null, initial_directories: [], ancestors: [], files: [] });
assert.equal(repositoryPath('/saved/project-other/file.py', '/saved/project'), '/saved/project-other/file.py');
assert.equal(repositoryPath('/saved/project/file.py', '/saved/project/'), 'file.py');
for (const path of ['', 'src', 'src/engine']) assert.equal(relativeDirectory(path), true);
for (const path of ['/outside', '../outside', 'src/../other', 'src//other']) assert.equal(relativeDirectory(path), false);

const neighbors = { ...loaded, 'src/engine/search': { path: 'src/engine/search', hidden: 0,
  entries: ['a.py', 'b.py', 'c.py', 'd.py', 'e.py', 'f.py', 'results.py'].map(name => ({ name, directory: false })) } };
const bounded = changeRows(changes, neighbors, opened, false, '');
assert.equal(bounded.filter(row => !row.directory && !row.hidden).length, 6, 'Five terminal items plus the unrelated root README');
assert.equal(bounded.find(row => row.hidden).hidden, 2);
assert.ok(bounded.some(row => row.changed?.path === 'src/engine/search/results.py'));
assert.equal(changeRows(changes, neighbors, opened, true, '').filter(row => row.hidden).length, 0);
const manyChanges = { ...changes, files: neighbors['src/engine/search'].entries.map(entry => ({
  ...changes.files[0], path: 'src/engine/search/' + entry.name })) };
assert.equal(changeRows(manyChanges, neighbors, opened, false, '').filter(row => row.changed).length, 7, 'Every change survives the five-item limit');
assert.equal(changeRows(changes, neighbors, new Set(), false, '').filter(row => row.changed).length, 0, 'Folders remain collapsible');
console.log('Changes tree checks passed: historical scope, targets, signs, lazy directories, compaction and required files.');
