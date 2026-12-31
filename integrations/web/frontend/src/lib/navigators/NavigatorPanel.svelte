<script lang="ts">
  import Button from '../Button.svelte';
  import FlowSignals from '../flows/FlowSignals.svelte';
  import Icon from '../ui/Icon.svelte';
  import Notice from '../Notice.svelte';
  import NavigatorPage from './NavigatorPage.svelte';
  import NavigatorSettings from './NavigatorSettings.svelte';
  import { sectionLabel, voyageRunning, type PanelProps } from './types';
  import './activity.css';

  let props: PanelProps = $props();
  const navigator = $derived(props.state.navigators.find(item => item.id === props.navigatorId));
  const activity = $derived(props.section === 'voyages' || props.section === 'logbook');
  const running = $derived(navigator?.voyages.filter(v => voyageRunning(v, props.waitingVoyages)).length ?? 0);
</script>

{#key JSON.stringify([props.navigatorId, props.section, props.logbookContext])}
    <section class="navigator-panel" class:activity aria-label="Navigator">
      <header>
        {#if props.onMenu}<button class="icon-control menu" type="button" aria-label="Saved sessions" aria-controls="session-sidebar" onclick={props.onMenu}><Icon name="menu" /></button>{/if}
        {#if navigator}
          {#if activity}
            <h1 class="type-section">
              <button type="button" class="navigator-title" title={navigator.id} onclick={() => props.onselect(props.navigatorId, 'voyages')}>
                <FlowSignals running={running > 0} />{navigator.name}
              </button>
            </h1>
          {:else}
            <button type="button" class="recent-session" onclick={() => props.onselect(props.navigatorId, 'voyages')}>
              {#if running}<FlowSignals running />{:else}<Icon name="compass" size="lg" />{/if}
              <strong>{navigator.name}</strong><Icon name="chevronRight" size="sm" /> {sectionLabel(props.section)}
            </button>
          {/if}
          <Button variant="ghost" onclick={() => props.onselect(props.navigatorId, 'history')}>
            {#if !activity}<Icon name="resume" />{/if} Revision {navigator.revision} <Icon name="chevronDown" size="sm" />
          </Button>
        {:else}<strong>Navigators</strong>{/if}
        <button type="button" class="icon-control" title="Refresh" aria-label="Refresh Navigators" disabled={props.busy} onclick={() => props.oncommand('list', {})}><Icon name="refresh" /></button>
        {#if activity && navigator && !navigator.deleted}
          <Button disabled={props.busy} onclick={() => props.onedit(navigator!)}><Icon name="pencil" size="sm" /> Edit Navigator</Button>
          {#if props.section === 'voyages'}
            <Button variant="primary" disabled={!props.canChooseSession} onclick={() => props.onvoyage(props.navigatorId)}><Icon name="plus" /> New voyage</Button>
          {/if}
        {/if}
      </header>
      <div class="page">
        {#if props.error}<Notice tone="error" title={props.error} />{/if}
        {#if navigator?.deleted}<p class="secondary">Deleted Navigator · Read-only</p>{/if}
        {#if props.section === 'create' || (navigator && props.section === 'profile')}
          <NavigatorSettings {...props} {navigator} />
        {:else if navigator}
          <NavigatorPage {...props} {navigator} {running} />
        {:else if !props.navigatorId}<p role="status">No active Navigators.</p>
        {:else}<p role="status">{props.busy ? 'Loading Navigator…' : 'Navigator unavailable.'}</p>{/if}
      </div>
    </section>
{/key}

<style>
  .navigator-panel { flex: 1; min-height: 0; min-width: 0; overflow: auto; overscroll-behavior: contain; }
  header { display: flex; align-items: center; gap: var(--space-3); padding: var(--space-5); min-height: 66px; color: var(--color-text-secondary); border-bottom: 1px solid var(--border-default); }
  header > strong, .recent-session { margin-right: auto; }
  .recent-session { min-width: 0; width: auto; color: inherit; gap: var(--space-4); font-size: var(--text-subsection); }
  .recent-session strong { overflow: hidden; text-overflow: ellipsis; color: var(--color-text-primary); font-size: var(--text-conversation); }
  .recent-session :global(.ds-icon:first-child) { color: var(--color-info); }
  .page { width: 100%; max-width: 1080px; margin-inline: auto; padding: var(--space-9) 5%; overflow-wrap: anywhere; container-type: inline-size; }
  .page :global(.notice) { margin-bottom: var(--space-6); }
  .page :global(h1) { font-size: calc(var(--text-page) + var(--space-2)); line-height: 1.25; }
  .activity header, .activity .page { width: 100%; max-width: 970px; margin-inline: auto; padding: var(--space-5) var(--space-7); }
  .activity header { min-height: 0; border-bottom: 0; }
  .activity .page { padding-block: 0 var(--space-8); }
  h1 { flex: 1; min-width: 0; }
  .navigator-title { display: flex; align-items: center; gap: var(--space-3); padding: 0; border: 0; background: transparent; color: var(--color-text-primary); text-align: left; overflow-wrap: anywhere; }
  .navigator-title:hover { text-decoration: underline; }
  .menu { display: none; }
  @media (max-width: 700px) { .menu { display: inline-flex; } }
  @container workspace (max-width: 735px) {
    .activity header { padding: var(--space-3) var(--space-4); gap: var(--space-2); flex-wrap: wrap; }
    h1 { flex-basis: 70%; font-size: var(--text-conversation); }
    .activity .page { padding-inline: var(--space-4); }
  }
  @container workspace (max-width: 560px) {
    header { padding: var(--space-2); gap: var(--space-1); flex-wrap: wrap; }
    .recent-session { flex: 1; min-width: 8rem; gap: var(--space-2); }
    .page { padding: var(--space-6) var(--space-5); }
  }
</style>
