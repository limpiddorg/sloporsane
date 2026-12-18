import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
const root = resolve(import.meta.dirname, '../../..');
const require = createRequire(resolve(root, 'build-ai/web-frontend/package.json'));
const output = resolve(root, 'build-ai/web-unit/commands.mjs');
require('esbuild').buildSync({ entryPoints: [resolve(root, 'integrations/web/frontend/src/lib/commands.ts')], outfile: output, platform: 'node', format: 'esm', bundle: true });
const { parseCommand, commandSuggestions, completionAt, draftMarkup } = await import(pathToFileURL(output));
const info = { skills: [{ name: 'check-api' }, { name: 'check-ui' }, { name: 'new' }] };

test('only implemented local commands and advertised non-native skills are suggested', () => {
  assert.deepEqual(commandSuggestions('/ch', info), ['check-api', 'check-ui']);
  assert.deepEqual(commandSuggestions('/ch', {}), []);
  assert.deepEqual(commandSuggestions('/new ', info), []);
  assert.deepEqual(commandSuggestions('/', info, true), ['check-api', 'check-ui', 'connect', 'mcps', 'model', 'permissions']);
});
test('draft ink follows known references without changing arguments, paths or review restrictions', () => {
  const text = 'Use /check-ui, /unknown /check-api-extra src/check-ui /check-ui.js /check-ui/src https://check-ui';
  assert.deepEqual(draftMarkup(text, info), { tokens: [{ start: 4, end: 13, skill: true }], hint: '' });
  assert.deepEqual(draftMarkup(' /new ', info).tokens, [{ start: 1, end: 5, skill: false }]);
  assert.deepEqual(draftMarkup('/new', info, true).tokens, []);
  assert.deepEqual(draftMarkup('/check-ui ', {}).tokens, []);
});
test('the last leading skill supplies a literal hint until the first argument', () => {
  const catalog = { skills: [{ name: 'one' }, { name: 'two', 'argument-hint': '<dir> [note]' }] };
  assert.deepEqual(draftMarkup('/one /two ', catalog), {
    tokens: [{ start: 0, end: 4, skill: true }, { start: 5, end: 9, skill: true }], hint: '<dir> [note]',
  });
  for (const text of ['/one /two src', 'Use /two', '/two /one', '/two '.repeat(7)]) {
    assert.equal(draftMarkup(text, catalog).hint, '');
  }
});
test('native commands are never forwarded as model messages or skills', () => {
  assert.deepEqual(parseCommand('/new', info), { local: 'new' });
  assert.match(parseCommand('/model invented-argument', info).error, /does not accept arguments/);
  assert.match(parseCommand('/unknown', info).error, /Unknown command/);
});
test('daemon selection is suggested and accepts no credentials in the composer', () => {
  assert.deepEqual(commandSuggestions('/dae', { skills: [{ name: 'daemon' }] }), ['daemon']);
  assert.deepEqual(parseCommand('/daemon', info), { local: 'daemon' });
  assert.match(parseCommand('/daemon wss://daemon.example.com/sos', info).error, /does not accept arguments/);
});
test('BTW accepts raw text and provider dialogs work during review', () => {
  assert.deepEqual(parseCommand('/btw btw-2 Explain this', info), { local: 'btw', input: 'btw-2 Explain this' });
  for (const name of ['mcps', 'permissions']) assert.deepEqual(parseCommand(`/${name}`, info, true), { local: name });
});
test('completion replaces only the token at the cursor, including prose and skill chains', () => {
  const prose = 'Please use /ch later';
  assert.deepEqual(completionAt(prose, 14, info), { start: 11, end: 14, options: ['check-api', 'check-ui'] });
  assert.deepEqual(parseCommand(prose, info), {});
  assert.deepEqual(completionAt('/check-api /ch rest', 13, info), { start: 11, end: 14, options: ['check-api', 'check-ui', 'compact', 'connect'] });
  assert.deepEqual(completionAt('Use (/ch-old), please', 8, info), { start: 5, end: 12, options: ['check-api', 'check-ui'] });
  for (const text of ['path/ch', 'https://ch', '/ch/file', '/ch.js', 'C:/ch']) {
    assert.equal(completionAt(text, text.indexOf('ch') + 2, info), null);
  }
});
test('worktree and turn navigation stay local and reject arguments', () => {
  for (const name of ['worktree', 'walkthrough', 'undo', 'redo']) {
    assert.deepEqual(parseCommand(`/${name}`, info), { local: name });
    assert.deepEqual(commandSuggestions(`/${name}`, info), [name]);
    assert.match(parseCommand(`/${name} extra`, info).error, /does not accept arguments/);
  }
});
test('review rejects native session commands and preserves plain discussion', () => {
  for (const command of ['new', 'resume', 'undo', 'redo', 'compact', 'worktree', 'walkthrough', 'btw', 'daemon', 'recap']) {
    assert.match(parseCommand(`/${command}`, info, true).error, /not available during review/);
  }
  assert.deepEqual(parseCommand('/model', info, true), { local: 'model' });
  assert.deepEqual(parseCommand('Explain /model without running it.', info, true), {});
});
test('leading skill chains share raw input and remain bounded', () => {
  assert.deepEqual(parseCommand('/check-api /check-ui "src dir" keep $ARGUMENTS\nraw  ', info), {
    skills: [{ name: 'check-api', input: '"src dir" keep $ARGUMENTS\nraw  ' }, { name: 'check-ui', input: '"src dir" keep $ARGUMENTS\nraw  ' }],
  });
  assert.deepEqual(parseCommand('/check-api', info, true), { skills: [{ name: 'check-api', input: '' }] });
  assert.match(parseCommand('/check-api '.repeat(7), info).error, /At most six/);
});
