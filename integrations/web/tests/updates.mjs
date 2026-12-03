import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
const root = resolve(import.meta.dirname, '../../..');
const require = createRequire(resolve(root, 'build-ai/web-frontend/package.json'));
const output = resolve(root, 'build-ai/web-unit/updates.mjs');
require('esbuild').buildSync({ entryPoints: [resolve(root, 'integrations/web/frontend/src/lib/updates.ts')], outfile: output, platform: 'node', format: 'esm', bundle: true });
const { HostUpdates, RESUME_KEY, updating } = await import(pathToFileURL(output));
const offer = { enabled: true, phase: 'idle', current: 'v1.0.0', available: 'v1.0.1', offerId: 'host-offer' };
function storage() {
  const values = new Map();
  globalThis.sessionStorage = { getItem: key => values.get(key) || null, setItem: (key, value) => values.set(key, value), removeItem: key => values.delete(key) };
}
test('lost start replies never replay installation and keep only return metadata', async () => {
  storage(); const calls = [];
  const updates = new HostUpdates(async (type, offerId) => {
    calls.push([type, offerId]);
    if (type === 'update.start') throw new Error('connection lost');
    return calls.length === 1 ? offer : { ...offer, phase: 'pulling-image' };
  }, () => {});
  await updates.poll(); await updates.start('saved-session'); await updates.start('saved-session');
  assert.equal(calls.filter(([type]) => type === 'update.start').length, 1);
  assert.deepEqual(calls.find(([type]) => type === 'update.start'), ['update.start', 'host-offer']);
  const saved = JSON.parse(sessionStorage.getItem(RESUME_KEY));
  assert.deepEqual(Object.keys(saved).sort(), ['created', 'offerId', 'sessionId', 'version']);
  assert.equal(saved.sessionId, 'saved-session');
  updates.close();
});
test('refresh restores observation only and disabled builds do not poll forever', async () => {
  storage(); sessionStorage.setItem(RESUME_KEY, JSON.stringify({ ...offer, version: offer.available, created: Date.now() }));
  const calls = []; const updates = new HostUpdates(async type => { calls.push(type); return { enabled: false, phase: 'idle' }; }, () => {});
  updates.resume(); assert.equal(updates.state.phase, 'reconnecting');
  await updates.poll(); assert.equal(updates.state.enabled, false); assert.deepEqual(calls, ['update.status']); updates.close();
});
test('definitive rejection clears return metadata; completion allows an explicit reload', async () => {
  storage(); const updates = new HostUpdates(async type => type === 'update.start' ? { error: 'Stale offer' } : offer, () => {});
  await updates.poll(); await updates.start(); assert.equal(updates.state.phase, 'failed'); assert.equal(sessionStorage.getItem(RESUME_KEY), null);
  assert.equal(updating({ ...offer, phase: 'completed' }), false); updates.close();
});
test('return monitoring has a deadline without retrying mutations', async () => {
  storage(); const saved = Date.now(); sessionStorage.setItem(RESUME_KEY, JSON.stringify({ offerId: 'x', created: saved }));
  const updates = new HostUpdates(async () => { throw new Error('offline'); }, () => {});
  updates.resume(); const now = Date.now; Date.now = () => saved + 1800001;
  try { await updates.poll(); assert.equal(updates.state.phase, 'failed'); } finally { Date.now = now; updates.close(); }
});
