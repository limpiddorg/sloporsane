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
const { changeType, layout, newNode, outputs, toggleConnection, withInput } = await import(pathToFileURL(outfile));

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
  connect(first, second);
  connect(second, first, 'failure');
  connect(first, end);
  connect(root, end);
  end.policy = 'all';
  const legacy = [end, first, second, root];
  const original = structuredClone(legacy);
  const [input, join, start, retry, other] = withInput(legacy);
  assert.deepEqual(legacy, original);
  assert.equal(join.policy, 'all');
  assert.deepEqual(join.rules, end.rules);
  assert.deepEqual(retry.rules, second.rules);
  for (const node of [start, other]) {
    assert.deepEqual(node.rules.at(-1), { agentId: input.id, event: 'input', count: 1, match: '', required: false });
  }
  assert.equal(start.rules[0].event, 'failure');
});
