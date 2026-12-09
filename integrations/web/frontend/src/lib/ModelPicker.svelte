<script lang="ts">
  import { tick } from 'svelte';
  import Icon from './ui/Icon.svelte';
  import { floating, menuKeys } from './ui/overlays';
  import { reveal } from './ui/motion';
  import type { DaemonConnection, Payload } from './daemon';

  let { connection, info, ready, onsettings, onselect }: {
    connection: DaemonConnection; info: Payload; ready: boolean;
    onsettings: () => void; onselect: (provider: string, model: string) => Promise<boolean>;
  } = $props();
  let root: HTMLDivElement;
  let trigger = $state<HTMLButtonElement>()!;
  let menu = $state<HTMLDivElement>();
  let open = $state(false);
  let loading = $state(false);
  let selecting = $state(false);
  let models = $state<Payload[]>([]);
  let failure = $state('');
  let generation = 0;
  const menuId = $props.id();

  function close(restoreFocus = false) {
    open = false; generation++;
    if (restoreFocus) trigger.focus();
  }
  async function load() {
    const current = ++generation, provider = info.provider;
    loading = true; failure = ''; models = [];
    try {
      const result = await connection.request('model.list');
      if (!open || current !== generation) return;
      // Catalog order is authoritative: newest for API catalogs, priority for Codex.
      models = (result.models ?? []).filter((item: Payload) => !provider || item.provider === provider).slice(0, 3);
      // Custom-provider errors carry display names, not stable provider IDs.
      failure = (result.errors ?? []).map((item: Payload) => `${item.provider}: ${item.error}`).join('\n');
    } catch (error) {
      if (open && current === generation) failure = error instanceof Error ? error.message : String(error);
    } finally {
      if (open && current === generation) {
        loading = false;
        await tick();
        if (document.activeElement === menu) items()[0]?.focus();
      }
    }
  }
  async function toggle() {
    if (open) { close(); return; }
    open = true;
    void load();
    await tick();
    menu?.focus();
  }
  function items() { return Array.from(menu?.querySelectorAll<HTMLButtonElement>('button:not(:disabled)') ?? []); }
  async function select(item: Payload) {
    if (selecting) return;
    if (item.provider === info.provider && item.model === info.model) { close(true); return; }
    selecting = true;
    const current = generation;
    try { if (await onselect(item.provider, item.model) && current === generation) close(true); }
    finally { selecting = false; }
  }
</script>

<svelte:window onpointerdown={event => { if (open && !root.contains(event.target as Node)) close(); }} />
<div class="model-picker" bind:this={root} onfocusout={event => {
  if (open && event.relatedTarget && !root.contains(event.relatedTarget as Node)) close();
}}>
  <button bind:this={trigger} type="button" class="composer-model" aria-label="Select model"
    aria-haspopup="menu" aria-expanded={open} aria-controls={open ? menuId : undefined}
    title={`${info.model ?? 'Select model'}${info.reasoning ? ` · ${info.reasoning}` : ''}`}
    onclick={toggle} onkeydown={event => {
      if (event.key === 'ArrowDown' || event.key === 'ArrowUp') { event.preventDefault(); if (!open) void toggle(); else items()[0]?.focus(); }
    }}>
    <span>{info.model?.split('/').at(-1) || 'Select model'}</span>
    <Icon name="chevronDown" size="sm" />
  </button>
  {#if open}
    <div bind:this={menu} id={menuId} class="model-menu ds-menu" role="menu" aria-label="Models" tabindex="-1"
      use:floating={{ anchor: trigger, side: 'top', align: 'end' }} use:menuKeys={close} transition:reveal>
      <p class="model-menu-heading" role="presentation">Models</p>
      {#if loading}<p class="model-menu-message" role="status">Loading models…</p>
      {:else}
        {#each models as item (`${item.provider}/${item.model}`)}
          <button type="button" class="model-menu-item" role="menuitemradio" tabindex="-1"
            aria-checked={item.provider === info.provider && item.model === info.model} title={item.model}
            disabled={!ready || selecting} onclick={() => select(item)}>
            <span>{item.model.split('/').at(-1)}</span>
            {#if item.provider === info.provider && item.model === info.model}
              <Icon name="check" />
            {/if}
          </button>
        {/each}
        {#if failure}<p class="model-menu-message model-menu-error" role="alert">{failure}</p>
          <button type="button" class="model-menu-item" role="menuitem" tabindex="-1" disabled={!ready || selecting} onclick={load}>Retry</button>
        {:else if !models.length}<p class="model-menu-message">No models available. Connect a provider in Settings.</p>{/if}
      {/if}
      <div class="model-menu-footer" role="presentation">
        <button type="button" class="model-menu-item" role="menuitem" tabindex="-1" onclick={() => { close(true); onsettings(); }}>Settings</button>
      </div>
    </div>
  {/if}
</div>
