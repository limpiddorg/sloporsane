<script lang="ts">
  import { onMount, tick, untrack, type Snippet } from 'svelte';
  import type { ReadingPosition } from './workspace-memory.svelte';
  import { numeric } from './ui/motion';
  let { viewKey, positions, label = 'Conversation history', followLatest = true,
    hasOlder = false, hasNewer = false, loadPage, children }: {
    viewKey: string; positions: Map<string, ReadingPosition>; label?: string; followLatest?: boolean; children: Snippet;
    hasOlder?: boolean; hasNewer?: boolean; loadPage?: (direction: 'before' | 'after') => Promise<boolean>;
  } = $props();
  let viewport: HTMLDivElement;
  let body: HTMLDivElement;
  let active = '';
  let restoring = false;
  let following = true;
  let loading = $state(false);
  let lastTop = 0;

  function remember(fromScroll = false) {
    if (!viewport || !active || restoring) return;
    const direction = viewport.scrollTop < lastTop ? -1 : viewport.scrollTop > lastTop ? 1 : 0;
    lastTop = viewport.scrollTop;
    following = followLatest && viewport.scrollHeight - viewport.scrollTop - viewport.clientHeight < numeric(viewport, 'scroll-follow-threshold', 24);
    positions.set(active, { top: viewport.scrollTop, following });
    if (fromScroll) boundary(direction);
  }
  function boundary(direction: number) {
    if (!loadPage || loading || restoring || !direction) return;
    if (direction < 0 && hasOlder && viewport.scrollTop <= 2) void changePage('before');
    if (direction > 0 && hasNewer && viewport.scrollHeight - viewport.scrollTop - viewport.clientHeight <= 2) void changePage('after');
  }
  async function changePage(direction: 'before' | 'after') {
    if (!loadPage) return;
    const key = active;
    const bounds = viewport.getBoundingClientRect();
    const visible = [...body.querySelectorAll<HTMLElement>('[data-message-id]')].filter(node => {
      const rect = node.getBoundingClientRect();
      return rect.bottom > bounds.top && rect.top < bounds.bottom;
    });
    const anchor = direction === 'before' ? visible[0] : visible.at(-1);
    const anchorId = anchor?.dataset.messageId, anchorTop = anchor?.getBoundingClientRect().top;
    loading = true; restoring = true;
    try {
      if (await loadPage(direction)) {
        await tick();
        if (active === key && viewport) {
          // Protocol-7 windows overlap. Keep the retained visible message stationary.
          const retained = [...body.querySelectorAll<HTMLElement>('[data-message-id]')].find(node => node.dataset.messageId === anchorId);
          if (retained && anchorTop !== undefined) viewport.scrollTop += retained.getBoundingClientRect().top - anchorTop;
          else viewport.scrollTop = direction === 'before' ? Math.max(0, viewport.scrollHeight - viewport.clientHeight - 1) : 1;
          lastTop = viewport.scrollTop;
          following = false;
          positions.set(active, { top: lastTop, following });
        }
      }
    } finally { loading = false; restoring = false; }
  }
  function keydown(event: KeyboardEvent) {
    if ((event.target as HTMLElement).closest('input, textarea, select, [contenteditable="true"]')) return;
    const direction = ['PageUp', 'ArrowUp', 'Home'].includes(event.key) ? -1 : ['PageDown', 'ArrowDown', 'End'].includes(event.key) ? 1 : 0;
    boundary(direction);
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
        lastTop = viewport.scrollTop;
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

<!-- svelte-ignore a11y_no_noninteractive_tabindex, a11y_no_noninteractive_element_interactions (This labelled, focusable scroll region extends native wheel and keyboard scrolling across history windows.) -->
<div class="reading-pane" bind:this={viewport} role="region" aria-label={label} aria-busy={loading} tabindex="0"
  onscroll={() => remember(true)} onwheel={event => boundary(event.deltaY)} onkeydown={keydown}>
  <div class="reading-body" bind:this={body}>{@render children()}</div>
  {#if loading}<span class="history-loading" role="status">Loading history…</span>{/if}
</div>
