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
const { statistics, aggregateModelCalls } = await load('statistics');
const { activityRows, visibleActivity, activityKinds, toolActivity, permissionLabels } = await load('activity');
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

test('activity throughput is weighted by measured model time, never missing measurements or wall time', () => {
  const measured = [{ output_tokens: 40, duration_ms: 2000 }, { output_tokens: 300, duration_ms: 3000 }];
  assert.equal(statistics(undefined, aggregateModelCalls(measured)), '68.0 tokens/s');
  const missing = [null, undefined, {}, { duration_ms: 60000 }, { output_tokens: 100 },
    { output_tokens: -1, duration_ms: 1000 }, { output_tokens: 100, duration_ms: 0 },
    { output_tokens: 100, duration_ms: -100 }, { output_tokens: Infinity, duration_ms: 1000 },
    { output_tokens: 100, duration_ms: Infinity }, { output_tokens: NaN, duration_ms: 1000 },
    { output_tokens: 100, duration_ms: '1000' }];
  assert.equal(aggregateModelCalls(missing), undefined);
  assert.deepEqual(aggregateModelCalls([...measured, ...missing]), { output_tokens: 340, duration_ms: 5000 });
  assert.equal(statistics(undefined, aggregateModelCalls([{ output_tokens: 0, duration_ms: 1000 }])), '0.0 tokens/s');
});

function activityRecord(id, content, model_call) {
  return { id, role: 'assistant', content, ...(model_call ? { model_call } : {}) };
}
const reasoningRecord = id => activityRecord(id, [{ type: 'reasoning', text: `Thinking ${id}` }]);

test('activity distinguishes process exits from failures and prefers saved permission traces', () => {
  const command = { toolName: 'bash', arguments: { mainCommand: 'npm\ntest' } };
  const trace = [{ decision: 'ai_accepted', confidence: 1 }];
  assert.equal(toolActivity(command, trace).status, 'Pending');
  assert.deepEqual(toolActivity(command, trace).permissions, [{ text: 'AI 100%', tone: 'sane' }]);
  const view = toolActivity({ ...command, result: { isError: true, metadata: { exit: 2, permissions: [{ decision: 'yes' }] } } }, trace);
  assert.equal(view.status, 'Completed');
  assert.equal(view.hint, 'npm test');
  assert.equal(view.exit, 2);
  assert.deepEqual(view.permissions, [{ text: 'Human', tone: 'sane' }]);
  for (const [metadata, status] of [[{ timedOut: true }, 'Failed'], [{ cancelled: true, started: true }, 'Cancelled'], [{ cancelled: true }, 'Not run']]) {
    const stopped = toolActivity({ ...command, result: { isError: true, metadata: { ...metadata, exit: 1 } } });
    assert.equal(stopped.status, status);
    assert.equal(stopped.exit, null);
  }
  assert.deepEqual(permissionLabels([{ decision: 'ai_refused' }, { decision: 'ai_refused' }, { decision: 'ai_refused', confidence: 0 }, { decision: 'no' }]),
    [{ text: 'AI', tone: 'slop' }, { text: 'AI 0%', tone: 'slop' }, { text: 'Human Refused', tone: 'slop' }]);
});

test('Sane activity bundles retain ordered tools/results, count entries and leave source history untouched', () => {
  const records = [
    activityRecord('first', [{ type: 'reasoning', text: 'Inspect the code' },
      { type: 'tool_call', toolName: 'read', callId: 'read', arguments: { filePath: 'src/main.ts' } },
      { type: 'tool_call', toolName: 'grep', callId: 'grep', arguments: { pattern: 'ready' } }], { output_tokens: 40, duration_ms: 2000 }),
    { id: 'read-result', role: 'tool', content: [{ type: 'tool_result', callId: 'read', output: 'Historical code', duration_ms: 90000 }] },
    { id: 'grep-result', role: 'tool', content: [{ type: 'tool_result', callId: 'grep', output: 'Match', isError: false }] },
    activityRecord('second', [{ type: 'reasoning', text: 'Build it' },
      { type: 'tool_call', toolName: 'bash', callId: 'build', arguments: { mainCommand: 'cargo' } },
      { type: 'tool_call', toolName: 'report_implementation_progress', callId: 'internal' }], { output_tokens: 300, duration_ms: 3000 }),
    { id: 'build-result', role: 'tool', content: [{ type: 'tool_result', callId: 'build', isError: true, output: 'Failure', metadata: { refused_message_id: 'refused' } }] },
  ];
  const before = structuredClone(records);
  for (const record of records) { Object.freeze(record.content); Object.freeze(record); }
  Object.freeze(records);
  const rows = activityRows(records, true);
  assert.equal(rows.length, 1);
  assert.equal(rows[0].record.id, 'first');
  assert.equal(rows[0].bundled, true);
  assert.deepEqual(rows[0].record.content, records.flatMap(record => record.content));
  const entries = visibleActivity(rows[0].record.content);
  assert.equal(entries.length, 5);
  assert.deepEqual(entries.map(part => part.toolName || part.type), ['reasoning', 'read', 'grep', 'reasoning', 'bash']);
  assert.equal(statistics(undefined, rows[0].record.model_call), '68.0 tokens/s');
  const results = new Map(rows[0].record.content.filter(part => part.type === 'tool_result').map(part => [part.callId, part]));
  assert.deepEqual(activityKinds(entries.map(part => ({ ...part, kind: part.type, result: results.get(part.callId) }))), ['reasoning', 'read', 'tools', 'refused']);
  assert.deepEqual(records, before);
  assert.ok(activityRows(records).every((row, index) => !row.bundled && row.record === records[index]));
});

test('bundles never cross visible text, user/system records, compaction, recap or lazy history boundaries', () => {
  const boundaries = [
    activityRecord('message', [{ type: 'text', text: 'Keep this explanation' }, { type: 'reasoning', text: 'Separate' }]),
    { ...reasoningRecord('compaction'), compaction: true },
    { ...reasoningRecord('recap'), recap: true },
    reasoningRecord('compaction-status-running'),
    { ...reasoningRecord('user'), role: 'user' },
    { ...reasoningRecord('system'), role: 'system' },
    { id: 'summary', role: 'activity', content: [], count: 2, kinds: ['read'] },
    { ...reasoningRecord('image'), images: [{ name: 'screen.png' }] },
    { ...reasoningRecord('footer'), metadata: { model: 'recorded-model', duration_ms: 2000 } },
    activityRecord('unknown', [{ type: 'future-visible-content' }]),
  ];
  for (const boundary of boundaries) {
    const rows = activityRows([reasoningRecord('before'), boundary, reasoningRecord('after')], true);
    assert.deepEqual(rows.map(row => row.bundled), [true, false, true], boundary.id);
    assert.equal(rows[1].record, boundary);
  }
});

test('live bundles keep their first identity, recompute measured rates and do not invent empty activity', () => {
  const first = activityRecord('stable', [{ type: 'reasoning', text: 'Start' }]);
  assert.equal(activityRows([first], true)[0].record.model_call, undefined);
  const updated = { ...first, model_call: { output_tokens: 50, duration_ms: 1000 } };
  const rows = activityRows([updated, reasoningRecord('next')], true);
  assert.equal(rows[0].record.id, first.id);
  assert.equal(visibleActivity(rows[0].record.content).length, 2);
  assert.equal(statistics(undefined, rows[0].record.model_call), '50.0 tokens/s');
  const empty = activityRecord('empty', [{ type: 'tool_call', toolName: 'complete_implementation_step' }]);
  assert.equal(activityRows([empty], true)[0].record, empty);
  assert.equal(activityRows([empty], true)[0].bundled, false);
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
