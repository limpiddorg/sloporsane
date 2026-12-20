import type { Agent, Rule } from './types';

export const outputs = ['success', 'failure'] as const;
export type Output = typeof outputs[number];
export type Port = { source: string; event: Output };

// Both verdicts share one rule and one queue. A text filter also listens to both verdicts.
export function connects(rule: Rule, event: Output) {
  return rule.event === event || rule.event === 'finished' || rule.event === 'contains';
}

export function disconnect(agent: Agent, source: string) {
  agent.rules = agent.rules.filter(rule => rule.agentId !== source);
  if (!agent.rules.length) agent.scope = 'task';
  if (agent.rules.length < 2) agent.policy = 'any';
  agent.minimum = Math.min(agent.minimum, agent.rules.length || 1);
}

export function toggleConnection(agent: Agent, { source, event }: Port) {
  const rule = agent.rules.find(item => item.agentId === source);
  if (!rule) {
    if (agent.rules.length < 2) agent.policy = 'any';
    agent.rules.push({ agentId: source, event, count: 1, match: '', required: false });
  } else if (rule.event === event) {
    disconnect(agent, source);
  } else {
    rule.event = connects(rule, event) ? (event === 'success' ? 'failure' : 'success') : 'finished';
    rule.match = '';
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
  // Match graphStarts even when a cycle is stored after its downstream agents.
  const candidates = agents.filter(visit);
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

export function layout(agents: Agent[], width: number, withInput: boolean) {
  const vertical = width <= 680;
  const columns = ranks(agents);
  const rows = Math.max(...columns.map(column => column.length));
  const gap = vertical ? 64 : 84, spacing = vertical ? 12 : 32;
  const inset = vertical ? (withInput ? 76 : 40) : 120;
  const available = vertical ? (width - 56 - (rows - 1) * spacing) / rows
    : (width - inset - 84 - (columns.length - 1) * gap) / columns.length;
  const cardWidth = vertical ? Math.max(140, Math.min(196, available)) : Math.max(174, Math.min(204, available));
  const cardHeight = vertical ? 92 : 132;
  // Use flow-relative coordinates so both orientations share the same routing.
  const length = vertical ? cardHeight : cardWidth, size = vertical ? cardWidth : cardHeight;
  const span = rows * (size + spacing) - spacing;
  const start = vertical ? 30 : 42, side = vertical ? 24 : 28;
  const nodes = columns.flatMap((column, i) => column.map((agent, j) => {
    const x = start + inset + i * (length + gap);
    const y = side + (rows - column.length) * (size + spacing) / 2 + j * (size + spacing);
    return { agent, i, x, y, left: vertical ? y : x, top: vertical ? x : y, used: new Set<Output>() };
  }));
  const byId = new Map(nodes.map(node => [node.agent.id, node]));
  const lines: { d: string; event?: Output }[] = [];
  const inputOffset = vertical ? size / 2 : 88;
  const inputCenter = side + (span - size) / 2 + inputOffset;
  let lanes = 0;
  for (const target of nodes) {
    const end = target.x - 15, at = target.y + inputOffset;
    const arrow = ' m-5 -4 5 4 -5 4';
    if (!target.i) {
      const x = start + inset - (vertical ? 46 : 54);
      lines.push({ d: `M${x} ${inputCenter} C${x + 18} ${inputCenter} ${end - 18} ${at} ${end} ${at}` + arrow });
    }
    for (const rule of target.agent.rules ?? []) {
      const source = byId.get(rule.agentId);
      if (!source) continue;
      for (const event of outputs) {
        if (!connects(rule, event)) continue;
        source.used.add(event);
        const x = source.x + length + 11;
        const y = source.y + (vertical ? size * (event === 'success' ? .25 : .75) : event === 'success' ? 66 : 110);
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
  const along = 2 * start + inset + columns.length * (length + gap) - gap;
  const across = 2 * side + span + (lanes ? 10 + lanes * 10 : 0);
  return { vertical, nodes, lines, cardWidth, cardHeight, inputCenter,
    width: vertical ? across : along, height: vertical ? along : across };
}
