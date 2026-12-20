import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const root = resolve(import.meta.dirname, '../../..');
const require = createRequire(resolve(root, 'build-ai/web-frontend/package.json'));
const outfile = resolve(root, 'build-ai/web-unit/flow_graph.mjs');
require('esbuild').buildSync({ entryPoints: [resolve(root, 'integrations/web/frontend/src/lib/flows/graph.ts')],
  outfile, platform: 'node', format: 'esm', bundle: true });
const { canGroup, changeType, disconnect, groupBoth, layout, newNode, outputs, replacePolicy, toggleConnection, ungroup, withInput } =
  await import(pathToFileURL(outfile));

function connect(source, target, event = 'success') {
  toggleConnection(target, { source: source.id, event });
}

test('one input output can start several agents, with no incoming or implicit links', () => {
  const input = newNode(true), left = newNode(), right = newNode(), idle = newNode();
  const nodes = [left, right, idle, input];
  assert.deepEqual(outputs(input), ['input']);
  connect(left, input);
  connect(input, input, 'input');
  assert.deepEqual(input.rules, []);
  connect(input, left, 'input');
  connect(input, right, 'input');
  assert.equal(withInput(nodes), nodes);
  for (const width of [400, 900]) {
    const { lines } = layout(nodes, width);
    assert.deepEqual(lines.map(line => line.event), ['input', 'input']);
    assert.equal(lines[0].d.split(' C')[0], lines[1].d.split(' C')[0]);
  }
  connect(input, left, 'input');
  assert.deepEqual(left.rules, []);
  assert.equal(right.rules[0].event, 'input');
});

test('changing type requires disconnecting the node first', () => {
  const input = newNode(true), node = newNode(), target = newNode();
  const nodes = [input, node, target];
  connect(input, node, 'input');
  connect(input, target, 'input');
  connect(node, target, 'failure');
  changeType(nodes, node);
  assert.deepEqual(outputs(node), ['success', 'failure']);
  connect(input, node, 'input');
  changeType(nodes, node);
  assert.equal(node.input, false);
  connect(node, target, 'failure');
  changeType(nodes, node);
  assert.deepEqual(outputs(node), ['input']);
  assert.deepEqual(node.rules, []);
  assert.deepEqual(target.rules.map(rule => rule.agentId), [input.id]);
  connect(node, target, 'input');
  changeType(nodes, node);
  assert.equal(node.input, true);
  connect(node, target, 'input');
  changeType(nodes, node);
  assert.deepEqual(outputs(node), ['success', 'failure']);
  assert.deepEqual(target.rules.map(rule => rule.agentId), [input.id]);
});

test('legacy cycles and roots keep their starts and saved result policies', () => {
  const end = newNode(), first = newNode(), second = newNode(), root = newNode();
  toggleConnection(second, { source: first.id, event: 'success' }, false);
  toggleConnection(first, { source: second.id, event: 'failure' }, false);
  toggleConnection(end, { source: first.id, event: 'success' }, false);
  toggleConnection(end, { source: root.id, event: 'success' }, false);
  end.policy = 'all';
  const legacy = [end, first, second, root];
  const original = structuredClone(legacy);
  const [input, join, start, retry, other] = withInput(legacy);
  assert.deepEqual(legacy, original);
  assert.equal(join.policy, 'all');
  assert.equal(join.trigger, undefined);
  assert.deepEqual(join.rules, end.rules);
  assert.deepEqual(retry.rules, second.rules);
  for (const node of [start, other]) {
    assert.deepEqual(node.rules.at(-1), { agentId: input.id, event: 'input', count: 1, match: '', required: false });
  }
  assert.equal(start.rules[0].event, 'failure');
});

test('grouping keeps both neighbors within the daemon depth limit', () => {
  const root = { op: 'or', children: Array.from({ length: 33 }, (_, i) => ({ agentId: `agent${i}`, event: 'success', count: 1 })) };
  for (let i = 0; i < 31; i++) {
    assert.ok(canGroup(root, 0, 0));
    groupBoth(root, 0);
  }
  assert.ok(!canGroup(root, 0, 0));
  ungroup(root, root.children[0]);
  assert.ok(canGroup(root, 0, 0));
});

test('nested joins survive a round trip, port changes, a loop and source removal', () => {
  const [build, review, tests, audit, ship] = ['Build', 'Review', 'Tests', 'Audit', 'Ship'].map(id => newNode(false, id));
  connect(newNode(true), ship, 'input');
  for (const agent of [build, review, tests, audit]) connect(agent, ship);
  const { trigger } = ship;
  const leaf = agentId => ({ agentId, event: 'success', count: 1 });
  assert.deepEqual(trigger, { op: 'or', children: [leaf('Build'), leaf('Review'), leaf('Tests'), leaf('Audit')] });
  groupBoth(trigger, 2);
  trigger.children[2].op = 'and';
  groupBoth(trigger, 1);
  trigger.op = 'and';
  const saved = JSON.parse(JSON.stringify(ship));
  const pair = { op: 'and', children: [leaf('Tests'), leaf('Audit')] };
  assert.deepEqual(saved.trigger, { op: 'and', children: [leaf('Build'), { op: 'or', children: [leaf('Review'), pair] }] });
  ungroup(trigger, trigger.children[1]);
  assert.deepEqual(trigger, { op: 'and', children: [leaf('Build'), leaf('Review'), pair] });
  tests.name = 'Renamed';
  const condition = saved.trigger.children[1].children[1].children[0];
  condition.count = 3;
  connect(tests, saved, 'failure');
  assert.equal(condition.event, 'finished');
  condition.event = 'failure';
  connect(tests, saved, 'failure');
  assert.deepEqual(condition, { ...leaf('Tests'), count: 3 });
  connect(saved, saved, 'failure');
  disconnect(saved, 'Audit');
  disconnect(saved, 'Review');
  assert.deepEqual(saved.trigger.children, [leaf('Build'), condition, { ...leaf('Ship'), event: 'failure' }]);
  connect(saved, saved, 'failure');
  disconnect(saved, 'Build');
  disconnect(saved, 'Tests');
  assert.deepEqual(saved.trigger, { op: 'or', children: [] });
  assert.equal(saved.rules[0].event, 'input');
});

test('existing minimum and text filters change only on explicit replacement', () => {
  const agent = newNode();
  const legacy = { agentId: 'old', event: 'contains', count: 3, match: 'ok', required: true };
  agent.rules.push(structuredClone(legacy));
  agent.policy = 'minimum';
  agent.scope = 'flow';
  connect(newNode(false, 'extra'), agent);
  assert.equal(agent.trigger, undefined);
  assert.deepEqual(agent.rules[0], legacy);
  assert.equal(agent.policy, 'minimum');
  replacePolicy(agent);
  assert.equal(agent.scope, 'flow');
  assert.equal(agent.policy, 'any');
  assert.deepEqual(agent.rules[0], { agentId: 'old', event: 'finished', count: 1, match: '', required: false });
  assert.deepEqual(agent.trigger.children[0], { agentId: 'old', event: 'finished', count: 3 });
});
