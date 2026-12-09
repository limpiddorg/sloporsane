<script lang="ts">
  import type { Snippet } from 'svelte';
  let { children, collapsed = false, open = false, id, label = 'Saved sessions' }: {
    children: Snippet; collapsed?: boolean; open?: boolean; id?: string; label?: string;
  } = $props();
</script>
<aside class="session-sidebar ds-sidebar" class:sidebar-open={open} class:is-collapsed={collapsed} {id} aria-label={label}>{@render children()}</aside>
