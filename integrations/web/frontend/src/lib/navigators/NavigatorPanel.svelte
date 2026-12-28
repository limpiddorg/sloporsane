<script lang="ts">
  import Button from '../Button.svelte';
  import Icon from '../ui/Icon.svelte';
  import Notice from '../Notice.svelte';
  import NavigatorPage from './NavigatorPage.svelte';
  import NavigatorSettings from './NavigatorSettings.svelte';
  import VoyageContext from './VoyageContext.svelte';
  import type { PanelProps } from './types';

  let props: PanelProps = $props();
  const navigator = $derived(props.state.navigators.find(item => item.id === props.navigatorId));
  const voyage = $derived(navigator?.voyages.find(item => item.sessionId === props.voyageId));
  const label = $derived(props.section.charAt(0).toUpperCase() + props.section.slice(1));
</script>

{#key JSON.stringify([props.navigatorId, props.section, props.voyageId])}
  {#if props.voyageId}
    {#if navigator && voyage}<VoyageContext {...props} {navigator} {voyage} />{/if}
  {:else}
    <section class="navigator-panel" aria-label="Navigator">
      <header>
        {#if props.onMenu}<button class="icon-control menu" type="button" aria-label="Saved sessions" aria-controls="session-sidebar" onclick={props.onMenu}><Icon name="menu" /></button>{/if}
        {#if navigator}
          <button type="button" class="recent-session" onclick={() => props.onselect(props.navigatorId, 'voyages')}>
            <Icon name="compass" size="lg" /><strong>{navigator.name}</strong><Icon name="chevronRight" size="sm" /> {label}
          </button>
          <Button variant="ghost" onclick={() => props.onselect(props.navigatorId, 'history')}>
            <Icon name="resume" /> Revision {navigator.revision} <Icon name="chevronDown" size="sm" />
          </Button>
        {:else}<strong>Navigators</strong>{/if}
        <button type="button" class="icon-control" title="Refresh" aria-label="Refresh Navigators" disabled={props.busy} onclick={() => props.oncommand('list', {})}><Icon name="refresh" /></button>
      </header>
      <div class="page">
        {#if props.error}<Notice tone="error" title={props.error} />{/if}
        {#if props.section === 'create' || (navigator && props.section === 'edit')}
          <NavigatorSettings {...props} {navigator} />
        {:else if navigator}
          <NavigatorPage {...props} {navigator} />
        {:else}<p role="status">{props.busy ? 'Loading Navigator…' : 'Navigator unavailable.'}</p>{/if}
      </div>
    </section>
  {/if}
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
  .menu { display: none; }
  @media (max-width: 700px) { .menu { display: inline-flex; } }
  @container workspace (max-width: 560px) {
    header { padding: var(--space-2); gap: var(--space-1); flex-wrap: wrap; }
    .recent-session { flex: 1; min-width: 8rem; gap: var(--space-2); }
    .page { padding: var(--space-6) var(--space-5); }
  }
</style>
