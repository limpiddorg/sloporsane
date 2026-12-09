<script lang="ts">
  import AgentStatus from './AgentStatus.svelte';
  let { complete, total, label, active = false, compact = false }: { complete: number; total: number; label: string; active?: boolean; compact?: boolean } = $props();
  let filled = $derived(total ? Math.round(Math.min(1, complete / total) * 8) : 0);
</script>
<div class="ds-task-progress" class:compact>
  {#if !compact || (active && label === 'Validating')}<AgentStatus {label} {active} />{/if}<span class="statistics">{complete}/{total}</span>
  {#if compact}<span class="text-progress" role="progressbar" aria-label={label} aria-valuemin="0" aria-valuemax={total} aria-valuenow={complete}>[{'#'.repeat(filled)}{'-'.repeat(8 - filled)}]</span>
  {:else}<progress max={Math.max(1, total)} value={complete} aria-label={label}></progress>{/if}
</div>
