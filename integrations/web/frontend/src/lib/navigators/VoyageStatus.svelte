<script lang="ts">
  import { CircleCheck, CirclePause, Dot } from '@lucide/svelte';
  import type { voyageStatus } from './types';

  let { status }: { status: ReturnType<typeof voyageStatus> } = $props();
  const glyphs = { Running: Dot, Paused: CirclePause, Completed: CircleCheck };
  const Glyph = $derived(glyphs[status]);
</script>

<span class="voyage-status" class:paused={status === 'Paused'} class:completed={status === 'Completed'}>
  <Glyph aria-hidden="true" size={15} strokeWidth={status === 'Running' ? 8 : 1.8} />{status}
</span>

<style>
  .voyage-status {
    display: inline-flex; align-items: center; gap: var(--space-2); color: var(--color-info);
    font-size: var(--text-control); font-weight: var(--font-weight-semibold); white-space: nowrap;
  }
  .paused { color: var(--color-attention); }
  .completed { color: var(--color-added); }
</style>
