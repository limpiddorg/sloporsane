<script lang="ts">
  import { untrack } from 'svelte';
  import { CornerDownRight, MessageCircle, Sailboat } from '@lucide/svelte';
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
</script>

{#snippet sessionLink(id: string)}
  <button type="button" class="link" disabled={!canChooseSession || !sessions.has(id)} onclick={() => onsession(navigator.id, id)}>
    Session: {sessions.get(id) ?? id} <Icon name="chevronRight" size="sm" />
  </button>
{/snippet}

{#snippet voyageLink(id: string)}
  <button type="button" class="link" disabled={!canChooseSession || !voyages.has(id)} onclick={() => onvoyage(navigator.id, id)}>
    Voyage: {voyages.get(id) ?? id} <Icon name="chevronRight" size="sm" />
  </button>
{/snippet}

{#snippet origin(entry: LogbookEntry)}
  {#if entry.triggerId}
    <button type="button" class="link" onclick={() => onselect(navigator.id, 'triggers')}>
      Trigger: {entry.source} <Icon name="chevronRight" size="sm" />
    </button>
  {:else if entry.sessionId && !entry.routingId}
    {@render sessionLink(entry.sessionId)}
  {:else if entry.voyageId && !entry.routingId}
    {@render voyageLink(entry.voyageId)}
  {:else}
    <span>{entry.source}</span>
  {/if}
{/snippet}

{#snippet outcome(entry: LogbookEntry)}
  <span>{entry.action}</span>
  {#if entry.voyageId && (entry.sessionId || entry.routingId)}{@render voyageLink(entry.voyageId)}{/if}
  {#if entry.sessionId && entry.routingId}{@render sessionLink(entry.sessionId)}{/if}
{/snippet}

<div class="toolbar">
  <h1>Logbook</h1>
  <Select label="Source" bind:value={source} options={sources} />
  <Select label="Voyage or session" bind:value={context} options={contexts} />
</div>
{#each filtered as entry, index (entry.id)}
  {#if !index || dayLabel(filtered[index - 1].at) !== dayLabel(entry.at)}
    <div class="day"><h2>{dayLabel(entry.at)}</h2>{#if !index}Local time{/if}</div>
  {/if}
  <article>
    <time title={dateLabel(entry.at)}>{timeLabel(entry.at)}</time>
    <div class="symbol">
      {#if entry.sessionId && !entry.routingId}<MessageCircle size={16} aria-hidden="true" />
      {:else if entry.voyageId && !entry.routingId}<Sailboat size={16} aria-hidden="true" />
      {:else}<Icon name="link" />{/if}
    </div>
    <div>
      <div class="origin">{@render origin(entry)}</div>
      {#if entry.text}<p class="excerpt">{entry.text}</p>{/if}
      <div class="decision">
        <button type="button" class="link" onclick={() => selected = entry.id}>
          <CornerDownRight size={16} aria-hidden="true" /> {entry.routingId ? 'Routing session' : 'Decision details'}
        </button>
        <Icon name="arrowRight" /> {@render outcome(entry)}
      </div>
    </div>
  </article>
{:else}
  <p role="status">{entries.length ? 'No matching events.' : 'No events yet.'}</p>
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
  .toolbar, .day, .decision, footer { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-4); }
  .toolbar { margin-bottom: var(--space-8); }
  .toolbar :global(.ds-select) { width: min(10rem, 100%); }
  h1, h2 { flex: 1; color: var(--color-text-primary); }
  h2 { font-size: var(--text-subsection); }
  .day, article { color: var(--color-text-secondary); border-bottom: 1px solid var(--border-default); padding-block: var(--space-4); }
  .day, time { font-size: var(--text-control); }
  article { display: grid; grid-template-columns: 4.25rem var(--icon-md) minmax(0, 1fr); gap: var(--space-5); }
  .symbol { padding-top: var(--space-1); }
  .origin { font-size: var(--text-conversation); font-weight: var(--font-weight-medium); }
  .link { display: inline-flex; align-items: center; gap: var(--space-3); padding: 0; border: 0; background: transparent; color: var(--color-info); text-align: left; font: inherit; overflow-wrap: anywhere; }
  .link:hover:not(:disabled) { text-decoration: underline; }
  p { color: var(--color-text-primary); margin-block: var(--space-3); }
  .excerpt { display: -webkit-box; line-clamp: 2; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
  dl { display: grid; grid-template-columns: 7rem minmax(0, 1fr); gap: var(--space-7) var(--space-4); padding-block: var(--space-5); }
  dt, footer { color: var(--color-text-secondary); }
  dd { margin: 0; }
  footer { justify-content: space-between; padding-top: var(--space-6); border-top: 1px solid var(--border-default); }
  @container (max-width: 560px) {
    .toolbar :global(.ds-select) { flex: 1; }
    h1 { flex-basis: 100%; }
    article { grid-template-columns: 4.25rem minmax(0, 1fr); gap: var(--space-2); }
    .symbol { display: none; }
    .decision { gap: var(--space-3); }
  }
  @media (max-width: 520px) {
    dl { grid-template-columns: minmax(0, 1fr); gap: var(--space-3); }
    dd { margin-bottom: var(--space-3); }
  }
</style>
