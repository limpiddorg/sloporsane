import type { Payload, RecordMessage } from './daemon';
import { aggregateModelCalls } from './statistics';

const internal = new Set(['report_implementation_progress', 'complete_implementation_step', 'submit_objective_plan', 'patch_objective_plan', 'submit_implementation_plan']);

export function visibleActivity(content: Payload[]) {
  return content.filter(part => part.type === 'reasoning' || (part.type === 'tool_call' && !internal.has(part.toolName)));
}

export function activityRows(records: RecordMessage[], bundle = false) {
  const rows: { record: RecordMessage; bundled: boolean }[] = [];
  let run: RecordMessage[] = [];
  function flush() {
    if (!run.length) return;
    const content = run.flatMap(record => record.content);
    if (visibleActivity(content).length) {
      rows.push({ record: { ...run[0], content, model_call: aggregateModelCalls(run.map(record => record.model_call)) }, bundled: true });
    } else rows.push(...run.map(record => ({ record, bundled: false })));
    run = [];
  }
  for (const record of records) {
    // Implement stores raw messages per substep. Keep text, compaction and
    // lazy history summaries as boundaries, with their original identities.
    const activityOnly = bundle && ['assistant', 'tool'].includes(record.role) && !record.compaction && !record.recap &&
      !record.id.startsWith('compaction-status-') && !record.images?.length && !record.metadata?.model &&
      record.content.every(part => ['reasoning', 'tool_call', 'tool_result'].includes(part.type) || (part.type === 'text' && !part.text?.trim()));
    if (activityOnly) run.push(record);
    else { flush(); rows.push({ record, bundled: false }); }
  }
  flush();
  return rows;
}

// Closed historical groups already carry these flags. Never fetch bodies for dots.
export function activityKinds(entries: Payload[], summary: string[] = []) {
  const kinds = new Set(summary);
  for (const entry of entries) {
    if (entry.kind === 'reasoning') kinds.add('reasoning');
    else if (entry.toolName === 'read') kinds.add('read');
    else if (entry.toolName === 'skill') kinds.add('skill');
    else kinds.add('tools');
    if (entry.result?.metadata?.refused_message_id) kinds.add('refused');
  }
  return [...kinds];
}
