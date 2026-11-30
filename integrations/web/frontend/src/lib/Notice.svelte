<script lang="ts">
  import type { Snippet } from 'svelte';
  let { tone = 'info', title, children }: {
    tone?: 'info' | 'success' | 'attention' | 'error';
    title: string;
    children?: Snippet;
  } = $props();
</script>

<div class="notice {tone}" role={tone === 'error' ? 'alert' : 'status'}>
  <strong>{title}</strong>
  {#if children}<div>{@render children()}</div>{/if}
</div>
