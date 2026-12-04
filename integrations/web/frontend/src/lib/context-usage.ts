import type { Payload } from './daemon';

// This is the latest provider measurement, not a local estimate or a turn total.
export function contextUsage(info: Payload, percentageOnly = false): string {
  const used = Number.isSafeInteger(info.last_turn_used_context) && info.last_turn_used_context >= 0 ? info.last_turn_used_context : null;
  const total = Number.isSafeInteger(info.total_context) && info.total_context > 0 ? info.total_context : null;
  const count = (value: number | null) => value === null ? '-' : String(value).replace(/\B(?=(\d{3})+(?!\d))/g, ' ');
  if (used === null && total === null) return '-';
  const percent = used !== null && total !== null ? `${Math.round(used / total * 100)}%` : '-';
  if (percentageOnly) return percent;
  return `${count(used)} / ${count(total)} [${percent}]`;
}
