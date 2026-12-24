<script lang="ts">
  import { onMount, untrack } from 'svelte';
  import FeatureDialog from './FeatureDialog.svelte';
  import Button from './Button.svelte';
  import Icon from './ui/Icon.svelte';
  import { authorizationUrl } from './authorization';
  import { confirmAction } from './ui/confirmation.svelte';
  import type { DaemonConnection, Payload } from './daemon';

  let { connection, onclose, onselected, initialAuth = null, currentProvider = '', inline = false, managed = false }: {
    connection: DaemonConnection; onclose: () => void; onselected: () => void;
    initialAuth?: Payload | null; currentProvider?: string; inline?: boolean; managed?: boolean;
  } = $props();
  const apiTypes = { chat_completions: 'Chat Completions', responses: 'Responses' };
  const methods: Record<string, string> = { api: 'API key', browser: 'Browser sign-in', device: 'Device code' };
  let supported = $state<string[]>(['chat_completions']);
  let providers = $state<Payload[]>([]), selected = $state(untrack(() => initialAuth ? 'openai' : ''));
  let busy = $state(false), error = $state(''), notice = $state('');
  let key = $state(''), name = $state(''), endpoint = $state(''), apiType = $state<keyof typeof apiTypes>('chat_completions');
  let creating = $state(false), auth = $state<Payload | null>(untrack(() => initialAuth));
  let disposed = false;
  let url = $derived(authorizationUrl(auth?.url));

  onMount(() => {
    void request('provider.list');
    const timer = setInterval(() => { if (auth && !busy) void poll(); }, 1000);
    // Pending OAuth is recoverable when returning to this tab, but drafts are not.
    return () => { disposed = true; key = ''; clearInterval(timer); };
  });
  async function request(type: string, fields: Payload = {}) {
    if (busy || disposed) return;
    busy = true; error = '';
    try {
      const result = await connection.request(type, fields);
      if (disposed) return;
      if (result.providers) providers = result.providers;
      if (result.custom_provider_api_types) supported = result.custom_provider_api_types;
      return result;
    } catch (failure) { if (!disposed) error = String(failure); }
    finally { busy = false; }
  }
  function show(id: string) { selected = selected === id ? '' : id; key = ''; notice = ''; error = ''; }
  async function select(provider: Payload) {
    if (!await confirmAction(`Use ${provider.name}? This starts a new conversation and cancels any current execution. Unsent drafts are preserved.`)) return;
    if (await request('provider.select', { provider: provider.id })) { onselected(); onclose(); }
  }
  async function authenticate(method: string) {
    notice = '';
    if (method === 'api') {
      const secret = key; key = '';
      if (await request('auth.api', { provider: selected, key: secret })) {
        notice = 'Credentials saved. Select the provider to start a new conversation.';
        await request('provider.list');
      }
    } else auth = await request('auth.start', { provider: 'openai', method }) ?? null;
  }
  async function poll() {
    const result = await request('auth.poll', { authId: auth?.authId });
    if (result?.type === 'auth.saved') {
      auth = null; notice = 'Credentials saved. Select the provider to start a new conversation.';
      await request('provider.list');
    } else if (!result) auth = null;
  }
  async function cancelAuth() {
    if (await request('auth.cancel', { authId: auth?.authId })) auth = null;
  }
  function newProvider() { creating = true; key = name = endpoint = notice = error = ''; apiType = 'chat_completions'; }
  async function create() {
    const secret = key; key = '';
    const result = await request('provider.create', { name: name.trim(), base_url: endpoint.trim(), api_type: apiType, ...(secret ? { key: secret } : {}) });
    if (result) { creating = false; selected = result.created_provider; }
  }
  async function remove(provider: Payload) {
    if (await confirmAction(`Delete ${provider.name}? Its credentials are removed; saved conversations are retained.`) &&
        await request('provider.delete', { provider: provider.id })) selected = '';
  }
</script>

{#snippet content()}
  <div class="providers">
    {#if error}<p role="alert" class="provider-error">{error}</p>{/if}
    {#if notice}<p role="status" class="connected">{notice}</p>{/if}
    {#if creating}
      <form class="provider-details" onsubmit={event => { event.preventDefault(); void create(); }}>
        <h3>Add a custom provider</h3>
        <label>Name<input bind:value={name} disabled={busy} required /></label>
        <label>API type<select bind:value={apiType} disabled={busy}>
          {#each Object.entries(apiTypes) as [id, label]}<option value={id} disabled={!supported.includes(id)}>{label}</option>{/each}
        </select></label>
        <label>API base URL<input type="url" bind:value={endpoint} placeholder="http://localhost:8001/v1" disabled={busy} required /></label>
        <p class="secondary">Include the API prefix, not the generation endpoint.</p>
        <label>API key (optional)<input type="password" autocomplete="off" bind:value={key} disabled={busy} /></label>
        <div class="actions"><Button type="submit" disabled={busy || !name.trim() || !endpoint.trim()}>Create provider</Button>
          <Button variant="ghost" disabled={busy} onclick={() => { creating = false; key = ''; error = ''; }}>Back</Button></div>
      </form>
    {:else}
      {#each providers as provider (provider.id)}
        <article class="provider-card" class:expanded={selected === provider.id}>
          <button type="button" class="provider-toggle" aria-expanded={selected === provider.id} disabled={busy || !!auth} onclick={() => show(provider.id)}>
            <span class="provider-icon" aria-hidden="true">{(provider.name || provider.id).slice(0, 1)}</span>
            <span class="provider-name"><strong>{provider.name}</strong><small>{provider.custom ? apiTypes[provider.api_type as keyof typeof apiTypes] ?? 'OpenAI-compatible' : provider.id === 'openai' ? 'OpenAI API and ChatGPT' : 'OpenRouter API'}</small></span>
            <span class:connected={provider.connected} class="provider-status">{provider.connected ? 'Connected' : 'Not connected'}</span>
            <Icon name="chevronRight" size="sm" />
          </button>
          {#if selected === provider.id}
            <div class="provider-details">
              {#if provider.base_url}<p class="secondary">{provider.base_url}</p>{/if}
              {#if provider.auth_method && !provider.custom}<p class="secondary">Authentication: {methods[provider.auth_method] ?? provider.auth_method}</p>{/if}
              {#if auth && provider.id === 'openai'}
                <p class="plain-message">{auth.instructions}</p>
                {#if url}<a href={url} target="_blank" rel="noopener noreferrer">Open authorization page</a>{:else}<p role="alert">Invalid authorization URL.</p>{/if}
                <p role="status" class="secondary">Waiting for authorization…</p>
                <div class="actions"><Button variant="ghost" disabled={busy} onclick={cancelAuth}>Cancel authorization</Button></div>
              {:else}
                {#if provider.connected || provider.custom}<div class="actions">
                  {#if provider.connected}<Button disabled={busy} onclick={() => select(provider)}>Select provider</Button>{/if}
                  {#if provider.custom}<Button variant="ghost" disabled={busy || currentProvider === provider.id} onclick={() => remove(provider)}>Delete provider</Button>{/if}
                </div>{/if}
                {#if provider.custom && currentProvider === provider.id}<p class="secondary">Select another provider before deleting this one.</p>{/if}
                {#if !provider.custom}
                  {#if provider.id === 'openai'}<div class="actions">{#if !managed}<Button variant="ghost" disabled={busy} onclick={() => authenticate('browser')}>Connect in browser</Button>{/if}<Button variant="ghost" disabled={busy} onclick={() => authenticate('device')}>Connect with device code</Button></div>{/if}
                  <form class="provider-key" onsubmit={event => { event.preventDefault(); void authenticate('api'); }}>
                    <label>API key<input type="password" autocomplete="off" bind:value={key} disabled={busy} required /></label>
                    <Button type="submit" disabled={busy || !key}>Connect API key</Button>
                  </form>
                {/if}
              {/if}
            </div>
          {/if}
        </article>
      {:else}
        {#if busy}<p role="status" class="secondary">Loading providers…</p>{:else}<Button onclick={() => request('provider.list')}>Retry loading providers</Button>{/if}
      {/each}
      <div class="actions"><Button variant="ghost" disabled={busy || !!auth || !providers.length} onclick={newProvider}><Icon name="plus" size="sm" />Add custom provider</Button></div>
    {/if}
    <p class="secondary">Keys stay on the host, never in chat or browser storage.</p>
  </div>
{/snippet}

{#if inline}{@render content()}
{:else}<FeatureDialog title="Connect provider" onclose={onclose}>{@render content()}</FeatureDialog>{/if}

<style>
  .providers, .provider-details { display: grid; gap: var(--space-4); min-width: 0; }
  .provider-card { border: var(--border-width) solid var(--border-subtle); border-radius: var(--radius-md); background: var(--color-background); }
  .provider-card.expanded { border-color: var(--border-default); }
  .provider-toggle { width: 100%; display: flex; align-items: center; gap: var(--space-3); padding: var(--space-4); text-align: left; color: var(--color-text-primary); background: transparent; border: 0; border-radius: var(--radius-md); }
  .provider-toggle:not(:disabled):hover { background: var(--color-hover); }
  .expanded .provider-toggle > :global(svg) { rotate: 90deg; }
  .provider-icon { display: grid; place-items: center; flex: none; width: var(--control-height); aspect-ratio: 1; background: var(--color-selected); border-radius: var(--radius-sm); }
  .provider-name { display: grid; gap: var(--space-1); flex: 1; min-width: 0; overflow-wrap: anywhere; }
  .provider-name small, .provider-status { font-size: var(--text-metadata); color: var(--color-text-secondary); }
  .provider-status { text-align: right; }
  .connected { color: var(--color-connected); }
  .provider-details { padding: var(--space-4); overflow-wrap: anywhere; }
  .provider-card .provider-details { border-top: var(--border-width) solid var(--border-subtle); }
  :is(.provider-details, .providers) p { margin: 0; }
  .provider-details label { display: grid; gap: var(--space-2); }
  .provider-details :is(input, select) { width: 100%; min-width: 0; }
  .provider-key, .actions { display: flex; flex-wrap: wrap; align-items: end; gap: var(--space-3); }
  .provider-key label { flex: 1 1 12rem; }
  .provider-error { color: var(--color-error); background: var(--color-on-accent); }
</style>
