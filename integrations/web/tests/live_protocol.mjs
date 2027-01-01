// Terminating protocol checks, compiled only into build-ai/.
import assert from 'node:assert/strict';
import { test, afterEach } from 'node:test';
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
const connections = [];
afterEach(() => { for (const connection of connections.splice(0)) connection.close(); });
class Connection extends DaemonConnection {
  constructor(changed) { super(changed); connections.push(this); }
  requests = [];
  request(type, fields) { this.requests.push({ type, fields }); return Promise.resolve({}); }
}

test('a pushed catalog refreshes the sidebar without switching the active conversation', () => {
  const connection = new Connection(() => {});
  connection.state.session = header.session;
  connection.state.messages = [record];
  const sessions = [{ id: 'other' }, header.session];
  connection.receive({ type: 'sessions.changed', catalogChanged: true, sessions, activity: {} });
  assert.deepEqual(connection.state.sessions, sessions);
  assert.equal(connection.state.session, header.session);
  assert.deepEqual(connection.state.messages, [record]);
  assert.equal(connection.requests.length, 0);
  connection.receive({ type: 'sessions.changed', catalogChanged: true, activity: {} });
  assert.equal(connection.requests[0].type, 'session.list');
});

test('Crewmate snapshots survive New chat and refresh for confirmed dives, not partial transfers', () => {
  const connection = new Connection(() => {});
  const lists = () => connection.requests.filter(request => request.type === 'crewmate.list').length;
  const info = { crewmates: true };
  connection.receive({ type: 'daemon.ready', protocolVersion: 7, info });
  assert.equal(lists(), 1);
  const state = { crewmates: [{ id: 'marketing', dives: [], sessions: [{ sessionId: 'talk' }], logbook: [],
    cocrewmateIds: [], listeners: [], revisions: [] }], flows: [] };
  connection.receive({ type: 'crewmate.state', state });
  connection.receive({ type: 'session.reset', info });
  assert.deepEqual(connection.state.crewmates, state);
  connection.receive({ type: 'session.created', session: { id: 'first' }, info });
  assert.equal(lists(), 2);
  connection.receive({ ...header, type: 'session.attach_started', info });
  connection.receive(chunk);
  assert.equal(lists(), 2);
  connection.receive({ ...header, type: 'session.attached' });
  assert.equal(lists(), 3);
  connection.receive({ type: 'sessions.changed', activity: {} });
  assert.equal(lists(), 4);
  connection.receive({ type: 'crewmate.state', state: { crewmates: [], flows: [] } });
  assert.deepEqual(connection.state.crewmates.crewmates, []);
  assert.equal(connection.state.session.id, 's');
  assert.deepEqual(connection.state.messages, [record]);
  connection.receive({ type: 'daemon.ready', protocolVersion: 7, info: {} });
  connection.receive({ type: 'sessions.changed', activity: {} });
  assert.equal(lists(), 4);
});

test('Crewmate removal clears each idle attachment even before session.reset, without sending requests', () => {
  const owner = { id: 'atlas', sessions: [{ sessionId: 'talk' }], dives: [{ sessionId: 'dive', navigationSessionId: 'worker' }] };
  const other = { id: 'other', sessions: [], dives: [] };
  for (const id of ['talk', 'dive', 'worker']) {
    const connection = new Connection(() => {});
    connection.state.session = { id };
    connection.state.messages = [record];
    connection.state.crewmates = { crewmates: [owner, other], flows: [] };
    connection.receive({ type: 'crewmate.state', state: { crewmates: [other], flows: [] } });
    assert.equal(connection.state.session, null);
    assert.deepEqual(connection.state.messages, []);
    connection.receive({ type: 'session.reset', info: { crewmates: true } });
    assert.deepEqual(connection.state.crewmates.crewmates, [other]);
    assert.deepEqual(connection.requests, []);
  }
});

test('Crewmate logbook preserves contiguous pages across refreshes and ignores obsolete cursors', () => {
  const connection = new Connection(() => {});
  const history = Array.from({ length: 60 }, (_, i) => ({ id: `entry-${i}` }));
  const receive = (logbook, before) => connection.receive({ type: 'crewmate.state', crewmateId: 'marketing', before,
    state: { crewmates: [{ id: 'marketing', dives: [], logbook }], flows: [] } });
  const current = () => connection.state.crewmates.crewmates[0];
  receive(history.slice(1, 51));
  receive(history.slice(51), history[50].id);
  assert.equal(current().logbookEnd, true);
  receive(history.slice(0, 50));
  assert.deepEqual(current().logbook, history);
  assert.equal(current().logbookEnd, true);
  receive(history.slice(51), history[50].id);
  assert.deepEqual(current().logbook, history);
  const replacement = history.slice(0, 50).map(item => ({ id: `new-${item.id}` }));
  receive(replacement);
  assert.deepEqual(current().logbook, replacement);
  assert.notEqual(current().logbookEnd, true);
});

test('Crewmate requests use legacy names only until a reconnect advertises both dialects', async t => {
  const { connection, sockets } = reconnectingConnection(t);
  const text = 'Navigator: Created voyage, crewmateId and dive';
  const profile = { name: 'Navigator', prompt: text, revision: 1, flowIds: ['flow'] };
  const target = { crewmateId: 'nav_07' };
  const listener = { kind: 'dive', name: 'dive', sourceSessionId: 'dive', text };
  const events = [];
  connection.subscribe(event => events.push(event));
  for (const legacy of [true, false]) {
    const socket = sockets.at(-1);
    const info = legacy ? { navigators: true } : { navigators: true, crewmates: true };
    const prefix = legacy ? 'navigator' : 'crewmate';
    const owner = legacy ? { navigatorId: 'nav_07' } : target;
    const state = legacy ? { navigators: [], flows: [] } : { crewmates: [], flows: [] };
    socket.emit({ type: 'daemon.ready', protocolVersion: 7, info });
    assert.equal(connection.state.info.crewmates, true);
    await assert.rejects(connection.request('crewmate.delete', { ...target, revision: 1, permanent: true }), /Update the daemon/);
    assert.deepEqual(socket.sent.map(item => item.type), ['session.list', `${prefix}.list`]);
    socket.emit({ type: `${prefix}.state`, requestId: socket.sent.at(-1).requestId, state });

    const saving = connection.request('crewmate.save', { ...target, ...profile, cocrewmateIds: ['peer'] });
    const save = socket.sent.at(-1);
    assert.deepEqual(save, { type: `${prefix}.save`, requestId: save.requestId, ...owner, ...profile,
      ...(legacy ? { conavigatorIds: ['peer'] } : { cocrewmateIds: ['peer'] }) });
    socket.emit({ type: `${prefix}.state`, requestId: save.requestId, ...owner, state });
    const saved = await saving;
    assert.deepEqual(saved, { type: 'crewmate.state', requestId: save.requestId, ...target, state: { crewmates: [], flows: [] } });
    assert.deepEqual(events.at(-1), saved);

    const listening = connection.request('crewmate.listen', { ...target, revision: 2, listener });
    const listen = socket.sent.at(-1);
    assert.deepEqual(listen, { type: `${prefix}.listen`, requestId: listen.requestId, ...owner, revision: 2,
      listener: { ...listener, kind: legacy ? 'voyage' : 'dive' } });
    socket.emit({ type: `${prefix}.state`, requestId: listen.requestId, state });
    await listening;

    for (const direct of [true, false]) {
      socket.emit({ type: 'session.reset', info });
      const sending = connection.request('message.send', { ...target, text, ...(direct && { crewmateSession: true }) });
      const first = socket.sent.at(-1);
      assert.deepEqual(first, { type: 'message.send', requestId: first.requestId, ...owner, text,
        ...(direct && { [`${prefix}Session`]: true }) });
      socket.emit({ type: 'request.failed', requestId: first.requestId, error: 'No provider' });
      await assert.rejects(sending, /No provider/);
    }
    socket.end(); connection.foreground();
  }
  const unsupported = sockets.at(-1);
  unsupported.emit({ type: 'daemon.ready', protocolVersion: 7, info: {} });
  await assert.rejects(connection.request('message.send', { ...target, text }), /unavailable/);
  assert.deepEqual(unsupported.sent.map(item => item.type), ['session.list']);
});

test('legacy Crewmate catalogs preserve links, history and user text while adapting protocol labels', () => {
  const connection = new Connection(() => {});
  const info = { navigators: true };
  connection.receive({ type: 'daemon.ready', protocolVersion: 7, info });
  const text = 'Navigator: Created voyage';
  const definition = { navigatorId: 'untouched', name: 'Voyage' };
  const flow = { id: 'f', navigatorId: 'owner' };
  const listener = { kind: 'voyage', name: 'Voyage', text, sourceSessionId: 'other' };
  const profile = { name: 'Navigator', prompt: text, conavigatorIds: ['peer'], listeners: [listener] };
  const revision = { ...profile, revision: 1, summary: 'Created navigator', flows: [{ ...flow, definition }] };
  const exchange = { navigatorId: 'peer', sessionId: 'other', messages: [{ navigatorId: 'owner', text }] };
  const work = { sessionId: 'work', title: 'Voyage', sessionIds: ['direct'], navigationSessionId: 'journal',
    turns: [{ anchor: 'm', revision: 1 }], memories: [{ id: 'note', text }] };
  const owner = { ...profile, id: 'owner', revisions: [revision], sessions: [{ sessionId: 'direct' }],
    voyages: [{ ...work, exchanges: [exchange] }] };
  const receive = (logbook, before) => connection.receive({ type: 'navigator.state', navigatorId: 'owner', before,
    state: structuredClone({ navigators: [{ ...owner, logbook }], flows: [flow] }) });
  receive([{ id: 'end', voyageId: 'work', action: 'Completed', source: 'Voyage', text },
    { id: 'update', voyageId: 'work', action: 'Updated voyage', source: 'Voyage', routingId: 'route', text }]);
  receive([{ id: 'start', voyageId: 'work', action: 'Created voyage', source: 'Session', sessionId: 'direct', text }], 'update');
  const { crewmates: [crew], flows } = connection.state.crewmates;
  assert.equal(crew.name, 'Navigator');
  assert.deepEqual(crew.cocrewmateIds, ['peer']);
  assert.deepEqual(crew.listeners, [{ ...listener, kind: 'dive' }]);
  assert.deepEqual(flows, [{ id: 'f', crewmateId: 'owner' }]);
  assert.deepEqual(crew.revisions, [{ name: 'Navigator', prompt: text, revision: 1, summary: 'Created crewmate',
    cocrewmateIds: ['peer'], listeners: crew.listeners, flows: [{ ...flows[0], definition }] }]);
  assert.deepEqual(crew.sessions, owner.sessions);
  assert.deepEqual(crew.dives, [{ ...work, exchanges: [{ crewmateId: 'peer', sessionId: 'other',
    messages: [{ crewmateId: 'owner', text }] }] }]);
  assert.deepEqual(crew.logbook, [
    { id: 'end', diveId: 'work', action: 'Completed', source: 'Dive', text },
    { id: 'update', diveId: 'work', action: 'Updated dive', source: 'Voyage', routingId: 'route', text },
    { id: 'start', diveId: 'work', action: 'Created dive', source: 'Session', sessionId: 'direct', text },
  ]);

  const historical = { id: 'm', role: 'assistant', content: [{ type: 'tool_call', toolName: 'navigator_memory',
    callId: 'c', arguments: { text } }] };
  const page = { ...header, sessionId: 'work', session: { id: 'work', voyage: true } };
  connection.receive({ ...page, type: 'session.attach_started', info });
  connection.receive({ ...chunk, sessionId: 'work', data: JSON.stringify(historical) });
  connection.receive({ ...page, type: 'session.attached' });
  assert.deepEqual(connection.state.messages, [historical]);
});

test('historical log labels are projected only for the corresponding system events', () => {
  const connection = new Connection(() => {});
  const events = [
    ['Added memory', 'Navigator memory', 'Crewmate memory'],
    ['Updated memory', 'Voyage memory', 'Dive memory'],
    ['Deleted memory', 'Navigator memory', 'Crewmate memory'],
    ['Requested stop', 'Voyage was not running', 'Dive was not running'],
    ['Received message', 'Navigator memory'], ['Sent message', 'Voyage memory'],
    ['Received message', 'Voyage was not running'], ['Added memory', 'Voyage memory!'],
    ['Requested stop', 'Voyage was not running.'],
  ];
  const logbook = events.map(([action, text]) => ({ action, text, source: 'Voyage', sessionId: 's', voyageId: 'd' }));
  connection.receive({ type: 'navigator.state', state: { navigators: [{ id: 'owner', logbook }] } });
  assert.deepEqual(connection.state.crewmates.crewmates[0].logbook, events.map(([action, text, label]) =>
    ({ action, text: label ?? text, source: 'Voyage', sessionId: 's', diveId: 'd' })));
});

test('only dive lifecycle entries collapse historical reasons to Paused', () => {
  const connection = new Connection(() => {});
  const causes = ['Awaiting validation', 'Waiting for input', 'Cancelled', 'Stopped', 'Interrupted', 'Failed'];
  const logbook = causes.map(action => ({ action, diveId: 'd', source: 'Dive', text: 'Old reason' }));
  const other = [{ action: 'Received message', diveId: 'd', source: 'You', text: 'Awaiting validation' },
    { action: 'Failed', routingId: 'r', diveId: 'd', source: 'Routing', text: 'Not a dive event' }];
  connection.receive({ type: 'crewmate.state', state: { crewmates: [{ id: 'owner', logbook: [...logbook, ...other] }] } });
  assert.deepEqual(connection.state.crewmates.crewmates[0].logbook,
    [...logbook.map(entry => ({ ...entry, action: 'Paused', text: '' })), ...other]);
});

test('only a routed share proves the origin of a dive, including across logbook pages', () => {
  const connection = new Connection(() => {});
  const source = 'Co-navigator: Navigator Voyage';
  const canonical = 'Co-Crewmate: Navigator Voyage';
  const receipt = { action: 'Received message', source, routingId: 'share', text: source };
  const created = { action: 'Created voyage', source, routingId: 'share', voyageId: 'work' };
  const voyages = ['work', 'trigger', 'other'].map(sessionId => ({ sessionId, title: source, source }));
  const receive = (logbook, before) => connection.receive({ type: 'navigator.state', navigatorId: 'owner', before,
    state: { navigators: [{ id: 'owner', voyages, logbook }] } });
  const current = () => connection.state.crewmates.crewmates[0];
  receive([created, { ...created, routingId: 'listener', voyageId: 'trigger' },
    { ...created, routingId: 'unknown', voyageId: 'other', id: 'cursor' }]);
  assert.deepEqual(current().dives, voyages);
  receive([receipt, { ...receipt, routingId: 'listener', triggerId: 't' },
    { ...receipt, routingId: 'unknown', action: 'Received trigger' }, { ...receipt, routingId: undefined }], 'cursor');
  assert.deepEqual(current().dives, [{ ...voyages[0], source: canonical }, ...voyages.slice(1)]);
  assert.deepEqual(current().logbook.map(item => item.source), [canonical, source, source, canonical, source, source, source]);
  assert.equal(current().logbook[3].text, source);
});

test('shared catalogs recognize both dive markers and flow owners without changing saved definitions', () => {
  const connection = new Connection(() => {});
  connection.receive({ type: 'session.listed', sessions: [{ id: 'direct', voyage: true }, { id: 'work', dive: true }, { id: 'plain' }] });
  assert.deepEqual(connection.state.sessions.filter(item => item.dive).map(item => item.id), ['direct', 'work']);
  const definition = { navigatorId: 'untouched', kind: 'voyage' };
  connection.receive({ type: 'flow.state', flowRevision: 1, state: { flows: [
    { id: 'a', navigatorId: 'owner', definition }, { id: 'b', crewmateId: 'owner' }, { id: 'c' },
  ] } });
  assert.deepEqual(connection.state.flows.flows, [{ id: 'a', crewmateId: 'owner', definition },
    { id: 'b', crewmateId: 'owner' }, { id: 'c' }]);
});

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
  connection.state.session = { id: 'old' };
  connection.state.info = { discussion_id: 'old' };
  connection.state.messages = [record];
  connection.receive({ ...header, type: 'session.attach_started', info: { discussion_id: 's' } });
  assert.equal(connection.state.restoring, true);
  assert.equal(connection.state.recovery, null);
  assert.deepEqual(connection.state.messages, [record]);
  connection.receive(chunk);
  assert.equal(connection.state.info.discussion_id, 'old');
  connection.receive({ ...header, type: 'session.attached', live: { executing: true, permission: { permissionId: 'p' } } });
  assert.equal(connection.state.info.discussion_id, 's');
  assert.equal(connection.state.restoring, false);
  assert.equal(connection.state.running, true);
  assert.equal(connection.state.permission.permissionId, 'p');
});

for (const legacy of [false, true]) test(`live updates retain split assistant text ${legacy ? 'without' : 'with'} textPart`, () => {
  const connection = new Connection(() => {});
  const fragment = (text, textPart) => ({ id: 'reply', role: 'assistant', content: [{ type: 'text', text }],
    ...(!legacy && { textPart }) });
  const records = [fragment('first', 0), { id: 'activity', role: 'activity', content: [] }, fragment('last', 2)];
  const page = { ...header, messageCount: records.length };
  connection.receive({ ...page, type: 'session.attach_started' });
  records.forEach((item, messageIndex) => connection.receive({ ...chunk, messageIndex, data: JSON.stringify(item) }));
  connection.receive({ ...page, type: 'session.attached' });
  const live = { type: 'harness.message_arrived', sessionId: 's', messages: [record] };
  connection.receive(live);
  connection.receive(live);
  assert.deepEqual(connection.state.messages.map(item => [item.id, item.content]),
    [...records, record].map(item => [item.id, item.content]));
});

test('late messages and completion cannot overwrite a different conversation', () => {
  const connection = new Connection(() => {});
  connection.state.session = header.session;
  connection.state.info = { discussion_id: 's' };
  connection.state.outgoing = record;
  connection.state.running = true;
  const late = { sessionId: 'old', info: { discussion_id: 'old' }, messages: [record] };
  connection.receive({ type: 'harness.message_arrived', ...late });
  connection.receive({ type: 'execution.completed', ...late });
  connection.receive({ type: 'message.retracted', sessionId: 'old', messageId: record.id });
  assert.equal(connection.state.info.discussion_id, 's');
  assert.deepEqual(connection.state.messages, []);
  assert.equal(connection.state.outgoing, record);
  assert.equal(connection.state.running, true);
  assert.deepEqual(connection.requests, []);
});

test('a retraction immediately removes just the withdrawn turn, including steering and replies', () => {
  const connection = new Connection(() => {});
  const { state } = connection;
  state.session = header.session;
  state.running = true;
  state.permission = { permissionId: 'p' };
  state.messages = [record, { ...record, id: 'target' }, { ...record, id: 'steer_1' }, { ...record, id: 'answer', role: 'assistant' }];
  connection.receive({ type: 'message.retracted', sessionId: 's', messageId: 'target' });
  assert.deepEqual(state.messages, [record]);
  assert.equal(state.running, false);
  assert.equal(state.permission, null);
  assert.ok(connection.requests.some(({ type, fields }) => type === 'session.history' && fields.direction === 'latest'));
});

test('only live shell calls start timers, and results end them even while browsing older history', () => {
  const connection = new Connection(() => {});
  const { state } = connection;
  const call = { id: 'call', role: 'assistant', content: [{ type: 'tool_call', toolName: 'bash', callId: 'c', arguments: { mainCommand: 'npm' } }] };
  connection.receive({ ...header, type: 'session.attach_started' });
  connection.receive({ ...chunk, data: JSON.stringify(call) });
  connection.receive({ ...header, type: 'session.attached', live: { executing: true } });
  assert.deepEqual(state.commands, []);
  connection.receive({ type: 'provider.message_arrived', sessionId: 's', messages: [call] });
  assert.equal(state.commands.length, 1);
  state.page = { ...state.page, hasNewer: true };
  connection.receive({ type: 'harness.message_arrived', sessionId: 's', messages: [
    { id: 'done', role: 'tool', content: [{ type: 'tool_result', callId: 'c' }] }] });
  assert.deepEqual(state.commands, []);
  assert.deepEqual(state.messages, [call]);
});

test('cancellation before session.created still releases the first outgoing message', async t => {
  const { connection, sockets: [socket] } = reconnectingConnection(t);
  socket.emit({ type: 'daemon.ready', protocolVersion: 7 });
  const sending = connection.request('message.send', { text: 'First message' });
  const requestId = socket.sent.at(-1).requestId;
  socket.emit({ type: 'execution.preparing', requestId, sessionId: 'new' });
  socket.emit({ type: 'execution.cancelled', requestId, sessionId: 'new', messages: [] });
  await sending;
  assert.equal(connection.state.outgoing, null);
  assert.equal(connection.state.running, false);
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

test('123 history fragments publish only the completed history, not staging data', () => {
  let notifications = 0;
  const connection = new Connection(() => notifications++), events = [];
  connection.subscribe(event => events.push(event.type));
  connection.receive({ ...header, type: 'session.attach_started' });
  const before = notifications, serialized = JSON.stringify({ ...record, content: [{ type: 'text', text: 'x'.repeat(500) }] });
  for (let partIndex = 0; partIndex < 123; partIndex++) {
    connection.receive({ ...chunk, partIndex, last: partIndex === 122,
      data: serialized.slice(Math.floor(partIndex * serialized.length / 123), Math.floor((partIndex + 1) * serialized.length / 123)) });
  }
  assert.equal(notifications, before);
  assert.ok(!events.includes('session.history_chunk'));
  connection.receive({ ...header, type: 'session.attached' });
  assert.equal(notifications, before + 1);
});

for (const timeout of [false, true]) for (const blocking of [false, true]) {
  test(`history ${timeout ? 'timeout' : 'failure'} cleans its transfer and ${blocking ? 'requires explicit reconnect' : 'keeps secondary reads nonblocking'}`, async t => {
    t.mock.timers.enable({ apis: ['setTimeout'] });
    const { connection, sent } = navigationConnection(t);
    const request = connection.history('latest', '', blocking ? 'other' : 's');
    const start = { ...header, requestId: sent.at(-1).requestId, sessionId: blocking ? 'other' : 's' };
    connection.receive({ ...start, type: 'session.attach_started' });
    connection.receive({ ...chunk, ...start, type: 'session.history_chunk', data: '{', last: false });
    const rejected = assert.rejects(request);
    if (timeout) t.mock.timers.tick(120000);
    else connection.receive({ type: 'request.failed', requestId: start.requestId, error: 'History unavailable' });
    await rejected;
    assert.equal(connection.transfers.size, 0);
    assert.equal(connection.transferTimers.size, 0);
    assert.deepEqual(connection.state.messages, [record]);
    assert.equal(connection.state.connected, !blocking);
    assert.equal(connection.state.restoring, false);
    assert.equal(connection.state.reconnecting, false);
    if (blocking) assert.match(connection.state.error, /Reconnect/);
    else {
      connection.receive({ ...chunk, requestId: start.requestId });
      connection.receive({ ...start, type: 'session.attached' });
      const send = connection.request('message.send', { text: 'Draft retained by its owner' });
      connection.receive({ type: 'message.accepted', requestId: sent.at(-1).requestId });
      await send;
    }
  });
}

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

test('a shared turn blocks local sends and queues until the session deadline, without replay', async t => {
  const sent = [], connection = new DaemonConnection(() => {});
  connection.socket = { readyState: 1, send: text => sent.push(JSON.parse(text)), close() {} };
  connection.state.connected = true;
  connection.state.session = { id: 's' };
  let now = 100;
  t.mock.method(performance, 'now', () => now);
  connection.receive({ type: 'message.accepted', session: { id: 's' }, turnRequestId: 'other', info: { send_wait_ms: 10000 } });
  assert.equal(connection.state.running, true);
  assert.equal(connection.state.sendDeadline, 10100);
  await assert.rejects(connection.request('message.send', { text: 'Not yet' }), /countdown/);
  await assert.rejects(connection.request('dive.decide', { sessionId: 's', validationId: 'check', verdict: 'accepted' }), /countdown/);
  await assert.rejects(connection.request('flow.resume', { sessionId: 's', runId: 'run', text: 'Not yet' }), /countdown/);
  await assert.rejects(connection.request('btw.send', { text: 'Not yet' }), /countdown/);
  await assert.rejects(connection.request('implementation.review', { text: 'Not yet' }), /countdown/);
  now += 9999;
  await assert.rejects(connection.request('message.queue', { text: 'Too early' }), /countdown/);
  assert.equal(sent.length, 0);
  now++;
  const queued = connection.request('message.queue', { text: 'Follow up' });
  assert.equal(sent[0].afterRequestId, 'other');
  assert.equal(sent[0].sessionId, 's');
  connection.receive({ type: 'message.queued', requestId: sent[0].requestId, info: { send_wait_ms: 0 } });
  await queued;
  assert.equal(sent.length, 1);
  assert.equal(connection.state.sendDeadline, 0);
  connection.close();
});

test('a concurrent rejection cannot finish a shared turn with the same request ID', async () => {
  const sent = [], connection = new DaemonConnection(() => {});
  connection.socket = { readyState: 1, send: text => sent.push(JSON.parse(text)), close() {} };
  connection.state.connected = true;
  connection.state.session = { id: 's' };
  const local = connection.request('message.send', { text: 'Keep my draft' });
  const requestId = sent[0].requestId;
  connection.receive({ type: 'message.accepted', session: { id: 's' }, turnRequestId: requestId, info: { send_wait_ms: 10000 } });
  connection.receive({ type: 'request.failed', requestId, code: 'send_cooldown', error: 'Wait' });
  await assert.rejects(local, /Wait/);
  assert.equal(connection.state.outgoing, null);
  assert.equal(connection.state.running, true);
  connection.close();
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

test('a late send and background history cannot replace a different attachment', async t => {
  const { connection, sent } = navigationConnection(t);
  const send = connection.request('message.send', { text: 'Original request' });
  const history = connection.history();
  const old = { ...header, requestId: sent[1].requestId };
  connection.receive({ ...old, type: 'session.attach_started' });
  const next = { ...header, sessionId: 'other', session: { id: 'other' }, messageCount: 0 };
  connection.receive({ ...next, type: 'session.attach_started' });
  connection.receive({ ...next, type: 'session.attached', live: { executing: true } });
  connection.receive({ ...chunk, requestId: old.requestId });
  connection.receive({ ...old, type: 'session.attached' });
  await history;
  connection.receive({ type: 'request.failed', requestId: sent[0].requestId, error: 'Rejected' });
  await assert.rejects(send, /Rejected/);
  assert.equal(connection.state.session.id, 'other');
  assert.equal(connection.state.running, true);
  assert.equal(connection.state.restoring, false);
  assert.equal(connection.state.error, '');
  assert.deepEqual(connection.state.messages, []);
});

test('image bytes and preview failures reach only the matching viewer', async t => {
  const { connection, sent } = navigationConnection(t);
  const events = [];
  connection.subscribe(event => events.push(event));
  const first = connection.request('workspace.image', { path: 'one.png' });
  const second = connection.request('workspace.image', { path: 'two.jpg' });
  const image = { type: 'workspace.image', requestId: sent[1].requestId, mime: 'image/jpeg', data: 'YWJj' };
  connection.receive(image);
  assert.deepEqual(await second, image);
  connection.receive({ type: 'request.failed', requestId: sent[0].requestId, error: 'Image unavailable' });
  await assert.rejects(first, /Image unavailable/);
  connection.receive(image);
  const attachment = connection.request('message.image', { sessionId: 's', messageId: 'm', id: 'pixels' });
  const reply = { ...sent[2], image: { data: 'YWJj' } };
  connection.receive(reply);
  assert.deepEqual(await attachment, reply);
  connection.receive(reply);
  const missing = connection.request('message.image', { sessionId: 's', messageId: 'm', id: 'gone' });
  connection.receive({ type: 'request.failed', requestId: sent[3].requestId, error: 'Unavailable' });
  await assert.rejects(missing, /Unavailable/);
  assert.deepEqual(events, []);
  assert.equal(connection.state.error, '');
});

test('video chunks and failed automatic poster reads never reach chat', async t => {
  const { connection, sent } = navigationConnection(t);
  const events = [];
  connection.subscribe(event => events.push(event));
  const video = connection.request('workspace.video', { path: 'clip.mp4', offset: 1024 });
  const poster = connection.request('workspace.video', { path: 'gone.webm', offset: 0 });
  const chunk = { type: 'workspace.video', requestId: sent[0].requestId, mime: 'video/mp4', data: 'YWJj' };
  connection.receive(chunk);
  assert.deepEqual(await video, chunk);
  connection.receive({ type: 'request.failed', requestId: sent[1].requestId, error: 'Video unavailable' });
  await assert.rejects(poster, /Video unavailable/);
  connection.receive(chunk);
  assert.deepEqual(events, []);
  assert.equal(connection.state.error, '');
});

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

test('lost background reads preserve the WebSocket diagnosis and never replay a request', async t => {
  const previous = { WebSocket: globalThis.WebSocket, location: globalThis.location };
  class Socket {
    static OPEN = 1;
    readyState = 1;
    sent = [];
    send(value) { this.sent.push(JSON.parse(value)); }
    close() {}
  }
  globalThis.WebSocket = Socket;
  globalThis.location = { protocol: 'http:', host: 'localhost' };
  const connection = new DaemonConnection(() => {});
  t.after(() => { connection.close(); Object.assign(globalThis, previous); });
  connection.connect('same-tab');
  const socket = connection.socket;
  connection.receive({ type: 'daemon.ready', protocolVersion: 7, session: { id: 's' }, live: { executing: true } });
  const restored = { ...header, requestId: 'bridge:restore:1' };
  connection.receive({ ...restored, type: 'session.attach_started' });
  connection.receive({ ...chunk, requestId: restored.requestId });
  connection.receive({ ...restored, type: 'session.attached' });
  const send = connection.request('message.send', { text: 'only once' });
  connection.state.error = 'An earlier request failed.';
  socket.onclose({ code: 1006 });
  await assert.rejects(send, /Request outcome may be unknown/);
  await Promise.resolve();
  assert.match(connection.state.error, /WebSocket 1006/);
  assert.match(connection.state.error, /no requests are replayed/);
  assert.equal(connection.state.connected, false);
  assert.equal(connection.state.running, true);
  connection.connect('same-tab');
  connection.receive({ type: 'daemon.ready', protocolVersion: 7, session: { id: 's' }, live: { executing: true } });
  assert.deepEqual(connection.socket.sent.map(item => item.type), ['session.list', 'btw.list']);
  connection.connect('same-tab');
  await Promise.resolve(); await Promise.resolve();
  assert.equal(connection.state.error, '');
  assert.equal(socket.sent.filter(item => item.type === 'message.send').length, 1);
  connection.socket.onmessage({ data: 'invalid JSON' });
  assert.match(connection.state.error, /Invalid or incomplete daemon history/);
});

function reconnectingConnection(t, savedSession = '') {
  const previous = { WebSocket: globalThis.WebSocket, location: globalThis.location };
  const sockets = [];
  class Socket {
    static OPEN = 1;
    readyState = 1;
    sent = [];
    constructor(url, protocol) { this.url = url; this.protocol = protocol; sockets.push(this); }
    send(value) { this.sent.push(JSON.parse(value)); }
    close() { this.readyState = 3; }
    end(code = 1006) { this.readyState = 3; this.onclose?.({ code }); }
    emit(event) { this.onmessage?.({ data: JSON.stringify(event) }); }
  }
  globalThis.WebSocket = Socket;
  globalThis.location = { protocol: 'http:', host: '127.0.0.1:8000' };
  t.mock.timers.enable({ apis: ['setTimeout'] });
  t.mock.method(Math, 'random', () => 0.5);
  const connection = new DaemonConnection(() => {});
  t.after(() => { connection.close(); Object.assign(globalThis, previous); });
  connection.connect('same-tab', false, savedSession);
  return { connection, sockets };
}

function attachTurn(socket, turnRequestId) {
  const { requestId, sessionId } = socket.sent.at(-1);
  const page = { ...header, requestId, sessionId, session: { id: sessionId }, messageCount: 0 };
  socket.emit({ ...page, type: 'session.attach_started' });
  socket.emit({ ...page, type: 'session.attached', live: turnRequestId && { executing: true, turnRequestId } });
}

test('private steering follows the original Discussion across navigation and reconnect, not a different turn', async t => {
  const { connection, sockets } = reconnectingConnection(t);
  const socket = sockets[0], events = [], token = 'a'.repeat(64);
  connection.subscribe(event => events.push(event));
  socket.emit({ type: 'daemon.ready', protocolVersion: 7 });
  const send = connection.request('message.send', { text: 'Start here' });
  const requestId = socket.sent.at(-1).requestId;
  socket.emit({ type: 'session.created', session: header.session, requestId, steeringToken: token });
  assert.equal('steeringToken' in await send, false);
  socket.emit({ type: 'sessions.changed', activity: { s: { working: true } } });
  const away = connection.request('session.attach', { sessionId: 'other' });
  assert.equal('steeringToken' in socket.sent.at(-1), false);
  attachTurn(socket);
  await away;
  const back = connection.request('session.attach', { sessionId: 's' });
  assert.equal(socket.sent.at(-1).steeringToken, token);
  attachTurn(socket, requestId);
  await back;
  const pending = connection.request('message.queue', { text: 'Change direction' });
  const queue = socket.sent.at(-1);
  assert.equal(queue.afterRequestId, requestId);
  assert.equal('steeringToken' in queue, false);
  socket.emit({ type: 'message.queued', requestId: queue.requestId, sessionId: 's' });
  await pending;
  socket.end(); connection.foreground();
  sockets[1].emit({ type: 'daemon.ready', protocolVersion: 7 });
  assert.equal(sockets[1].sent.at(-1).steeringToken, token);
  attachTurn(sockets[1], 'different');
  sockets[1].end(); connection.foreground();
  sockets[2].emit({ type: 'daemon.ready', protocolVersion: 7 });
  assert.equal('steeringToken' in sockets[2].sent.at(-1), false);
  assert.equal(JSON.stringify([events, connection.state]).includes(token), false);
});

for (const type of ['execution.completed', 'message.queued', 'message.queue_changed'])
test(`${type} continuation replaces the previous turn secret and stays busy without a resend`, async t => {
  const { connection, sockets: [socket] } = reconnectingConnection(t);
  restoreSnapshot(socket)();
  const first = connection.request('message.send', { text: 'First' });
  const requestId = socket.sent.at(-1).requestId;
  socket.emit({ type: 'message.accepted', requestId, session: header.session, steeringToken: 'a'.repeat(64) });
  await first;
  const token = 'b'.repeat(64);
  const next = connection.request('message.queue', { text: 'Second' });
  const continued = socket.sent.at(-1).requestId;
  if (type !== 'message.queued') socket.emit({ type: 'message.queued', requestId: continued, sessionId: 's' });
  if (type !== 'execution.completed') socket.emit({ type: 'execution.completed', sessionId: 's' });
  socket.emit({ type, sessionId: 's', continued, steeringToken: token, requestId: type === 'message.queued' ? continued : undefined });
  assert.equal('steeringToken' in await next, false);
  assert.equal(connection.state.running, true);
  const attach = connection.request('session.attach', { sessionId: 's' });
  assert.equal(socket.sent.at(-1).steeringToken, token);
  attachTurn(socket, continued);
  await attach;
  const follow = connection.request('message.queue', { text: 'Third' });
  assert.equal(socket.sent.at(-1).afterRequestId, continued);
  socket.emit({ type: 'message.queued', requestId: socket.sent.at(-1).requestId, sessionId: 's' });
  await follow;
  socket.emit({ type: 'execution.completed', sessionId: 's', continued: 'foreign' });
  const observer = connection.request('session.attach', { sessionId: 's' });
  assert.equal('steeringToken' in socket.sent.at(-1), false);
  attachTurn(socket, 'foreign');
  await observer;
  assert.equal(socket.sent.filter(item => item.type === 'message.send').length, 1);
});

for (const type of ['execution.completed', 'execution.cancelled', 'execution.failed', 'message.retracted', 'sessions.changed', 'daemon switch'])
test(`steering is forgotten after ${type}`, async t => {
  const { connection, sockets } = reconnectingConnection(t);
  restoreSnapshot(sockets[0])();
  const sent = connection.request('message.send', { text: 'One turn' });
  const requestId = sockets[0].sent.at(-1).requestId;
  sockets[0].emit({ type: 'message.accepted', requestId, session: header.session, steeringToken: 'c'.repeat(64) });
  await sent;
  if (type === 'daemon switch') {
    connection.connect('same-tab', true);
    sockets[1].emit({ type: 'daemon.ready', protocolVersion: 7 });
  } else sockets[0].emit({ type, sessionId: 's', activity: {} });
  const open = connection.request('session.attach', { sessionId: 's' });
  assert.equal('steeringToken' in sockets.at(-1).sent.at(-1), false);
  attachTurn(sockets.at(-1));
  await open;
});

test('only a committed opening arms its own final reply, independently of the catalog', async t => {
  const a = 'a'.repeat(32), b = 'b'.repeat(32);
  const { connection, sockets: [socket] } = reconnectingConnection(t, a);
  const reply = { ...record, id: 'answer', role: 'assistant', textPart: 2 };
  const records = [record, { ...reply, textPart: 0 }, { ...record, role: 'activity', content: [] }, reply];
  function transfer(request, messages, unseenCompletion = true, executing = false) {
    const { requestId, sessionId } = request;
    const page = { ...header, requestId, sessionId, session: { id: sessionId, unseenCompletion }, messageCount: messages.length };
    const prior = connection.state.unseenReply;
    socket.emit({ ...page, type: 'session.attach_started' });
    messages.forEach((item, messageIndex) => socket.emit({ ...chunk, requestId, sessionId, messageIndex, data: JSON.stringify(item) }));
    socket.emit({ type: 'sessions.changed', sessions: [{ id: sessionId }] });
    assert.equal(connection.state.unseenReply, prior);
    socket.emit({ ...page, type: 'session.attached', live: { executing } });
  }
  async function open(sessionId, messages = records, unseen = true, executing = false) {
    const result = connection.request('session.attach', { sessionId });
    transfer(socket.sent.at(-1), messages, unseen, executing);
    await result;
    return connection.state.unseenReply;
  }

  socket.emit({ type: 'daemon.ready', protocolVersion: 7, info: {} });
  transfer(socket.sent.find(item => item.type === 'session.attach'), records);
  const first = connection.state.unseenReply;
  assert.deepEqual(first, { sessionId: a, key: 'answer:2' });
  // The target may still be offscreen when a history page replaces its row.
  const refresh = connection.history();
  transfer(socket.sent.at(-1), [record], false);
  await refresh;
  assert.equal(connection.state.unseenReply, first);
  const latest = connection.history();
  transfer(socket.sent.at(-1), records, false);
  await latest;
  assert.equal(connection.state.unseenReply, first);
  const other = await open(b);
  connection.dismissReply(first); // The first timer must not dismiss the second session's matching ID.
  assert.deepEqual(connection.state.unseenReply, { sessionId: b, key: 'answer:2' });
  connection.dismissReply(other);
  const page = connection.history();
  transfer(socket.sent.at(-1), records);
  await page;
  assert.equal(connection.state.unseenReply, undefined);
  assert.equal(await open(a, records, false), undefined);
  assert.equal(await open(b, records, true, true), undefined);
  socket.emit({ type: 'execution.completed', sessionId: b, messages: [reply] });
  assert.equal(connection.state.unseenReply, undefined);
  for (const tail of [record, { ...reply, recap: true }, { ...reply, compaction: {} }, { ...reply, content: [] }]) {
    assert.equal(await open(a, [...records, record, tail]), undefined);
  }
  const next = [record, { ...reply, id: 'next' }, { ...record, role: 'system', backgroundDone: 'finished' }];
  const second = await open(a, next);
  assert.deepEqual(second, { sessionId: a, key: 'next:2' });
  connection.dismissReply(first);
  assert.equal(connection.state.unseenReply, second);
  connection.dismissReply(second);
  assert.equal(await open(a, next, false), undefined);
});

test('managed retries identify only the original page and order attempts outside the URL', t => {
  const previous = globalThis.document;
  const meta = { content: 'binding', dataset: { reconnect: '1' } };
  globalThis.document = { querySelector: () => meta };
  t.after(() => { globalThis.document = previous; });
  const { sockets } = reconnectingConnection(t);
  const first = sockets[0];
  assert.match(first.protocol, /^sos\.web\.[0-9a-f-]{36}\.1$/);
  assert.equal(first.url, 'ws://127.0.0.1:8000/webapp/ws?client=same-tab&view=binding');
  first.end(); t.mock.timers.tick(1000);
  assert.equal(sockets[1].protocol, first.protocol.slice(0, -1) + '2');
  assert.equal(sockets[1].url, first.url);
  const duplicate = new DaemonConnection(() => {});
  t.after(() => duplicate.close());
  duplicate.connect('same-tab');
  assert.notEqual(sockets[2].protocol, first.protocol);
  delete meta.dataset.reconnect;
  sockets[1].end(); t.mock.timers.tick(2000);
  assert.equal(sockets[3].protocol, undefined);
});

function restoreSnapshot(socket, info = {}, live = {}) {
  socket.emit({ type: 'daemon.ready', protocolVersion: 7, session: header.session, info, live });
  const start = { ...header, requestId: 'bridge:restore:1' };
  socket.emit({ ...start, type: 'session.attach_started' });
  socket.emit({ ...chunk, requestId: start.requestId });
  return () => socket.emit({ ...start, type: 'session.attached' });
}

for (const withHeader of [false, true]) for (const timeout of [false, true])
test(`worktree history ${timeout ? 'timeout' : 'failure'} ${withHeader ? 'after' : 'before'} its header requires reconnect without replay`, async t => {
  const { connection, sockets } = reconnectingConnection(t), socket = sockets[0];
  socket.emit({ type: 'daemon.ready', protocolVersion: 7, info: {} });
  const creation = connection.request('worktree.create', { name: 'new-worktree' });
  socket.emit({ type: 'worktree.switched', requestId: socket.sent.at(-1).requestId, sessionId: 's' });
  await creation;
  const history = socket.sent.find(request => request.type === 'session.history');
  if (withHeader) {
    socket.emit({ ...header, type: 'session.attach_started', requestId: history.requestId });
    socket.emit({ ...chunk, requestId: history.requestId, last: false, data: '{' });
  }
  if (timeout) t.mock.timers.tick(125000);
  else socket.emit({ type: 'request.failed', requestId: history.requestId, error: 'Injected read failure' });
  await Promise.resolve();
  assert.equal(connection.state.connected, false);
  assert.equal(connection.state.restoring, false);
  assert.equal(connection.state.reconnecting, false);
  assert.match(connection.state.error, /Reconnect/);
  assert.deepEqual(connection.state.messages, []);
  assert.equal(connection.transfers.size, 0);
  t.mock.timers.tick(125000);
  assert.equal(sockets.length, 1);
  assert.equal(socket.sent.filter(request => request.type === 'worktree.create').length, 1);
});

test('reconnect after a switch drops the previous page before receiving live messages', t => {
  const { connection, sockets } = reconnectingConnection(t);
  restoreSnapshot(sockets[0])();
  connection.state.page.hasNewer = true;
  sockets[0].end(); t.mock.timers.tick(1000);
  sockets[1].emit({ type: 'daemon.ready', protocolVersion: 7, session: { id: 'other' }, live: { executing: true } });
  assert.equal(connection.state.restoring, true);
  assert.deepEqual(connection.state.messages, []);
  const next = { ...record, id: 'next' };
  sockets[1].emit({ type: 'harness.message_arrived', sessionId: 'other', messages: [next] });
  assert.deepEqual(connection.state.messages, [next]);
});

test('automatic reconnect keeps the snapshot and tab identity, blocks mutations and never replays requests', async t => {
  const { connection, sockets } = reconnectingConnection(t);
  restoreSnapshot(sockets[0])();
  const pending = connection.request('permission.reply', { permissionId: 'p', decision: 'yes' });
  const staleMessage = sockets[0].onmessage, staleClose = sockets[0].onclose;
  sockets[0].end();
  await assert.rejects(pending, /outcome may be unknown/);
  assert.deepEqual(connection.state.messages, [record]);
  assert.equal(connection.state.reconnecting, true);
  assert.equal(connection.state.recovery, 'restoring');
  t.mock.timers.tick(749); assert.equal(sockets.length, 1);
  t.mock.timers.tick(1); assert.equal(sockets.length, 2);
  assert.equal(sockets[1].url, sockets[0].url);
  assert.deepEqual(connection.state.messages, [record]);
  await assert.rejects(connection.request('message.send', { text: 'offline' }), /Not connected/);
  const finish = restoreSnapshot(sockets[1], {}, { permission: { permissionId: 'new' } });
  assert.equal(connection.state.restoring, true);
  assert.equal(connection.state.recovery, 'restoring');
  for (const type of ['message.send', 'permission.reply', 'question.reply', 'session.undo', 'implementation.accept_rework'])
    await assert.rejects(connection.request(type), /session to be restored/);
  staleMessage({ data: 'invalid JSON' }); staleClose({ code: 1008 });
  assert.equal(connection.state.connected, true);
  finish();
  assert.equal(connection.state.recovery, null);
  assert.equal(connection.state.restoring, false);
  assert.equal(connection.state.reconnecting, false);
  assert.equal(connection.state.permission.permissionId, 'new');
  assert.deepEqual(sockets[1].sent.map(item => item.type), ['session.list', 'btw.list']);
  assert.equal(sockets.flatMap(socket => socket.sent).filter(item => item.type === 'permission.reply').length, 1);
});

test('retry delays grow with jitter, cap at 30 seconds and only reset after stable restoration', t => {
  const { connection, sockets } = reconnectingConnection(t);
  for (const delay of [750, 1500, 3000, 6000, 12000, 22500, 22500]) {
    const count = sockets.length;
    sockets.at(-1).end();
    t.mock.timers.tick(delay - 1); assert.equal(sockets.length, count);
    t.mock.timers.tick(1); assert.equal(sockets.length, count + 1);
  }
  restoreSnapshot(sockets.at(-1))();
  t.mock.timers.tick(10000);
  const count = sockets.length;
  sockets.at(-1).end();
  t.mock.timers.tick(749); assert.equal(sockets.length, count);
  t.mock.timers.tick(1); assert.equal(sockets.length, count + 1);
  assert.equal(connection.state.reconnecting, true);
});

test('Retry replaces the pending timer, ignores concurrent attempts and deadlines bound a silent peer', t => {
  const { connection, sockets } = reconnectingConnection(t);
  assert.equal(connection.state.recovery, 'connecting');
  sockets[0].end();
  assert.equal(connection.state.recovery, 'lost');
  connection.connect('same-tab'); connection.connect('same-tab');
  assert.equal(connection.state.recovery, 'connecting');
  assert.equal(sockets.length, 2);
  t.mock.timers.tick(750); assert.equal(sockets.length, 2);
  t.mock.timers.tick(14250);
  assert.match(connection.state.error, /timed out/);
  assert.equal(connection.state.recovery, 'failed');
  assert.equal(sockets[1].readyState, 3);
  t.mock.timers.tick(1500); assert.equal(sockets.length, 3);
  restoreSnapshot(sockets[2]);
  t.mock.timers.tick(30000);
  assert.equal(connection.state.connected, false);
  assert.match(connection.state.error, /restoration timed out/);
});

test('explicit release, unload, disposal, normal and terminal closes do not reconnect', t => {
  const { connection, sockets } = reconnectingConnection(t);
  for (const action of ['release', 'releaseOnUnload', 'close', 1000, 1002, 1008, 4401, 4403]) {
    if (!connection.socket) connection.connect('same-tab');
    const socket = sockets.at(-1);
    if (typeof action === 'string') connection[action](); else socket.end(action);
    socket.end();
    const count = sockets.length;
    connection.foreground();
    t.mock.timers.tick(120000);
    assert.equal(sockets.length, count, String(action));
    assert.equal(connection.state.reconnecting, false);
  }
  assert.equal(sockets[0].sent[0].type, 'integration.close');
});

test('invalid protocol, malformed snapshot and rejected restoration stop rather than looping', t => {
  const { connection, sockets } = reconnectingConnection(t);
  for (const fault of ['protocol', 'history', 'rejected']) {
    if (!connection.socket) connection.connect('same-tab');
    const socket = sockets.at(-1);
    if (fault === 'protocol') socket.emit({ type: 'daemon.ready', protocolVersion: 6 });
    else {
      restoreSnapshot(socket);
      if (fault === 'history') socket.emit({ ...chunk, requestId: 'unknown' });
      else socket.emit({ type: 'request.failed', requestId: 'bridge:restore:1', error: 'History unavailable' });
    }
    assert.equal(connection.state.connected, false);
    assert.equal(connection.state.reconnecting, false);
    const count = sockets.length;
    t.mock.timers.tick(120000); assert.equal(sockets.length, count);
  }
});

test('implementation restoration waits for current review state before enabling actions', async t => {
  const { connection, sockets } = reconnectingConnection(t);
  const socket = sockets[0];
  restoreSnapshot(socket, { implementation_view: true, discussion_id: 'parent' }, { implementation: { status: 'awaiting_review' } })();
  assert.equal(connection.state.restoring, true);
  assert.equal(connection.state.recovery, 'restoring');
  await assert.rejects(connection.request('implementation.review'), /session to be restored/);
  const request = socket.sent.find(item => item.type === 'implementation.state');
  socket.emit({ type: 'implementation.updated', requestId: request.requestId, implementation: { status: 'awaiting_review' } });
  await new Promise(setImmediate);
  assert.equal(connection.state.restoring, false);
  assert.equal(connection.state.recovery, null);
});

test('pull, foreground and reconnect share the catalog but always refresh activity', async t => {
  const { connection, sockets } = reconnectingConnection(t);
  const socket = sockets[0];
  restoreSnapshot(socket)();
  assert.equal(socket.sent[0].catalogVersion, undefined);
  const startup = connection.refreshSessions();
  socket.emit({ type: 'session.listed', requestId: socket.sent[0].requestId, sessions: [header.session], catalogVersion: 'one' });
  await startup;
  const cached = connection.state.sessions;
  connection.foreground();
  const pull = connection.refreshSessions();
  assert.equal(socket.sent.length, 3);
  assert.equal(socket.sent[2].catalogVersion, 'one');
  socket.emit({ type: 'session.listed', requestId: socket.sent[2].requestId, unchanged: true, catalogVersion: 'one',
    activity: { s: { working: true } } });
  await pull;
  assert.equal(connection.state.sessions, cached);
  assert.equal(connection.state.sessionActivity.s.working, true);
  const before = performance.now();
  socket.emit({ type: 'sessions.changed', activity: { s: { expiresInMs: 4800 } } });
  const deadline = connection.state.sessionActivity.s.expiry;
  assert.ok(deadline >= before + 4800 && deadline <= performance.now() + 4800);
  socket.emit({ type: 'sessions.changed', activity: { s: { openedBy: 'mobile' } } });
  assert.equal(connection.state.sessionActivity.s.expiry, undefined);
  socket.emit({ type: 'sessions.changed', catalogChanged: true, catalogVersion: 'two', sessions: [{ id: 'new' }], activity: {} });
  socket.end(); connection.foreground();
  restoreSnapshot(sockets[1])();
  assert.equal(sockets[1].sent[0].catalogVersion, 'two');
  assert.deepEqual(connection.state.sessions, [{ id: 'new' }]);
  sockets[1].emit({ type: 'session.listed', requestId: sockets[1].sent[0].requestId, sessions: [] });
  await new Promise(setImmediate);
  connection.foreground();
  assert.equal(sockets[1].sent.at(-1).catalogVersion, undefined);
  assert.deepEqual(connection.state.sessions, []);
});

test('foreground checks a seemingly open socket once and replaces a silent one', async t => {
  const { connection, sockets } = reconnectingConnection(t);
  const socket = sockets[0];
  restoreSnapshot(socket)();
  socket.emit({ type: 'session.listed', requestId: socket.sent[0].requestId, sessions: [] });
  await new Promise(setImmediate);
  connection.foreground(); connection.foreground();
  assert.deepEqual(socket.sent.map(item => item.type), ['session.list', 'btw.list', 'session.list']);
  socket.emit({ type: 'session.listed', requestId: socket.sent.at(-1).requestId, sessions: [] });
  await new Promise(setImmediate);
  t.mock.timers.tick(6000);
  assert.equal(sockets.length, 1);
  connection.foreground();
  t.mock.timers.tick(5000);
  assert.equal(connection.state.reconnecting, true);
  assert.equal(socket.readyState, 3);
  t.mock.timers.tick(750);
  assert.equal(sockets.length, 2);
  assert.equal(sockets[1].url, socket.url);
});

test('foreground skips the retry delay and reattaches once without replaying mutations', async t => {
  const { connection, sockets } = reconnectingConnection(t);
  restoreSnapshot(sockets[0])();
  const pending = connection.request('message.send', { text: 'only once' });
  sockets[0].end();
  await assert.rejects(pending, /outcome may be unknown/);
  connection.foreground(); connection.foreground();
  const socket = sockets[1];
  socket.emit({ type: 'daemon.ready', protocolVersion: 7, info: {}, live: {} });
  connection.foreground(); t.mock.timers.tick(750);
  assert.equal(sockets.length, 2);
  assert.deepEqual(connection.state.messages, [record]);
  assert.equal(connection.state.session.id, 's');
  assert.equal(connection.state.sessionLost, false);
  assert.equal(connection.state.restoring, true);
  assert.deepEqual(socket.sent.map(item => item.type), ['session.list', 'session.attach']);
  assert.equal(socket.sent.at(-1).sessionId, 's');
  await assert.rejects(connection.request('message.send', { text: 'do not start elsewhere' }), /session to be restored/);
  const start = { ...header, requestId: socket.sent.at(-1).requestId };
  socket.emit({ ...start, type: 'session.attach_started' });
  socket.emit({ ...chunk, requestId: start.requestId });
  assert.equal(connection.state.restoring, true);
  socket.emit({ ...start, type: 'session.attached', live: { executing: true, permission: { permissionId: 'new' } } });
  assert.equal(connection.state.sessionLost, false);
  assert.equal(connection.state.restoring, false);
  assert.equal(connection.state.running, true);
  assert.equal(connection.state.permission.permissionId, 'new');
  assert.deepEqual(socket.sent.map(item => item.type), ['session.list', 'session.attach', 'btw.list']);
});

for (const ephemeral of [true, false]) test(`${ephemeral ? 'expired temporary' : 'deleted saved'} chat restores to an empty, writable chat only once`, async t => {
  const id = 'a'.repeat(32);
  const { connection, sockets } = reconnectingConnection(t, id);
  if (ephemeral) {
    restoreSnapshot(sockets[0], { ephemeral: true }, { executing: true, permission: { permissionId: 'old' } })();
    sockets[0].end(); connection.foreground();
  }
  const socket = sockets.at(-1);
  socket.emit({ type: 'daemon.ready', protocolVersion: 7, info: { workspace: '/launch' } });
  const [list, attach] = socket.sent;
  assert.equal(attach.sessionId, ephemeral ? header.sessionId : id);
  socket.emit({ type: 'session.listed', requestId: list.requestId, sessions: [{ id: 'other' }] });
  assert.equal(connection.state.restoring, true);
  socket.emit({ type: 'request.failed', requestId: attach.requestId, error: 'Session not found' });
  await new Promise(resolve => setImmediate(resolve));
  const state = connection.state;
  assert.equal(state.connected, true);
  assert.equal(state.restoring || state.sessionLost || state.running, false);
  assert.equal(state.recovery, null);
  assert.equal(state.error, '');
  assert.equal(state.session, null);
  assert.equal(state.permission, null);
  assert.deepEqual(state.messages, []);
  assert.deepEqual(state.sessions, [{ id: 'other' }]);
  assert.deepEqual(state.info, { workspace: '/launch' });
  assert.deepEqual(socket.sent.map(item => item.type), ['session.list', 'session.attach']);
  const send = connection.request('message.send', { text: 'Fresh start' });
  socket.emit({ type: 'message.accepted', requestId: socket.sent.at(-1).requestId });
  await send;
  socket.end(); connection.foreground();
  sockets.at(-1).emit({ type: 'daemon.ready', protocolVersion: 7 });
  assert.deepEqual(sockets.at(-1).sent.map(item => item.type), ['session.list']);
});

test('a transient refusal keeps the target, and a late failure cannot reset the retried temporary session', async t => {
  const id = 'b'.repeat(32);
  const { connection, sockets: [socket] } = reconnectingConnection(t, id);
  socket.emit({ type: 'daemon.ready', protocolVersion: 7 });
  const first = socket.sent.at(-1);
  socket.emit({ type: 'request.failed', requestId: first.requestId, error: 'Session metadata not found' });
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(connection.state.sessionLost, true);
  connection.resumeSession();
  const retry = socket.sent.at(-1);
  assert.equal(retry.sessionId, id);
  assert.notEqual(retry.requestId, first.requestId);
  const start = { ...header, requestId: retry.requestId, sessionId: id, session: { id }, info: { ephemeral: true } };
  socket.emit({ ...start, type: 'session.attach_started' });
  socket.emit({ ...chunk, requestId: retry.requestId, sessionId: id });
  socket.emit({ ...start, type: 'session.attached' });
  socket.emit({ type: 'request.failed', requestId: first.requestId, error: 'Session not found' });
  assert.equal(connection.state.session.id, id);
  assert.equal(connection.state.info.ephemeral, true);
  assert.deepEqual(connection.state.messages, [record]);
  assert.equal(connection.state.recovery, null);
  assert.equal(connection.state.error, '');
  const manual = connection.request('session.attach', { sessionId: 'other' });
  socket.emit({ type: 'request.failed', requestId: socket.sent.at(-1).requestId, error: 'Session not found' });
  await assert.rejects(manual, /Session not found/);
  assert.equal(connection.state.session.id, id);
});

test('a failed partial history never proves disappearance, even when resuming after an update', t => {
  const { connection, sockets } = reconnectingConnection(t);
  const id = 'c'.repeat(32);
  sockets[0].emit({ type: 'daemon.ready', protocolVersion: 7 });
  connection.resumeSession(id);
  const { requestId } = sockets[0].sent.at(-1);
  sockets[0].emit({ ...header, type: 'session.attach_started', requestId, sessionId: id, session: { id } });
  sockets[0].emit({ type: 'request.failed', requestId, error: 'Session not found' });
  assert.equal(connection.state.connected, false);
  connection.connect('same-tab');
  sockets[1].emit({ type: 'daemon.ready', protocolVersion: 7 });
  assert.equal(sockets[1].sent.at(-1).sessionId, id);
});

test('a missing retained bridge session must reset the bridge before allowing a fresh send', async t => {
  const { connection, sockets: [socket] } = reconnectingConnection(t);
  socket.emit({ type: 'daemon.ready', protocolVersion: 7, session: header.session, info: { ephemeral: true } });
  socket.emit({ type: 'request.failed', requestId: 'bridge:restore:1', error: 'Session not found' });
  const reset = socket.sent.at(-1);
  assert.equal(reset.type, 'session.new');
  await assert.rejects(connection.request('message.send', { text: 'too early' }), /session to be restored/);
  socket.emit({ type: 'session.reset', requestId: reset.requestId, info: {} });
  t.mock.timers.tick(30001);
  assert.equal(connection.state.connected, true);
  assert.equal(connection.state.recovery, null);
  assert.equal(connection.state.session, null);
  assert.equal(connection.state.info.ephemeral, undefined);
  socket.emit({ type: 'session.created', session: { id: 'new' } });
  socket.emit({ type: 'request.failed', requestId: 'bridge:restore:1', error: 'Session not found' });
  assert.equal(connection.state.session.id, 'new');
  assert.equal(connection.state.connected, true);
  assert.equal(socket.sent.filter(item => item.type === 'session.new').length, 1);
});

test('a retained server attachment overrides the saved session and reset forgets it', t => {
  const { connection, sockets } = reconnectingConnection(t, 'a'.repeat(32));
  assert.equal(connection.state.recovery, 'restoring');
  restoreSnapshot(sockets[0])();
  assert.equal(connection.state.session.id, 's');
  sockets[0].emit({ type: 'session.reset', info: {} });
  sockets[0].end(); connection.foreground();
  sockets[1].emit({ type: 'daemon.ready', protocolVersion: 7 });
  assert.equal(connection.state.session, null);
  assert.equal(connection.state.restoring, false);
  assert.ok(sockets.every(socket => !socket.sent.some(item => item.type === 'session.attach')));
});

test('invalid saved session metadata never becomes an attachment request', t => {
  const { connection, sockets } = reconnectingConnection(t, 'not-a-session-id');
  sockets[0].emit({ type: 'daemon.ready', protocolVersion: 7 });
  assert.equal(connection.state.restoring, false);
  assert.deepEqual(sockets[0].sent.map(item => item.type), ['session.list']);
});

test('brief handshakes do not reset backoff and pagehide cancels a queued retry', t => {
  const { connection, sockets } = reconnectingConnection(t);
  sockets[0].end(); t.mock.timers.tick(750);
  restoreSnapshot(sockets[1])();
  t.mock.timers.tick(1000); sockets[1].end();
  t.mock.timers.tick(1499); assert.equal(sockets.length, 2);
  t.mock.timers.tick(1); assert.equal(sockets.length, 3);
  sockets[2].end();
  connection.releaseOnUnload();
  t.mock.timers.tick(120000); assert.equal(sockets.length, 3);
  // A page returning from the back/forward cache can reconnect explicitly.
  connection.connect('same-tab'); assert.equal(sockets.length, 4);
});

test('a manual summary delays the snapshot without restarting it or timing out the healthy connection', t => {
  const { connection, sockets } = reconnectingConnection(t);
  const socket = sockets[0];
  socket.emit({ type: 'daemon.ready', protocolVersion: 7, session: header.session, info: {},
    live: { summary: { kind: 'compaction', automatic: false } } });
  t.mock.timers.tick(60000);
  assert.equal(connection.state.connected, true);
  assert.equal(connection.state.restoring, true);
  assert.equal(sockets.length, 1);
  const start = { ...header, requestId: 'bridge:restore:1' };
  socket.emit({ ...start, type: 'session.attach_started' });
  t.mock.timers.tick(30000);
  assert.equal(connection.state.connected, false);
  assert.ok(socket.sent.every(item => ['session.list', 'btw.list'].includes(item.type)));
});
