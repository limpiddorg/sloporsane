import type { ActivitySource } from './activity';
import type { Payload, RecordMessage } from './daemon';

interface Row {
  record: RecordMessage;
  sources: ActivitySource[];
  activity: boolean;
  message: boolean;
}

// A live Activity can be bundled before its indexed ID arrives on refresh.
function matches(row: Row, after: string) {
  if (row.record.id === after) return true;
  if (!row.activity) return false;
  const source = after.match(/^(.*)\/activity\/\d+$/)?.[1];
  return row.sources.some(({ record }) => record.id === after || record.id === source);
}

export function subsessionDrawers(rows: Row[], live: boolean) {
  const drawers = new Map<Row, Payload>();
  let start = 0;
  for (let end = 1; end <= rows.length; ++end) {
    if (end < rows.length && rows[end].record.role !== 'user') continue;
    const summary = rows[start].record.subsessions;
    if (summary?.items.length) {
      const turn = rows.slice(start, end);
      const first = turn.find(row => row.activity);
      turn.reverse();
      const last = turn.find(row => row.activity || row.message || row.record.compaction);
      // Older journals have no completion anchors.
      if (!summary.drawers) {
        const target = summary.running ? last : first;
        if (target) drawers.set(target, summary);
      } else {
        const items = new Map<string, Payload>(summary.items.map((item: Payload) => [item.id, item]));
        for (const drawer of summary.drawers as Payload[]) {
          const anchored = turn.find(row => matches(row, drawer.after)) ??
            (rows[start].record.id === summary.turn && drawer.after === `${summary.turn}/activity/0` ? first : undefined);
          const children = drawer.ids.map((id: string) => {
            const item = items.get(id)!;
            const parent = items.get(item.parentId);
            return parent ? { ...item, parentName: parent.name } : item;
          });
          const target = live && drawer.running && children.every((item: Payload) => item.running) ? last : anchored;
          if (target) drawers.set(target, { ...drawer, turn: summary.turn, items: children });
        }
      }
    }
    start = end;
  }
  return drawers;
}
