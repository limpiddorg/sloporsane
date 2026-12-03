import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
const root = resolve(import.meta.dirname, '../../..');
const require = createRequire(resolve(root, 'build-ai/web-frontend/package.json'));
async function load(name) {
  const output = resolve(root, `build-ai/web-unit/${name}.mjs`);
  require('esbuild').buildSync({ entryPoints: [resolve(root, `integrations/web/frontend/src/lib/${name}.ts`)], outfile: output,
    platform: 'node', format: 'esm', bundle: true, alias: { 'highlight.js/lib/common': require.resolve('highlight.js/lib/common') } });
  return import(pathToFileURL(output));
}
const { highlightLines, highlightPatch } = await load('syntax');
const { authorizationUrl } = await load('authorization');
const { statistics } = await load('statistics');
const { RecapIdle } = await load('recap-idle');

test('recap requires five continuous idle minutes and never retries a consumed period', () => {
  const idle = new RecapIdle();
  assert.equal(idle.due(100), false); assert.equal(idle.due(300099), false); assert.equal(idle.due(300100), true);
  idle.markRequested(); assert.equal(idle.due(900000), false);
  idle.activity(); assert.equal(idle.due(900000), false); assert.equal(idle.due(1200000), true);
  idle.pause(); assert.equal(idle.due(1500000), false); assert.equal(idle.due(1800000), true);
});

test('authentication URLs allow HTTPS and explicit loopback only', () => {
  for (const url of ['https://example.test/authorize?code=x', 'http://127.0.0.1:123/authorize', 'http://localhost:123/auth']) assert.ok(authorizationUrl(url));
  for (const url of ['javascript:alert(1)', 'data:text/html,test', 'http://example.test/', 'https://user:pass@example.test', '//example.test', null]) assert.equal(authorizationUrl(url), null);
});
test('statistics preserve unknown durations and missing throughput', () => {
  assert.equal(statistics(null, null), '');
  assert.equal(statistics(125000, { duration_ms: 2000, output_tokens: 100 }), '2m 5s · 50.0 tokens/s');
  assert.equal(statistics(1000, { duration_ms: 2000 }), '1s');
});
test('whole-document syntax retains multiline lexical context and never trusts source HTML', () => {
  const code = '/* start\n<script>unsafe</script>\nend */\nconst value = "text";';
  const lines = highlightLines(code, 'test.cpp');
  assert.equal(lines.length, 4);
  assert.match(lines[1], /hljs-comment/);
  assert.match(lines[1], /&lt;script&gt;/);
  assert.ok(lines.every(line => !line.includes('<script>')));
  assert.equal(highlightLines('plain <script>', 'unknown')[0], 'plain &lt;script&gt;');
  const patch = '@@ -2,1 +2,1 @@\n-<script>unsafe</script>\n+safe';
  const colored = highlightPatch(patch, 'test.cpp', code, code.replace('<script>unsafe</script>', 'safe'));
  assert.match(colored[1], /hljs-comment/); assert.match(colored[2], /hljs-comment/);
  assert.ok(colored.every(line => !line.includes('<script>')));
});
