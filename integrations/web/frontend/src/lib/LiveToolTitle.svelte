<script lang="ts">
  import { changePath, permissionSegments, shellTools, toolName, toolStatus, type ChangeFile } from './activity';
  import type { Payload } from './daemon';
  let { item, file }: { item: Payload; file?: ChangeFile } = $props();
  let tool = $derived(item.toolName ?? 'tool');
  let args = $derived(item.arguments ?? {});
  let metadata = $derived(item.result?.metadata ?? {});
  let name = $derived(toolName(tool, { mcp_server: item.identity?.server, mcp_tool: item.identity?.mcp_tool, ...metadata }));
  let permissions = $derived(permissionSegments(item.permissions ?? metadata.permissions));
  let skill = $derived(tool === 'skill' ? args.name || item.user_skill : '');
  let outcome = $derived(toolStatus(tool, item.result));
  let label = $derived(String(file ? changePath(file) : shellTools.includes(tool) ? args.mainCommand ?? '' :
    ['grep', 'glob'].includes(tool) ? args.pattern ?? '' : metadata.filepath ?? args.filePath ??
    (metadata.files?.length === 1 ? metadata.files[0].filePath : '')).replace(/[\r\n]/g, ' ').trim());
</script>

<span class="tool-title">
  <span>{skill ? `${name} · ${skill}` : name}{tool === 'read' && args.outline === true ? ' · Outline' : ''}</span>
  {#each permissions as { label, tone }}<span> • <span class={tone}>{label}</span></span>{/each}
  {#if tool !== 'read' || item.result?.isError}
    {@const status = tool === 'read' ? 'Failed' : outcome.status}
    <span>{permissions.length ? ' • ' : ' · '}<span class:accepted={status === 'Completed'} class:refused={status === 'Failed'}>{status}</span></span>
  {/if}
  {#if label}<span class="tool-label" title={label}>{['read', 'write', 'edit', 'apply_patch'].includes(tool) ? ' · ' : ' • '}{label}</span>{/if}
  {#if outcome.exit !== null}<span> · <span class:accepted={outcome.exit === 0} class:refused={outcome.exit !== 0}>Exit code {outcome.exit}</span></span>{/if}
</span>

<style>
  .tool-title { display: flex; min-width: 0; white-space: pre; }
  .tool-label { color: var(--color-text-secondary); min-width: 0; overflow: hidden; text-overflow: ellipsis; }
  .accepted { color: var(--color-success); }
  .refused { color: var(--color-refused); background: var(--color-on-accent); }
</style>
