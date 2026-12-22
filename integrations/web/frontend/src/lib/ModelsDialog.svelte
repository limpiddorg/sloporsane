<script lang="ts">
  import { onMount, tick } from 'svelte';
  import FeatureDialog from './FeatureDialog.svelte';
  import Button from './Button.svelte';
  import RefreshModels from './RefreshModels.svelte';
  import type { DaemonConnection, Payload } from './daemon';
  let { connection, info, onclose, initialModel, editContext = false, ondraft, modelOnly = false }: {
    connection: DaemonConnection; info: Payload; onclose: (saved: boolean) => void; initialModel?: Payload; editContext?: boolean;
    modelOnly?: boolean;
    ondraft?: (provider: string, model: string, contextLimit?: number) => void;
  } = $props();
  const contextOnly = $derived(editContext || !!initialModel);
  let models = $state<Payload[]>([]), query = $state(''), error = $state(''), loading = $state(false), saving = $state(false);
  let selected = $state<Payload | null>(null), budget = $state<number | null>();
  let disposed = false;
  let search = $state<HTMLInputElement>()!, field = $state<HTMLInputElement>(), catalog = $state<HTMLDivElement>()!;
  let catalogError = $state('');
  const tokens = new Intl.NumberFormat('en-US');
  function current(item: Payload) {
    return item.provider === info.provider && item.model === info.model;
  }
  function providerLabel(item: Payload) {
    if (item.provider_name) return `${item.provider_name} · Custom`;
    const name = item.provider === 'openai' ? 'OpenAI' : item.provider === 'openrouter' ? 'OpenRouter' : item.provider;
    return `${name}${item.auth_method === 'api' ? ' · API key' : ['browser', 'device'].includes(item.auth_method) ? ' · Codex' : ''}`;
  }
  const terms = $derived(query.trim().toLowerCase().split(/\s+/));
  const filtered = $derived(models.filter(item => {
    const text = `${providerLabel(item)} ${item.model}`.toLowerCase();
    return terms.every(term => text.includes(term));
  }));
  function navigate(event: KeyboardEvent, index = -1) {
    if (event.isComposing || !filtered.length) return;
    if (event.key === 'Enter' && index === -1) {
      event.preventDefault(); choose(filtered[0]); return;
    }
    if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') return;
    event.preventDefault();
    const next = index === -1 && event.key === 'ArrowUp' ? filtered.length - 1 : index + (event.key === 'ArrowDown' ? 1 : -1);
    (catalog.querySelectorAll('button')[next] ?? search).focus();
  }
  onMount(() => {
    if (initialModel) choose(initialModel);
    else { search?.focus(); void load(); }
    return () => {
      disposed = true;
      if (loading) void connection.request('model.cancel').catch(() => {});
    };
  });
  async function load(refresh = false) {
    loading = true; catalogError = '';
    try {
      const result = await connection.request('model.list', refresh ? { refresh } : {});
      if (disposed) return;
      models = result.models ?? [];
      if (editContext) {
        const model = models.find(current);
        if (model) await choose(model);
        else catalogError = result.errors?.find((item: Payload) => item.provider === info.provider)?.error || 'The current model is not in the catalog.';
        return;
      }
      catalogError = (result.errors ?? []).map((item: Payload) => `${item.provider}: ${item.error}`).join('\n');
    }
    catch (failure) { if (!disposed) catalogError = String(failure); }
    finally { loading = false; }
  }
  async function close() {
    if (saving) return;
    if (selected && !contextOnly) {
      const previous = selected;
      selected = null; error = '';
      await tick();
      const index = filtered.findIndex(item => item.provider === previous.provider && item.model === previous.model);
      (catalog?.querySelectorAll('button')[index] ?? search)?.focus();
      return;
    }
    onclose(false);
  }
  async function choose(item: Payload) {
    if (modelOnly && ondraft) { ondraft(item.provider, item.model); onclose(true); return; }
    selected = item;
    budget = (current(item) ? info.context_limit : null) ?? item.max_context ?? undefined;
    await tick();
    field?.focus(); field?.select();
  }
  async function save() {
    if (!selected || saving) return;
    if (budget != null && (!Number.isSafeInteger(budget) || budget < 32768 || (selected.max_context != null && budget > selected.max_context))) {
      error = 'Context limit must be a whole number, at least 32,768 and no greater than the advertised maximum.'; return;
    }
    const { provider, model } = selected;
    if (ondraft) { ondraft(provider, model, budget ?? undefined); onclose(true); return; }
    saving = true; error = '';
    try { await connection.request('model.select', { provider, model, ...(budget == null ? {} : { context_limit: budget }) }); onclose(true); }
    catch (failure) { error = String(failure); }
    finally { saving = false; }
  }
</script>
<FeatureDialog title={contextOnly ? 'Set context limit' : 'Model catalog'} busy={saving} onclose={close} showClose={!contextOnly}>
  {#if selected}
    <div class="identity"><strong>{selected.model}</strong><small>{providerLabel(selected)}</small></div>
    <label>Context limit<input bind:this={field} type="number" min="32768" max={selected.max_context ?? undefined} step="1" bind:value={budget} disabled={saving}
      onkeydown={event => { if (event.key === 'Enter') { event.preventDefault(); void save(); } }} /></label>
    <p class="secondary">Minimum: 32,768 tokens. Maximum: {selected.max_context == null ? 'Unknown' : tokens.format(selected.max_context)}. Leave blank for the provider default.</p>
    {#if error}<p role="alert">{error}</p>{/if}
  {:else if editContext}
    {#if catalogError}<p role="alert">{catalogError}</p>
    {:else}<p role="status">Loading context limit…</p>{/if}
  {:else}
    <div class="catalog-search">
      <RefreshModels {loading} onclick={() => { search.focus(); void load(true); }} />
      <input bind:this={search} type="search" aria-label="Search models" placeholder="Search models or providers" bind:value={query}
        oninput={() => catalog.scrollTop = 0} onkeydown={event => navigate(event)} />
    </div>
    {#if catalogError}<p role="alert">{catalogError}</p>{/if}
    <div class="summary" role="status">
      <span>{loading ? (models.length ? 'Refreshing models…' : 'Loading models…') : `${filtered.length} ${filtered.length === 1 ? 'model' : 'models'}`}</span>
      {#if filtered.length}<span>Max context</span>{/if}
    </div>
    <div class="catalog" bind:this={catalog} role="list" aria-label="All models">
      {#each filtered as model, index (`${model.provider}/${model.model}`)}
        <div role="listitem">
          <button type="button" class="model-row" aria-current={current(model) ? 'true' : undefined}
            onkeydown={event => navigate(event, index)} onclick={() => choose(model)}>
            <span class="identity"><strong>{model.model}</strong><small>{providerLabel(model)}{#if current(model)}<b>Current</b>{/if}</small></span>
            <span class="limit">{model.max_context == null ? 'Unknown' : tokens.format(model.max_context)}</span>
          </button>
        </div>
      {/each}
    </div>
    {#if !loading && !filtered.length}
      <p class="secondary">No matching models. {models.length ? 'Try another search.' : 'Refresh the catalog or connect a provider with /connect.'}</p>
    {/if}
  {/if}
  {#snippet actions()}
    {#if selected}
      <Button disabled={saving} onclick={save}>{editContext ? 'Save' : 'Select model'}</Button>
    {:else if editContext && catalogError}
      <Button onclick={() => load(true)}>Retry</Button>
    {/if}
    {#if contextOnly || selected}
      <Button disabled={saving} onclick={close}>{contextOnly ? 'Cancel' : 'Back to catalog'}</Button>
    {:else if filtered.length}
      <small class="keys">↑ ↓ Navigate · Enter Select · Esc Close</small>
    {/if}
  {/snippet}
</FeatureDialog>
<style>
  .catalog-search { display: flex; gap: var(--space-2); }
  .catalog-search input { min-width: 0; flex: 1; }
  .summary, .model-row { display: flex; align-items: center; justify-content: space-between; gap: var(--space-3); padding-inline: var(--space-3); }
  .summary, small, .limit { color: var(--color-text-secondary); font-size: var(--text-description); }
  .catalog { max-height: 45dvh; overflow: auto; min-width: 0; }
  .catalog:empty { display: none; }
  .model-row { width: 100%; text-align: left; padding-block: var(--space-3); font-size: var(--text-body); background: transparent; color: var(--color-text-primary); border: 0; border-radius: var(--radius-sm); }
  .model-row[aria-current] { background: var(--color-selected); }
  .model-row:hover, .model-row:focus-visible { background: var(--color-hover); outline-offset: calc(-1 * var(--space-1)); }
  .identity { min-width: 0; overflow-wrap: anywhere; }
  .identity small { display: block; margin-top: var(--space-1); }
  b { color: var(--color-text-primary); margin-left: var(--space-2); }
  .limit { font-variant-numeric: tabular-nums; white-space: nowrap; }
  @media (pointer: coarse) { .keys { display: none; } }
</style>
