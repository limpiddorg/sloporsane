// Terminating protocol checks, compiled only into build-ai/.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
const root = resolve(import.meta.dirname, '../../..');
const require = createRequire(resolve(root, 'build-ai/web-frontend/package.json'));
require('esbuild').buildSync({ entryPoints: [resolve(root, 'integrations/web/frontend/src/lib/daemon.ts')],
  outfile: resolve(root, 'build-ai/web-unit/daemon.mjs'), platform: 'node', format: 'esm', bundle: true });
const { HistoryTransfer, DaemonConnection } = await import(pathToFileURL(resolve(root, 'build-ai/web-unit/daemon.mjs')));
const header = { requestId: 'r', sessionId: 's', messageCount: 1, session: { id: 's' },
  purpose: 'page', page: { first: 'm', last: 'm', hasOlder: false, hasNewer: false } };
const record = { id: 'm', role: 'user', content: [{ type: 'text', text: 'héllo' }] };
const chunk = { ...header, type: 'session.history_chunk', messageIndex: 0, partIndex: 0, last: true, data: JSON.stringify(record) };
class Connection extends DaemonConnection {
  requests = [];
  request(type, fields) { this.requests.push({ type, fields }); return Promise.resolve({}); }
}

test('history requires correlation, contiguous parts and exact completion count', () => {
  for (const change of [{ requestId: 'other' }, { sessionId: 'other' }, { messageIndex: 1 }, { partIndex: 1 }, { data: 'invalid' }]) {
    assert.throws(() => new HistoryTransfer(header).append({ ...chunk, ...change }));
  }
  const transfer = new HistoryTransfer(header);
  transfer.append({ ...chunk, data: chunk.data.slice(0, 10), last: false });
  assert.throws(() => transfer.finish(header));
  transfer.append({ ...chunk, data: chunk.data.slice(10), partIndex: 1 });
  assert.deepEqual(transfer.finish(header), [record]);
  assert.throws(() => transfer.finish({ ...header, messageCount: 2 }));
});

test('partial history leaves the old view intact and disables input', () => {
  const connection = new Connection(() => {});
  connection.state.messages = [record];
  connection.receive({ ...header, type: 'session.attach_started' });
  assert.equal(connection.state.restoring, true);
  assert.deepEqual(connection.state.messages, [record]);
  connection.receive(chunk);
  connection.receive({ ...header, type: 'session.attached', live: { executing: true, permission: { permissionId: 'p' } } });
  assert.equal(connection.state.restoring, false);
  assert.equal(connection.state.running, true);
  assert.equal(connection.state.permission.permissionId, 'p');
});

test('refreshing the displayed conversation keeps input available; restoring it after reload does not', () => {
  const connection = new Connection(() => {});
  connection.state.session = { id: 's' };
  connection.state.messages = [record];
  connection.receive({ ...header, type: 'session.attach_started' });
  assert.equal(connection.state.restoring, false);
  assert.deepEqual(connection.state.messages, [record]);
  connection.receive(chunk);
  connection.receive({ ...header, type: 'session.attached' });
  assert.equal(connection.state.restoring, false);
  const reloaded = new Connection(() => {});
  reloaded.receive({ type: 'daemon.ready', protocolVersion: 7, session: { id: 's' }, live: {} });
  reloaded.receive({ ...header, type: 'session.attach_started' });
  assert.equal(reloaded.state.restoring, true);
});

test('Discussion preview never replaces the attached implementation or permissions', () => {
  const connection = new Connection(() => {});
  connection.state.info = { implementation_view: true, discussion_id: 's' };
  connection.state.session = { id: 'branch' };
  connection.state.messages = [];
  connection.state.implementation = { status: 'running' };
  connection.receive({ ...header, type: 'session.attach_started' });
  connection.receive(chunk);
  connection.receive({ ...header, type: 'session.attached' });
  assert.equal(connection.state.session.id, 'branch');
  assert.equal(connection.state.implementation.status, 'running');
  assert.deepEqual(connection.state.messages, []);
  assert.equal(connection.state.restoring, false);
});

test('older history is not overwritten by unsolicited live messages', () => {
  const connection = new Connection(() => {});
  connection.state.page.hasNewer = true;
  connection.receive({ type: 'provider.message_arrived', messages: [record] });
  assert.deepEqual(connection.state.messages, []);
  connection.state.page.hasNewer = false;
  connection.receive({ type: 'provider.message_arrived', messages: [record] });
  connection.receive({ type: 'provider.message_arrived', messages: [record] });
  assert.deepEqual(connection.state.messages, [record]);
});

test('new session clears pending approvals, histories and construction state', () => {
  const connection = new Connection(() => {});
  connection.state.permission = { permissionId: 'p' }; connection.state.implementation = {};
  connection.state.messages = [record];
  connection.receive({ type: 'session.reset', info: {} });
  assert.equal(connection.state.permission, null);
  assert.equal(connection.state.implementation, null);
  assert.deepEqual(connection.state.messages, []);
});

test('unknown transfers and incompatible daemon versions fail closed', () => {
  const connection = new Connection(() => {});
  assert.throws(() => connection.receive(chunk));
  assert.throws(() => connection.receive({ type: 'daemon.ready', protocolVersion: 6 }));
});

test('refresh restoration issues reads, never sends messages or attaches again', () => {
  const connection = new Connection(() => {});
  connection.receive({ type: 'daemon.ready', protocolVersion: 7, session: { id: 's' }, info: {}, live: { executing: true } });
  assert.equal(connection.state.running, true);
  assert.deepEqual(connection.requests.map(item => item.type), ['session.list', 'btw.list']);
});

function reviewTransfer(connection, branch, records = [record], sessionId = 's') {
  const start = { ...header, sessionId, requestId: `review-${branch.id}`, messageCount: records.length, branch };
  connection.receive({ ...start, type: 'btw.started' });
  for (const [messageIndex, item] of records.entries())
    connection.receive({ ...start, type: 'btw.chunk', messageIndex, partIndex: 0, last: true, data: JSON.stringify(item) });
  connection.receive({ ...start, type: 'btw.finished' });
}

test('revision-plan history is separate from step review and commits only complete transfers', () => {
  const connection = new Connection(() => {});
  connection.state.session = { id: 's' };
  reviewTransfer(connection, { id: 'step', review: true, review_step: 0, status: 'completed', error: '' });
  const answer = { ...record, id: 'revision-answer' };
  reviewTransfer(connection, { id: 'revision', review: true, revision_planning: true, status: 'completed', error: '' }, [answer]);
  assert.deepEqual(connection.state.review.records, [record]);
  assert.equal(connection.state.review.step, 0);
  assert.deepEqual(connection.state.revisionReview.records, [answer]);
  assert.equal(connection.state.revisionReview.step, null);
  // implementation.state sends branch histories before its implementation.updated reply.
  connection.receive({ type: 'implementation.updated', implementation: { revision: 1, revision_planning: true } });
  assert.deepEqual(connection.state.revisionReview.records, [answer]);
  // Publishing a new candidate changes the revision, not the discussion's lifetime.
  connection.receive({ type: 'implementation.updated', implementation: { revision: 2, revision_planning: true } });
  assert.deepEqual(connection.state.revisionReview.records, [answer]);
  connection.receive({ ...header, requestId: 'partial', type: 'btw.started', branch: { review: true, revision_planning: true } });
  assert.deepEqual(connection.state.revisionReview.records, [answer]);
  connection.receive({ type: 'implementation.updated', implementation: { revision: 3, revision_planning: false } });
  assert.equal(connection.state.revisionReview, null);
});

test('review lifecycle outlives acknowledgement and never replaces construction status', () => {
  const connection = new Connection(() => {});
  connection.state.session = { id: 's' };
  connection.state.implementation = { review_step: 0 };
  connection.state.running = true;
  connection.receive({ type: 'implementation.review.accepted', sessionId: 's' });
  assert.equal(connection.state.review.status, 'running');
  reviewTransfer(connection, { id: 'step', review: true, review_step: 0, status: 'failed', error: 'Provider unavailable' });
  assert.equal(connection.state.review.status, 'failed');
  assert.equal(connection.state.review.error, 'Provider unavailable');
  assert.equal(connection.state.running, true);
  connection.receive({ type: 'implementation.review.accepted', sessionId: 's' });
  assert.equal(connection.state.review.error, '');
  assert.deepEqual(connection.state.review.records, [record]);
  reviewTransfer(connection, { id: 'step', review: true, review_step: 0, status: 'interrupted', error: '' });
  assert.equal(connection.state.review.status, 'interrupted');
  connection.receive({ type: 'implementation.revision.review.accepted', sessionId: 's' });
  assert.equal(connection.state.revisionReview.status, 'running');
  assert.equal(connection.state.review.status, 'interrupted');
});

test('review transfers from other sessions and non-review branches cannot replace visible review', () => {
  const connection = new Connection(() => {});
  connection.state.session = { id: 's' };
  const branch = { id: 'step', review: true, review_step: 0, status: 'completed' };
  reviewTransfer(connection, branch);
  reviewTransfer(connection, branch, [], 'other');
  reviewTransfer(connection, { ...branch, review: false }, []);
  assert.deepEqual(connection.state.review.records, [record]);
  connection.receive({ type: 'session.reset', info: {} });
  assert.equal(connection.state.review, null);
  assert.equal(connection.state.revisionReview, null);
});

test('pending review belongs to the connection through acknowledgement, rejection and disconnection', async t => {
  const original = globalThis.WebSocket;
  globalThis.WebSocket = { OPEN: 1 };
  t.after(() => { globalThis.WebSocket = original; });
  const sent = [], connection = new DaemonConnection(() => {});
  connection.socket = { readyState: 1, send: text => sent.push(JSON.parse(text)), close() {} };
  connection.state.connected = true;
  connection.state.session = { id: 's' };
  connection.state.implementation = { review_step: 0 };
  const pending = connection.request('implementation.review', { sessionId: 's', step: 0, text: 'Review' });
  assert.equal(connection.state.reviewPending, true);
  await assert.rejects(connection.request('implementation.review', { text: 'Duplicate' }), /pending review/);
  assert.equal(sent.length, 1);
  connection.receive({ type: 'implementation.review.accepted', sessionId: 's', requestId: sent[0].requestId });
  await pending;
  assert.equal(connection.state.reviewPending, false);
  assert.equal(connection.state.review.status, 'running');
  const rejected = connection.request('implementation.review', { text: 'Rejected' });
  connection.receive({ type: 'request.failed', requestId: sent[1].requestId, error: 'Rejected by daemon' });
  await assert.rejects(rejected, /Rejected by daemon/);
  assert.equal(connection.state.reviewPending, false);
  const disconnected = connection.request('implementation.review', { text: 'Disconnect' });
  connection.receive({ type: 'session.reset', info: {} });
  const newer = connection.request('implementation.review', { text: 'New session' });
  assert.equal(connection.state.reviewPending, true);
  connection.receive({ type: 'request.failed', requestId: sent[2].requestId, error: 'Old request rejected' });
  await assert.rejects(disconnected, /Old request rejected/);
  assert.equal(connection.state.reviewPending, true);
  connection.close();
  await assert.rejects(newer, /Connection lost/);
  assert.equal(connection.state.reviewPending, false);
});

function navigationConnection(t) {
  const original = globalThis.WebSocket;
  globalThis.WebSocket = { OPEN: 1 };
  t.after(() => { globalThis.WebSocket = original; });
  const sent = [], connection = new DaemonConnection(() => {});
  connection.socket = { readyState: 1, send: text => sent.push(JSON.parse(text)), close() {} };
  connection.state.connected = true;
  connection.state.session = header.session;
  connection.state.messages = [record];
  t.after(() => connection.close());
  return { connection, sent };
}

test('Bash prompts restore metadata and clear only on their own acknowledged reply', async t => {
  const { connection, sent } = navigationConnection(t);
  const prompt = { type: 'bash_prompt.requested', sessionId: 's', questionId: 'q',
    command: 'grep -F -e "$PATTERN" -- file.txt', workdir: '/workspace', fields: { PATTERN: true } };
  connection.receive(prompt);
  assert.deepEqual(connection.state.question, prompt);
  const reloaded = new Connection(() => {});
  reloaded.receive({ type: 'daemon.ready', protocolVersion: 7, session: { id: 's' }, live: { executing: true, question: prompt } });
  assert.deepEqual(reloaded.state.question, prompt);
  assert.equal(reloaded.state.running, true);
  assert.deepEqual(reloaded.requests.map(item => item.type), ['session.list', 'btw.list']);
  const rejected = connection.request('bash_prompt.reply', { questionId: 'q', values: { PATTERN: 'private-test-input' } });
  connection.receive({ type: 'request.failed', requestId: sent.at(-1).requestId, error: 'Invalid Bash prompt reply' });
  await assert.rejects(rejected, /Invalid Bash prompt/);
  assert.deepEqual(connection.state.question, prompt);
  const pending = connection.request('bash_prompt.reply', { questionId: 'q', values: { PATTERN: 'private-test-input' } });
  assert.ok(!JSON.stringify(connection.state).includes('private-test-input'));
  assert.deepEqual(Object.keys([...connection.pending.values()][0]).sort(), ['questionId', 'reject', 'resolve', 'timer', 'type']);
  connection.receive({ type: 'bash_prompt.answered', requestId: 'unrelated' });
  assert.deepEqual(connection.state.question, prompt);
  connection.receive({ ...prompt, questionId: 'next' });
  connection.receive({ type: 'bash_prompt.answered', requestId: sent.at(-1).requestId });
  await pending;
  assert.equal(connection.state.question.questionId, 'next');
  const cancelled = connection.request('bash_prompt.reject', { questionId: 'next' });
  assert.equal(Object.hasOwn(sent.at(-1), 'values'), false);
  connection.receive({ type: 'bash_prompt.answered', requestId: sent.at(-1).requestId });
  await cancelled;
  assert.equal(connection.state.question, null);
  for (const type of ['execution.completed', 'execution.cancelled', 'execution.failed', 'session.reset']) {
    connection.receive(prompt);
    connection.receive({ type });
    assert.equal(connection.state.question, null);
  }
});

test('undo and redo commit only complete navigation history and exclude the draft record', async t => {
  const { connection, sent } = navigationConnection(t);
  for (const type of ['session.undo', 'session.redo']) {
    const pending = connection.request(type);
    const start = { ...header, requestId: sent.at(-1).requestId, purpose: 'navigation', messageCount: 2 };
    const draft = { ...record, id: 'draft', images: [{ name: 'saved.png', mime: 'image/png', data: 'AAEC', origin: 'clipboard' }] };
    assert.equal(connection.state.navigating, true);
    await assert.rejects(connection.request(type), /idle/);
    connection.receive({ ...start, type: 'session.attach_started' });
    connection.receive({ ...start, type: 'session.history_chunk', messageIndex: 0, partIndex: 0, last: true, data: JSON.stringify(draft) });
    assert.deepEqual(connection.state.messages, [record]);
    connection.receive({ ...start, type: 'session.history_chunk', messageIndex: 1, partIndex: 0, last: true, data: JSON.stringify(record) });
    connection.receive({ ...start, type: 'session.attached' });
    const result = await pending;
    assert.equal(result.draft.text, 'héllo');
    assert.equal(result.draft.attachments[0].data, 'AAEC');
    assert.equal(connection.state.navigating, false);
    assert.deepEqual(connection.state.messages, [record]);
    assert.equal(sent.filter(item => item.type === type).length, 1);
  }
});

test('navigation rejection preserves history; unknown or malformed transfers cannot replace it', async t => {
  const { connection, sent } = navigationConnection(t);
  const failed = connection.request('session.undo');
  connection.receive({ type: 'request.failed', requestId: sent[0].requestId, error: 'File conflict' });
  await assert.rejects(failed, /File conflict/);
  assert.equal(connection.state.navigating, false);
  assert.deepEqual(connection.state.messages, [record]);
  assert.throws(() => connection.receive({ ...header, purpose: 'navigation', type: 'session.attach_started' }), /Unexpected/);
  const pending = connection.request('session.undo');
  const start = { ...header, requestId: sent.at(-1).requestId, purpose: 'navigation' };
  assert.throws(() => connection.receive({ ...start, sessionId: 'other', type: 'session.attach_started' }), /Unexpected/);
  connection.receive({ ...start, type: 'session.attach_started' });
  connection.receive({ ...chunk, requestId: start.requestId, data: JSON.stringify({ ...record, role: 'assistant' }) });
  assert.throws(() => connection.receive({ ...start, type: 'session.attached' }), /user message/);
  assert.deepEqual(connection.state.messages, [record]);
  connection.close();
  await assert.rejects(pending, /Connection lost/);
  assert.equal(connection.state.navigating, false);
  assert.equal(sent.filter(item => item.type === 'session.undo').length, 2);
});

test('a first worktree switch restores the new empty session with history, never attach', () => {
  const connection = new Connection(() => {});
  connection.receive({ type: 'worktree.switched', sessionId: 'created', info: { workspace: '/worktree' } });
  assert.equal(connection.state.session.id, 'created');
  assert.equal(connection.state.restoring, true);
  assert.equal(connection.state.running, false);
  assert.deepEqual(connection.requests, [
    { type: 'session.history', fields: { sessionId: 'created', direction: 'latest' } },
    { type: 'session.list', fields: {} },
  ]);
});

test('summary, retry and BTW state restore independently from principal execution', () => {
  const connection = new Connection(() => {}), events = [];
  connection.subscribe(event => events.push(event.type));
  connection.receive({ type: 'daemon.ready', protocolVersion: 7, session: { id: 's' }, live: {
    summary: { kind: 'recap', requestId: 'recap' }, retry: { attempt: 2, limit: 10, until: 100 }, executing: false } });
  assert.equal(connection.state.summary.kind, 'recap');
  connection.receive({ type: 'recap.cancelled', requestId: 'recap' });
  assert.equal(connection.state.summary, null);
  connection.state.running = true;
  connection.receive({ type: 'compaction.progress', automatic: true, attempt: 2, limit: 3 });
  assert.equal(connection.state.summary.attempt, 2);
  connection.receive({ type: 'compaction.completed', automatic: true });
  assert.equal(connection.state.running, true);
  reviewTransfer(connection, { id: 'btw-1', review: false, status: 'completed', standalone: true });
  assert.deepEqual(connection.state.threads['btw-1'].records, [record]);
  assert.equal(connection.state.running, true);
  connection.receive({ type: 'provider.selected', info: {} });
  assert.equal(connection.state.session, null);
  assert.deepEqual(connection.state.threads, {});
  assert.ok(events.includes('compaction.completed'));
});
