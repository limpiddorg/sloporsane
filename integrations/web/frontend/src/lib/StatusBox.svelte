<script lang="ts">
  import type { Snippet } from 'svelte';
  let { title, children, actions, error = false, inline = false }: { title?: string; children?: Snippet; actions?: Snippet; error?: boolean; inline?: boolean } = $props();
</script>
<div class="status-box" role={error ? 'alert' : 'status'}>
  <div class="status-copy" class:inline>{#if title}<strong>{title}</strong>{/if}{@render children?.()}</div>
  {#if actions}<div class="status-actions">{@render actions()}</div>{/if}
</div>
<style>
  .status-box { display: flex; align-items: center; justify-content: space-between; gap: var(--space-3); padding: var(--space-3) var(--space-4); background: var(--color-surface); border: 1px solid var(--border-default); border-radius: var(--radius-sm); font-size: var(--text-control); line-height: var(--leading-body); }
  .status-copy { min-width: 0; overflow-wrap: anywhere; }
  .status-copy.inline { flex: 1; display: flex; align-items: center; gap: var(--space-4); }
  strong { display: block; font-weight: var(--font-weight-medium); margin-bottom: var(--space-1); }
  .status-actions { display: flex; flex-wrap: wrap; flex: none; gap: var(--space-2); }
  @media (max-width: 500px) { .status-box { flex-wrap: wrap; } }
</style>
