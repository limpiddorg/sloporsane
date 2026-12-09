<script lang="ts">
  import { onMount } from 'svelte';
  import { statistics } from './statistics';
  import type { Payload } from './daemon';
  let { startedAt = 0, duration, model, active = true }: { startedAt?: number; duration?: number; model?: Payload; active?: boolean } = $props();
  let now = $state(Date.now());
  onMount(() => { const timer = setInterval(() => { if (active) now = Date.now(); }, 500); return () => clearInterval(timer); });
</script>
<span class="secondary statistics">{statistics(duration ?? (startedAt ? Math.max(0, now - startedAt) : undefined), model)}</span>
