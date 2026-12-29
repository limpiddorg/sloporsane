<script lang="ts">
  import { onMount, tick, untrack, type Snippet } from 'svelte';
  import type { ReadingPosition } from './reading-positions';
  import Button from './Button.svelte';
  let { viewKey, positions, label = 'Conversation history', followLatest = true,
    hasOlder = false, hasNewer = false, loadPage, children, showJump = false, outgoingId }: {
    viewKey: string; positions: Map<string, ReadingPosition>; label?: string; followLatest?: boolean; children: Snippet;
    hasOlder?: boolean; hasNewer?: boolean; loadPage?: (direction: 'before' | 'after') => Promise<boolean>;
    showJump?: boolean; outgoingId?: string;
  } = $props();
  let viewport: HTMLDivElement;
  let body: HTMLDivElement;
  let active = '';
  let restoring = false;
  let following = $state(true);
  let loading = $state(false);
  let lastTop = 0;

  // Expanding a long plan should leave its heading in view, not jump to its end.
  export function pauseFollowing() {
    following = false;
  }

  export function jumpToLatest() {
    if (!viewport || !active) return;
    following = followLatest;
    viewport.scrollTop = viewport.scrollHeight;
    lastTop = viewport.scrollTop;
    positions.set(active, { top: lastTop, following });
  }

  function remember(fromScroll = false) {
    // Teardown can run after removal; an empty detached viewport is not "at bottom".
    if (!viewport?.isConnected || !viewport.clientHeight || !active || restoring) return;
    const direction = viewport.scrollTop < lastTop ? -1 : viewport.scrollTop > lastTop ? 1 : 0;
    // A queued programmatic scroll can arrive after the next response has grown.
    if (fromScroll && !direction) return;
    lastTop = viewport.scrollTop;
    // Even a small upward gesture pauses live updates. Allow fractional pixels on return.
    const gap = viewport.scrollHeight - lastTop - viewport.clientHeight;
    following = followLatest && (gap <= 0 || (direction > 0 && gap <= 1));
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
    const anchorId = anchor?.dataset.messageId, textPart = anchor?.dataset.textPart, anchorTop = anchor?.getBoundingClientRect().top;
    loading = true; restoring = true;
    try {
      if (await loadPage(direction)) {
        await tick();
        if (active === key && viewport) {
          // Protocol-7 windows overlap. Keep the retained visible message stationary.
          const retained = [...body.querySelectorAll<HTMLElement>('[data-message-id]')].find(node =>
            node.dataset.messageId === anchorId && node.dataset.textPart === textPart);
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
  // Only a new local send overrides a paused reading position, not its acknowledgement.
  $effect(() => {
    if (outgoingId) untrack(jumpToLatest);
  });
  onMount(() => {
    const observer = new ResizeObserver(() => {
      if (!restoring && following && viewport.clientHeight) jumpToLatest();
    });
    observer.observe(body);
    observer.observe(viewport);
    return () => { remember(); observer.disconnect(); };
  });
</script>

<!-- While following, let the resize observer pin the tail. Browser anchoring on a focused
     Activity can otherwise look like a manual scroll when a message moves the wait lines. -->
<!-- svelte-ignore a11y_no_noninteractive_tabindex, a11y_no_noninteractive_element_interactions (This labelled, focusable scroll region extends native wheel and keyboard scrolling across history windows.) -->
<div class="reading-pane" bind:this={viewport} role="region" aria-label={label} aria-busy={loading} tabindex="0"
  style:overflow-anchor={following ? 'none' : undefined}
  onscroll={() => remember(true)} onwheel={event => boundary(event.deltaY)} onkeydown={keydown}>
  <div class="reading-body" bind:this={body}>{@render children()}</div>
  {#if showJump && !following && followLatest}<div class="reading-jump"><Button onclick={jumpToLatest}>Jump to latest</Button></div>{/if}
  {#if loading}<span class="history-loading" role="status">Loading history…</span>{/if}
</div>
<style>
  .reading-jump { position: sticky; bottom: var(--space-3); height: 0; display: flex; justify-content: flex-end; overflow-anchor: none; z-index: var(--z-sticky); }
  .reading-jump :global(button) { transform: translateY(-100%); box-shadow: var(--shadow-sm); }
</style>
