<script lang="ts">
  import type { ComponentProps, Snippet } from 'svelte';
  import Icon from './Icon.svelte';
  let { id, panelId, label, items, value, disabled = false, onselect }: {
    id: string; panelId: string; label: string;
    items: { id: string; label: string; verdict?: string; icon?: ComponentProps<typeof Icon>['name']; leading?: Snippet; status?: string }[];
    value: string; disabled?: boolean; onselect: (value: string) => void;
  } = $props();
</script>
<div class="ds-tabbar" role="tablist" aria-label={label}>
  {#each items as item, index}<button type="button" role="tab" id={`${id}-${item.id}`} aria-controls={panelId}
    data-verdict={item.verdict} data-status={item.status} title={item.status}
    aria-selected={value === item.id} tabindex={value === item.id ? 0 : -1} aria-disabled={disabled}
    onclick={() => { if (!disabled) onselect(item.id); }} onkeydown={event => {
      if (disabled || !['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) return;
      event.preventDefault();
      const next = event.key === 'Home' ? 0 : event.key === 'End' ? items.length - 1 : (index + (event.key === 'ArrowRight' ? 1 : -1) + items.length) % items.length;
      onselect(items[next].id); document.getElementById(`${id}-${items[next].id}`)?.focus();
    }}>{#if item.leading}{@render item.leading()}{:else if item.icon}<Icon name={item.icon} />{/if}{item.label}</button>{/each}
</div>
