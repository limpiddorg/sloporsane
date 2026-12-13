<script lang="ts">
  import { tick } from 'svelte';
  import Icon from './ui/Icon.svelte';
  import ReasoningPicker from './ReasoningPicker.svelte';
  import RefreshModels from './RefreshModels.svelte';
  import ModelsDialog from './ModelsDialog.svelte';
  import { floating, menuKeys } from './ui/overlays';
  import type { DaemonConnection, Payload } from './daemon';

  let { connection, info, ready, onsettings }: {
    connection: DaemonConnection; info: Payload; ready: boolean;
    onsettings: () => void;
  } = $props();
  let root: HTMLDivElement;
  let trigger = $state<HTMLButtonElement>()!, chooser = $state<HTMLButtonElement>();
  let search = $state<HTMLInputElement>(), menu = $state<HTMLDivElement>();
  let open = $state(false), browsing = $state(false), loading = $state(false);
  let selecting = $state<Payload>();
  let providers = $state<Payload[]>([]), models = $state<Payload[]>([]);
  let failure = $state(''), query = $state('');
  let generation = 0;
  const id = $props.id();
  const name = $derived(info.model?.split('/').at(-1) || 'Select model');
  function providerName(provider: string, item?: Payload) {
    const source = providers.find(p => p.id === provider);
    const label = source?.name || item?.provider_name || provider;
    return provider === 'openai' && ['browser', 'device'].includes(source?.auth_method ?? item?.auth_method) ? 'OpenAI Codex' : label;
  }
  const groups = $derived.by(() => {
    const result = new Map<string, Payload[]>();
    const term = query.trim().toLowerCase();
    for (const item of models) {
      if (!`${providerName(item.provider, item)} ${item.model}`.toLowerCase().includes(term)) continue;
      if (!result.has(item.provider)) result.set(item.provider, []);
      result.get(item.provider)!.push(item);
    }
    return result;
  });
  function close(restore = false) {
    if (loading) void connection.request('model.cancel').catch(() => {});
    loading = browsing = open = false;
    generation++;
    if (restore) trigger.focus();
  }
  async function toggle() {
    if (open) { close(); return; }
    open = true;
    const current = ++generation;
    void connection.request('provider.list').then(result => {
      if (current === generation) providers = result.providers ?? [];
    }).catch(() => { /* Keep the provider ID when names are unavailable. */ });
    await tick(); chooser?.focus();
  }
  async function back() {
    if (loading) void connection.request('model.cancel').catch(() => {});
    loading = browsing = false;
    await tick(); chooser?.focus();
  }
  let catalogRequest = 0;
  async function browse(refresh = false) {
    if (loading || selecting) return;
    browsing = loading = true; failure = '';
    if (!refresh) { query = ''; models = []; }
    const current = ++catalogRequest;
    await tick();
    if (!browsing || current !== catalogRequest) return;
    search?.focus();
    try {
      const result = await connection.request('model.list', refresh ? { refresh } : {});
      if (!browsing || current !== catalogRequest) return;
      models = result.models ?? [];
      failure = (result.errors ?? []).map((item: Payload) => `${item.provider}: ${item.error}`).join('\n');
    } catch (error) {
      if (current === catalogRequest) failure = error instanceof Error ? error.message : String(error);
    } finally { if (current === catalogRequest) loading = false; }
  }
  async function finishSelection(saved: boolean) {
    selecting = undefined;
    if (saved) await back();
    else { await tick(); search?.focus(); }
  }
</script>

<svelte:window onpointerdown={event => { if (open && !root.contains(event.target as Node)) close(); }} />
<div class="model-picker" bind:this={root} onfocusout={event => {
  if (open && event.relatedTarget && !root.contains(event.relatedTarget as Node)) close();
}}>
  <button bind:this={trigger} type="button" class="composer-model" aria-label="Select model"
    aria-haspopup="dialog" aria-expanded={open} aria-controls={open ? id : undefined}
    title={`${info.model ?? 'Select model'} · ${info.reasoning || 'Default'}`}
    onclick={toggle} onkeydown={event => {
      if (!open && ['ArrowDown', 'ArrowUp'].includes(event.key)) { event.preventDefault(); void toggle(); }
    }}>
    <span>{name}</span>
    <span class="thinking">
      <Icon name="brain" size="sm" />
      <span class="level">
        <span>{info.reasoning || 'Default'}</span>
        {#each info.reasoning_levels ?? [] as level}<span aria-hidden="true">{level}</span>{/each}
      </span>
      <Icon name="chevronDown" size="xs" />
    </span>
  </button>
  {#if open}
    <div {id} class="ds-popover picker" class:browsing role="dialog" aria-label="Model and thinking" tabindex="-1"
      use:floating={{ anchor: trigger, side: 'top', align: 'end' }}
      onkeydown={event => {
        if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); if (browsing) void back(); else close(true); }
      }}>
      {#if browsing}
        <section class="catalog" aria-label="Model catalog">
          <div class="catalog-search">
            <RefreshModels {loading} disabled={!ready || !!selecting} onclick={() => browse(true)} />
            <input type="search" aria-label="Search models" placeholder="Search models" bind:this={search} bind:value={query}
              onkeydown={event => {
                if (['ArrowDown', 'ArrowUp'].includes(event.key)) {
                  event.preventDefault();
                  const buttons = menu?.querySelectorAll<HTMLButtonElement>('button:not(:disabled)');
                  if (buttons?.length) buttons[event.key === 'ArrowDown' ? 0 : buttons.length - 1].focus();
                }
              }} />
          </div>
          <div bind:this={menu} role="menu" aria-label="Models" use:menuKeys={back}>
            {#if loading && !models.length}<p class="model-menu-message" role="status">Loading models…</p>
            {:else}
              {#each groups as [provider, items] (provider)}
                <div role="group" aria-label={providerName(provider, items[0])}>
                  <p class="model-menu-heading">{providerName(provider, items[0])}</p>
                  {#each items as item (item.model)}
                    {@const active = provider === info.provider && item.model === info.model}
                    <button type="button" class="model-menu-item" role="menuitemradio" tabindex="-1" aria-checked={active}
                      title={item.model} disabled={!ready || !!selecting} onclick={() => selecting = item}>
                      <span>{item.model}</span>{#if active}<Icon name="check" />{/if}
                    </button>
                  {/each}
                </div>
              {/each}
              {#if failure}<p class="model-menu-message model-menu-error" role="alert">{failure}</p>
                <button type="button" class="model-menu-item" role="menuitem" tabindex="-1" disabled={!ready || !!selecting} onclick={() => browse(true)}>Retry</button>
              {:else if !groups.size}<p class="model-menu-message">{models.length ? 'No matching models.' : 'No models available. Connect a provider in Settings.'}</p>{/if}
            {/if}
          </div>
        </section>
      {/if}
      <div class="preferences">
        <div class="picker-heading">
          <button type="button" class="model-menu-item" bind:this={chooser} aria-label="Change model" aria-expanded={browsing}
            title={info.model} onclick={() => browsing ? back() : browse()}><span>{name}</span><Icon name="chevronDown" size="sm" /></button>
          <button type="button" class="icon-control" aria-label="Provider settings" title="Providers" onclick={() => { close(true); onsettings(); }}><Icon name="settings" /></button>
        </div>
        <p class="provider">{providerName(info.provider, models.find(item => item.provider === info.provider)) || 'No provider'}</p>
        {#key JSON.stringify([info.provider, info.model])}
          <ReasoningPicker {connection} {info} ready={ready && !selecting} />
        {/key}
      </div>
    </div>
  {/if}
  {#if selecting}
    <ModelsDialog {connection} {info} initialModel={selecting} onclose={finishSelection} />
  {/if}
</div>

<style>
  .composer-model { flex-direction: column; align-items: stretch; text-align: left; justify-content: center; gap: 0; line-height: 1.15; padding-block: var(--space-1); color: var(--color-text-primary); }
  .composer-model > span:first-child { max-width: 100%; }
  .thinking, .provider { font-size: var(--text-metadata); color: var(--color-text-secondary); }
  .thinking { display: flex; align-items: center; gap: var(--space-1); max-width: 100%; text-transform: capitalize; }
  /* Size the label to the widest level without moving the icons on selection. */
  .level { display: grid; min-width: 0; margin-right: auto; }
  .level > span { grid-area: 1 / 1; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .level > [aria-hidden] { visibility: hidden; }
  .picker { width: 18rem; padding: 0; font-size: var(--text-description); background: transparent; border: 0; box-shadow: none; overflow: visible; pointer-events: none; }
  .picker:popover-open { display: flex; align-items: flex-end; gap: var(--popover-gap); }
  .picker.browsing { width: calc(38rem + var(--popover-gap)); }
  .preferences, .catalog { pointer-events: auto; max-height: inherit; overflow: auto; background: var(--color-surface); border: var(--border-width) solid var(--border-strong); border-radius: var(--radius-sm); box-shadow: var(--shadow-md); }
  .preferences { width: 18rem; max-width: 100%; padding: var(--space-4); }
  .catalog { width: 20rem; min-width: 0; padding: var(--space-2); }
  .catalog-search, .picker-heading { display: flex; align-items: center; gap: var(--space-2); }
  .catalog-search input, .picker-heading .model-menu-item { min-width: 0; flex: 1; }
  .picker-heading .model-menu-item { width: auto; flex: 0 1 auto; font-size: var(--text-subsection); font-weight: var(--font-weight-semibold); padding-inline: var(--space-1); }
  .picker-heading .icon-control { margin-left: auto; }
  .provider { padding: 0 var(--space-1) var(--space-3); margin-bottom: var(--space-4); border-bottom: var(--border-width) solid var(--border-subtle); overflow-wrap: anywhere; }
  [role='menu'] { overflow-y: auto; max-height: min(45dvh, 22rem); }
  @media (max-width: 680px) {
    .browsing .preferences { display: none; }
    .picker.browsing { width: 18rem; }
    .catalog { width: 100%; }
  }
</style>
