<script lang="ts">
  import { Compass } from '@lucide/svelte';
  import Button from '../Button.svelte';
  import Icon from '../ui/Icon.svelte';
  import { voyageTitle, type Exchange, type Navigator, type PanelProps, type Voyage } from './types';

  let { navigator, voyage, exchange, peer, onvoyage, onshare, onlisteners }: {
    navigator: Navigator; voyage: Voyage; exchange: Exchange; peer?: Navigator; onvoyage: PanelProps['onvoyage'];
    onshare: () => void; onlisteners: () => void;
  } = $props();
  const linked = $derived(peer?.voyages.find(item => item.sessionId === exchange.sessionId));
  const name = $derived(peer?.name || exchange.navigatorId);
</script>

<h2>{linked ? voyageTitle(linked) : exchange.sessionId}</h2>
<p>One shared session between two separate voyages.</p>
<div class="participants">
  <button type="button" onclick={() => onvoyage(navigator.id, voyage.sessionId)}>
    <strong><Compass size={18} /> {navigator.name}</strong>{voyageTitle(voyage)}
  </button>
  <Icon name="link" size="lg" />
  <button type="button" class="peer" disabled={!linked} onclick={() => onvoyage(exchange.navigatorId, exchange.sessionId)}>
    <strong><Compass size={18} /> {name}</strong>{linked ? voyageTitle(linked) : exchange.sessionId}
  </button>
</div>
<div class="messages">
  {#each exchange.messages as message}
    {@const fromPeer = message.navigatorId === exchange.navigatorId}
    <strong class:peer={fromPeer}><Compass size={18} /> {fromPeer ? name : navigator.name}</strong>
    <p class="plain-message">{message.text}</p>
  {:else}<p>No shared messages yet.</p>{/each}
</div>
<p class="privacy"><Icon name="lock" /> Only messages are shared. Each Navigator keeps its own memory.</p>
<div class="controls">
  {#if navigator.conavigatorIds.includes(exchange.navigatorId)}<Button variant="primary" onclick={onshare}>Share message</Button>{/if}
  <Button variant="ghost" onclick={onlisteners}>View listeners <Icon name="chevronRight" /></Button>
</div>

<style>
  p:not(.plain-message) { color: var(--color-text-secondary); margin-top: var(--space-3); }
  .participants { display: grid; grid-template-columns: minmax(0, 1fr) auto minmax(0, 1fr); align-items: center; gap: var(--space-7); margin-block: var(--space-8); }
  button { text-align: left; background: var(--color-surface); border: 0; border-radius: var(--radius-md); padding: var(--space-6); color: inherit; font-size: var(--text-conversation); overflow-wrap: anywhere; }
  button:hover:not(:disabled) { background: var(--color-hover); }
  strong, .privacy { display: flex; align-items: center; gap: var(--space-4); margin-bottom: var(--space-4); }
  strong { color: var(--color-info); font-size: var(--text-conversation); }
  .peer strong, strong.peer { color: color-mix(in srgb, var(--color-tag) 50%, var(--color-text-primary)); }
  .messages { border-block: 1px solid var(--border-default); padding-top: var(--space-8); margin-bottom: var(--space-7); }
  .plain-message { margin: 0 0 var(--space-8) var(--space-8); }
  @media (max-width: 700px) { .participants { grid-template-columns: minmax(0, 1fr); gap: var(--space-3); } }
</style>
