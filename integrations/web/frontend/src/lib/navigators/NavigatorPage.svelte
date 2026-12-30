<script lang="ts">
  import { untrack } from 'svelte';
  import { MessageCircle, Search } from '@lucide/svelte';
  import Button from '../Button.svelte';
  import FlowSignals from '../flows/FlowSignals.svelte';
  import Icon from '../ui/Icon.svelte';
  import Select from '../ui/Select.svelte';
  import NavigatorAction, { type Action } from './NavigatorAction.svelte';
  import NavigatorLogbook from './NavigatorLogbook.svelte';
  import NavigatorSettings from './NavigatorSettings.svelte';
  import ExchangeView from './ExchangeView.svelte';
  import RevisionHistory from './RevisionHistory.svelte';
  import VoyageRoute from './VoyageRoute.svelte';
  import { dateLabel, updatedLabel, voyageTitle, type Navigator, type PanelProps, type Voyage } from './types';

  let { navigator, state: catalog, section, busy, canChooseSession, error, unreadVoyages, waitingVoyages,
    logbookContext, oncommand, onselect, onedit, onvoyage, onsession, onopenflow, onback }: PanelProps & { navigator: Navigator } = $props();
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
  function select(section: string) { onselect(navigator.id, section); }
</script>

{#snippet link(label: string, destination: string)}
  <button type="button" class="link" onclick={() => select(destination)}>{label} <Icon name="chevronRight" size="sm" /></button>
{/snippet}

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
  <div class="hero">
    <div>
      <div class="controls"><h1>{navigator.name}</h1>
        {#if !navigator.deleted}
          <button type="button" class="icon-control" aria-label="Edit Navigator" title="Edit Navigator" disabled={busy} onclick={() => onedit(navigator)}><Icon name="pencil" /></button>
        {/if}
      </div>
      <p class="prompt">{navigator.prompt}</p>
      <div class="controls meta">Navigator / {navigator.id} {@render link('View memory', 'memory')}</div>
    </div>
    <VoyageRoute />
  </div>
  <div class="row voyages">
    <h2>Voyages</h2>
    {#if search}<input type="search" aria-label="Search voyages" placeholder="Search voyages" bind:value={query} />{/if}
    <button class="icon-control" type="button" aria-label={search ? 'Close search' : 'Search voyages'} onclick={() => search = !search}>
      {#if search}<Icon name="close" />{:else}<Search size={16} />{/if}
    </button>
    {#if !navigator.deleted}
      <Button variant="primary" disabled={!canChooseSession} onclick={() => onvoyage(navigator.id)}><Icon name="plus" /> New voyage</Button>
    {/if}
  </div>
  <div class="list">
    <div class="grid labels"><span>Voyage</span><span>Origin</span><span>Status</span><span>Updated</span></div>
    {#each voyages as voyage (voyage.sessionId)}
      {@const status = voyage.running || voyage.navigationRunning ? 'running' : voyage.status || 'completed'}
      {@const pending = waitingVoyages.has(voyage.sessionId)}
      {@const unread = unreadVoyages.has(voyage.sessionId)}
      {@const session = origin(voyage)}
      <button type="button" class="grid entry" disabled={!canChooseSession} title={voyage.objective} onclick={() => onvoyage(navigator.id, voyage.sessionId)}>
        <strong class="voyage-name" class:unread>
          <span>{voyageTitle(voyage)}</span>
          <FlowSignals {unread} {pending} />
        </strong>
        <span class="event">
          {#if session || voyage.source === 'You'}<MessageCircle size={16} />{:else}<Icon name="link" />{/if}
          {session ? voyageTitle(session) : voyage.source}
        </span>
        <span class:accent={status === 'running'} class:awaiting={pending} class:failed={!pending && status === 'failed'}>
          {pending ? 'Waiting for you' : status.charAt(0).toUpperCase() + status.slice(1)}
        </span>
        <span title={dateLabel(voyage.updatedAt)}>{updatedLabel(voyage.updatedAt)}</span><Icon name="chevronRight" />
      </button>
    {:else}<p>{navigator.voyages.length ? 'No matching voyages.' : 'No voyages yet.'}</p>{/each}
  </div>
{/if}

{#if action && !navigator.deleted}
  <NavigatorAction {action} {navigator} state={catalog} {busy} {error} {oncommand} onclose={() => action = undefined} />
{/if}

<style>
  .row, .hero, .event, .link { display: flex; align-items: center; gap: var(--space-4); }
  .hero { justify-content: space-between; }
  .hero h1 { font-size: var(--leading-page); }
  .hero > div { min-width: 0; }
  .prompt { display: -webkit-box; line-clamp: 3; -webkit-line-clamp: 3; -webkit-box-orient: vertical; overflow: hidden; }
  p, .meta { margin-top: var(--space-4); color: var(--color-text-secondary); }
  p { font-size: var(--text-conversation); }
  .meta { font-size: var(--text-control); gap: var(--space-6); }
  .link { background: transparent; padding: 0; border: 0; gap: var(--space-2); font-size: var(--text-body); min-height: var(--control-height); }
  .link:hover { text-decoration: underline; }
  .link, .accent { color: var(--color-info); }
  .awaiting { color: var(--color-attention); }
  .failed { color: var(--color-failure); }
  .row { flex-wrap: wrap; }
  .row h1, .row h2, .note span, .row.entry strong { flex: 1; }
  .voyages, .shared { margin-top: var(--space-10); }
  h2 { font-size: var(--text-prose-title); }
  .list { margin-block: var(--space-8) var(--space-7); }
  .grid { display: grid; align-items: center; grid-template-columns: minmax(0, 1fr) 23% 18% 10% var(--icon-md); gap: var(--space-4); }
  .labels { font-size: var(--text-control); color: var(--color-text-secondary); border-bottom: 1px solid var(--border-default); padding-bottom: var(--space-4); }
  .entry, .note { border: 0; border-bottom: 1px solid var(--border-default); padding-block: var(--space-6); }
  .entry { text-align: left; width: 100%; background: transparent; color: var(--color-text-secondary); cursor: pointer; padding-inline: 0; }
  .entry:hover:not(:disabled) { background: var(--color-hover); }
  strong { font-weight: var(--font-weight-medium); color: var(--color-text-primary); font-size: var(--text-conversation); }
  .voyage-name { display: flex; align-items: center; justify-content: space-between; gap: var(--space-2); }
  .voyage-name.unread { font-weight: var(--font-weight-semibold); }
  .event :global(svg) { flex-shrink: 0; }
  @container (max-width: 680px) {
    .grid { grid-template-columns: minmax(0, 1fr) auto; gap: var(--space-3); }
    .grid.labels, .entry > :global(.ds-icon:last-child) { display: none; }
    .entry { padding-block: var(--space-5); font-size: var(--text-control); }
    input { min-width: 0; max-width: 55%; }
  }
</style>
