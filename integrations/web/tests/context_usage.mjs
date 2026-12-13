import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
const root = resolve(import.meta.dirname, '../../..');
const require = createRequire(resolve(root, 'build-ai/web-frontend/package.json'));
const output = resolve(root, 'build-ai/web-unit/context-usage.mjs');
require('esbuild').buildSync({ entryPoints: [resolve(root, 'integrations/web/frontend/src/lib/context-usage.ts')], outfile: output, platform: 'node', format: 'esm', bundle: true });
const { contextUsage: usage } = await import(pathToFileURL(output));
function contextUsage(info, percentageOnly = false) {
  const { counts, percent } = usage(info);
  return percentageOnly || !counts ? percent : `${counts} [${percent}]`;
}

test('provider usage and effective budget use spaced integers and rounded percentage', () => {
  assert.equal(contextUsage({ last_turn_used_context: 171658, total_context: 280000, context_limit: null }), '171 658 / 280 000 [61%]');
  assert.equal(contextUsage({ last_turn_used_context: 0, total_context: 280000 }), '0 / 280 000 [0%]');
  assert.equal(contextUsage({ last_turn_used_context: 1, total_context: 8 }), '1 / 8 [13%]');
  assert.equal(contextUsage({ last_turn_used_context: 300000, total_context: 280000 }), '300 000 / 280 000 [107%]');
});
test('composer percentage uses the same measurement, never draft estimates', () => {
  assert.equal(contextUsage({ last_turn_used_context: 171658, total_context: 280000 }, true), '61%');
  assert.equal(contextUsage({ last_turn_used_context: 0, total_context: 280000 }, true), '0%');
  assert.equal(contextUsage({ last_turn_used_context: 1, total_context: 8 }, true), '13%');
  assert.equal(contextUsage({ last_turn_used_context: 300000, total_context: 280000 }, true), '107%');
  assert.equal(contextUsage({}, true), '-');
  for (const invalid of [null, -1, 1.5, '100', NaN, Infinity, Number.MAX_SAFE_INTEGER + 1]) {
    assert.equal(contextUsage({ last_turn_used_context: invalid, total_context: 280000 }, true), '-');
    assert.equal(contextUsage({ last_turn_used_context: 120, total_context: invalid }, true), '-');
  }
  assert.equal(contextUsage({ last_turn_used_context: 120, total_context: 0 }, true), '-');
});
test('missing or invalid measurements never invent zero usage or a percentage', () => {
  assert.equal(contextUsage({}), '-');
  assert.equal(contextUsage({ last_turn_used_context: null, total_context: 280000 }), '- / 280 000 [-]');
  assert.equal(contextUsage({ last_turn_used_context: 120, total_context: null }), '120 / - [-]');
  for (const invalid of [-1, 1.5, '100', NaN, Infinity, Number.MAX_SAFE_INTEGER + 1]) {
    assert.equal(contextUsage({ last_turn_used_context: invalid, total_context: 280000 }), '- / 280 000 [-]');
    assert.equal(contextUsage({ last_turn_used_context: 120, total_context: invalid }), '120 / - [-]');
  }
  assert.equal(contextUsage({ last_turn_used_context: 120, total_context: 0 }), '120 / - [-]');
});
test('only the latest context fields count; cumulative, cached and output limits do not', () => {
  assert.equal(contextUsage({ last_turn_used_context: 4200, total_context: 128000, context_limit: 64000,
    max_output_tokens: 1000, usage: { cached_tokens: 500, reasoning_tokens: 100 } }), '4 200 / 128 000 [3%]');
  assert.equal(contextUsage({ last_turn_used_context: null, total_context: null, context_limit: 64000 }), '-');
});
