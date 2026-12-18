<script lang="ts">
  import Icon from './ui/Icon.svelte';
  import { short } from './walkthrough';
  let { entry }: {entry: {base: string; head: string; scope: string}} = $props();
</script>

<span class="range">
  {short(entry.base)}<span class="arrow"><Icon name="arrowUp" size="sm"/></span>
  {entry.scope === 'snapshot' ? 'Local edits' : short(entry.head)}
</span>

<style>
  .range,.arrow { display:inline-flex; align-items:center; vertical-align:middle; }
  .range { gap:var(--space-2); white-space:nowrap; }
  .arrow { transform:rotate(90deg); color:var(--color-text-secondary); }
</style>
