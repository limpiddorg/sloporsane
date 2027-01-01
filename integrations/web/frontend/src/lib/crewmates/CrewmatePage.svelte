<script lang="ts">
  import { untrack } from 'svelte';
  import { MessageCircle, Sailboat, Search } from '@lucide/svelte';
  import Button from '../Button.svelte';
  import FlowSignals from '../flows/FlowSignals.svelte';
  import Icon from '../ui/Icon.svelte';
  import Select from '../ui/Select.svelte';
  import CrewmateAction, { type Action } from './CrewmateAction.svelte';
  import CrewmateLogbook from './CrewmateLogbook.svelte';
  import CrewmateSettings from './CrewmateSettings.svelte';
  import ExchangeView from './ExchangeView.svelte';
  import RevisionHistory from './RevisionHistory.svelte';
  import { dateLabel, updatedLabel, diveStatus, diveTitle, type Crewmate, type PanelProps, type Dive } from './types';

  let { crewmate, state: catalog, section, busy, canChooseSession, error, unreadDives, waitingDives,
    logbookContext, oncommand, onselect, ondive, onsession, onopenflow, onback, running }: PanelProps & { crewmate: Crewmate; running: number } = $props();
  let action = $state.raw<Action>();
  let search = $state(false), query = $state('');
  let memoryScope = $state(untrack(() => section === 'memory' ? logbookContext ?? '' : ''));
  let shared = $state.raw<{ sessionId: string; peerSessionId: string }>();
  const dives = $derived(crewmate.dives.filter(v => !search || diveTitle(v).toLowerCase().includes(query.trim().toLowerCase())));
  const scopes = $derived([{ value: '', label: 'All dives' }, ...crewmate.dives.map(v => ({ value: v.sessionId, label: diveTitle(v) }))]);
  const memory = $derived(memoryScope ? crewmate.dives.find(v => v.sessionId === memoryScope) : crewmate);
  const exchanges = $derived(crewmate.dives.flatMap(dive => dive.exchanges.map(exchange => ({ dive, exchange,
    peer: catalog.crewmates.find(item => item.id === exchange.crewmateId) }))));
  const detail = $derived(exchanges.find(item => item.dive.sessionId === shared?.sessionId && item.exchange.sessionId === shared?.peerSessionId));
  const sessions = $derived(new Map((crewmate.sessions ?? []).map(session => [session.sessionId, session])));
  const origins = $derived(new Map((crewmate.logbook ?? []).filter(entry => entry.diveId && entry.action === 'Created dive')
    .map(entry => [entry.diveId, entry.sessionId])));

  function origin(dive: Dive) {
    const id = origins.get(dive.sessionId) ?? (dive.source === 'Session' && dive.sessionIds?.length === 1 ? dive.sessionIds[0] : '');
    return sessions.get(id);
  }
</script>

{#if section === 'history'}
  <RevisionHistory {crewmate} {ondive} {onsession} />
{:else if section === 'triggers'}
  <h1>Triggers</h1>
  <p>No triggers yet.</p>
{:else if section === 'logbook'}
  <CrewmateLogbook {crewmate} {ondive} {onsession} {onselect} {oncommand} {busy} {canChooseSession} {logbookContext} />
{:else if section === 'memory'}
  <div class="row"><h1>Memory</h1>
    {#if !crewmate.deleted}
      <Button variant="primary" disabled={!memory || busy} onclick={() => action = { type: 'note', sessionId: memoryScope || undefined }}><Icon name="plus" /> Add note</Button>
    {/if}
  </div>
  <p>Keep notes for {crewmate.name} or a single dive. Each conversation’s Memory setting controls the Crewmate’s access.</p>
  <div class="list">
    <Select label="Memory scope" options={scopes} bind:value={memoryScope} />
    {#each memory?.memories ?? [] as note (note.id)}
      <div class="row note">
        <span class="plain-message">{note.text}</span>
        {#if !crewmate.deleted}
          <button type="button" class="icon-control" aria-label="Edit note" disabled={busy} onclick={() => action = { type: 'note', sessionId: memoryScope || undefined, note }}><Icon name="pencil" /></button>
          <button type="button" class="icon-control trash" aria-label="Delete note" disabled={busy} onclick={() => action = { type: 'delete', sessionId: memoryScope || undefined, note }}><Icon name="trash" /></button>
        {/if}
      </div>
    {:else}<p>{memory ? 'No notes yet.' : 'Dive unavailable.'}</p>{/each}
  </div>
{:else if section === 'cocrewmates' && detail}
  <Button onclick={() => shared = undefined}><Icon name="chevronLeft" /> Back to Co-Crewmates</Button>
  <div class="list">
    <ExchangeView {crewmate} {...detail} {ondive}
      onshare={() => action = { type: 'share', peerId: detail!.exchange.crewmateId, sessionId: detail!.dive.sessionId }} />
  </div>
{:else if section === 'cocrewmates' || section === 'flows'}
  <CrewmateSettings {crewmate} state={catalog} {section} {busy} {oncommand} {onselect} {onopenflow} {onback} />
  {#if section === 'cocrewmates'}
    <div class="row shared">
      <h2>Shared sessions</h2>
      {#if !crewmate.deleted && crewmate.dives.length && catalog.crewmates.some(peer => !peer.deleted && crewmate.cocrewmateIds.includes(peer.id))}
        <Button disabled={busy} onclick={() => action = { type: 'share' }}><Icon name="link" /> Share message</Button>
      {/if}
    </div>
    {#each exchanges as { dive, exchange, peer }}
      <button type="button" class="row entry" onclick={() => shared = { sessionId: dive.sessionId, peerSessionId: exchange.sessionId }}>
        <Icon name="link" /><strong>{peer?.name ?? exchange.crewmateId}</strong> {diveTitle(dive)} <Icon name="chevronRight" />
      </button>
    {:else}<p>No shared messages yet.</p>{/each}
  {/if}
{:else}
  <div class="mission secondary">
    <span>{crewmate.prompt}</span>
    <Button variant="ghost" onclick={() => onselect(crewmate.id, 'memory')}>View memory <Icon name="chevronRight" size="sm" /></Button>
  </div>
  <div class="activity-heading">
    <h2 class="type-subsection"><FlowSignals running={running > 0} />Dives
      <span class="sub">{dives.length}{#if dives.length !== crewmate.dives.length} of {crewmate.dives.length}{/if}</span>
    </h2>
    <span class="sub" role="status">{running} running</span>
    {#if search}<input type="search" aria-label="Search dives" placeholder="Search dives" bind:value={query} />{/if}
    <button class="icon-control" type="button" aria-label={search ? 'Close search' : 'Search dives'} onclick={() => search = !search}>
      {#if search}<Icon name="close" />{:else}<Search size={16} />{/if}
    </button>
  </div>
  <div class="grid heading secondary"><span>Dive</span><span>Origin</span><span>Status</span><span>Launched</span></div>
  {#each dives as dive (dive.sessionId)}
    {@const pending = waitingDives.has(dive.sessionId)}
    {@const unread = unreadDives.has(dive.sessionId)}
    {@const status = diveStatus(dive, pending)}
    {@const working = status === 'Running'}
    {@const session = origin(dive)}
    <div class="activity-row">
      <Button class="grid" variant="ghost" disabled={!canChooseSession} title={dive.objective} onclick={() => ondive(crewmate.id, dive.sessionId)}>
        <span class="line">
          <span class="icon-slot">
            {#if working || pending || unread}<FlowSignals running={working} {pending} {unread} />{:else}<Sailboat size={16} />{/if}
          </span>
          <span class:unread>{diveTitle(dive)}</span>
        </span>
        <span class="line sub">
          {#if session || dive.source === 'You'}<MessageCircle size={15} />{:else}<Icon name="link" />{/if}
          {session ? diveTitle(session) : dive.source}
        </span>
        <span class="flow-status" data-status={status === 'Completed' ? 'success' : working ? 'running' : 'waiting'}>{status}</span>
        {#if dive.launchedAt != null}
          <time class="sub" title={dateLabel(dive.launchedAt)}>{updatedLabel(dive.launchedAt)}</time>
        {:else}<span class="sub">–</span>{/if}
        <Icon name="chevronRight" size="sm" />
      </Button>
    </div>
  {:else}<p class="sub">{crewmate.dives.length ? 'No matching dives.' : 'No dives yet.'}</p>{/each}
{/if}

{#if action && !crewmate.deleted}
  <CrewmateAction {action} {crewmate} state={catalog} {busy} {error} {oncommand} onclose={() => action = undefined} />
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
