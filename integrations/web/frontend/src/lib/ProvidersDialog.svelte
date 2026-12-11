<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import FeatureDialog from './FeatureDialog.svelte';
  import Button from './Button.svelte';
  import { authorizationUrl } from './authorization';
  import { confirmAction } from './ui/confirmation.svelte';
  import type { DaemonConnection, Payload } from './daemon';
  let { connection, onclose, onselected, initialAuth = null, managed = false }: { connection: DaemonConnection; onclose: () => void; onselected: () => void; initialAuth?: Payload | null; managed?: boolean } = $props();
  let providers = $state<Payload[]>([]), selected = $state('openai'), busy = $state(false), error = $state('');
  let key = $state(''), name = $state(''), endpoint = $state(''), creating = $state(false), auth = $state<Payload | null>(untrack(() => initialAuth));
  let epoch = 0, disposed = false;
  let item = $derived(providers.find(item => item.id === selected));
  let url = $derived(authorizationUrl(auth?.url));
  onMount(() => {
    void request('provider.list');
    const timer = setInterval(() => { if (auth && !busy) void poll(); }, 1000);
    return () => { disposed = true; ++epoch; key = ''; clearInterval(timer); };
  });
  async function request(type: string, fields: Payload = {}) {
    if (busy) return;
    busy = true; error = ''; const current = epoch;
    try {
      const result = await connection.request(type, fields);
      if (disposed || current !== epoch) return;
      if (result.providers) providers = result.providers;
      return result;
    } catch (failure) { if (!disposed && current === epoch) error = String(failure); }
    finally { if (current === epoch) busy = false; }
  }
  async function cancel(close = false) {
    ++epoch; auth = null; key = ''; busy = false;
    try { await connection.request('auth.cancel'); } catch (failure) { error = String(failure); }
    if (close) onclose();
  }
  async function select(provider = selected) {
    if (!await confirmAction('Select this provider? This cancels current execution and starts a new conversation. Unsent drafts are preserved.')) return;
    if (await request('provider.select', { provider })) { onselected(); onclose(); }
  }
  async function authenticate(method: string) {
    if (method === 'api') {
      const secret = key; key = '';
      if (await request('auth.api', { provider: selected, key: secret })) { await request('provider.list'); await select(); }
    } else auth = await request('auth.start', { provider: 'openai', method }) ?? null;
  }
  async function poll() {
    const result = await request('auth.poll', { authId: auth?.authId });
    if (result?.type === 'auth.saved') { auth = null; await request('provider.list'); await select('openai'); }
    else if (!result) auth = null;
  }
  async function create() {
    const secret = key; key = '';
    const result = await request('provider.create', { name: name.trim(), base_url: endpoint.trim(), ...(secret ? { key: secret } : {}) });
    if (result) { creating = false; selected = result.created_provider; }
  }
  async function remove() {
    if (await confirmAction(`Delete custom provider ${item?.name}? Its credentials are removed; saved conversations are retained.`)) await request('provider.delete', { provider: selected });
  }
</script>
<FeatureDialog title="Connect provider" onclose={() => cancel(true)}>
  {#if error}<p role="alert">{error}</p>{/if}
  {#if creating}
    <label>Name<input bind:value={name} disabled={busy} /></label>
    <label>API base URL<input type="url" bind:value={endpoint} placeholder="http://localhost:8001/v1" disabled={busy} /></label>
    <label>API key (optional)<input type="password" autocomplete="off" bind:value={key} disabled={busy} /></label>
  {:else}
    <label>Provider<select aria-label="Provider" bind:value={selected} disabled={busy || !!auth} onchange={() => key = ''}>
      {#each providers as provider (provider.id)}<option value={provider.id}>{provider.name || provider.id} · {provider.connected ? provider.auth_method || 'Connected' : 'Not connected'}</option>{/each}
    </select></label>
    {#if item?.base_url}<p>{item.base_url}</p>{/if}
    <div class="actions"><Button disabled={busy || !!auth || !item?.connected} onclick={() => select()}>Select provider</Button>
      {#if item?.custom}<Button disabled={busy || !!auth} onclick={remove}>Delete provider</Button>{/if}
      <Button disabled={busy || !!auth} onclick={() => { creating = true; key = ''; }}>Custom provider</Button></div>
    {#if item && !item.custom && !auth}
      <label>API key<input type="password" autocomplete="off" bind:value={key} disabled={busy} /></label>
      <div class="actions"><Button disabled={busy || !key} onclick={() => authenticate('api')}>Connect API key</Button>
        {#if selected === 'openai'}{#if !managed}<Button disabled={busy} onclick={() => authenticate('browser')}>Connect in browser</Button>{/if}<Button disabled={busy} onclick={() => authenticate('device')}>Connect with device code</Button>{/if}</div>
    {/if}
    {#if auth}<p>{auth.instructions}</p>{#if url}<a href={url} target="_blank" rel="noopener noreferrer">Open authorization page</a>{:else}<p role="alert">Invalid authorization URL.</p>{/if}<p role="status">Waiting for authorization…</p>{/if}
  {/if}
  <p class="secondary">Keys stay on the host, never in chat or browser storage.</p>
  {#snippet actions()}{#if creating}<Button disabled={busy || !name.trim() || !endpoint.trim()} onclick={create}>Create provider</Button><Button disabled={busy} onclick={() => { creating = false; key = ''; }}>Back</Button>{:else if busy || auth}<Button onclick={() => cancel()}>Cancel authorization</Button>{/if}{/snippet}
</FeatureDialog>
