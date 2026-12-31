<script lang="ts">
  import { untrack } from 'svelte';
  import { MessageCircle, Sailboat, Search } from '@lucide/svelte';
  import Button from '../Button.svelte';
  import FlowSignals from '../flows/FlowSignals.svelte';
  import Icon from '../ui/Icon.svelte';
  import Select from '../ui/Select.svelte';
  import NavigatorAction, { type Action } from './NavigatorAction.svelte';
  import NavigatorLogbook from './NavigatorLogbook.svelte';
  import NavigatorSettings from './NavigatorSettings.svelte';
  import ExchangeView from './ExchangeView.svelte';
  import RevisionHistory from './RevisionHistory.svelte';
  import { dateLabel, updatedLabel, voyageRunning, voyageTitle, type Navigator, type PanelProps, type Voyage } from './types';

  let { navigator, state: catalog, section, busy, canChooseSession, error, unreadVoyages, waitingVoyages,
    logbookContext, oncommand, onselect, onvoyage, onsession, onopenflow, onback, running }: PanelProps & { navigator: Navigator; running: number } = $props();
  let action = $state.raw<Action>();
  let search = $state(false), query = $state('');
  let memoryScope = $state(untrack(() => section === 'memory' ? logbookContext ?? '' : ''));
  let shared = $state.raw<{ sessionId: string; peerSessionId: string }>();
  const voyages = $derived(navigator.voyages.filter(v => !search || voyageTitle(v).toLowerCase().includes(query.trim().toLowerCase())));
  const scopes = $derived([{ value: '', label: 'All voyages' }, ...navigator.voyages.map(v => ({ value: v.sessionId, label: voyageTitle(v) }))]);
  const memory = $derived(memoryScope ? navigator.voyages.find(v => v.sessionId === memoryScope) : navigator);
  const exchanges = $derived(navigator.voyages.flatMap(voyage => voyage.exchanges.map(exchange => ({ voyage, exchange,
    peer: catalog.navigators.find(item => item.id === exchange.navigatorId) }))));
  const detail = $derived(exchanges.find(item => item.voyage.sessionId === shared?.sessionId && item.exchange.sessionId === shared?.peerSessionId));
  const sessions = $derived(new Map((navigator.sessions ?? []).map(session => [session.sessionId, session])));
  const origins = $derived(new Map((navigator.logbook ?? []).filter(entry => entry.voyageId && entry.action === 'Created voyage')
    .map(entry => [entry.voyageId, entry.sessionId])));

  function origin(voyage: Voyage) {
    const id = origins.get(voyage.sessionId) ?? (voyage.source === 'Session' && voyage.sessionIds?.length === 1 ? voyage.sessionIds[0] : '');
    return sessions.get(id);
  }
</script>

{#if section === 'history'}
  <RevisionHistory {navigator} {onvoyage} {onsession} />
{:else if section === 'triggers'}
  <h1>Triggers</h1>
  <p>No triggers yet.</p>
{:else if section === 'logbook'}
  <NavigatorLogbook {navigator} {onvoyage} {onsession} {onselect} {oncommand} {busy} {canChooseSession} {logbookContext} />
{:else if section === 'memory'}
  <div class="row"><h1>Memory</h1>
    {#if !navigator.deleted}
      <Button variant="primary" disabled={!memory || busy} onclick={() => action = { type: 'note', sessionId: memoryScope || undefined }}><Icon name="plus" /> Add note</Button>
    {/if}
  </div>
  <p>Keep notes for {navigator.name} or a single voyage. Each conversation’s Memory setting controls the Navigator’s access.</p>
  <div class="list">
    <Select label="Memory scope" options={scopes} bind:value={memoryScope} />
    {#each memory?.memories ?? [] as note (note.id)}
      <div class="row note">
        <span class="plain-message">{note.text}</span>
        {#if !navigator.deleted}
          <button type="button" class="icon-control" aria-label="Edit note" disabled={busy} onclick={() => action = { type: 'note', sessionId: memoryScope || undefined, note }}><Icon name="pencil" /></button>
          <button type="button" class="icon-control trash" aria-label="Delete note" disabled={busy} onclick={() => action = { type: 'delete', sessionId: memoryScope || undefined, note }}><Icon name="trash" /></button>
        {/if}
      </div>
    {:else}<p>{memory ? 'No notes yet.' : 'Voyage unavailable.'}</p>{/each}
  </div>
{:else if section === 'conavigators' && detail}
  <Button onclick={() => shared = undefined}><Icon name="chevronLeft" /> Back to Co-Navigators</Button>
  <div class="list">
    <ExchangeView {navigator} {...detail} {onvoyage}
      onshare={() => action = { type: 'share', peerId: detail!.exchange.navigatorId, sessionId: detail!.voyage.sessionId }} />
  </div>
{:else if section === 'conavigators' || section === 'flows'}
  <NavigatorSettings {navigator} state={catalog} {section} {busy} {oncommand} {onselect} {onopenflow} {onback} />
  {#if section === 'conavigators'}
    <div class="row shared">
      <h2>Shared sessions</h2>
      {#if !navigator.deleted && navigator.voyages.length && catalog.navigators.some(peer => !peer.deleted && navigator.conavigatorIds.includes(peer.id))}
        <Button disabled={busy} onclick={() => action = { type: 'share' }}><Icon name="link" /> Share message</Button>
      {/if}
    </div>
    {#each exchanges as { voyage, exchange, peer }}
      <button type="button" class="row entry" onclick={() => shared = { sessionId: voyage.sessionId, peerSessionId: exchange.sessionId }}>
        <Icon name="link" /><strong>{peer?.name ?? exchange.navigatorId}</strong> {voyageTitle(voyage)} <Icon name="chevronRight" />
      </button>
    {:else}<p>No shared messages yet.</p>{/each}
  {/if}
{:else}
  <div class="mission secondary">
    <span>{navigator.prompt}</span>
    <Button variant="ghost" onclick={() => onselect(navigator.id, 'memory')}>View memory <Icon name="chevronRight" size="sm" /></Button>
  </div>
  <div class="activity-heading">
    <h2 class="type-subsection"><FlowSignals running={running > 0} />Voyages
      <span class="sub">{voyages.length}{#if voyages.length !== navigator.voyages.length} of {navigator.voyages.length}{/if}</span>
    </h2>
    <span class="sub" role="status">{running} running</span>
    {#if search}<input type="search" aria-label="Search voyages" placeholder="Search voyages" bind:value={query} />{/if}
    <button class="icon-control" type="button" aria-label={search ? 'Close search' : 'Search voyages'} onclick={() => search = !search}>
      {#if search}<Icon name="close" />{:else}<Search size={16} />{/if}
    </button>
  </div>
  <div class="grid heading secondary"><span>Voyage</span><span>Origin</span><span>Status</span><span>Launched</span></div>
  {#each voyages as voyage (voyage.sessionId)}
    {@const working = voyageRunning(voyage, waitingVoyages)}
    {@const pending = waitingVoyages.has(voyage.sessionId)}
    {@const unread = unreadVoyages.has(voyage.sessionId)}
    {@const status = pending ? 'waiting' : working ? 'running' : voyage.status || 'completed'}
    {@const session = origin(voyage)}
    <div class="activity-row">
      <Button class="grid" variant="ghost" disabled={!canChooseSession} title={voyage.objective} onclick={() => onvoyage(navigator.id, voyage.sessionId)}>
        <span class="line">
          <span class="icon-slot">
            {#if working || pending || unread}<FlowSignals running={working} {pending} {unread} />{:else}<Sailboat size={16} />{/if}
          </span>
          <span class:unread>{voyageTitle(voyage)}</span>
        </span>
        <span class="line sub">
          {#if session || voyage.source === 'You'}<MessageCircle size={15} />{:else}<Icon name="link" />{/if}
          {session ? voyageTitle(session) : voyage.source}
        </span>
        <span class="flow-status" data-status={status === 'completed' ? 'success' : status === 'failed' ? 'failure' : status}>
          {pending ? 'Waiting for you' : status.charAt(0).toUpperCase() + status.slice(1)}
        </span>
        {#if voyage.launchedAt != null}
          <time class="sub" title={dateLabel(voyage.launchedAt)}>{updatedLabel(voyage.launchedAt)}</time>
        {:else}<span class="sub">–</span>{/if}
        <Icon name="chevronRight" size="sm" />
      </Button>
    </div>
  {:else}<p class="sub">{navigator.voyages.length ? 'No matching voyages.' : 'No voyages yet.'}</p>{/each}
{/if}

{#if action && !navigator.deleted}
  <NavigatorAction {action} {navigator} state={catalog} {busy} {error} {oncommand} onclose={() => action = undefined} />
{/if}

<style>
  .mission { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-3); font-size: var(--text-body); }
  .mission span { display: -webkit-box; line-clamp: 3; -webkit-line-clamp: 3; -webkit-box-orient: vertical; overflow: hidden; }
  .mission :global(button) { color: var(--color-info); }
  .heading span:first-child { padding-left: calc(32px + var(--space-3)); }
  .icon-slot { display: grid; place-content: center; min-width: 32px; flex: none; color: var(--color-text-secondary); }
  .unread { font-weight: var(--font-weight-semibold); }
  .activity-heading input { min-width: 0; max-width: 55%; }
  p { margin-top: var(--space-4); color: var(--color-text-secondary); font-size: var(--text-conversation); }
  .row { display: flex; align-items: center; gap: var(--space-4); flex-wrap: wrap; }
  .row h1, .row h2, .note span, .row.entry strong { flex: 1; }
  .shared { margin-top: var(--space-10); }
  .shared h2 { font-size: var(--text-prose-title); }
  .list { margin-block: var(--space-8) var(--space-7); }
  .entry, .note { border: 0; border-bottom: 1px solid var(--border-default); padding-block: var(--space-6); }
  .entry { text-align: left; width: 100%; background: transparent; color: var(--color-text-secondary); cursor: pointer; padding-inline: 0; }
  .entry:hover:not(:disabled) { background: var(--color-hover); }
  strong { font-weight: var(--font-weight-medium); color: var(--color-text-primary); font-size: var(--text-conversation); }
  @container workspace (max-width: 735px) {
    .flow-status { grid-column: 2; grid-row: 1; }
    .line.sub { padding-left: calc(32px + var(--space-2)); }
  }
  @container (max-width: 680px) {
    .entry { padding-block: var(--space-5); font-size: var(--text-control); }
  }
</style>
