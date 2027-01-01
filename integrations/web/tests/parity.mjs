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
const { activityRows, activityEntries, visibleActivity, activityKinds, toolStatus, permissionSegments,
  changeFiles, changePath, memoryDiffs, projectedEdit, waitStatuses } = await load('activity');
const { RecapIdle } = await load('recap-idle');
const { subsessionDrawers, subsessionItem, subsessionFlows } = await load('subsessionDrawers');

test('only the direct caller sees each graph, even before a job starts or with legacy job ownership', () => {
  const child = { id: 'sub_4', name: 'Nested flow test', running: true };
  const sibling = { ...child, id: 'sub_6' };
  const deeper = { ...child, id: 'sub_7', parentId: child.id };
  const primary = { id: 'job_1', name: 'Review', running: true };
  const nested = { ...primary, id: 'job_2', parentId: child.id };
  const flow = (id, job) => ({ id, after: 'a', running: true, nodes: [{ id: 'review', dependsOn: [], job }] });
  const summary = { turn: 'u', items: [child, sibling, deeper], drawers: [{ after: 'a', ids: [child.id, deeper.id, sibling.id], running: true }],
    flows: [{ ...flow('once_5', primary), name: 'Main flow test' }, flow('once_9', nested),
      { ...flow('once_10'), parentId: deeper.id }, { ...flow('once_11'), parentId: sibling.id }] };
  const activity = { record: { id: 'a', role: 'activity', subsessions: summary }, activity: true, sources: [] };
  const tail = { record: { id: 'b', role: 'assistant' }, message: true };
  for (const live of [true, false]) {
    const { drawers, flows } = subsessionDrawers([activity, tail], live);
    const anchor = live ? tail : activity;
    assert.deepEqual(drawers.get(anchor).items, [{ ...child, children: [{ ...deeper, children: [] }] }, { ...sibling, children: [] }]);
    assert.deepEqual(flows.get(anchor).map(({ turn, flow }) => [turn, flow.id, flow.nodes[0].job.id]),
      [['u', 'once_5', 'job_1']]);
  }
  assert.equal(subsessionItem(summary, 'job_2'), nested);
  assert.equal(subsessionItem(summary, child.id), child);
  summary.flows.shift();
  assert.equal(subsessionDrawers([activity, tail], true).flows.size, 0);
  for (const [owner, expected] of [[child, 'once_9'], [deeper, 'once_10'], [sibling, 'once_11']]) {
    const groups = subsessionFlows([activity.record, tail.record], owner.id, summary);
    assert.deepEqual(groups.get(2).map(({ flow }) => flow.id), [expected]);
  }
});

test('frozen graphs split child Activity by raw offsets, while paused and legacy graphs follow the tail', () => {
  const flow = { id: 'once_9', parentId: 'sub_4', running: false, afterOffset: 3, nodes: [{ id: 'test' }] };
  const records = [
    { id: 'ask', role: 'user', content: [], subsessions: { turn: 'prior', flows: [flow] } },
    activityRecord('run', [{ type: 'text', text: 'Starting.' }, { type: 'tool_call', toolName: 'run_flow', callId: 'run' }]),
    { id: 'result', role: 'tool', content: [{ type: 'tool_result', callId: 'run' }] },
    reasoningRecord('verify'), reasoningRecord('more'),
  ];
  const current = { turn: 'u', flows: [{ ...flow, running: true, status: 'paused' }, { ...flow, id: 'legacy', afterOffset: undefined }] };
  const offsets = subsessionFlows(records, 'sub_4', current);
  const rows = activityRows(records, true, offsets);
  assert.deepEqual(rows.map(row => [row.record.id, row.flowOffset]), [
    ['ask', undefined], ['run', undefined], ['run/activity/1', 3], ['verify', 5],
  ]);
  assert.deepEqual(offsets.get(3), [{ turn: 'prior', flow }]);
  assert.deepEqual(offsets.get(5).map(({ turn, flow }) => [turn, flow.id]), [['u', 'once_9'], ['u', 'legacy']]);
});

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
  assert.equal(statistics(125000, { duration_ms: 2000, output_tokens: 100 }), '2m 5s · 50.0 tok/s');
  assert.equal(statistics(1000, { duration_ms: 2000 }), '1s');
});

test('activity throughput is weighted by measured model time, never missing measurements or wall time', () => {
  const measured = [{ output_tokens: 40, duration_ms: 2000 }, { output_tokens: 300, duration_ms: 3000 }];
  assert.equal(statistics(undefined, aggregateModelCalls(measured)), '68.0 tok/s');
  const missing = [null, undefined, {}, { duration_ms: 60000 }, { output_tokens: 100 },
    { output_tokens: -1, duration_ms: 1000 }, { output_tokens: 100, duration_ms: 0 },
    { output_tokens: 100, duration_ms: -100 }, { output_tokens: Infinity, duration_ms: 1000 },
    { output_tokens: 100, duration_ms: Infinity }, { output_tokens: NaN, duration_ms: 1000 },
    { output_tokens: 100, duration_ms: '1000' }];
  assert.equal(aggregateModelCalls(missing), undefined);
  assert.deepEqual(aggregateModelCalls([...measured, ...missing]), { output_tokens: 340, duration_ms: 5000 });
  assert.equal(statistics(undefined, aggregateModelCalls([{ output_tokens: 0, duration_ms: 1000 }])), '0.0 tok/s');
});

function activityRecord(id, content, model_call) {
  return { id, role: 'assistant', content, ...(model_call ? { model_call } : {}) };
}
const reasoningRecord = id => activityRecord(id, [{ type: 'reasoning', text: `Thinking ${id}` }]);

test('waits combine restored calls and live jobs by call ID, not label', () => {
  const wait = callId => ({ type: 'tool_call', toolName: 'wait', callId, arguments: { status: 'Checking build' } });
  const records = [activityRecord('old', [wait('old')]), { id: 'turn', role: 'user', content: [] },
    activityRecord('first', [wait('a')]), { id: 'steer_1', role: 'user', content: [] }, activityRecord('second', [wait('b')])];
  const commands = [{ callId: 'fast', visible: false }, { callId: 'b', status: 'Checking build', visible: true }];
  const ids = () => waitStatuses(records, commands).map(line => line.callId);
  assert.deepEqual(ids(), ['a', 'b']);
  records.push(activityRecord('moved', [{ type: 'tool_result', callId: 'b', metadata: { background_job: 'job' } }]));
  assert.deepEqual(ids(), ['a', 'b']);
  commands.pop();
  assert.deepEqual(ids(), ['a']);
  records.push(activityRecord('failed', [{ type: 'tool_result', callId: 'a', isError: true }]));
  assert.deepEqual(ids(), []);
});

test('activity distinguishes process exits from failures and missing scores from zero', () => {
  assert.equal(toolStatus('bash').status, 'Pending');
  assert.deepEqual(toolStatus('bash', { isError: true, metadata: { exit: 2 } }), { status: 'Completed', exit: 2 });
  for (const [metadata, status] of [[{ timedOut: true }, 'Failed'], [{ cancelled: true, started: true }, 'Cancelled'], [{ cancelled: true }, 'Not run']]) {
    const stopped = toolStatus('bash', { isError: true, metadata: { ...metadata, exit: 1 } });
    assert.equal(stopped.status, status);
    assert.equal(stopped.exit, null);
  }
  assert.deepEqual(permissionSegments([{ decision: 'ai_refused' }, { decision: 'ai_refused' }, { decision: 'ai_refused', confidence: 0 }, { decision: 'no' }]),
    [{ label: 'AI', tone: 'refused' }, { label: 'AI 0%', tone: 'refused' }, { label: 'Human Refused', tone: 'refused' }]);
});

test('approved edit replays use daemon projections, including move destinations, without splitting the call', () => {
  const replay = [{ type: 'tool_call', toolName: 'rerun_approved_action', callId: 'approved', arguments: { id: 'opaque' } }];
  const args = { filePaths: ['after', 'removed'], files: [
    { type: 'move', filePath: 'before', movePath: 'after' }, { type: 'delete', filePath: 'removed' }] };
  const permissions = { approved: [{ decision: 'manually_approved', tool: 'edit', details: { arguments: args } }] };
  const files = [{ type: 'move', filePath: '/work/before', movePath: '/work/after', relativePath: 'after', patch: '' },
    { type: 'delete', filePath: '/work/removed', relativePath: 'removed', patch: '-old' }];
  const result = { metadata: { approved_action: { tool: 'edit', arguments: args }, files } };
  for (const results of [new Map(), new Map([['approved', result]])]) {
    const items = activityEntries(replay, results, permissions);
    assert.equal(items.length, 1);
    const [item] = items;
    assert.equal(item.toolName, 'edit');
    const changes = changeFiles(item.toolName, item.arguments, item.result?.metadata);
    assert.deepEqual(changes, results.size ? files : args.files);
    assert.deepEqual(changes.map(changePath), args.filePaths);
  }
  assert.deepEqual(changeFiles('edit', { edits: '[invalid]' }), []);
  assert.equal(projectedEdit('edit', { edits: '[invalid]' }), true);
  assert.equal(projectedEdit('edit', { filePath: 'old', oldString: '', newString: 'was empty' }), false);
});

test('only native memory calls contribute the memory marker, once per Activity', () => {
  const names = ['memory_read', 'memory_save', 'memory_update', 'memory_delete',
    'crewmate_memory', 'dive_memory', 'navigator_memory', 'voyage_memory'];
  const calls = activityEntries(names.map(toolName => ({ type: 'tool_call', toolName, callId: toolName })), new Map(), {});
  assert.deepEqual(calls.map(call => call.toolName), names);
  for (const call of calls) assert.deepEqual(activityKinds([call]), ['memory'], call.toolName);
  assert.deepEqual(activityKinds(calls), ['memory']);
  assert.deepEqual(activityKinds([{ toolName: 'memory_other' }, { toolName: 'mcp_memory_read' }]), ['tools']);
  assert.deepEqual(activityKinds([{ toolName: 'crewmate_note' }, { toolName: 'navigator_note' },
    { toolName: 'mcp_crewmate_memory' }, { toolName: 'mcp_navigator_memory' }]), ['tools']);
  assert.deepEqual(activityKinds([...calls, { toolName: 'grep' }], ['read', 'memory']), ['read', 'memory', 'tools']);
});

test('only completed memory updates show their own recorded fields, in order', () => {
  const field = (title, oldText, newText) => ({ title, diff: `--- ${title}\n+++ ${title}\n@@ -1 +1 @@\n-${oldText}\n+${newText}\n` });
  const changes = [field('Test policy', 'Retry once.', 'Retry twice.'), field('Description', 'Old', 'New')];
  const metadata = { memory_diffs: changes };
  assert.deepEqual(memoryDiffs('memory_update', { metadata }), [
    { title: 'Test policy', diff: '@@ -1 +1 @@\n-Retry once.\n+Retry twice.' },
    { title: 'Description', diff: '@@ -1 +1 @@\n-Old\n+New' },
  ]);
  for (const [tool, title] of [['crewmate_memory', 'Crewmate memory'], ['navigator_memory', 'Crewmate memory'],
    ['dive_memory', 'Dive memory'], ['voyage_memory', 'Dive memory']]) {
    const note = field(title, 'Keep replies short.', 'Use one sentence.');
    assert.deepEqual(memoryDiffs(tool, { metadata: { memory_diffs: [note] } }),
      [{ title, diff: '@@ -1 +1 @@\n-Keep replies short.\n+Use one sentence.' }], tool);
  }
  for (const tool of ['memory_read', 'memory_save', 'memory_delete', 'mcp_memory_update', 'edit'])
    assert.deepEqual(memoryDiffs(tool, { metadata }), [], tool);
  for (const result of [undefined, {}, { isError: true, metadata }, { metadata: { ...metadata, cancelled: true } },
    { metadata: { memory_diffs: [{ title: 'Test policy', diff: 'not a patch' }] } },
    { metadata: { memory_diffs: [{ title: 'Test policy', diff: 'text @@ -1 +2 @@' }] } },
    { metadata: { memory_diffs: [] } }, { metadata: { memory_diffs: [null, {}, { title: 'Empty', diff: '' }] } }])
    assert.deepEqual(memoryDiffs('memory_update', result), []);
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
  assert.equal(statistics(undefined, rows[0].record.model_call), '68.0 tok/s');
  const results = new Map(rows[0].record.content.filter(part => part.type === 'tool_result').map(part => [part.callId, part]));
  assert.deepEqual(activityKinds(entries.map(part => ({ ...part, kind: part.type, result: results.get(part.callId) }))), ['reasoning', 'read', 'tools', 'refused']);
  assert.deepEqual(records, before);
  assert.ok(activityRows(records).every((row, index) => !row.bundled && row.record === records[index]));
});

test('bundles never cross visible text, user/system records, compaction, recap or lazy history boundaries', () => {
  const boundaries = [
    activityRecord('message', [{ type: 'text', text: 'Keep this explanation' }]),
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

test('mixed replies keep each Activity between the original text fragments, live and in readers', () => {
  const content = [
    { type: 'reasoning', text: 'Opening' },
    { type: 'text', text: 'Starting' },
    { type: 'reasoning', text: 'Middle' },
    { type: 'tool_call', toolName: 'read', callId: 'read' },
    { type: 'text', text: 'Waiting' },
    { type: 'reasoning', text: 'Closing' },
    { type: 'text', text: 'Done' },
  ];
  const call = { duration_ms: 1000, output_tokens: 15 };
  const metadata = { model: 'example' };
  for (const liveReply of [true, false]) for (const bundle of [true, false]) {
    const reply = { ...activityRecord('reply', content, call), metadata, liveReply };
    const before = structuredClone(reply);
    const rows = activityRows([reply], bundle).map(row => row.record);
    assert.deepEqual(rows.map(row => [row.id, row.textPart]), [
      ['reply/activity/0', undefined], ['reply', 1], ['reply/activity/2', undefined], ['reply', 4],
      ['reply/activity/5', undefined], ['reply', 6],
    ]);
    assert.deepEqual(rows.flatMap(row => row.content), content);
    assert.deepEqual(rows.filter(row => row.model_call), [rows[0]]);
    assert.deepEqual(rows[0].model_call, call);
    assert.deepEqual(rows.filter(row => row.metadata), [rows.at(-1)]);
    assert.deepEqual(reply, before);
  }
});

test('text boundaries separate adjacent activity runs even without leading or trailing Activity', () => {
  const reply = { ...activityRecord('reply', [
    { type: 'text', text: 'First' }, { type: 'reasoning', text: 'Middle' }, { type: 'text', text: 'Second' },
  ]), liveReply: true };
  const rows = activityRows([reasoningRecord('before'), reply, reasoningRecord('after')], true);
  assert.deepEqual(rows.map(row => row.record.content.map(part => part.text)),
    [['Thinking before'], ['First'], ['Middle'], ['Second'], ['Thinking after']]);
  assert.deepEqual(rows.map(row => row.bundled), [true, false, true, false, true]);
});

test('trailing Activity starts at its first visible part and joins only the following run', () => {
  const reply = activityRecord('reply', [
    { type: 'text', text: 'Keep this explanation' }, { type: 'text', text: '  ' },
    { type: 'reasoning', text: '' }, { type: 'reasoning', text: 'Separate' },
  ]);
  const rows = activityRows([reasoningRecord('before'), reply, reasoningRecord('after')], true);
  assert.deepEqual(rows.map(row => row.record.id), ['before', 'reply', 'reply/activity/3']);
  assert.deepEqual(rows[2].record.content.map(part => part.text), ['Separate', 'Thinking after']);
});

test('live bundles keep their first identity, recompute measured rates and do not invent empty activity', () => {
  const first = activityRecord('stable', [{ type: 'reasoning', text: 'Start' }]);
  assert.equal(activityRows([first], true)[0].record.model_call, undefined);
  const updated = { ...first, model_call: { output_tokens: 50, duration_ms: 1000 } };
  const rows = activityRows([updated, reasoningRecord('next')], true);
  assert.equal(rows[0].record.id, first.id);
  assert.equal(visibleActivity(rows[0].record.content).length, 2);
  assert.equal(statistics(undefined, rows[0].record.model_call), '50.0 tok/s');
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
