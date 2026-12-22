import type { Agent, DiscussionNode, Rule, TriggerCondition, TriggerGroup, TriggerLeaf, TriggerTimer } from './types';

export type Output = 'input' | 'success' | 'failure';
export type Port = { source: Agent; event: Output };

export function outputs(agent: Agent): Output[] {
  return agent.input ? ['input'] : ['success', 'failure'];
}

export function outputLabel(event: Rule['event'], humanValidation = false) {
  if (event === 'input') return 'Output';
  if (event === 'success') return humanValidation ? 'Approved' : 'Success';
  if (event === 'failure') return humanValidation ? 'Rejected' : 'Failure';
  return 'Either';
}

export function newNode(input = false, id: string = crypto.randomUUID()): Agent {
  return {
    id, input, name: input ? 'Input' : 'New agent', mode: 'slop',
    icon: input ? 'list-checks' : 'bot', color: 'mist', instructions: '',
    criterion: 'The task meets all requirements in my instructions.',
    onSuccess: 'Summarize the result and supporting evidence.',
    onFailure: 'Explain the blocker and what is needed next.',
    notify: false, notifySuccess: false, notifyFailure: false,
    scope: 'flow', policy: 'any', minimum: 1, rules: [],
  };
}

// Discussion jobs wait for all dependencies, with no synthetic Input or failure routes.
export function discussionAgents(nodes: DiscussionNode[]): Agent[] {
  return nodes.map(({ id, name, dependsOn }) => ({
    ...newNode(false, id), name, policy: 'all',
    rules: dependsOn.map(agentId => ({ agentId, event: 'success', count: 1, match: '', required: true })),
  }));
}

export function newHumanValidation(): Agent {
  return {
    ...newNode(), humanValidation: true, name: 'Human validation', icon: 'user-round-check',
    notifyArrival: false, criterion: '', onSuccess: '', onFailure: '',
  };
}

// Materialize the old implicit entry without changing the saved flow or its joins.
export function withInput(agents: Agent[]) {
  if (agents.some(node => node.input)) return agents;
  const input = newNode(true);
  const starts = new Set(ranks(agents)[0]);
  return [input, ...agents.map(node => {
    if (!starts.has(node)) return node;
    const target = { ...node, rules: [...node.rules] };
    toggleConnection(target, { source: input, event: 'input' });
    return target;
  })];
}

// Evaluate the draft as if this agent had no override, including when offering Reset.
export function canInheritModel(agent: Agent, byId: ReadonlyMap<string, Agent>) {
  const pending = [agent];
  const seen = new Set([agent.id]);
  let common: Agent['selection'];
  for (const node of pending) {
    if (!node.rules.length) return false;
    for (const rule of node.rules) {
      if (rule.event === 'input') return false;
      if (seen.has(rule.agentId)) continue;
      seen.add(rule.agentId);
      const source = byId.get(rule.agentId);
      if (!source || source.input) return false;
      if (!source.selection) {
        pending.push(source);
        continue;
      }
      common ??= source.selection;
      if (source.selection.provider !== common.provider || source.selection.model !== common.model) return false;
    }
  }
  return !!common;
}

// Both verdicts share one rule and one queue. A text filter also listens to both verdicts.
export function connects(rule: Rule, event: Output) {
  return rule.event === event || (event !== 'input' && (rule.event === 'finished' || rule.event === 'contains'));
}

// Only replace legacy policy and result filters at the user's request.
export function replacePolicy(agent: Agent) {
  const children: TriggerLeaf[] = [];
  for (const rule of agent.rules) {
    if (rule.event === 'input') continue;
    if (rule.event === 'contains') rule.event = 'finished';
    children.push({ agentId: rule.agentId, event: rule.event, count: rule.count });
    rule.count = 1;
    rule.required = false;
    rule.match = '';
  }
  agent.trigger = { op: 'or', children };
  agent.policy = 'any';
  agent.minimum = 1;
}

// Keep the order and nesting of untouched conditions. A subgroup losing a
// neighbor disappears, leaving its surviving child in the same position.
function syncPort(group: TriggerGroup, source: string, event?: TriggerLeaf['event']) {
  for (let i = 0; i < group.children.length; i++) {
    const child = group.children[i];
    if ('children' in child) {
      syncPort(child, source, event);
      if (child.children.length < 2) group.children.splice(i, 1, ...child.children);
    } else if ('agentId' in child && child.agentId === source) {
      if (event) child.event = event;
      else group.children.splice(i, 1);
      return;
    }
  }
}

export function newTimer(): TriggerTimer {
  return { timerId: crypto.randomUUID(), durationSeconds: 60 };
}

export function hasTimer(group: TriggerGroup): boolean {
  return group.children.some(child => 'children' in child ? hasTimer(child) : 'timerId' in child);
}

export type TriggerSlot = { level: TriggerGroup; index: number };

// Compute a preview against the original gaps. Insert before collapsing any
// stranded groups, so moving within a pair never loses its operator.
export function placeCondition(group: TriggerGroup, row: TriggerCondition, slot?: TriggerSlot): TriggerGroup {
  const children: TriggerGroup['children'] = [];
  for (const [index, child] of group.children.entries()) {
    if (group === slot?.level && slot.index === index) children.push(row);
    if (child === row) continue;
    if ('children' in child) {
      const nested = placeCondition(child, row, slot);
      if (nested.children.length < 2) children.push(...nested.children);
      else children.push(nested);
    } else children.push(child);
  }
  if (group === slot?.level && slot.index === group.children.length) children.push(row);
  return { op: children.length ? group.op : 'or', children };
}

const MAX_TRIGGER_LEVELS = 32;

export function levels(node: TriggerGroup | TriggerCondition): number {
  return 'children' in node ? 1 + node.children.reduce((max, child) => Math.max(max, levels(child)), 0) : 0;
}

export function canGroup(group: TriggerGroup, index: number, depth: number) {
  return (depth === 0 || group.children.length > 2) &&
    depth + 2 + Math.max(levels(group.children[index]), levels(group.children[index + 1])) <= MAX_TRIGGER_LEVELS;
}

export function groupBoth(group: TriggerGroup, index: number) {
  const children = group.children.slice(index, index + 2);
  group.children.splice(index, 2, { op: group.op, children });
}

export function ungroup(parent: TriggerGroup, group: TriggerGroup) {
  parent.children.splice(parent.children.indexOf(group), 1, ...group.children);
}

export function disconnect(agent: Agent, source: string) {
  const removed = agent.rules.find(rule => rule.agentId === source);
  if (!removed) return;
  agent.rules = agent.rules.filter(rule => rule.agentId !== source);
  if (removed.event === 'input') return;
  if (agent.trigger) {
    syncPort(agent.trigger, source);
    if (!agent.trigger.children.length) agent.trigger.op = 'or';
  }
  const triggers = agent.rules.filter(rule => rule.event !== 'input');
  if (triggers.length < 2) {
    agent.policy = 'any';
    for (const rule of triggers) rule.required = false;
  }
  agent.minimum = Math.min(agent.minimum, triggers.length || 1);
}

export function canConnect(agent: Agent, { source, event }: Port) {
  return !agent.input && outputs(source).includes(event) &&
    (!agent.humanValidation || (!source.input && !source.humanValidation));
}

export function toggleConnection(agent: Agent, port: Port, triggers = true) {
  if (!canConnect(agent, port)) return;
  const { event } = port;
  const source = port.source.id;
  const rule = agent.rules.find(item => item.agentId === source);
  if (!rule) {
    // Each matching result creates a separate validation job, never a batch.
    if (event !== 'input' && !agent.humanValidation) {
      if (!agent.rules.some(item => item.event !== 'input')) {
        agent.policy = 'any';
        if (triggers && !agent.trigger) replacePolicy(agent);
      }
      agent.trigger?.children.push({ agentId: source, event, count: 1 });
    }
    agent.rules.push({ agentId: source, event, count: 1, match: '', required: false });
  } else if (rule.event === event) {
    disconnect(agent, source);
  } else {
    rule.event = connects(rule, event) ? (event === 'success' ? 'failure' : 'success') : 'finished';
    rule.match = '';
    if (agent.trigger) syncPort(agent.trigger, source, rule.event);
  }
}

// Lay out the longest forward paths. A DFS back edge closes a loop rather than
// pushing its destination to another column. No position is saved in the flow.
function ranks(agents: Agent[]) {
  const children = new Map(agents.map(agent => [agent.id, [] as Agent[]]));
  for (const agent of agents) {
    for (const rule of agent.rules ?? []) children.get(rule.agentId)?.push(agent);
  }
  const seen = new Set<string>(), order: Agent[] = [];
  function visit(agent: Agent) {
    if (seen.has(agent.id)) return false;
    seen.add(agent.id);
    for (const child of children.get(agent.id)!) visit(child);
    order.push(agent);
    return true;
  }
  // Match graphStarts: a cycle starts with an agent, never a validation.
  // Disconnected draft nodes still need a position before they can be linked.
  const candidates = agents.filter(node => (!node.humanValidation || !node.rules.length) && visit(node));
  seen.clear();
  const entries = candidates.reverse().filter(visit).reverse();
  seen.clear();
  order.length = 0;
  for (const entry of entries) visit(entry);
  const rank = new Map<string, number>();
  seen.clear();
  for (const agent of order.reverse()) {
    seen.add(agent.id);
    const next = (rank.get(agent.id) ?? 0) + 1;
    for (const child of children.get(agent.id)!) {
      if (!seen.has(child.id)) rank.set(child.id, Math.max(next, rank.get(child.id) ?? 0));
    }
  }
  const columns: Agent[][] = [];
  for (const agent of agents) (columns[rank.get(agent.id) ?? 0] ??= []).push(agent);
  // Keep siblings in the same order as their incoming ports, regardless of
  // creation order (Success above Failure on desktop, to its left on phones).
  for (let i = 1; i < columns.length; ++i) {
    const previous = new Map(columns[i - 1].map((node, j) => [node.id, j]));
    function position(node: Agent) {
      const inputs = node.rules.filter(rule => previous.has(rule.agentId));
      return inputs.reduce((sum, rule) => sum + previous.get(rule.agentId)! +
        (rule.event === 'success' ? -.25 : rule.event === 'failure' ? .25 : 0), 0) / inputs.length;
    }
    columns[i].sort((a, b) => position(a) - position(b));
  }
  return columns;
}

export function layout(agents: Agent[], width: number, discussion = false) {
  const vertical = width <= 680;
  const columns = ranks(agents);
  const rows = Math.max(...columns.map(column => column.length));
  // Read-only Discussion nodes have no outer ports or port labels. Keep four stages within chat.
  const start = vertical ? 30 : discussion ? 12 : 42;
  const gap = vertical ? 64 : discussion ? 54 : 84, spacing = vertical ? 12 : 32;
  const available = vertical ? (width - 56 - (rows - 1) * spacing) / rows
    : (width - 2 * start - (columns.length - 1) * gap) / columns.length;
  const cardWidth = vertical ? Math.max(140, Math.min(196, available)) : Math.max(discussion ? 142 : 174, Math.min(204, available));
  const cardHeight = vertical ? 104 : 132;
  // Use flow-relative coordinates so both orientations share the same routing.
  const length = vertical ? cardHeight : cardWidth, size = vertical ? cardWidth : cardHeight;
  const span = rows * (size + spacing) - spacing;
  const side = vertical ? Math.max(2, Math.min(24, (width - span) / 2)) : 28;
  const nodes = columns.flatMap((column, i) => column.map((agent, j) => {
    const x = start + i * (length + gap);
    const y = side + (rows - column.length) * (size + spacing) / 2 + j * (size + spacing);
    return { agent, i, x, y, left: vertical ? y : x, top: vertical ? x : y, used: new Set<Output>() };
  }));
  const byId = new Map(nodes.map(node => [node.agent.id, node]));
  const lines: { d: string; event: Output }[] = [];
  const inputOffset = vertical ? size / 2 : 88;
  const outputOffset = { input: inputOffset, success: vertical ? size / 4 : 66, failure: vertical ? size * .75 : 110 };
  let lanes = 0;
  for (const target of nodes) {
    const end = target.x - 15, at = target.y + inputOffset;
    const arrow = ' m-5 -4 5 4 -5 4';
    for (const rule of target.agent.rules ?? []) {
      const source = byId.get(rule.agentId);
      if (!source) continue;
      for (const event of outputs(source.agent)) {
        if (!connects(rule, event)) continue;
        source.used.add(event);
        const x = source.x + length + 11;
        const y = source.y + outputOffset[event];
        let d = `M${x} ${y}`;
        if (target.i === source.i + 1) {
          const mid = (x + end) / 2;
          d += ` C${mid} ${y} ${mid} ${at} ${end} ${at}`;
        } else {
          // Return and skip links go around the cards, including for self-loops.
          const lane = side + span + 20 + lanes++ * 10;
          const a = x + (vertical ? 14 : 22), b = end - (vertical ? 11 : 18);
          const turn = Math.sign(b - a) * 10;
          d += ` Q${a} ${y} ${a} ${y + 12} V${lane - 10} Q${a} ${lane} ${a + turn} ${lane}` +
            ` H${b - turn} Q${b} ${lane} ${b} ${lane - 10} V${at + 12} Q${b} ${at} ${end} ${at}`;
        }
        lines.push({ d: d + arrow, event });
      }
    }
  }
  const along = 2 * start + columns.length * (length + gap) - gap;
  const across = 2 * side + span + (lanes ? 10 + lanes * 10 : 0);
  return { vertical, nodes, lines, cardWidth, cardHeight,
    width: vertical ? across : along, height: vertical ? along : across };
}
