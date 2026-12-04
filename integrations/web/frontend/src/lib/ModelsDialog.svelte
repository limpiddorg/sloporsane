<script lang="ts">
  import { onMount } from 'svelte';
  import FeatureDialog from './FeatureDialog.svelte';
  import Button from './Button.svelte';
  import type { DaemonConnection, Payload } from './daemon';
  let { connection, info, onclose }: { connection: DaemonConnection; info: Payload; onclose: () => void } = $props();
  let models = $state<Payload[]>([]), query = $state(''), error = $state(''), loading = $state(false), saving = $state(false);
  let selected = $state<Payload | null>(null), budget = $state<number | undefined>();
  let disposed = false;
  let filtered = $derived(models.filter(item => `${item.provider_name || item.provider} ${item.model}`.toLowerCase().includes(query.toLowerCase())));
  onMount(() => { void load(); return () => { disposed = true; }; });
  async function load() {
    loading = true; error = '';
    try { const result = await connection.request('model.list'); if (!disposed) { models = result.models ?? []; error = (result.errors ?? []).map((item: Payload) => `${item.provider}: ${item.error}`).join('\n'); } }
    catch (failure) { if (!disposed) error = String(failure); }
    finally { loading = false; }
  }
  async function close() {
    if (saving) return;
    if (selected) { selected = null; return; }
    if (loading) { try { await connection.request('model.cancel'); } catch { /* The disconnected picker can still close. */ } }
    onclose();
  }
  function choose(item: Payload) {
    selected = item;
    budget = (item.provider === info.provider && item.model === info.model ? info.context_limit : null) ?? item.max_context ?? undefined;
  }
  async function save() {
    if (!selected || saving) return;
    if (budget !== undefined && (!Number.isSafeInteger(budget) || budget < 32768 || (selected.max_context != null && budget > selected.max_context))) {
      error = 'Context limit must be a whole number, at least 32,768 and no greater than the advertised maximum.'; return;
    }
    saving = true; error = '';
    try { await connection.request('model.select', { provider: selected.provider, model: selected.model, ...(budget === undefined ? {} : { context_limit: budget }) }); onclose(); }
    catch (failure) { error = String(failure); }
    finally { saving = false; }
  }
</script>
<FeatureDialog title="Model catalog" busy={saving} onclose={close}>
  {#if error}<p role="alert">{error}</p>{/if}
  {#if selected}
    <h3>{selected.provider_name || selected.provider} / {selected.model}</h3>
    <label>Context limit<input type="number" min="32768" max={selected.max_context ?? undefined} step="1" bind:value={budget} disabled={saving} /></label>
    <p class="secondary">Maximum: {selected.max_context ?? 'Unknown'}. Leave blank for the provider default. This conversation is preserved.</p>
  {:else}
    <label>Search models<input type="search" bind:value={query} /></label>
    {#if loading}<p role="status">Loading models…</p>{/if}
    <div class="catalog" role="list" aria-label="All models">
      {#each filtered as model (`${model.provider}/${model.model}`)}<div role="listitem"><Button disabled={loading} onclick={() => choose(model)}><span>{model.model}<small>{model.provider_name || model.provider}{model.provider_name ? ' · Custom' : model.auth_method === 'api' ? ' · API key' : ['browser', 'device'].includes(model.auth_method) ? ' · Codex' : ''}</small></span></Button></div>{/each}
    </div>
    {#if !loading && !filtered.length}<p>No matching models.</p>{/if}
  {/if}
  {#snippet actions()}{#if selected}<Button disabled={saving} onclick={save}>Select model</Button><Button disabled={saving} onclick={() => selected = null}>Back to catalog</Button>{:else}<Button disabled={loading} onclick={load}>Reload catalog</Button>{/if}{/snippet}
</FeatureDialog>
<style>.catalog { max-height: 40vh; overflow: auto; display: grid; gap: var(--space-2); } .catalog :global(button) { width: 100%; justify-content: flex-start; text-align: left; padding: var(--space-3); font-size: var(--text-body); } small { display: block; margin-top: var(--space-1); color: var(--color-text-secondary); font-size: var(--text-description); }</style>
