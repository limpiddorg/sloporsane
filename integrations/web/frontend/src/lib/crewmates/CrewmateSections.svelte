<script lang="ts">
  import FlowSignals from '../flows/FlowSignals.svelte';
  import Icon from '../ui/Icon.svelte';
  import { sectionLabel, diveTitle, type Crewmate, type PanelProps, type Dive } from './types';

  let { crewmate, section, sessionId, canBrowse, canChooseSession, onselect, onsession, unreadDives, waitingDives, running }:
    Pick<PanelProps, 'section' | 'canChooseSession' | 'onselect' | 'onsession' | 'unreadDives' | 'waitingDives'> & {
      crewmate: Crewmate; sessionId?: string; canBrowse: boolean; running: boolean;
    } = $props();
  const profile = ['memory', 'cocrewmates', 'flows'];
  let expanded = $state(true);
  const sessions = $derived(crewmate.sessions ?? []);
  const latest = $derived(sessions.reduce<Dive | undefined>((best, item) =>
    !best || item.updatedAt > best.updatedAt ? item : best, undefined));
  let recent = $state(false);

  // Opening the picker must not renew this shortcut. Include the exact ten-minute boundary.
  $effect(() => {
    const remaining = latest ? latest.updatedAt + 10 * 60_000 + 1 - Date.now() : 0;
    recent = remaining > 0;
    if (remaining > 0) {
      const timer = setTimeout(() => recent = false, remaining);
      return () => clearTimeout(timer);
    }
  });
</script>

{#snippet row(key: string, conversations?: Dive[])}
  <button type="button" class="recent-session crewmate-section" class:child={profile.includes(key)} disabled={!canBrowse}
    aria-current={section === key ? 'page' : undefined} aria-haspopup={key === 'sessions' ? 'dialog' : undefined}
    onclick={() => {
      if (key === 'profile') expanded = true;
      onselect(crewmate.id, key);
    }}>
    {#if key === 'dives' && running}<span class="buoy"><FlowSignals running /></span>{/if}
    <span class="recent-session-title">{sectionLabel(key)}</span>
    {#if conversations}
      <FlowSignals unread={conversations.some(v => unreadDives.has(v.sessionId))} pending={conversations.some(v => waitingDives.has(v.sessionId))} />
    {/if}
  </button>
{/snippet}

{@render row('dives', crewmate.dives)}
{@render row('sessions', sessions)}
{#if recent && latest}
  {@const id = latest.sessionId}
  <button type="button" class="recent-session shortcut" disabled={!canChooseSession}
    aria-current={section === 'sessions' && sessionId === id ? 'page' : undefined}
    onclick={() => onsession(crewmate.id, id)}>
    <span class="recent-session-title" title={diveTitle(latest)}>{diveTitle(latest)}</span>
    <FlowSignals unread={unreadDives.has(id)} pending={waitingDives.has(id)} />
  </button>
{/if}
{@render row('triggers')}
<div class="profile">
  {@render row('profile')}
  <details bind:open={expanded}>
    <summary class="icon-control" aria-label={expanded ? 'Collapse Profile' : 'Expand Profile'}>
      <Icon name={expanded ? 'chevronDown' : 'chevronRight'} size="sm" />
    </summary>
    {#each profile as child}{@render row(child)}{/each}
  </details>
</div>
{@render row('logbook')}

<style>
  .profile { position: relative; }
  .buoy { position: absolute; left: var(--space-3); display: flex; }
  .profile > .crewmate-section { position: absolute; width: calc(100% - var(--control-height)); }
  summary.icon-control { display: flex; margin-left: auto; cursor: pointer; }
  summary::-webkit-details-marker { display: none; }
  .crewmate-section.child { padding-left: calc(var(--space-9) + var(--space-7)); }
  .shortcut { margin-left: calc(var(--space-9) + var(--space-7) - var(--control-padding-x)); width: calc(100% - var(--space-9) - var(--space-7) + var(--control-padding-x)); }
  .icon-control :global(.ds-icon:first-child) { color: var(--color-text-secondary); }
</style>
