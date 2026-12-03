<script lang="ts">
  import type { Snippet } from 'svelte';
  let { children, tone = 'neutral' }: { children: Snippet; tone?: 'neutral' | 'sane' | 'slop' | 'error' } = $props();
</script>
<span class="ds-badge {tone}">{@render children()}</span>
