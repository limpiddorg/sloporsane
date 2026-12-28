import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const root = resolve(import.meta.dirname, '../../..');
const require = createRequire(resolve(root, 'build-ai/web-frontend/package.json'));
const output = resolve(root, 'build-ai/web-unit/session-search.mjs');
require('esbuild').buildSync({ entryPoints: [resolve(root, 'integrations/web/frontend/src/lib/session-search.ts')],
  outfile: output, platform: 'node', format: 'esm', bundle: true });
const { compactSessions, orderSessions, searchSessions } = await import(pathToFileURL(output));

test('More deduplicates before searching and uses updatedAt only for missing send dates', () => {
  const a = { id: 'a', title: 'Projet A', lastUserMessageAt: 12 };
  const b = { id: 'b', title: 'Projet B', updatedAt: 11 };
  const c = { id: 'c', title: 'Projet C', lastUserMessageAt: 10, updatedAt: 13 };
  const empty = { id: 'empty', lastUserMessageAt: 0, updatedAt: 14 };
  const catalog = [empty, c, b, a, b];
  for (const pins of [[], ['b'], ['a', 'b', 'c', 'empty']]) {
    const { all } = orderSessions(catalog, new Set(pins));
    assert.deepEqual(all, [a, b, c, empty]);
    assert.deepEqual(searchSessions(all, 'Projet'), [a, b, c]);
  }
});

test('equal dates retain catalog order in More and within each compact group', () => {
  const sessions = ['a', 'b', 'c', 'd'].map(id => ({ id, title: 'Révision', workspace: '/repo/mobile', updatedAt: 10 }));
  const { all, pinned, conversations } = orderSessions(sessions, new Set(['d', 'b']));
  assert.deepEqual(searchSessions(all, ' rvsi  MBL '), sessions);
  assert.deepEqual(pinned, [sessions[1], sessions[3]]);
  assert.deepEqual(conversations, [sessions[0], sessions[2]]);
});

test('a sixth unpinned session stays visible until ten minutes after its last signal', () => {
  const sessions = Array.from({ length: 7 }, (_, i) => ({ id: String(i), lastUserMessageAt: i }));
  const sixth = sessions[0];
  const { pinned, conversations } = orderSessions([...sessions, sixth], new Set(['6']));
  const latest = sessions.slice(1, 6).reverse();
  assert.deepEqual(pinned, [sessions[6]]);
  assert.deepEqual(compactSessions(conversations, {}, undefined, 0).rows, latest);
  const activity = { [sixth.id]: { working: true } };
  assert.deepEqual(compactSessions(conversations, activity, undefined, 1).rows, [...latest, sixth]);
  sixth.unseenCompletion = true;
  assert.deepEqual(compactSessions(conversations, {}, undefined, 700_000).rows, [...latest, sixth]);
  sixth.unseenCompletion = false;
  sixth.lastActiveEndedAt = 700_000;
  assert.deepEqual(compactSessions(conversations, {}, undefined, 1_299_999).rows, [...latest, sixth]);
  assert.deepEqual(compactSessions(conversations, {}, undefined, 1_300_000).rows, latest);
});
