import type { Payload, RecordMessage } from './daemon';
import { aggregateModelCalls } from './statistics';

const internal = new Set(['report_implementation_progress', 'complete_implementation_step', 'submit_objective_plan', 'patch_objective_plan', 'submit_implementation_plan']);
export const shellTools = new Set(['bash', 'wait', 'bash_prompt']);

export function scorePercent(score: unknown) {
  return typeof score === 'number' && score >= 0 && score <= 1 ? `${Number((score * 100).toPrecision(12))}%` : '';
}

export function permissionLabels(records: Payload[]) {
  const labels = new Map<string, { text: string; tone: 'sane' | 'slop' }>();
  for (const { decision, confidence } of records) {
    const ai = decision === 'ai_accepted' || decision === 'ai_refused';
    if (!ai && !['yes', 'no', 'always', 'manually_approved'].includes(decision)) continue;
    const score = scorePercent(confidence);
    const text = ai ? `AI${score ? ` ${score}` : ''}` : `${decision === 'no' ? 'Human Refused' : 'Human'}${score ? ` (AI ${score})` : ''}`;
    const tone = ['no', 'ai_refused'].includes(decision) ? 'slop' : 'sane';
    labels.set(`${tone}:${text}`, { text, tone });
  }
  return [...labels.values()];
}

export function toolActivity(item: Payload, trace: Payload[] = []) {
  const metadata = item.result?.metadata ?? {};
  const replay = metadata.approved_action;
  const manual = trace.find(entry => entry.decision === 'manually_approved');
  const tool = replay?.tool ?? (item.toolName === 'rerun_approved_action' ? manual?.tool : undefined) ?? item.toolName ?? 'Tool';
  const args = replay?.arguments ?? (item.toolName === 'rerun_approved_action' ? manual?.details?.arguments : undefined) ?? item.arguments ?? {};
  const context = trace.find(entry => entry.details?.server && entry.details?.mcp_tool)?.details;
  const server = metadata.mcp_server ?? context?.server;
  const mcpTool = metadata.mcp_tool ?? context?.mcp_tool;
  const name = server && mcpTool ? `mcp • ${server} • ${mcpTool}` : tool.startsWith('mcp_') ? 'mcp' : tool;
  const skill = tool === 'skill' ? args.name || item.user_skill : '';
  const shell = shellTools.has(tool);
  const exit = shell && Number.isInteger(metadata.exit) && !metadata.timedOut && !metadata.cancelled ? metadata.exit : null;
  const status = !item.result ? 'Pending' : metadata.cancelled ? metadata.started ? 'Cancelled' : 'Not run' :
    (item.result.isError && exit === null) || (shell && metadata.timedOut) ? 'Failed' : 'Completed';
  const files = Array.isArray(metadata.files) ? metadata.files : [];
  const file = files.length === 1 ? files[0] : null;
  const path = tool === 'read' ? args.filePath : ['write', 'edit', 'apply_patch'].includes(tool)
    ? file?.newPath ?? file?.oldPath ?? file?.filePath ?? file?.filepath ?? file?.path ?? metadata.filepath ?? args.filePath : '';
  const pattern = ['grep', 'glob'].includes(tool) ? args.pattern : '';
  const hint = String((shell ? args.mainCommand : pattern || path) ?? '').replace(/[\r\n]/g, ' ').trim();
  return { tool, args, name, skill, exit, status, hint, pattern, shell, permissions: permissionLabels(metadata.permissions ?? trace) };
}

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
    else if (entry.toolName === 'skill' || entry.user_skill || entry.skill_script) kinds.add('skill');
    else if ((entry.result?.metadata?.approved_action?.tool ?? entry.toolName) === 'read') kinds.add('read');
    else kinds.add('tools');
    if (entry.result?.metadata?.refused_message_id || entry.result?.metadata?.permissions?.some((permission: Payload) => permission.decision === 'ai_refused')) kinds.add('refused');
  }
  return [...kinds];
}
