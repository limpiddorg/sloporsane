<script lang="ts">
  import Button from '../Button.svelte';
  import Icon from '../ui/Icon.svelte';
  import SavedFlow from './SavedFlow.svelte';
  import { flowVersionLabel, type Flow } from '../flows/types';
  import { dateLabel, listenerEvent, voyageTitle, type Navigator, type PanelProps, type Revision } from './types';

  let { navigator, onvoyage, onsession }: Pick<PanelProps, 'onvoyage' | 'onsession'> & { navigator: Navigator } = $props();
  let selected = $state<number>();
  let snapshot = $state<number>();
  let flowId = $state('');
  const revisions = $derived(navigator.revisions);
  const number = $derived(snapshot ?? selected ?? navigator.revision);
  const revision = $derived(revisions.find(item => item.revision === number));
  const previous = $derived(revisions[revisions.findIndex(item => item.revision === number) - 1]);
  const usage = $derived([
    ...(navigator.sessions ?? []).map(voyage => ({ voyage, label: 'Session', id: voyage.sessionId, turns: voyage.turns })),
    ...navigator.voyages.flatMap(voyage => [
      { voyage, label: 'Voyage', id: voyage.sessionId, turns: voyage.turns },
      { voyage, label: 'Navigation', id: voyage.navigationSessionId, turns: voyage.navigationTurns ?? [] },
    ]),
  ].filter(session => session.id && session.turns.some(turn => turn.revision === number)));
  const changes = $derived.by(() => {
    if (!revision) return [];
    const fields = { name: 'Name', prompt: 'Description', conavigatorIds: 'Co-Navigators', listeners: 'Listeners', flows: 'Flows' } as const;
    return (Object.keys(fields) as (keyof typeof fields)[]).filter(key =>
      JSON.stringify(previous?.[key]) !== JSON.stringify(revision[key])).map(key => fields[key]);
  });

  function open(saved: Revision, id = '') {
    snapshot = saved.revision;
    flowId = id;
  }

  // A snapshot must never fall back to a live flow, even if the ID still exists.
  function isGraph(definition: unknown): definition is Flow {
    return !!definition && typeof definition === 'object' && 'stages' in definition && Array.isArray(definition.stages)
      && definition.stages.every(Array.isArray) && definition.stages.flat().length > 0
      && definition.stages.flat().every(node => typeof node?.name === 'string' && Array.isArray(node.rules));
  }
</script>

{#if !revision}
  <p>No saved revision available.</p>
{:else if snapshot !== undefined}
  <div class="row">
    <h1>Revision {revision.revision}</h1>
    <Button onclick={() => snapshot = undefined}><Icon name="chevronLeft" /> Back to history</Button>
  </div>
  <p>{revision.name}</p>
  <div class="banner"><Icon name="lock" /> Read-only snapshot. Viewing it does not restore permissions or run a flow.</div>
  {#each revision.flows as saved (saved.id)}
    {@const definition = saved.definition}
    <details open={flowId === saved.id || revision.flows.length === 1}>
      <summary>{saved.name} {isGraph(definition) ? flowVersionLabel(definition.version) : ''}</summary>
      {#if isGraph(definition)}<SavedFlow flow={definition} />{/if}
      <details><summary>Saved definition</summary><pre>{JSON.stringify(definition, null, 2)}</pre></details>
    </details>
  {:else}<p>No flows saved with this revision.</p>{/each}
  <h3>Description</h3><p class="plain-message">{revision.prompt}</p>
  <h3>Co-Navigators</h3><p>{revision.conavigatorIds.join(', ') || 'None'}</p>
  <h3>Listeners</h3>
  {#each revision.listeners as listener}
    <p>{listener.name} · {listenerEvent(listener)} · {listener.addedBy}</p>
    <p>{listener.sourceSessionId ?? listener.id} → {listener.targetSessionId || 'New voyage'}</p>
    <p class="plain-message">{listener.text}</p>
  {:else}<p>None</p>{/each}
{:else}
  <h1>Revision history</h1>
  <p>{navigator.name} / {navigator.id} · Each turn keeps the revision it used.</p>
  <div class="history">
    <nav aria-label="Saved revisions">
      {#each revisions.slice().reverse() as item (item.revision)}
        <button type="button" aria-pressed={revision === item} onclick={() => selected = item.revision}>
          <span class="row"><strong>Revision {item.revision}</strong>{#if item.revision === navigator.revision}<span class="current">Current</span>{/if}</span>
          <span>{item.summary}</span><span class="secondary">{dateLabel(item.at)}</span>
        </button>
      {/each}
    </nav>
    <div class="diff">
      <h2>{#if previous}Revision {previous.revision} <Icon name="arrowRight" /> {/if}Revision {revision.revision}</h2>
      <p>{revision.summary}</p>
      {#if changes.length}<p>Changed: {changes.join(', ')}</p>{/if}
      {#if previous}
        {#each previous.flows as flow (flow.id)}
          {#if !revision.flows.some(item => item.id === flow.id)}
            <button type="button" class="removed row" onclick={() => open(previous, flow.id)}>
              <span>Removed · {flow.name}</span><span>View saved flow <Icon name="chevronRight" /></span>
            </button>
          {/if}
        {/each}
      {/if}
      {#each revision.flows as flow (flow.id)}
        <Button onclick={() => open(revision, flow.id)}><Icon name="workflow" /> {flow.name} <Icon name="chevronRight" /></Button>
      {/each}
      <div class="controls">
        {#if previous}<Button onclick={() => open(previous)}>View revision {previous.revision}</Button>{/if}
        <Button onclick={() => open(revision)}><Icon name="resume" /> View revision {revision.revision}</Button>
      </div>
      <h3>Used by</h3>
      {#each usage as { voyage, id, label, turns } (id)}
        <Button variant="ghost" onclick={() => (label === 'Session' ? onsession : onvoyage)(navigator.id, id)}>
          {voyageTitle(voyage)} · {label} · Turns {turns.flatMap((t, i) => t.revision === number ? [i + 1] : []).join(', ')} <Icon name="chevronRight" />
        </Button>
      {:else}<p>No turns recorded for this revision.</p>{/each}
    </div>
  </div>
{/if}

<style>
  .row { display: flex; align-items: center; justify-content: space-between; gap: var(--space-3); flex-wrap: wrap; }
  p, .secondary { color: var(--color-text-secondary); margin-top: var(--space-3); }
  p { font-size: var(--text-conversation); }
  h3, .controls { margin-top: var(--space-7); }
  .history { display: grid; grid-template-columns: minmax(12rem, 31%) minmax(0, 1fr); gap: var(--space-8); margin-top: var(--space-9); }
  nav { border-right: 1px solid var(--border-default); padding-right: var(--space-5); margin-left: calc(-1 * var(--space-5)); }
  button { background: transparent; text-align: left; width: 100%; color: inherit; border: 0; border-radius: var(--radius-md); padding: var(--space-5); }
  nav button { display: grid; gap: var(--space-2); }
  nav button:hover { background: var(--color-hover); }
  nav button[aria-pressed='true'] { background: var(--color-selected); }
  .current { color: var(--color-info); font-size: var(--text-control); }
  h2, .banner { display: flex; align-items: center; gap: var(--space-4); }
  h2 { font-size: var(--text-prose-title); }
  .diff { display: flex; flex-direction: column; align-items: start; gap: var(--space-3); padding-top: var(--space-5); }
  .removed { margin-top: var(--space-5); background: var(--color-removed-surface); color: var(--color-removed); }
  .banner { padding: var(--space-5); margin-block: var(--space-8); color: var(--color-attention); border-radius: var(--radius-md); background: color-mix(in srgb, currentColor 10%, transparent); }
  details { margin-top: var(--space-5); min-width: 0; }
  summary { cursor: pointer; font-size: var(--text-section); margin-bottom: var(--space-4); }
  details details summary { font-size: var(--text-body); }
  pre { white-space: pre-wrap; overflow-wrap: anywhere; }
  @container (max-width: 680px) {
    .history { grid-template-columns: minmax(0, 1fr); gap: var(--space-3); }
    nav { border: 0; margin: 0; padding: 0; display: flex; overflow: auto; }
    nav button { min-width: 13rem; }
  }
</style>
