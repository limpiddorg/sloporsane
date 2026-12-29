<script lang="ts">
  import { Radio } from '@lucide/svelte';
  import FeatureDialog from '../FeatureDialog.svelte';
  import Icon from '../ui/Icon.svelte';
  import ExchangeView from './ExchangeView.svelte';
  import NavigatorAction, { type Action } from './NavigatorAction.svelte';
  import RevisionHistory from './RevisionHistory.svelte';
  import { voyageTitle, type Navigator, type PanelProps, type Voyage } from './types';

  let { navigator, voyage, state: catalog, error, busy, onselect, onvoyage, oncommand }: PanelProps & { navigator: Navigator; voyage: Voyage } = $props();
  let action = $state.raw<Action>();
  let expanded = $state(false);
  let turn = $state.raw<{ title: string; number: number; revision: number }>();
  let linkedSession = $state('');
  const exchange = $derived(voyage.exchanges.find(item => item.sessionId === linkedSession));
  const peers = $derived(new Map(catalog.navigators.map(item => [item.id, item])));
  const flows = $derived(catalog.flows.filter(flow => flow.navigatorId
    ? flow.navigatorId === navigator.id : navigator.flowIds.includes(flow.id)));
  const notes = $derived([...navigator.memories, ...voyage.memories]);
  const listeners = $derived(navigator.listeners.filter(listener => listener.targetSessionId === voyage.sessionId || listener.sourceSessionId === voyage.sessionId));
  function share(peerId: string) {
    linkedSession = '';
    action = { type: 'share', peerId, sessionId: voyage.sessionId };
  }
  function select(section: string) { onselect(navigator.id, section); }
</script>

{#snippet context()}
  <div class="context">
    <h2>Voyage context
      <button type="button" class="icon-control" aria-label="Refresh voyage context" disabled={busy} onclick={() => oncommand('list', {})}><Icon name="refresh" size="sm" /></button>
    </h2>
    <section>
      <h3><Icon name="workflow" /> Flows <small>{flows.length} flow{flows.length === 1 ? '' : 's'}</small></h3>
      {#each flows as flow (flow.id)}
        <p>{flow.name} · {flow.navigatorId ? 'Owned' : 'Linked'}</p>
      {:else}
        <p>No flows owned or linked yet.</p>
      {/each}
      <button type="button" class="link" onclick={() => select('flows')}>Manage flows <Icon name="chevronRight" size="sm" /></button>
    </section>
    <section>
      <h3><Icon name="book" /> Memory <small>{notes.length} note{notes.length === 1 ? '' : 's'}</small></h3>
      {#each notes as note}<p>{note.text}</p>{/each}
      <button type="button" class="link" onclick={() => select('memory')}>Open memory <Icon name="chevronRight" size="sm" /></button>
      <button type="button" class="link" disabled={busy} onclick={() => action = { type: 'note', sessionId: voyage.sessionId }}>Add voyage note <Icon name="plus" size="sm" /></button>
    </section>
    <section>
      <h3><Icon name="link" /> Conavigators</h3>
      {#each voyage.exchanges as item (item.sessionId)}
        {@const peer = peers.get(item.navigatorId)}
        {@const linked = peer?.voyages.find(v => v.sessionId === item.sessionId)}
        <strong><Icon name="compass" /> {peer?.name ?? item.navigatorId}</strong>
        <p>{linked ? voyageTitle(linked) : item.sessionId}</p>
        <button type="button" class="link" onclick={() => linkedSession = item.sessionId}>Read shared session <Icon name="chevronRight" size="sm" /></button>
      {/each}
      {#each navigator.conavigatorIds as id}
        <button type="button" class="link" disabled={busy} onclick={() => share(id)}>Share with {peers.get(id)?.name ?? id} <Icon name="chevronRight" size="sm" /></button>
      {:else}
        <button type="button" class="link" onclick={() => select('conavigators')}>Link a Conavigator <Icon name="chevronRight" size="sm" /></button>
      {/each}
    </section>
    <section>
      <h3><Icon name="resume" /> Revision history</h3>
      {#each voyage.turns.slice().reverse() as item, index (item.anchor)}
        {@const number = voyage.turns.length - index}
        <button type="button" class="turn" onclick={() => turn = { number, title: voyageTitle(voyage), revision: item.revision }}>
          Turn {number} <span>Revision {item.revision}</span> <Icon name="chevronRight" size="sm" />
        </button>
      {:else}
        <button type="button" class="link" onclick={() => select('history')}>View history <Icon name="chevronRight" size="sm" /></button>
      {/each}
    </section>
    <section>
      <h3><Radio size={16} /> Listening</h3>
      {#each listeners as listener}<p>{listener.name}</p>{/each}
      <button type="button" class="link" onclick={() => select('listeners')}>View listeners <Icon name="chevronRight" size="sm" /></button>
    </section>
  </div>
{/snippet}

<aside aria-label="Voyage context">
  <button type="button" class="icon-control compact" aria-label="Open voyage context" onclick={() => expanded = true}><Icon name="compass" /></button>
  {#if !expanded}{@render context()}{/if}
</aside>
{#if expanded}
  <FeatureDialog title={voyageTitle(voyage)} onclose={() => expanded = false}>{@render context()}</FeatureDialog>
{/if}
{#if action}
  <NavigatorAction {action} {navigator} state={catalog} {busy} {error} {oncommand} onclose={() => action = undefined} />
{:else if turn}
  <FeatureDialog title="Turn {turn.number}" wide onclose={() => turn = undefined}>
    <RevisionHistory {navigator} {onvoyage} {turn} />
  </FeatureDialog>
{:else if exchange}
  <FeatureDialog title="Shared session" wide onclose={() => linkedSession = ''}>
    <ExchangeView {navigator} {voyage} {exchange} peer={peers.get(exchange.navigatorId)} {onvoyage}
      onshare={() => share(exchange!.navigatorId)} onlisteners={() => select('listeners')} />
  </FeatureDialog>
{/if}

<style>
  aside { width: clamp(250px, 30%, 320px); border-left: 1px solid var(--border-default); overflow: auto; overscroll-behavior: contain; }
  .context { overflow-wrap: anywhere; color: var(--color-text-secondary); }
  aside .context { padding: var(--space-8) var(--space-7); }
  h2, h3, strong, .turn, .link { display: flex; align-items: center; gap: var(--space-3); }
  h2, h3, strong { color: var(--color-text-primary); }
  h2 { justify-content: space-between; font-size: var(--text-prose-section); }
  h3 { margin-bottom: var(--space-4); }
  h3 :global(.ds-icon) { color: var(--color-text-secondary); }
  small { font-size: var(--text-control); margin-left: auto; color: var(--color-text-secondary); font-weight: var(--font-weight-regular); }
  section { padding-block: var(--space-7); }
  section + section { border-top: 1px solid var(--border-default); }
  .turn, .link { background: transparent; padding: 0; border: 0; min-height: var(--control-height); color: inherit; text-align: left; }
  .turn { width: 100%; }
  .turn span { margin-left: auto; color: var(--color-text-primary); font-weight: var(--font-weight-medium); }
  .turn:hover, .link:hover { text-decoration: underline; }
  .link, h3 :global(svg.lucide-radio) { color: var(--color-info); }
  p + .link, strong + p, .link + strong { margin-top: var(--space-4); }
  p { white-space: pre-wrap; }
  .compact { display: none; }
  @container workspace (max-width: 760px) {
    aside { width: auto; }
    aside .context { display: none; }
    .compact { display: inline-flex; }
  }
</style>
