<script lang="ts">
  import { MessageCircle, Search } from '@lucide/svelte';
  import Button from '../Button.svelte';
  import FlowSignals from '../flows/FlowSignals.svelte';
  import { searchSessions } from '../session-search';
  import Icon from '../ui/Icon.svelte';
  import NavigatorDialog from './NavigatorDialog.svelte';
  import { dateLabel, updatedLabel, voyageTitle, type Navigator, type PanelProps } from './types';

  let { navigator, onsession, onclose, unreadVoyages, waitingVoyages, canChooseSession }:
    Pick<PanelProps, 'onsession' | 'unreadVoyages' | 'waitingVoyages' | 'canChooseSession'> & {
      navigator: Navigator; onclose: () => void;
    } = $props();
  let query = $state('');
  const results = $derived(searchSessions(navigator.sessions ?? [], query));

  function lastActivity(at: number) {
    const minutes = Math.floor((Date.now() - at) / 60_000);
    return minutes <= 0 ? 'Now' : minutes < 60 ? `${minutes} min ago` : updatedLabel(at);
  }

  function choose(id?: string) {
    if (!canChooseSession) return;
    const owner = navigator.id;
    onclose();
    onsession(owner, id);
  }
</script>

<NavigatorDialog title="Sessions / {navigator.name}" {onclose}>
  <div class="filters">
    <label>
      <Search size={16} aria-hidden="true" />
      <input type="search" aria-label="Search sessions" placeholder="Search sessions" bind:value={query}
        onkeydown={event => {
          if (event.key === 'Escape' && !event.isComposing) { event.preventDefault(); event.currentTarget.closest('dialog')?.close(); }
        }} />
    </label>
    {#if !navigator.deleted}
      <Button variant="primary" disabled={!canChooseSession} onclick={() => choose()}><Icon name="plus" /> New</Button>
    {/if}
  </div>
  <div class="results">
    {#each results as session (session.sessionId)}
      {@const unread = unreadVoyages.has(session.sessionId)}
      {@const pending = waitingVoyages.has(session.sessionId)}
      <button type="button" class="recent-session" disabled={!canChooseSession} onclick={() => choose(session.sessionId)}>
        <span class="signal">
          {#if unread || pending}<FlowSignals {unread} {pending} />{:else}<MessageCircle size={16} aria-hidden="true" />{/if}
        </span>
        <span class="recent-session-title" title={voyageTitle(session)}>{voyageTitle(session)}</span>
        <span class="time" title={dateLabel(session.updatedAt)}>{lastActivity(session.updatedAt)}</span>
      </button>
    {:else}
      <p role="status">{query.trim() ? 'No matching sessions.' : 'No sessions yet.'}</p>
    {/each}
  </div>
</NavigatorDialog>

<style>
  .filters, label, .signal { display: flex; align-items: center; gap: var(--space-4); }
  label { flex: 1; position: relative; min-width: 0; }
  label :global(svg) { position: absolute; left: var(--space-4); color: var(--color-text-secondary); }
  input[type='search'] { width: 100%; padding-left: calc(var(--space-6) + var(--icon-md)); background: var(--color-background); }
  .results { height: 14rem; min-height: var(--menu-item-height); overflow: auto; overscroll-behavior: contain; }
  .results .recent-session { min-height: calc(var(--space-10) + var(--space-2)); font-size: var(--text-subsection); gap: var(--space-3); }
  .signal { min-width: var(--icon-xl); justify-content: center; }
  .signal, .time, p { color: var(--color-text-secondary); }
  .time { font-size: var(--text-control); }
</style>
