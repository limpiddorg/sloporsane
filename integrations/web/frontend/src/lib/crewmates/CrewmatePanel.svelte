<script lang="ts">
  import Button from '../Button.svelte';
  import FlowSignals from '../flows/FlowSignals.svelte';
  import Icon from '../ui/Icon.svelte';
  import Notice from '../Notice.svelte';
  import CrewmatePage from './CrewmatePage.svelte';
  import CrewmateProfile from './CrewmateProfile.svelte';
  import CrewmateSettings from './CrewmateSettings.svelte';
  import { sectionLabel, diveRunning, type PanelProps } from './types';
  import './activity.css';

  let props: PanelProps = $props();
  let profile = $state<CrewmateProfile>();
  const crewmate = $derived(props.state.crewmates.find(item => item.id === props.crewmateId));
  const activity = $derived(props.section === 'dives' || props.section === 'logbook');
  const running = $derived(crewmate?.dives.filter(v => diveRunning(v, props.waitingDives)).length ?? 0);
</script>

{#key JSON.stringify([props.crewmateId, props.section, props.logbookContext])}
    <section class="crewmate-panel" class:activity aria-label="Crewmate">
      <header>
        {#if props.onMenu}<button class="icon-control menu" type="button" aria-label="Saved sessions" aria-controls="session-sidebar" onclick={props.onMenu}><Icon name="menu" /></button>{/if}
        {#if crewmate}
          {#if activity}
            <h1 class="type-section">
              <button type="button" class="crewmate-title" title={crewmate.id} onclick={() => props.onselect(props.crewmateId, 'dives')}>
                <FlowSignals running={running > 0} />{crewmate.name}
              </button>
            </h1>
          {:else}
            <button type="button" class="recent-session" onclick={() => props.onselect(props.crewmateId, 'dives')}>
              {#if running}<FlowSignals running />{:else}<Icon name="compass" size="lg" />{/if}
              <strong>{crewmate.name}</strong><Icon name="chevronRight" size="sm" /> {sectionLabel(props.section)}
            </button>
          {/if}
          <Button variant="ghost" onclick={() => props.onselect(props.crewmateId, 'history')}>
            {#if !activity}<Icon name="resume" />{/if} Revision {crewmate.revision} <Icon name="chevronDown" size="sm" />
          </Button>
        {:else}<strong>Crewmates</strong>{/if}
        <button type="button" class="icon-control" title="Refresh" aria-label="Refresh Crewmates" disabled={props.busy}
          onclick={() => { props.oncommand('list', {}); profile?.refresh(); }}><Icon name="refresh" /></button>
        {#if activity && crewmate}
          <Button disabled={props.busy} onclick={() => props.onedit(crewmate!)}><Icon name="pencil" size="sm" /> Edit Crewmate</Button>
          {#if props.section === 'dives'}
            <Button variant="primary" disabled={!props.canChooseSession} onclick={() => props.ondive(props.crewmateId)}><Icon name="plus" /> New dive</Button>
          {/if}
        {/if}
      </header>
      <div class="page">
        {#if props.error}<Notice tone="error" title={props.error} />{/if}
        {#if props.section === 'create'}
          <CrewmateSettings {...props} />
        {:else if crewmate && props.section === 'profile'}
          <CrewmateProfile {...props} {crewmate} bind:this={profile} />
        {:else if crewmate}
          <CrewmatePage {...props} {crewmate} {running} />
        {:else}<p role="status">{props.busy ? 'Loading Crewmate…' : 'Crewmate unavailable.'}</p>{/if}
      </div>
    </section>
{/key}

<style>
  .crewmate-panel { flex: 1; min-height: 0; min-width: 0; overflow: auto; overscroll-behavior: contain; }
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
  .crewmate-title { display: flex; align-items: center; gap: var(--space-3); padding: 0; border: 0; background: transparent; color: var(--color-text-primary); text-align: left; overflow-wrap: anywhere; }
  .crewmate-title:hover { text-decoration: underline; }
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
