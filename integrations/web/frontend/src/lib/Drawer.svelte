<script lang="ts">
  import type { Snippet } from 'svelte';
  import { preserveComposerFocus } from './focus';
  import Notice from './Notice.svelte';

  let { id, title, open = $bindable(false), tone = 'neutral', loading = false,
    error = '', children, ontoggle }: {
    id: string;
    title: string;
    open?: boolean;
    tone?: 'neutral' | 'sane';
    loading?: boolean;
    error?: string;
    children?: Snippet;
    ontoggle?: (open: boolean) => void;
  } = $props();
</script>

<div class="drawer {tone}">
  <button type="button" class="drawer-toggle" id="{id}-toggle" aria-expanded={open}
    aria-controls="{id}-content" onpointerdown={preserveComposerFocus}
    onclick={() => { open = !open; ontoggle?.(open); }}>
    <span aria-hidden="true">{open ? '▾' : '▸'}</span> {title}
    {#if loading}<span class="spinner" aria-hidden="true"></span><span>Loading</span>{/if}
  </button>
  <div id="{id}-content" hidden={!open} class="drawer-content" aria-busy={loading || undefined}>
    {#if open}
      {#if error}<Notice tone="error" title={error} />
      {:else if loading}<p role="status">Loading details…</p>
      {:else if children}{@render children()}{/if}
    {/if}
  </div>
</div>
