<script lang="ts">
  import type { Snippet } from 'svelte';
  import TabBar from './TabBar.svelte';
  let { label, items, value = $bindable(''), children }: { label: string; items: { id: string; label: string; verdict?: string }[]; value?: string; children: Snippet<[string]> } = $props();
  const id = $props.id();
</script>
<div class="ds-tabs">
  <TabBar {id} panelId={`${id}-panel`} {label} {items} {value} onselect={next => value = next} />
  <div role="tabpanel" id={`${id}-panel`} aria-labelledby={`${id}-${value}`} tabindex="0">{@render children(value)}</div>
</div>
