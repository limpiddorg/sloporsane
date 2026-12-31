<script lang="ts">
  import { untrack } from 'svelte';
  import { MessageCircle, Sailboat } from '@lucide/svelte';
  import Button from '../Button.svelte';
  import Icon from '../ui/Icon.svelte';
  import Select from '../ui/Select.svelte';
  import NavigatorDialog from './NavigatorDialog.svelte';
  import { dateLabel, dayLabel, timeLabel, voyageTitle, type LogbookEntry, type Navigator, type PanelProps } from './types';

  let { navigator, onvoyage, onsession, onselect, oncommand, busy, canChooseSession, logbookContext }:
    Pick<PanelProps, 'onvoyage' | 'onsession' | 'onselect' | 'oncommand' | 'busy' | 'canChooseSession' | 'logbookContext'>
    & { navigator: Navigator } = $props();
  let source = $state('');
  let context = $state(untrack(() => logbookContext ?? ''));
  let selected = $state('');
  const entries = $derived(navigator.logbook ?? []);
  const sessions = $derived(new Map((navigator.sessions ?? []).map(item => [item.sessionId, voyageTitle(item)])));
  const voyages = $derived(new Map(navigator.voyages.map(item => [item.sessionId, voyageTitle(item)])));
  const sources = $derived([{ value: '', label: 'All sources' },
    ...Array.from(new Set(entries.map(entry => entry.source)), value => ({ value, label: value }))]);
  const contexts = $derived([{ value: '', label: 'All voyages' },
    ...Array.from(voyages, ([value, label]) => ({ value, label })),
    ...Array.from(sessions, ([value, name]) => ({ value, label: `Session: ${name}` }))]);
  const filtered = $derived(entries.filter(entry => (!source || entry.source === source) &&
    (!context || entry.sessionId === context || entry.voyageId === context)));
  const detail = $derived(entries.find(entry => entry.id === selected));
  const parent = $derived(detail?.parentId ? entries.find(entry => entry.id === detail?.parentId) : undefined);
  // Only explicitly related public records belong here, never a routing conversation's transcript.
  const route = $derived(detail?.routingId ? entries.filter(entry => entry.routingId === detail?.routingId).reverse() : []);
  const effects = $derived(entries.filter(entry => entry.parentId === selected).reverse());
  const oldest = $derived(entries.at(-1));
  const hasOlder = $derived(navigator.logbookEnd === undefined ? entries.length >= 50 : !navigator.logbookEnd);

  function outcomeTone(action: string) {
    if (action === 'Completed') return 'success';
    if (action === 'Waiting for input' || action === 'Awaiting validation' || action === 'Paused') return 'waiting';
    if (action === 'Failed') return 'failure';
  }
</script>

{#snippet sessionLink(id: string, compact = false)}
  <button type="button" class="link" aria-label="Session: {sessions.get(id) ?? id}" disabled={!canChooseSession || !sessions.has(id)} onclick={() => onsession(navigator.id, id)}>
    {#if compact}{sessions.get(id) ?? id}{:else}Session: {sessions.get(id) ?? id} <Icon name="chevronRight" size="sm" />{/if}
  </button>
{/snippet}

{#snippet voyageLink(id: string, compact = false)}
  <button type="button" class="link" aria-label="Voyage: {voyages.get(id) ?? id}" disabled={!canChooseSession || !voyages.has(id)} onclick={() => onvoyage(navigator.id, id)}>
    {#if compact}{voyages.get(id) ?? id}{:else}Voyage: {voyages.get(id) ?? id} <Icon name="chevronRight" size="sm" />{/if}
  </button>
{/snippet}

{#snippet origin(entry: LogbookEntry, compact = false)}
  {#if entry.triggerId}
    <button type="button" class="link" aria-label="Trigger: {entry.source}" onclick={() => onselect(navigator.id, 'triggers')}>
      {#if compact}{entry.source}{:else}Trigger: {entry.source} <Icon name="chevronRight" size="sm" />{/if}
    </button>
  {:else if entry.sessionId && !entry.routingId}
    {@render sessionLink(entry.sessionId, compact)}
  {:else if entry.voyageId && !entry.routingId}
    {@render voyageLink(entry.voyageId, compact)}
  {:else}
    <span>{entry.source}</span>
  {/if}
{/snippet}

{#snippet outcome(entry: LogbookEntry, compact = false)}
  <span class="flow-status" data-status={outcomeTone(entry.action)}>{entry.action}</span>
  {#if entry.voyageId && (entry.sessionId || entry.routingId)}{@render voyageLink(entry.voyageId, compact)}{/if}
  {#if entry.sessionId && entry.routingId}{@render sessionLink(entry.sessionId, compact)}{/if}
{/snippet}

<div class="activity-heading">
  <h2 class="type-subsection">Logbook <span class="sub">{filtered.length}</span></h2>
  <Select label="Source" bind:value={source} options={sources} />
  <Select label="Voyage or session" bind:value={context} options={contexts} />
</div>
{#each filtered as entry, index (entry.id)}
  {#if !index || dayLabel(filtered[index - 1].at) !== dayLabel(entry.at)}
    <div class="day"><h3>{dayLabel(entry.at)}</h3>{#if !index}<span class="sub">Local time</span>{/if}</div>
    <div class="grid log heading secondary"><span>Time</span><span>Source</span><span>Event</span><span>Outcome</span></div>
  {/if}
  <article class="activity-row">
    <div class="grid log">
      <time class="sub" title={dateLabel(entry.at)}>{timeLabel(entry.at)}</time>
      <div class="line">
        {#if entry.sessionId && !entry.routingId}<MessageCircle size={16} aria-hidden="true" />
        {:else if entry.voyageId && !entry.routingId}<Sailboat size={16} aria-hidden="true" />
        {:else}<Icon name="link" />{/if}
        {@render origin(entry, true)}
      </div>
      <span class="sub excerpt">{entry.text}</span>
      <div class="summary">{@render outcome(entry, true)}</div>
      <Button variant="ghost" class="details" aria-label={entry.routingId ? 'Routing session' : 'Decision details'} onclick={() => selected = entry.id}>
        <Icon name="chevronRight" size="sm" />
      </Button>
    </div>
  </article>
{:else}
  <p class="sub" role="status">{entries.length ? 'No matching events.' : 'No events yet.'}</p>
{/each}
{#if oldest && hasOlder}
  {@const before = oldest.id}
  <Button variant="ghost" disabled={busy} onclick={() => oncommand('list', { navigatorId: navigator.id, before })}>
    Older entries <Icon name="chevronRight" size="sm" />
  </Button>
{/if}

{#if detail}
  {@const event = route[0] ?? detail}
  {@const decisions = route.length > 1 ? route.slice(1) : [detail]}
  <NavigatorDialog title="{detail.routingId ? 'Routing session' : 'Decision details'} / {timeLabel(event.at)}" wide onclose={() => selected = ''}>
    <dl>
      <dt>Source</dt><dd>{@render origin(event)}</dd>
      <dt>Event</dt><dd class="plain-message">{event.text}</dd>
      <dt>Navigator</dt><dd>{navigator.name}</dd>
      {#if !detail.routingId && detail.parentId}
        <dt>In response to</dt>
        <dd>
          {#if parent}
            <button type="button" class="link" onclick={() => selected = parent!.id}>{parent.action} · {dateLabel(parent.at)} <Icon name="chevronRight" /></button>
            <p class="plain-message">{parent.text}</p>
          {:else}Earlier event not loaded.{/if}
        </dd>
      {/if}
      {#each decisions as item (item.id)}
        <dt>Decision</dt>
        <dd>
          <div class="decision">{@render outcome(item)}</div>
          {#if item.id !== event.id}<p class="plain-message">{item.text}</p>{/if}
        </dd>
      {/each}
      {#each detail.routingId ? [] : effects as item (item.id)}
        <dt>Outcome</dt>
        <dd>
          <div class="decision">{@render outcome(item)}</div>
          <p class="plain-message">{item.text}</p>
        </dd>
      {/each}
    </dl>
    <footer><span>Read-only</span><Button onclick={() => selected = ''}><Icon name="chevronLeft" /> Back to Logbook</Button></footer>
  </NavigatorDialog>
{/if}

<style>
  .decision, footer { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-4); }
  .activity-heading :global(.ds-select) { width: auto; max-width: 100%; min-width: 9rem; }
  .day { display: flex; align-items: center; justify-content: space-between; margin-block: var(--space-6) var(--space-2); }
  article .log { position: relative; font-weight: var(--font-weight-medium); min-height: var(--control-height); border-radius: var(--radius-sm); }
  article .log:hover { background: var(--color-hover); }
  article .log:active { background: var(--color-pressed); }
  .summary { display: grid; gap: var(--space-1); }
  /* The row opens the decision; its conversation links stay independent. */
  .log :global(.details.control) { position: absolute; inset: 0; justify-content: flex-end; color: var(--color-text-secondary); padding-inline: var(--space-3); background: transparent; }
  .log .link { position: relative; z-index: 1; color: inherit; }
  .log .link:hover:not(:disabled) { color: var(--color-info); }
  .summary .link { font-size: var(--text-control); font-weight: var(--font-weight-regular); color: var(--color-text-secondary); }
  .link { display: inline-flex; align-items: center; gap: var(--space-3); padding: 0; border: 0; background: transparent; color: var(--color-info); text-align: left; font: inherit; overflow-wrap: anywhere; }
  .link:hover:not(:disabled) { text-decoration: underline; }
  p { color: var(--color-text-primary); margin-block: var(--space-3); }
  .excerpt { display: -webkit-box; line-clamp: 2; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
  dl { display: grid; grid-template-columns: 7rem minmax(0, 1fr); gap: var(--space-7) var(--space-4); padding-block: var(--space-5); }
  dt, footer { color: var(--color-text-secondary); }
  dd { margin: 0; }
  footer { justify-content: space-between; padding-top: var(--space-6); border-top: 1px solid var(--border-default); }
  @container workspace (max-width: 735px) {
    .line { grid-row: 1; }
    .excerpt, .summary { grid-column: 1 / -1; }
    .summary { display: flex; flex-wrap: wrap; gap: var(--space-3); }
    .log :global(.details .ds-icon) { display: none; }
    .activity-heading :global(.ds-select) { min-width: 0; flex: 1; }
    .decision { gap: var(--space-3); }
  }
  @media (max-width: 520px) {
    dl { grid-template-columns: minmax(0, 1fr); gap: var(--space-3); }
    dd { margin-bottom: var(--space-3); }
  }
</style>
