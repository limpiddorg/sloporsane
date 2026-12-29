<script lang="ts">
  import { CodeXml, MessageCircle, Radio, Search } from '@lucide/svelte';
  import Button from '../Button.svelte';
  import FlowSignals from '../flows/FlowSignals.svelte';
  import Icon from '../ui/Icon.svelte';
  import Select from '../ui/Select.svelte';
  import NavigatorAction, { type Action } from './NavigatorAction.svelte';
  import NavigatorSettings from './NavigatorSettings.svelte';
  import ExchangeView from './ExchangeView.svelte';
  import RevisionHistory from './RevisionHistory.svelte';
  import VoyageRoute from './VoyageRoute.svelte';
  import { dateLabel, listenerEvent, voyageTitle, type Navigator, type PanelProps } from './types';

  let { navigator, state: catalog, section, busy, canChooseSession, error, unreadVoyages, waitingVoyages,
    oncommand, onselect, onvoyage, onopenflow, onback }: PanelProps & { navigator: Navigator } = $props();
  let action = $state.raw<Action>();
  let search = $state(false), query = $state('');
  let memoryScope = $state('');
  let shared = $state.raw<{ sessionId: string; peerSessionId: string }>();
  const voyages = $derived(navigator.voyages.filter(v => !search || voyageTitle(v).toLowerCase().includes(query.trim().toLowerCase())));
  const scopes = $derived([{ value: '', label: 'All voyages' }, ...navigator.voyages.map(v => ({ value: v.sessionId, label: voyageTitle(v) }))]);
  const memory = $derived(memoryScope ? navigator.voyages.find(v => v.sessionId === memoryScope) : navigator);
  const exchanges = $derived(navigator.voyages.flatMap(voyage => voyage.exchanges.map(exchange => ({ voyage, exchange,
    peer: catalog.navigators.find(item => item.id === exchange.navigatorId) }))));
  const detail = $derived(exchanges.find(item => item.voyage.sessionId === shared?.sessionId && item.exchange.sessionId === shared?.peerSessionId));
  const names = $derived(new Map(catalog.navigators.flatMap(item => item.voyages.map(v => [v.sessionId, voyageTitle(v)] as const))));
  function select(section: string) { onselect(navigator.id, section); }
</script>

{#snippet link(label: string, destination: string)}
  <button type="button" class="link" onclick={() => select(destination)}>{label} <Icon name="chevronRight" size="sm" /></button>
{/snippet}

{#if section === 'history'}
  <RevisionHistory {navigator} {onvoyage} />
{:else if section === 'listeners'}
  <div class="row"><h1>Listeners</h1>
    <Button variant="primary" disabled={busy} onclick={() => action = { type: 'listen' }}><Icon name="plus" /> Add listener</Button>
  </div>
  <p>{navigator.name} listens for these events across all its voyages.</p>
  <div class="list">
    <div class="grid labels listener"><span>When</span><span>Action</span><span>Added by</span><span>Status</span></div>
    {#each navigator.listeners as listener (listener.id)}
      <details>
        <summary class="grid listener">
          <span class="event">
            {#if listener.kind === 'interval'}<Icon name="clock" size="lg" />
            {:else if listener.kind === 'webhook'}<CodeXml size={20} />{:else}<Radio size={20} />{/if}
            <span><strong>{listener.name}</strong>{listenerEvent(listener)}
              {#if listener.sourceSessionId} · {names.get(listener.sourceSessionId) || listener.sourceSessionId}{/if}</span>
          </span>
          <span>{listener.targetSessionId ? 'Resume voyage' : 'New voyage'}
            {#if listener.targetSessionId}<small>{names.get(listener.targetSessionId) || listener.targetSessionId}</small>{/if}</span>
          <span>{listener.addedBy}</span><span class="accent">Active</span><Icon name="chevronRight" />
        </summary>
        <div class="expanded">
          <p class="plain-message">{listener.text}</p>
          <p>Listener / {listener.id}</p>
          <div class="controls">
            {#if listener.kind === 'webhook'}<Button disabled={busy} onclick={() => action = { type: 'trigger', listener }}>Trigger webhook</Button>{/if}
            <button type="button" class="icon-control trash" aria-label="Remove {listener.name}" disabled={busy} onclick={() => action = { type: 'unlisten', listener }}><Icon name="trash" /></button>
          </div>
        </div>
      </details>
    {:else}<p>No listeners yet.</p>{/each}
  </div>
  {@render link('Review revision history', 'history')}
{:else if section === 'memory'}
  <div class="row"><h1>Memory</h1>
    <Button variant="primary" disabled={!memory || busy} onclick={() => action = { type: 'note', sessionId: memoryScope || undefined }}><Icon name="plus" /> Add note</Button>
  </div>
  <p>Keep notes for {navigator.name} or a single voyage.</p>
  <div class="list">
    <Select label="Memory scope" options={scopes} bind:value={memoryScope} />
    {#each memory?.memories ?? [] as note (note.id)}
      <div class="row note">
        <span class="plain-message">{note.text}</span>
        <button type="button" class="icon-control" aria-label="Edit note" disabled={busy} onclick={() => action = { type: 'note', sessionId: memoryScope || undefined, note }}><Icon name="pencil" /></button>
        <button type="button" class="icon-control trash" aria-label="Delete note" disabled={busy} onclick={() => action = { type: 'delete', sessionId: memoryScope || undefined, note }}><Icon name="trash" /></button>
      </div>
    {:else}<p>{memory ? 'No notes yet.' : 'Voyage unavailable.'}</p>{/each}
  </div>
{:else if section === 'conavigators' && detail}
  <Button onclick={() => shared = undefined}><Icon name="chevronLeft" /> Back to Conavigators</Button>
  <div class="list">
    <ExchangeView {navigator} {...detail} {onvoyage} onlisteners={() => select('listeners')}
      onshare={() => action = { type: 'share', peerId: detail!.exchange.navigatorId, sessionId: detail!.voyage.sessionId }} />
  </div>
{:else if section === 'conavigators' || section === 'flows'}
  <NavigatorSettings {navigator} state={catalog} {section} {busy} {oncommand} {onselect} {onopenflow} {onback} />
  {#if section === 'conavigators'}
    <div class="row shared">
      <h2>Shared sessions</h2>
      {#if navigator.voyages.length && navigator.conavigatorIds.length}
        <Button disabled={busy} onclick={() => action = { type: 'share' }}><Icon name="link" /> Share message</Button>
      {/if}
    </div>
    {#each exchanges as { voyage, exchange, peer }}
      <button type="button" class="row entry" onclick={() => shared = { sessionId: voyage.sessionId, peerSessionId: exchange.sessionId }}>
        <Icon name="link" /><strong>{peer?.name ?? exchange.navigatorId}</strong> {voyageTitle(voyage)} <Icon name="chevronRight" />
      </button>
    {:else}<p>Share a message from a voyage to start an exchange.</p>{/each}
  {/if}
{:else}
  <div class="hero">
    <div>
      <div class="controls"><h1>{navigator.name}</h1>
        <button type="button" class="icon-control" aria-label="Edit Navigator" title="Edit Navigator" onclick={() => select('edit')}><Icon name="pencil" /></button>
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
    <Button variant="primary" disabled={!canChooseSession} onclick={() => onvoyage(navigator.id)}><Icon name="plus" /> New voyage</Button>
  </div>
  <div class="list">
    <div class="grid labels"><span>Voyage</span><span>Started by</span><span>Status</span><span>Updated</span></div>
    {#each voyages as voyage (voyage.sessionId)}
      {@const running = voyage.running || voyage.navigationRunning}
      {@const unread = unreadVoyages.has(voyage.sessionId)}
      <button type="button" class="grid entry" disabled={!canChooseSession} onclick={() => onvoyage(navigator.id, voyage.sessionId)}>
        <strong class="voyage-name" class:unread>
          <span>{voyageTitle(voyage)}</span>
          <FlowSignals {unread} pending={waitingVoyages.has(voyage.sessionId)} />
        </strong>
        <span class="event">{#if voyage.source === 'You'}<MessageCircle size={16} />{:else}<Icon name="link" />{/if}{voyage.source}</span>
        <span class:accent={running} class:awaiting={!!voyage.navigationWaitingFor}>{voyage.navigationWaitingFor ? 'Waiting for you' : running ? 'Running' : 'Completed'}</span>
        <span>{dateLabel(voyage.updatedAt)}</span><Icon name="chevronRight" />
      </button>
    {:else}<p>{navigator.voyages.length ? 'No matching voyages.' : 'No voyages yet.'}</p>{/each}
  </div>
  {@render link(`${navigator.listeners.length} active listener${navigator.listeners.length === 1 ? '' : 's'}`, 'listeners')}
{/if}

{#if action}<NavigatorAction {action} {navigator} state={catalog} {busy} {error} {oncommand} onclose={() => action = undefined} />{/if}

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
  .meta .link { color: var(--color-text-secondary); }
  .row { flex-wrap: wrap; }
  .row h1, .row h2, .note span, .row.entry strong { flex: 1; }
  .voyages, .shared { margin-top: var(--space-10); }
  h2 { font-size: var(--text-prose-title); }
  .list { margin-block: var(--space-8) var(--space-7); }
  .grid { display: grid; align-items: center; grid-template-columns: minmax(0, 1fr) 21% 16% 15% auto; gap: var(--space-4); }
  .grid.listener { grid-template-columns: minmax(0, 1fr) 26% 17% 8% auto; }
  .labels { font-size: var(--text-control); color: var(--color-text-secondary); border-bottom: 1px solid var(--border-default); padding-bottom: var(--space-4); }
  .entry, details, .note { border: 0; border-bottom: 1px solid var(--border-default); }
  .entry, summary, .note { padding-block: var(--space-7); }
  .entry, summary { text-align: left; width: 100%; background: transparent; color: var(--color-text-secondary); cursor: pointer; padding-inline: 0; }
  .entry:hover:not(:disabled), summary:hover { background: var(--color-hover); }
  strong { font-weight: var(--font-weight-medium); color: var(--color-text-primary); font-size: var(--text-conversation); }
  .voyage-name { display: flex; align-items: center; justify-content: space-between; gap: var(--space-2); }
  .voyage-name.unread { font-weight: var(--font-weight-semibold); }
  summary strong, small { display: block; }
  summary strong { margin-bottom: var(--space-3); }
  summary { min-height: 110px; }
  summary::-webkit-details-marker { display: none; }
  details[open] summary > :global(.ds-icon) { transform: rotate(90deg); }
  .expanded { padding: 0 var(--space-5) var(--space-7); }
  .expanded .controls { margin-top: var(--space-4); }
  .event :global(svg) { flex-shrink: 0; }
  @container (max-width: 680px) {
    .grid, .grid.listener { grid-template-columns: minmax(0, 1fr) auto; gap: var(--space-3); }
    .grid.labels, .entry > :global(.ds-icon:last-child) { display: none; }
    .entry, summary { padding-block: var(--space-5); font-size: var(--text-control); }
    input { min-width: 0; max-width: 55%; }
  }
</style>
