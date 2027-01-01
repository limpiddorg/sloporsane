import type { LiveState, Payload, RecordMessage } from './daemon';
import { aggregateModelCalls } from './statistics';

const internal = new Set(['report_implementation_progress', 'complete_implementation_step', 'submit_objective_plan', 'patch_objective_plan', 'submit_implementation_plan']);
export const shellTools = ['bash', 'wait', 'bash_prompt'];
const memoryUpdateTools = new Set([
  'memory_update', 'crewmate_memory', 'dive_memory',
  'navigator_memory', 'voyage_memory', // Historical calls keep their recorded names.
]);
export const memoryTools = new Set(['memory_read', 'memory_save', 'memory_delete', ...memoryUpdateTools]);

export interface WaitLine { callId: string; status: string }

export function waitStatuses(records: RecordMessage[], commands: LiveState['commands']): WaitLine[] {
  // Restored calls may predate the live command stream. A steering message stays in the same turn.
  const pending = new Map<string, WaitLine>();
  for (const record of records) {
    if (record.role === 'user' && !record.id.startsWith('steer_')) pending.clear();
    for (const { type, toolName, callId, arguments: args } of record.content ?? []) {
      if (type === 'tool_call' && toolName === 'wait') {
        pending.set(callId, { callId, status: args?.status || 'Waiting for external operation' });
      } else if (type === 'tool_result') pending.delete(callId);
    }
  }
  // Live commands keep their launch order, including slow Bash and jobs with provisional results.
  for (const command of commands) pending.delete(command.callId);
  return [...pending.values(), ...commands.filter(command => command.visible)];
}

export interface ActivitySource {
  record: RecordMessage;
  inline?: Payload[];
  measured: boolean;
  flowOffset?: number;
}

export function score(value: unknown) {
  return typeof value === 'number' && value >= 0 && value <= 1 ? `${Number((value * 100).toPrecision(12))}%` : '';
}

export function permissionSegments(records: Payload[] = []) {
  const segments = new Map<string, { label: string; tone: string }>();
  for (const { decision, confidence } of records) {
    const ai = decision === 'ai_accepted' || decision === 'ai_refused';
    const refused = decision === 'no' || decision === 'ai_refused';
    if (!ai && !['yes', 'no', 'always', 'manually_approved'].includes(decision)) continue;
    const percentage = score(confidence);
    const label = ai ? `AI${percentage ? ` ${percentage}` : ''}` :
      `${decision === 'no' ? 'Human Refused' : 'Human'}${percentage ? ` (AI ${percentage})` : ''}`;
    const tone = refused ? 'refused' : 'accepted';
    segments.set(`${tone}/${label}`, { label, tone });
  }
  return [...segments.values()];
}

export function toolName(tool: string, metadata: Payload = {}) {
  return typeof metadata.mcp_server === 'string' && typeof metadata.mcp_tool === 'string' ?
    `mcp • ${metadata.mcp_server} • ${metadata.mcp_tool}` : tool.startsWith('mcp_') ? 'mcp' : tool;
}

export interface ChangeFile {
  filePath: string;
  relativePath?: string;
  movePath?: string;
  type?: string;
  patch?: string;
}

export function projectedEdit(tool: string, args: Payload) {
  return tool === 'edit' && ('edits' in args || !('oldString' in args));
}

// Only the daemon interprets edits. A file drawer shares the call's status,
// approval target and lazy detail index with the other files in the batch.
export function changeFiles(tool: string, args: Payload = {}, metadata: Payload = {}): ChangeFile[] {
  if (tool !== 'edit' && tool !== 'apply_patch') return [];
  for (const files of [metadata.files, args.files]) {
    if (Array.isArray(files) && files.length) return files;
  }
  return Array.isArray(args.filePaths) ? args.filePaths.map(filePath => ({ filePath })) : [];
}

export function changePath(file: ChangeFile) {
  return file.relativePath || file.movePath || file.filePath;
}

export function toolStatus(tool: string, result?: Payload) {
  const metadata = result?.metadata ?? {};
  const shell = shellTools.includes(tool);
  if (shell && typeof metadata.background_job === 'string' && metadata.background_job) return { status: 'Backgrounded', exit: null };
  const exit = shell && Number.isInteger(metadata.exit) && !metadata.timedOut && !metadata.cancelled ? metadata.exit : null;
  const status = !result ? 'Pending' : metadata.cancelled ? metadata.started ? 'Cancelled' : 'Not run' :
    (result.isError && exit === null) || (shell && metadata.timedOut) ? 'Failed' : 'Completed';
  return { status, exit };
}

export function memoryDiffs(tool: string, result?: Payload): { title: string; diff: string }[] {
  const changes = result?.metadata?.memory_diffs;
  if (!memoryUpdateTools.has(tool) || toolStatus(tool, result).status !== 'Completed' || !Array.isArray(changes)) return [];
  // The label already identifies the memory. Keep the recorded hunks without file headers.
  return changes.filter(change => typeof change?.title === 'string' && change.title.trim() &&
    typeof change.diff === 'string' && /^@@ -\d+(?:,\d+)? \+\d+(?:,\d+)? @@/m.test(change.diff)).map(({ title, diff }) => ({
      title, diff: diff.replace(/^--- [^\n]*\n\+\+\+ [^\n]*\n(?=@@ )/, '').replace(/\n$/, ''),
    }));
}

export function activityEntries(content: Payload[], results: Map<string, Payload>, permissions: Record<string, Payload[]>) {
  return visibleActivity(content).map(part => {
    if (part.type === 'reasoning') return { ...part, kind: 'reasoning' };
    const result = results.get(part.callId);
    const trace = permissions[part.callId];
    const replay = result?.metadata?.approved_action;
    const liveReplay = trace?.find(event => part.toolName === 'rerun_approved_action' && event.decision === 'manually_approved');
    return { ...part, kind: 'tool', result, permissions: result?.metadata?.permissions ?? trace,
      toolName: replay?.tool ?? liveReplay?.tool ?? part.toolName,
      arguments: replay?.arguments ?? liveReplay?.details?.arguments ?? part.arguments,
      identity: trace?.find(event => typeof event.details?.server === 'string')?.details };
  });
}

function isActivity(part: Payload) {
  return (part.type === 'reasoning' && !!part.text) || (part.type === 'tool_call' && !internal.has(part.toolName));
}

export function visibleActivity(content: Payload[]) {
  return content.filter(isActivity);
}

// Raw replies (including subsession transcripts) can alternate text and Activity
// several times. Use the same content indices as the daemon's history projection.
function splitReply(record: RecordMessage): RecordMessage[] {
  const { id, role, content } = record;
  if (role !== 'assistant' || record.compaction || record.recap || content.length < 2) return [record];
  if (!content.some(isActivity)) return [record];

  const parts: RecordMessage[] = [];
  let activity: RecordMessage | undefined, lastText: RecordMessage | undefined;
  for (const [index, part] of content.entries()) {
    if (part.type === 'text' && part.text?.trim()) {
      activity = undefined;
      lastText = { ...record, textPart: index, content: [part], model_call: undefined, metadata: undefined, images: undefined };
      parts.push(lastText);
    } else if (isActivity(part)) {
      if (!activity) {
        activity = { id: `${id}/activity/${index}`, role, content: [] };
        parts.push(activity);
      }
      activity.content.push(part);
    }
  }
  if (!lastText) return [record];
  lastText.metadata = record.metadata;
  lastText.images = record.images;
  // Charge the generation once, even when it spans several drawers.
  parts[0].model_call = record.model_call;
  return parts;
}

export function finalReply(records: RecordMessage[]) {
  for (let i = records.length - 1; i >= 0; i--) {
    const record = records[i];
    if (record.role === 'user') break;
    if (record.role !== 'assistant' || !record.id || record.compaction || record.recap ||
        record.objective_plan || record.implementation_plan) continue;
    const reply = splitReply(record).reverse().find(part => part.content.some(item => item.type === 'text' && item.text?.trim()));
    if (reply) return reply;
  }
}

export function activityRows(records: RecordMessage[], bundle = false, flowOffsets?: ReadonlyMap<number, unknown>) {
  const rows: { record: RecordMessage; bundled: boolean; endsFlow?: boolean; flowOffset?: number }[] = [];
  let run: RecordMessage[] = [];
  function flush() {
    if (!run.length) return;
    const content = run.flatMap(record => record.content);
    if (visibleActivity(content).length) {
      rows.push({ record: { ...run[0], content, model_call: aggregateModelCalls(run.map(record => record.model_call)) }, bundled: true });
    } else rows.push(...run.map(record => ({ record, bundled: false })));
    run = [];
  }
  function append(original: RecordMessage) {
    // Tool screenshots stay in Activity. Only an explicit desktop_image yields a chat preview.
    const record = original.role === 'tool' && original.images?.length && original.content.some(part =>
      part.metadata?.desktop_image || part.metadata?.mcp_server === 'desktop') ? { ...original, images: undefined } : original;
    // Keep text, compaction and lazy history summaries as boundaries.
    const activityOnly = bundle && ['assistant', 'tool'].includes(record.role) && !record.compaction && !record.recap &&
      !record.id.startsWith('compaction-status-') && !record.images?.length && !record.metadata?.model &&
      record.content.every(part => ['reasoning', 'tool_call', 'tool_result'].includes(part.type) || (part.type === 'text' && !part.text?.trim()));
    if (activityOnly) run.push(record);
    else { flush(); rows.push({ record, bundled: false }); }
    // A successful stop has no separate flow-end report. Keep its result in this Activity.
    if (record.content.some(part => part.type === 'tool_result' && part.metadata?.flow_stopped === true)) {
      flush();
      rows.at(-1)!.endsFlow = true;
    }
  }
  for (const [index, raw] of records.entries()) {
    splitReply(raw).forEach(append);
    if (flowOffsets?.has(index + 1)) {
      flush();
      rows.at(-1)!.flowOffset = index + 1;
    }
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
    else if (entry.toolName === 'skill' || entry.user_skill || entry.skill_script) kinds.add('skill');
    else if (memoryTools.has(entry.toolName)) kinds.add('memory');
    else kinds.add('tools');
    if (entry.result?.metadata?.refused_message_id ||
        (entry.result?.metadata?.permissions ?? entry.permissions)?.some((permission: Payload) => permission.decision === 'ai_refused')) kinds.add('refused');
  }
  return [...kinds];
}
