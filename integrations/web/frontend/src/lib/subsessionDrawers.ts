import type { ActivitySource } from './activity';
import type { Payload, RecordMessage } from './daemon';
import type { DiscussionFlow } from './flows/types';

interface Row {
  record: RecordMessage;
  sources: ActivitySource[];
  activity: boolean;
  message: boolean;
}

export interface SubsessionNode extends Payload {
  id: string;
  children: SubsessionNode[];
}

// IDs aren't in traversal order: a descendant can precede its parent.
function tree(items: Payload[]) {
  const nodes = new Map<string, SubsessionNode>();
  for (const item of items) nodes.set(item.id, { ...item, id: item.id, children: [] });
  for (const node of nodes.values()) nodes.get(node.parentId)?.children.push(node);
  return new Map([...nodes].filter(([, item]) => !item.parentId));
}

// A live Activity can be bundled before its indexed ID arrives on refresh.
function matches(row: Row, after: string) {
  if (row.record.id === after) return true;
  if (!row.activity) return false;
  const source = after.match(/^(.*)\/activity\/\d+$/)?.[1];
  return row.sources.some(({ record }) => record.id === after || record.id === source);
}

export function subsessionItem(summary: Payload | undefined, id: string) {
  const child = summary?.items?.find((item: Payload) => item.id === id);
  if (child) return child;
  for (const flow of (summary?.flows ?? []) as DiscussionFlow[]) {
    for (const node of flow.nodes) if (node.job?.id === id) return node.job;
  }
}

export function ownedFlows(summary?: Payload, caller?: string) {
  return ((summary?.flows ?? []) as DiscussionFlow[]).filter(flow => {
    const owner = flow.parentId ?? flow.nodes.find(node => node.job?.parentId)?.job?.parentId;
    return owner === caller && flow.nodes.length > 0;
  });
}

type TurnFlow = { turn: string; flow: DiscussionFlow };

// Read spans follow-ups. Its offsets count raw records, before splitting replies or bundling tools.
export function subsessionFlows(records: RecordMessage[], caller: string, current?: Payload) {
  const flows = new Map<number, TurnFlow[]>();
  function collect(summary: Payload) {
    for (const flow of ownedFlows(summary, caller)) {
      const offset = flow.running || !flow.afterOffset ? records.length : Math.min(flow.afterOffset, records.length);
      const group = flows.get(offset) ?? [];
      group.push({ turn: summary.turn, flow });
      flows.set(offset, group);
    }
  }
  for (const { subsessions } of records) {
    if (subsessions && subsessions.turn !== current?.turn) collect(subsessions);
  }
  if (current) collect(current);
  return flows;
}

export function subsessionDrawers(rows: Row[], live: boolean, nested?: Map<number, TurnFlow[]>) {
  const drawers = new Map<Row, Payload>();
  const flows = new Map<Row, TurnFlow[]>();
  if (nested) {
    for (const row of rows) {
      const offset = row.sources.at(-1)?.flowOffset;
      if (offset) flows.set(row, nested.get(offset)!);
    }
    return { drawers, flows };
  }
  let start = 0;
  for (let end = 1; end <= rows.length; ++end) {
    if (end < rows.length && (rows[end].record.role !== 'user' || rows[end].record.id.startsWith('steer_'))) continue;
    const summary = rows[start].record.subsessions;
    if (summary?.items?.length || summary?.flows?.length) {
      const branches = tree(summary.items ?? []);
      const turn = rows.slice(start, end);
      const first = turn.find(row => row.activity);
      turn.reverse();
      const last = turn.find(row => row.activity || row.message || row.record.compaction);
      const anchor = (after: string) => turn.find(row => matches(row, after)) ??
        (rows[start].record.id === summary.turn && after === `${summary.turn}/activity/0` ? first : undefined);
      for (const flow of ownedFlows(summary)) {
        const target = live && flow.running ? last : flow.after && anchor(flow.after);
        if (!target) continue;
        const group = flows.get(target) ?? [];
        group.push({ turn: summary.turn, flow });
        flows.set(target, group);
      }
      // Older journals have no completion anchors.
      if (!summary.drawers) {
        const target = summary.running ? last : first;
        if (target && branches.size) drawers.set(target, { ...summary, items: [...branches.values()] });
      } else {
        for (const drawer of summary.drawers as Payload[]) {
          const roots = (drawer.ids as string[]).map(id => branches.get(id)).filter(item => item !== undefined);
          const target = live && drawer.running && roots.every(item => item.running) ? last : anchor(drawer.after);
          if (target && roots.length) drawers.set(target, { ...drawer, turn: summary.turn, items: roots });
        }
      }
    }
    start = end;
  }
  return { drawers, flows };
}
