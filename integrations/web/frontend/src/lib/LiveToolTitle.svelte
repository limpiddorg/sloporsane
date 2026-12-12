<script lang="ts">
  import { toolActivity } from './activity';
  import type { Payload } from './daemon';
  let { item, trace = [] }: { item: Payload; trace?: Payload[] } = $props();
  let view = $derived(toolActivity(item, trace));
</script>

<span class="tool-title">
  <span class:activity-read-label={view.tool === 'read'}>{view.skill ? `${view.name} · ${view.skill}` : view.name}</span>
  {#each view.permissions as permission}
    <span class={permission.tone}> • {permission.text}</span>
  {/each}
  {#if view.tool !== 'read' || view.status === 'Failed'}
    <span class:sane={view.status === 'Completed'} class:slop={view.status === 'Failed'}>{view.permissions.length && view.tool !== 'read' ? ' • ' : ' · '}{view.status}</span>
  {/if}
  {#if view.hint}<span class="tool-hint" title={view.hint}>{view.shell || view.pattern ? ' • ' : ' · '}{view.hint}</span>{/if}
  {#if view.exit !== null}<span class:sane={view.exit === 0} class:slop={view.exit !== 0}> · Exit code {view.exit}</span>{/if}
</span>

<style>
  .tool-title { display: flex; flex-wrap: wrap; align-items: baseline; min-width: 0; font-weight: normal; color: var(--color-text-primary); }
  .tool-title > span { white-space: pre-wrap; overflow-wrap: anywhere; min-width: 0; }
  .tool-title > .tool-hint { color: var(--color-text-secondary); flex: 0 1 auto; max-width: 100%; overflow: hidden; white-space: pre; text-overflow: ellipsis; }
  .tool-title > .sane { color: var(--color-success); }
  .tool-title > .slop { color: var(--color-error); }
</style>
