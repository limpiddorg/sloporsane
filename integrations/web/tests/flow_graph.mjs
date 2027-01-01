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
const { canGroup, canInheritModel, conditionName, disconnect, discussionAgents, groupBoth, hasTimer, layout, newCondition, newCrewmateCheck, newHumanValidation,
  missingConditions, newNode, newSwitch, newTimer, outputLabel, outputs, placeCondition, removeCondition, replacePolicy, toggleConnection,
  triggerLeaves, ungroup, withInput } = await import(pathToFileURL(outfile));

function connect(source, target, event = 'success') {
  toggleConnection(target, { source, event });
}

test('CSV export uses the shared graph routes and joins both branches without adding an Input', () => {
  const stages = [ ['Contract', []], ['Web', ['Contract']], ['Mobile', ['Contract']],
    ['Integration', ['Web', 'Mobile']], ['Review', ['Integration']] ];
  const agents = discussionAgents(stages.map(([id, dependsOn]) => ({ id, name: id, dependsOn })));
  assert.ok(agents.every(agent => !agent.input));
  assert.equal(agents[3].policy, 'all');
  assert.deepEqual(agents[3].rules.map(rule => rule.agentId), ['Web', 'Mobile']);
  for (const width of [348, 768]) {
    const horizontal = layout(agents, width, { discussion: true });
    assert.equal(horizontal.vertical, false);
    assert.equal(horizontal.width > width, width === 348);
    const vertical = layout(agents, width, { discussion: true, vertical: true });
    assert.equal(vertical.vertical, true);
    assert.ok(vertical.width <= width);
    for (const graph of [horizontal, vertical]) {
      assert.deepEqual(graph.nodes.map(node => [node.agent.name, node.i]),
        [['Contract', 0], ['Web', 1], ['Mobile', 1], ['Integration', 2], ['Review', 3]]);
      assert.deepEqual(graph.lines.map(line => line.event), Array(5).fill('success'));
      assert.equal(graph.nodes.at(-1).used.size, 0);
      const [contract, web, mobile, join, review] = graph.nodes;
      const axis = graph.vertical ? 'top' : 'left';
      assert.ok(contract[axis] < web[axis] && web[axis] === mobile[axis] && mobile[axis] < join[axis] && join[axis] < review[axis]);
    }
  }
});

test('long Discussion flows scroll instead of shrinking nodes, and editor sizing is unchanged', () => {
  const nodes = Array.from({ length: 5 }, (_, i) => ({ id: `${i}`, name: `Job ${i}`, dependsOn: i ? [`${i - 1}`] : [] }));
  const agents = discussionAgents(nodes);
  const graph = layout(agents, 790, { discussion: true });
  assert.ok(graph.width > 790);
  assert.ok(graph.nodes.every(node => node.w >= 140));
  assert.ok(layout(agents, 790).nodes.every(node => node.w === 174));
  assert.deepEqual(layout(agents, 390, { discussion: true, vertical: true }), layout(agents, 390, { vertical: true }));
});

test('one input output can start several agents, with no incoming or implicit links', () => {
  const input = newNode(true), left = newNode(), right = newNode(), idle = newNode();
  const nodes = [left, right, idle, input];
  assert.deepEqual(outputs(input), [{ source: input, event: 'input' }]);
  connect(left, input);
  connect(input, input, 'input');
  assert.deepEqual(input.rules, []);
  connect(input, left, 'input');
  connect(input, right, 'input');
  assert.equal(withInput(nodes), nodes);
  for (const vertical of [false, true]) {
    const { lines } = layout(nodes, 400, { vertical });
    assert.deepEqual(lines.map(line => line.event), ['input', 'input']);
    assert.equal(lines[0].d.split(' C')[0], lines[1].d.split(' C')[0]);
  }
  connect(input, left, 'input');
  assert.deepEqual(left.rules, []);
  assert.equal(right.rules[0].event, 'input');
});

test('new nodes have distinct defaults and return to the same isolated state after disconnecting', () => {
  const input = newNode(true), agent = newNode();
  assert.notEqual(input.id, agent.id);
  assert.deepEqual([input.name, input.icon, outputs(input).map(port => port.event)], ['Input', 'list-checks', ['input']]);
  assert.deepEqual([agent.name, agent.icon, outputs(agent).map(port => port.event)], ['New agent', 'bot', ['success', 'failure']]);
  assert.equal(agent.scope, 'flow');
  for (const key of ['notify', 'notifyRunning', 'notifySuccess', 'inboxRunning', 'inboxSuccess']) {
    assert.equal(agent[key], false);
  }
  const [discussion] = discussionAgents([{ id: 'job', name: 'Job', dependsOn: [] }]);
  for (const key of ['notifyFailure', 'inboxFailure']) {
    assert.equal(agent[key], true);
    for (const node of [input, newHumanValidation(), newSwitch(), discussion]) assert.equal(node[key], false);
  }
  const nodes = [input, agent];
  const original = structuredClone(nodes);
  assert.deepEqual(layout(withInput(nodes), 900).lines, []);
  connect(input, agent, 'input');
  assert.equal(agent.rules.length, 1);
  connect(input, agent, 'input');
  assert.deepEqual(nodes, original);
});

test('human validation accepts individual agent verdicts only, even when flow triggers are available', () => {
  const validation = newHumanValidation(), implement = newNode(), review = newNode();
  assert.equal(validation.humanValidation, true);
  assert.equal(validation.humanValidationEnabled, true);
  assert.equal(validation.name, 'Human validation');
  assert.equal(validation.icon, 'user-round-check');
  assert.equal(validation.notifyArrival, false);
  assert.equal(validation.selection, undefined);
  const original = structuredClone(validation);
  connect(newNode(true), validation, 'input');
  connect(newHumanValidation(), validation);
  connect(validation, validation, 'failure');
  assert.deepEqual(validation, original);

  connect(implement, validation);
  connect(review, validation, 'failure');
  const rule = (agentId, event) => ({ agentId, event, count: 1, match: '', required: false });
  assert.deepEqual(validation.rules, [rule(implement.id, 'success'), rule(review.id, 'failure')]);
  connect(implement, validation, 'failure');
  assert.deepEqual(validation.rules, [rule(implement.id, 'finished'), rule(review.id, 'failure')]);
  assert.equal(validation.trigger, undefined);
  assert.equal(validation.policy, 'any');
  connect(implement, validation);
  assert.deepEqual(validation.rules[0], rule(implement.id, 'failure'));
  disconnect(validation, implement.id);
  disconnect(validation, review.id);
  assert.deepEqual(validation, original);
});

test('Crewmate Check consumes individual agent verdicts and only routes Continue', () => {
  const check = newCrewmateCheck(), source = newNode(), next = newNode(), validation = newHumanValidation();
  assert.equal(check.crewmateCheck, true);
  assert.equal(check.name, 'Crewmate Check');
  for (const key of ['selection', 'memoryMode', 'humanValidation', 'humanValidationEnabled', 'notifyArrival']) {
    assert.equal(check[key], undefined);
  }
  for (const node of [newNode(true), newSwitch(), validation, check]) toggleConnection(check, outputs(node)[0]);
  connect(check, validation);
  assert.deepEqual(check.rules, []);
  assert.deepEqual(validation.rules, []);
  connect(source, check, 'failure');
  connect(source, check);
  assert.deepEqual(check.rules, [{ agentId: source.id, event: 'finished', count: 1, match: '', required: false }]);
  assert.equal(check.trigger, undefined);
  assert.deepEqual(outputs(check), [{ source: check, event: 'success' }]);
  connect(check, next, 'failure');
  assert.deepEqual(next.rules, []);
  connect(check, next);
  assert.deepEqual(next.trigger.children, [{ agentId: check.id, event: 'success', count: 1 }]);
  for (const vertical of [false, true]) {
    const graph = layout([source, check, next], 320, { vertical });
    const { x, y, length, size } = graph.nodes[1];
    assert.equal(graph.lines.at(-1).d.split(' C')[0], `M${x + length + 11} ${y + (vertical ? size / 2 : 88)}`);
  }
  const input = newNode(true);
  connect(input, source, 'input');
  assert.ok(layout([input, source, check, next], 922).width <= 922);
});

test('approved and rejected outputs feed ordinary downstream triggers in both graph orientations', () => {
  const implement = newNode(), validation = newHumanValidation(), ship = newNode(), fix = newNode();
  assert.deepEqual(outputs(validation).map(port => outputLabel(port.event, validation.humanValidation)), ['Approved', 'Rejected']);
  connect(implement, validation);
  connect(validation, ship);
  connect(validation, fix, 'failure');
  assert.deepEqual(ship.trigger.children, [{ agentId: validation.id, event: 'success', count: 1 }]);
  assert.deepEqual(fix.trigger.children, [{ agentId: validation.id, event: 'failure', count: 1 }]);
  for (const vertical of [false, true]) {
    const graph = layout([implement, validation, fix, ship], 320, { vertical });
    assert.deepEqual(graph.lines.map(line => line.event), ['success', 'success', 'failure']);
    assert.deepEqual([...graph.nodes.find(node => node.agent === validation).used], ['success', 'failure']);
  }
});

test('Switch routes start at evenly spaced ports on the square edge opposite the input', () => {
  const input = newNode(true), source = newSwitch(), receiver = newNode();
  connect(input, source, 'input');
  for (let count = 1; count <= 4; count++) {
    if (count > 1) source.conditions.push(newCondition());
    toggleConnection(receiver, outputs(source).at(-1));
    for (const vertical of [false, true]) {
      const { nodes, lines } = layout([input, source, receiver], 320, { vertical });
      const { x, y, w, h } = nodes[1];
      assert.equal(w, h);
      assert.equal(w, Math.max(192, count * (vertical ? 68 : 48)));
      assert.ok(lines[0].d.endsWith(` ${x - 15} ${y + h / 2} m-5 -4 5 4 -5 4`));
      assert.deepEqual(lines.slice(1).map(line => line.d.split(' C')[0]),
        source.conditions.map((_, i) => `M${x + w + 11} ${y + h * (i + .5) / count}`));
    }
  }
});

test('Switch conditions route independently by ID, including multiple links into the same trigger', () => {
  const source = newSwitch(), receiver = newNode(), other = newNode(), validation = newHumanValidation();
  assert.equal(source.switchNode, true);
  assert.equal(source.conditions.length, 1);
  connect(newNode(true), source, 'input');
  connect(other, source, 'failure');
  assert.equal(source.trigger, undefined);
  assert.equal(source.policy, 'any');
  source.conditions.push(newCondition(), newCondition(), newCondition());
  const ports = outputs(source);
  const ids = ports.map(port => port.conditionId);
  assert.equal(new Set(ids).size, 4);
  for (const port of ports) toggleConnection(receiver, port);
  toggleConnection(other, ports[0]);
  toggleConnection(validation, ports[0]);
  assert.deepEqual(validation.rules, []);
  connect(source, receiver, 'failure');
  toggleConnection(receiver, { source, event: 'condition', conditionId: 'stale' });
  assert.deepEqual(receiver.rules.map(rule => rule.conditionId), ids);
  assert.deepEqual(receiver.trigger.children, ids.map(conditionId => ({ agentId: source.id, event: 'condition', conditionId, count: 1 })));
  for (const vertical of [false, true]) {
    const graph = layout([source, receiver, other], 320, { vertical });
    const lines = graph.lines.filter(line => line.event === 'condition');
    assert.equal(lines.length, 5);
    assert.equal(new Set(lines.map(line => line.d.split(' ')[1])).size, 4);
    assert.equal(graph.nodes.find(node => node.agent === source).used.size, 4);
  }
  source.conditions[1].name = 'Renamed';
  receiver.trigger.children[1].count = 3;
  groupBoth(receiver.trigger, 0);
  removeCondition([receiver, other], source, ids[0]);
  assert.deepEqual(other.rules, []);
  assert.deepEqual(other.trigger.children, []);
  assert.deepEqual(receiver.rules.map(rule => rule.conditionId), ids.slice(1));
  assert.equal(conditionName(source, receiver.trigger.children[0].conditionId), 'Renamed');
  assert.equal(receiver.trigger.children[0].count, 3);
  toggleConnection(receiver, ports[3]);
  assert.deepEqual(receiver.trigger.children.map(leaf => leaf.conditionId), ids.slice(1, 3));
  replacePolicy(receiver);
  assert.deepEqual(receiver.trigger.children.map(leaf => leaf.conditionId), ids.slice(1, 3));
  disconnect(receiver, source.id);
  assert.deepEqual(receiver.rules, []);
  assert.deepEqual(receiver.trigger.children, []);
});

test('a cycle with no explicit input starts at the agent even if validation was saved first', () => {
  const validation = newHumanValidation(), implement = newNode();
  connect(implement, validation);
  connect(validation, implement, 'failure');
  const [input, check, start] = withInput([validation, implement]);
  assert.deepEqual(check.rules, validation.rules);
  assert.equal(start.rules.at(-1).agentId, input.id);
  assert.equal(start.rules.at(-1).event, 'input');
});

test('joins compare upstream provider and model, not context or thinking, after each edit', () => {
  const input = newNode(true), build = newNode(), tests = newNode(), review = newNode(), join = newNode();
  const nodes = new Map([input, build, tests, review, join].map(node => [node.id, node]));
  connect(input, build, 'input');
  connect(input, review, 'input');
  connect(build, tests);
  connect(tests, join, 'failure');
  connect(review, join);
  const model = { provider: 'openai', model: 'same' };
  review.selection = { ...model, reasoning: 'high', contextLimit: 65536 };
  assert.equal(canInheritModel(join, nodes), false);
  build.selection = model;
  assert.equal(canInheritModel(build, nodes), false);
  assert.equal(canInheritModel(join, nodes), true);
  for (const change of [{ model: 'other' }, { provider: 'openrouter' }]) {
    build.selection = { ...model, ...change };
    assert.equal(canInheritModel(join, nodes), false);
    build.selection = model;
    assert.equal(canInheritModel(join, nodes), true);
  }
  connect(input, join, 'input');
  assert.equal(canInheritModel(join, nodes), false);
  disconnect(join, input.id);
  assert.equal(canInheritModel(join, nodes), true);
  disconnect(tests, build.id);
  assert.equal(canInheritModel(tests, nodes), false);
  assert.equal(canInheritModel(join, nodes), false);
});

test('feedback follows another explicit model but cannot inherit its own override', () => {
  const build = newNode(), review = newNode(), fix = newNode();
  const nodes = new Map([build, review, fix].map(node => [node.id, node]));
  build.selection = { provider: 'openai', model: 'first' };
  connect(build, review);
  connect(review, fix, 'failure');
  connect(fix, review);
  assert.equal(canInheritModel(review, nodes), true);
  disconnect(review, build.id);
  assert.equal(canInheritModel(review, nodes), false);
  review.selection = build.selection;
  assert.equal(canInheritModel(review, nodes), false);
  assert.equal(canInheritModel(fix, nodes), true);
});

test('legacy cycles and roots keep their starts and saved result policies', () => {
  const end = newNode(), first = newNode(), second = newNode(), root = newNode();
  toggleConnection(second, { source: first, event: 'success' }, false);
  toggleConnection(first, { source: second, event: 'failure' }, false);
  toggleConnection(end, { source: first, event: 'success' }, false);
  toggleConnection(end, { source: root, event: 'success' }, false);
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
  assert.equal(saved.scope, 'flow');
});

test('omitted ports stay connected and restore from current rules, not old counts or selected verdicts', () => {
  const ship = newNode(), build = newNode(), source = newSwitch();
  source.conditions.push(newCondition());
  connect(newNode(true), ship, 'input');
  connect(build, ship);
  connect(build, ship, 'failure');
  for (const port of outputs(source)) toggleConnection(ship, port);
  const rules = structuredClone(ship.rules);
  const [result, first, second] = ship.trigger.children;
  result.event = 'failure';
  result.count = 4;
  groupBoth(ship.trigger, 0);
  groupBoth(ship.trigger, 0);
  const missing = () => missingConditions(ship.rules, triggerLeaves(ship.trigger));
  assert.deepEqual(missing(), []);
  ship.trigger = placeCondition(ship.trigger, first);
  assert.deepEqual(missing(), [first]);
  ship.trigger = placeCondition(ship.trigger, result);
  assert.deepEqual(ship.trigger.children, [second]);
  assert.deepEqual(ship.rules, rules);
  assert.deepEqual(missing(), [{ agentId: build.id, event: 'finished', count: 1 }, first]);
  connect(build, ship, 'failure');
  assert.deepEqual(ship.trigger.children, [second]);
  assert.deepEqual(missing(), [{ agentId: build.id, event: 'success', count: 1 }, first]);
  removeCondition([ship], source, first.conditionId);
  assert.deepEqual(missing(), [{ agentId: build.id, event: 'success', count: 1 }]);
  disconnect(ship, source.id);
  assert.deepEqual(ship.trigger, { op: 'or', children: [{ agentId: build.id, event: 'success', count: 1 }] });
});

test('existing minimum and text filters change only on explicit replacement', () => {
  const agent = newNode();
  const legacy = { agentId: 'old', event: 'contains', count: 3, match: 'ok', required: true };
  agent.rules.push(structuredClone(legacy));
  agent.policy = 'minimum';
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

test('moving an agent into a timer group changes only the expression, not routing or identities', () => {
  const ship = newNode();
  for (const id of ['Build', 'Review', 'Audit']) connect(newNode(false, id), ship);
  const rules = structuredClone(ship.rules);
  const timer = newTimer();
  assert.notEqual(newTimer().timerId, timer.timerId);
  assert.equal(timer.durationSeconds, 60);
  timer.durationSeconds = 300;
  const root = ship.trigger;
  const [build, review, audit] = root.children;
  audit.count = 3;
  root.children.push(timer);
  const reordered = placeCondition(root, timer, { level: root, index: 2 });
  assert.deepEqual(root.children, [build, review, audit, timer]); // Cancelling leaves the draft untouched.
  groupBoth(reordered, 1);
  reordered.op = 'and';
  ship.trigger = placeCondition(reordered, audit, { level: reordered.children[1], index: 1 });
  const saved = JSON.parse(JSON.stringify(ship));
  assert.deepEqual(saved.trigger, { op: 'and', children: [build, { op: 'or', children: [review, audit, timer] }] });
  assert.deepEqual(saved.rules, rules);
  assert.equal(saved.scope, 'flow');
  assert.equal(hasTimer(saved.trigger), true);
  disconnect(ship, 'Audit');
  const pair = ship.trigger.children[1];
  const reverse = placeCondition(ship.trigger, timer, { level: pair, index: 0 });
  assert.deepEqual(reverse.children[1], { op: 'or', children: [timer, review] });
  const outside = placeCondition(ship.trigger, timer, { level: ship.trigger, index: 2 });
  assert.deepEqual(outside, { op: 'and', children: [build, review, timer] });
  const removed = placeCondition(ship.trigger, timer);
  assert.deepEqual(removed, { op: 'and', children: [build, review] });
  assert.equal(hasTimer(removed), false);
  connect(newNode(false, 'Review'), ship, 'failure');
  assert.equal(review.event, 'finished');
  assert.equal(pair.children[1], timer);
});

test('timer display uses elapsed time since receipt, never the client wall clock or a local trigger', async () => {
  const timers = resolve(root, 'build-ai/web-unit/flow_timers.mjs');
  require('esbuild').buildSync({ entryPoints: [resolve(root, 'integrations/web/frontend/src/lib/flows/timers.ts')],
    outfile: timers, platform: 'node', format: 'esm', bundle: true });
  const { clock, durationLabel, remainingSeconds } = await import(pathToFileURL(timers));
  const timer = { timerId: 'limit', durationSeconds: 300, serverNowMs: 1000, deadlineMs: 301000, satisfied: false };
  for (const [elapsed, expected] of [[0, '05:00'], [999, '05:00'], [1000, '04:59'], [120000, '03:00'], [600000, '00:00']]) {
    assert.equal(clock(remainingSeconds(timer, elapsed)), expected);
  }
  assert.equal(remainingSeconds({ ...timer, satisfied: true }, 0), 0);
  assert.equal(remainingSeconds({ ...timer, serverNowMs: 300999 }, 0), 1);
  assert.equal(clock(3600), '01:00:00');
  assert.equal(durationLabel(300), '5 min');
});
