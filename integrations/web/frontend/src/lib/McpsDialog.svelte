<script lang="ts">
  import { onMount } from 'svelte';
  import FeatureDialog from './FeatureDialog.svelte';
  import Button from './Button.svelte';
  import { authorizationUrl } from './authorization';
  import type { DaemonConnection, Payload } from './daemon';
  let { connection, onclose, initialAuth = null }: { connection: DaemonConnection; onclose: () => void; initialAuth?: Payload | null } = $props();
  let servers = $state<Payload[]>([]), selected = $state(''), error = $state(''), notice = $state('');
  let pending = $state(false), refreshing = false, disposed = false, epoch = 0;
  let target = $state<Payload | null>(null), form = $state<'trust' | 'token' | 'oauth' | ''>('');
  let token = $state(''), oauth = $state<Payload | null>(null), attempted = false;
  let item = $derived(servers.find(server => server.name === selected));
  let url = $derived(authorizationUrl(oauth?.url));
  onMount(() => {
    // The daemon intentionally excludes even mcp.list while OAuth is active.
    // Polling revalidates the frozen identity and returns the fresh list on success.
    if (initialAuth?.url) { selected = initialAuth.name; target = { name: initialAuth.name, identity: initialAuth.identity }; attempted = true; oauth = initialAuth; form = 'oauth'; }
    else void refresh();
    const timer = setInterval(() => { if (!pending) { if (form === 'oauth') void perform('mcp.oauth_poll'); else if (!target) void refresh(); } }, 1500);
    return () => { disposed = true; epoch++; token = ''; clearInterval(timer); };
  });
  function update(result: Payload) {
    if (!Array.isArray(result.servers)) return;
    servers = result.servers;
    if (!servers.some(server => server.name === selected)) selected = servers[0]?.name ?? '';
    notice = (result.issues ?? []).map((issue: Payload) => issue.message).join('\n') || result.notice || '';
  }
  async function refresh() {
    if (refreshing || pending || target) return;
    refreshing = true;
    try { const result = await connection.request('mcp.list'); if (!disposed && !target) update(result); }
    catch (failure) { if (!disposed) error = String(failure); }
    finally { refreshing = false; }
  }
  function fields(server: Payload) { return { name: server.name, identity: server.identity }; }
  function stop() { target = null; form = ''; token = ''; oauth = null; }
  async function cancel(close = false) {
    ++epoch; stop(); pending = false;
    try { await connection.request('mcp.cancel'); } catch (failure) { if (!disposed) error = String(failure); }
    if (close) onclose(); else void refresh();
  }
  async function perform(type: string, extra: Payload = {}, authorize = true) {
    if (pending) return;
    pending = true; error = '';
    const current = epoch;
    try {
      const result = await connection.request(type, extra);
      if (disposed || current !== epoch) return;
      update(result);
      pending = false;
      if (result.type === 'mcp.oauth_started') { oauth = result; form = 'oauth'; return; }
      if (result.type === 'mcp.oauth_pending') return;
      if (!target) return;
      const server = servers.find(server => server.name === target?.name && server.identity === target?.identity);
      if (!server) throw new Error('Configuration changed. Review it and connect again.');
      if (['mcp.trust', 'mcp.token', 'mcp.oauth_poll'].includes(type)) {
        form = ''; oauth = null; await perform('mcp.connect', fields(server));
      } else if (type === 'mcp.connect' && server.state === 'needs_auth' && !attempted && authorize) {
        attempted = true;
        if (server.config.authentication === 'token') form = 'token';
        else if (['auto', 'oauth', undefined].includes(server.config.authentication)) await perform('mcp.oauth_start', fields(server));
        else throw new Error('Check authentication settings in the MCP configuration file.');
      } else stop();
    } catch (failure) { if (current === epoch && !disposed) { error = String(failure); stop(); } }
    finally { if (current === epoch) pending = false; }
  }
  function connect() {
    if (!item || pending) return;
    if (item.state === 'connected') { void perform('mcp.disconnect', fields(item)); return; }
    target = item; attempted = false; error = '';
    if (!item.trusted) form = 'trust'; else void perform('mcp.connect', fields(item));
  }
</script>
<FeatureDialog title="MCP servers" onclose={() => cancel(true)}>
  {#if error}<p role="alert">{error}</p>{/if}
  {#if notice}<p class="secondary">{notice}</p>{/if}
  <label>Server · Scope · Connected · Enabled<select aria-label="MCP server" size="5" bind:value={selected} disabled={pending || !!target}>
    {#each servers as server (server.name)}<option value={server.name}>{server.name} · {server.scope} · {server.state} · {server.config.enabled ? 'Enabled' : 'Disabled'}</option>{/each}
  </select></label>
  {#if item}<p>{item.state === 'connected' ? `${item.tool_count} tools` : item.error || item.state}</p>{/if}
  {#snippet actions()}
    <Button disabled={!item || pending || !!target} onclick={connect}>{item?.state === 'connected' ? 'Disconnect' : 'Connect'}</Button>
    <Button disabled={!item || pending || !!target} onclick={() => item && perform('mcp.enable', { ...fields(item), enabled: !item.config.enabled })}>{item?.config.enabled ? 'Disable' : 'Enable'}</Button>
    {#if pending}<Button onclick={() => cancel()}>Cancel connection</Button>{/if}
  {/snippet}
  <p class="secondary">Edit servers in .sos/mcps.json. Disable hides tools without disconnecting.</p>
</FeatureDialog>
{#if form && target}
  <FeatureDialog title={form === 'trust' ? 'Approve MCP configuration' : form === 'token' ? 'MCP bearer token' : 'MCP authorization'} onclose={() => cancel()}>
    {#if form === 'trust'}
      <p>Approve this exact configuration and connect? Local programs run with your user privileges.</p>
      <p>{target.scope} / {target.name}</p><pre>{JSON.stringify(target.config, null, 2)}</pre>
    {:else if form === 'token'}
      <label>Bearer token<input type="password" autocomplete="off" bind:value={token} /></label>
    {:else}
      <p>{oauth?.instructions}</p>
      {#if url}<a href={url} target="_blank" rel="noopener noreferrer">Open in Browser</a>
      {:else}<p role="alert">Invalid authorization URL. Cancel and check the server configuration.</p>{/if}
      <p role="status">Waiting for authorization…</p>
    {/if}
    {#snippet actions()}{#if form === 'trust'}<Button class="approve" disabled={pending} onclick={() => target && perform('mcp.trust', { ...fields(target), accepted: true })}>Approve and connect</Button>{:else if form === 'token'}<Button disabled={pending || !token} onclick={() => { const secret = token; token = ''; if (target) void perform('mcp.token', { ...fields(target), token: secret }); }}>Connect</Button>{/if}{/snippet}
  </FeatureDialog>
{/if}
