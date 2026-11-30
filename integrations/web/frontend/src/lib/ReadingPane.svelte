<script lang="ts">
  import { onMount, tick, untrack, type Snippet } from 'svelte';
  import type { ReadingPosition } from './workspace-memory.svelte';
  let { viewKey, positions, label = 'Conversation history', followLatest = true, children }: {
    viewKey: string; positions: Map<string, ReadingPosition>; label?: string; followLatest?: boolean; children: Snippet;
  } = $props();
  let viewport: HTMLDivElement;
  let body: HTMLDivElement;
  let active = '';
  let restoring = false;
  let following = true;

  function remember() {
    if (!viewport || !active || restoring) return;
    following = followLatest && viewport.scrollHeight - viewport.scrollTop - viewport.clientHeight < 24;
    positions.set(active, { top: viewport.scrollTop, following });
  }
  $effect.pre(() => {
    const key = viewKey;
    untrack(() => {
      if (active === key) return;
      remember();
      active = key;
      restoring = true;
      void tick().then(() => {
        if (active !== key || !viewport) return;
        const saved = positions.get(key);
        following = followLatest && (saved?.following ?? true);
        viewport.scrollTop = following ? viewport.scrollHeight : saved?.top ?? 0;
        restoring = false;
      });
    });
  });
  onMount(() => {
    const observer = new ResizeObserver(() => {
      if (!restoring && following) viewport.scrollTop = viewport.scrollHeight;
    });
    observer.observe(body);
    return () => { remember(); observer.disconnect(); };
  });
</script>

<!-- svelte-ignore a11y_no_noninteractive_tabindex (Named scroll regions must support native keyboard scrolling.) -->
<div class="reading-pane" bind:this={viewport} role="region" aria-label={label} tabindex="0" onscroll={remember}>
  <div class="reading-body" bind:this={body}>{@render children()}</div>
</div>
