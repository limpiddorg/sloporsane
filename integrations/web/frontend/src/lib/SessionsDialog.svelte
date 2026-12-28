<script lang="ts">
  import { onMount, tick, type Snippet } from 'svelte';
  import type { Payload } from './daemon';
  import { searchSessions } from './session-search';
  import Icon from './ui/Icon.svelte';
  import { modal } from './ui/overlays';

  let { sessions, pins, tags, sessionRow, actions, filters, selection, onclose }: {
    sessions: Payload[]; pins: ReadonlySet<string>; tags: string[];
    sessionRow: Snippet<[Payload, boolean, boolean]>; actions: Snippet; filters: Snippet; selection: Snippet;
    onclose: () => void;
  } = $props();
  let dialog: HTMLDialogElement;
  let search: HTMLInputElement;
  let viewport: HTMLDivElement;
  let query = $state('');
  const results = $derived(searchSessions(sessions, query, pins));
  let top = $state(0), height = $state(0), stride = $state(32);
  const pinnedSize = $derived(results.pinned.length ? results.pinned.length + 1 : 0);

  onMount(() => {
    dialog.showModal();
    search.focus();
  });
  $effect(() => {
    // Reset only for an intentional search change, not a live catalog refresh.
    query; tags;
    viewport.scrollTop = 0;
    top = 0;
  });
  export function close() { dialog.close(); }
  export async function focusPin(id: string) {
    const pinned = pins.has(id);
    const index = (pinned ? results.pinned : results.conversations).findIndex(item => item.id === id);
    if (index < 0) return search.focus();
    const y = (index + 1 + (pinned ? 0 : pinnedSize)) * stride;
    if (y < top || y + stride > top + height) {
      viewport.scrollTop = y - stride;
      top = viewport.scrollTop;
      await tick();
    }
    document.getElementById(`all-session-pin-${id}`)?.focus();
  }
</script>

<dialog bind:this={dialog} use:modal class="ds-modal sessions-dialog" aria-labelledby="all-sessions-title" {onclose}
  onpointerdown={event => {
    if (event.target !== dialog) return;
    const box = dialog.getBoundingClientRect();
    if (event.clientX < box.left || event.clientX > box.right || event.clientY < box.top || event.clientY > box.bottom) {
      event.preventDefault(); // Keep the focus restored by the dialog.
      close();
    }
  }}>
  <header>
    <h2 id="all-sessions-title">All sessions</h2>
    <button class="icon-control" type="button" aria-label="Close sessions" onclick={close}><Icon name="close" /></button>
  </header>
  <div class="session-filters">
    <input bind:this={search} class="session-search" type="search" aria-label="Search sessions" placeholder="Search sessions" bind:value={query}
      onkeydown={event => {
        // A search field would otherwise consume Escape to clear its value.
        if (event.key === 'Escape' && !event.isComposing) { event.preventDefault(); close(); }
      }} />
    {@render actions()}
  </div>
  {@render filters()}
  {@render selection()}
  <!-- Headers and single-line rows share one measured stride, including on touch screens.
       Keep a buffer on either side for continuous scrolling and keyboard focus. -->
  {#snippet group(rows: Payload[], pinned: boolean, offset: number)}
    {@const title = pinned ? 'Pinned sessions' : 'Sessions'}
    {@const start = Math.min(rows.length, Math.max(0, Math.floor(top / stride) - offset - 8))}
    {@const end = Math.max(0, Math.min(rows.length, Math.ceil((top + height) / stride) - offset + 8))}
    <h3 class="recents-heading" bind:clientHeight={stride}>{title}</h3>
    <nav class={pinned ? 'pinned-sessions' : 'recent-sessions'} aria-label={title}
      style:padding-top="{start * stride}px" style:padding-bottom="{(rows.length - end) * stride}px">
      {#each rows.slice(start, end) as session (session.id)}
        {@render sessionRow(session, pinned, true)}
      {/each}
    </nav>
  {/snippet}
  <div class="sessions-scroll" bind:this={viewport} bind:clientHeight={height} onscroll={() => top = viewport.scrollTop}>
    {#if results.pinned.length}{@render group(results.pinned, true, 1)}{/if}
    {#if results.conversations.length}{@render group(results.conversations, false, pinnedSize + 1)}{/if}
    {#if !results.pinned.length && !results.conversations.length}
      <p class="session-search-empty secondary" role="status">{query.trim() || tags.length ? 'No matching sessions' : 'No saved sessions'}</p>
    {/if}
  </div>
</dialog>

<style>
  .sessions-dialog { width: min(35rem, calc(100vw - 2 * var(--viewport-gutter))); height: min(31rem, calc(100dvh - 2 * var(--viewport-gutter))); }
  .sessions-dialog[open] { display: flex; flex-direction: column; }
  header { display: flex; align-items: center; justify-content: space-between; }
  .session-search { min-height: var(--control-height); background: var(--color-background); outline-offset: calc(-1 * var(--focus-ring-width)); }
  .sessions-scroll { overflow: auto; overscroll-behavior: contain; overflow-anchor: none; flex: 1; min-height: var(--menu-item-height); }
  .recents-heading { display: flex; align-items: center; padding-block: 0; height: var(--menu-item-height); }
  .sessions-scroll :global(.recent-session-row) { height: var(--menu-item-height); margin: 0; }
</style>
