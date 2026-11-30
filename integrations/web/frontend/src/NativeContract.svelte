<script lang="ts">
  import { onMount } from 'svelte';
  import Notice from './lib/Notice.svelte';
  import type { ServerEnvelope } from './lib/protocol';

  let status = $state<'connecting' | 'ready' | 'closed'>('connecting');
  let count = $state(0);
  onMount(() => {
    const url = new URL('/native/ws', location.href);
    url.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
    const socket = new WebSocket(url);
    socket.onmessage = (event) => {
      const envelope = JSON.parse(event.data) as ServerEnvelope;
      if (envelope.v === 1 && envelope.type === 'state') {
        count = envelope.state.sessions.length;
        status = 'ready';
      }
    };
    socket.onerror = socket.onclose = () => { status = 'closed'; };
    return () => socket.close();
  });
</script>

<main class="workbench">
  <header><h1>Native preview contract</h1><a href="/">Terminal comparison preview</a></header>
  {#if status === 'ready'}
    <Notice title="Headless connection ready">{count} synthetic fixtures available. This connection has its own in-memory controller and no terminal process.</Notice>
  {:else if status === 'connecting'}
    <Notice title="Connecting to the local preview">Waiting for the initial semantic state.</Notice>
  {:else}
    <Notice tone="attention" title="Native connection closed">Reload explicitly to start a fresh connection. No reconnection or persistence is provided.</Notice>
  {/if}
  <p>Discussion and Implement rendering are not assembled here yet. This entry exercises the native transport, not a simulated task workflow.</p>
</main>
