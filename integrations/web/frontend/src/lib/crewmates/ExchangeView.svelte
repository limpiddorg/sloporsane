<script lang="ts">
  import { Compass } from '@lucide/svelte';
  import Button from '../Button.svelte';
  import Icon from '../ui/Icon.svelte';
  import { diveTitle, type Exchange, type Crewmate, type PanelProps, type Dive } from './types';

  let { crewmate, dive, exchange, peer, ondive, onshare }: {
    crewmate: Crewmate; dive: Dive; exchange: Exchange; peer?: Crewmate; ondive: PanelProps['ondive'];
    onshare?: () => void;
  } = $props();
  const linked = $derived(peer?.dives.find(item => item.sessionId === exchange.sessionId));
  const name = $derived(peer?.name ?? exchange.peerName ?? exchange.crewmateId);
</script>

{#if onshare}
<h2>{linked ? diveTitle(linked) : name}</h2>
<p>One shared session between two separate dives.</p>
<div class="participants">
  <button type="button" onclick={() => ondive(crewmate.id, dive.sessionId)}>
    <strong><Compass size={18} /> {crewmate.name}</strong>{diveTitle(dive)}
  </button>
  <Icon name="link" size="lg" />
  {#if linked}
    <button type="button" class="peer" onclick={() => ondive(exchange.crewmateId, exchange.sessionId)}>
      <strong><Compass size={18} /> {name}</strong>{diveTitle(linked)}
    </button>
  {:else}
    <div class="peer"><strong><Compass size={18} /> {name}</strong>Dive unavailable</div>
  {/if}
</div>
{:else}
  <header>
    <h2>{crewmate.name} <Icon name="link" /> {name}</h2>
    {#if linked}
      <Button variant="ghost" onclick={() => ondive(exchange.crewmateId, exchange.sessionId)}>
        Open {name}’s dive <Icon name="arrowRight" />
      </Button>
    {/if}
  </header>
{/if}
<div class="messages">
  {#each exchange.messages as message}
    {@const fromPeer = message.crewmateId === exchange.crewmateId}
    <strong class:peer={fromPeer}><Compass size={18} /> {fromPeer ? name : crewmate.name}</strong>
    <p class="plain-message">{message.text}</p>
  {:else}<p>No shared messages yet.</p>{/each}
</div>
{#if onshare && peer}
<p class="privacy"><Icon name="lock" /> Only messages are shared. Each Crewmate keeps its own memory.</p>
<div class="controls">
  {#if crewmate.cocrewmateIds.includes(exchange.crewmateId)}
    <Button variant="primary" onclick={onshare}>Share message</Button>
  {/if}
</div>
{/if}

<style>
  header, header h2 { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-4); }
  header { justify-content: space-between; padding-block: var(--space-5); overflow-wrap: anywhere; }
  header h2 { font-size: var(--text-conversation); }
  header :global(button) { color: var(--color-info); }
  header + .messages { border-bottom: 0; }
  p:not(.plain-message) { color: var(--color-text-secondary); margin-top: var(--space-3); }
  .participants { display: grid; grid-template-columns: minmax(0, 1fr) auto minmax(0, 1fr); align-items: center; gap: var(--space-7); margin-block: var(--space-8); }
  button, .participants div { text-align: left; background: var(--color-surface); border: 0; border-radius: var(--radius-md); padding: var(--space-6); color: inherit; font-size: var(--text-conversation); overflow-wrap: anywhere; }
  button:hover:not(:disabled) { background: var(--color-hover); }
  strong, .privacy { display: flex; align-items: center; gap: var(--space-4); margin-bottom: var(--space-4); }
  strong { color: var(--color-info); font-size: var(--text-conversation); }
  .peer strong, strong.peer { color: color-mix(in srgb, var(--color-tag) 50%, var(--color-text-primary)); }
  .messages { border-block: 1px solid var(--border-default); padding-top: var(--space-8); margin-bottom: var(--space-7); }
  .plain-message { margin: 0 0 var(--space-8) var(--space-8); }
  @media (max-width: 700px) { .participants { grid-template-columns: minmax(0, 1fr); gap: var(--space-3); } }
</style>
