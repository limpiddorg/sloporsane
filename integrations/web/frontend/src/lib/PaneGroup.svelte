<script lang="ts">
  import type { Snippet } from 'svelte';
  let { layout = 'single', children }: {
    layout?: 'single' | 'split' | 'sidebar';
    children: Snippet;
  } = $props();
</script>

<div class="pane-group {layout}">{@render children()}</div>
