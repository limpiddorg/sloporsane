<script lang="ts">
  import { tick } from 'svelte';
  import { floating } from './ui/overlays';
  import type { DaemonConnection, Payload } from './daemon';

  let { connection, info, ready }: { connection: DaemonConnection; info: Payload; ready: boolean } = $props();
  let root: HTMLDivElement;
  let trigger = $state<HTMLButtonElement>()!;
  let panel = $state<HTMLDivElement>();
  let open = $state(false);
  let loading = $state(false);
  let saving = $state(false);
  let failure = $state('');
  let preview = $state<string>();
  let latest = 0;
  let levels = $derived((info.reasoning_levels ?? []) as string[]);
  let selected = $derived(preview ?? info.reasoning);
  const id = $props.id();

  function close(focus = false) {
    open = false;
    if (!saving) preview = undefined;
    if (focus) trigger.focus();
  }
  async function toggle() {
    if (open) { close(); return; }
    open = true;
    failure = '';
    await tick();
    panel?.focus();
    if (info.reasoning_levels != null || loading) return;
    loading = true;
    try { await connection.request('reasoning.list'); }
    catch (error) { failure = error instanceof Error ? error.message : String(error); }
    finally { loading = false; }
  }
  async function select(index: number) {
    const reasoning = levels[index];
    if (!ready || !reasoning || (!saving && reasoning === info.reasoning)) { preview = undefined; return; }
    const request = ++latest;
    failure = '';
    preview = reasoning;
    saving = true;
    try { await connection.request('reasoning.set', { provider: info.provider, model: info.model, reasoning }); }
    catch (error) { if (request === latest) failure = error instanceof Error ? error.message : String(error); }
    finally { if (request === latest) { saving = false; preview = undefined; } }
  }
</script>

<svelte:window onpointerdown={event => { if (open && !root.contains(event.target as Node)) close(); }} />
<div class="reasoning-picker" bind:this={root} onfocusout={event => {
  if (open && event.relatedTarget && !root.contains(event.relatedTarget as Node)) close();
}}>
  <button bind:this={trigger} type="button" class="composer-model" aria-label="Set reasoning level" title={`Reasoning: ${selected || 'Default'}`}
    aria-expanded={open} aria-controls={open ? id : undefined} disabled={!ready || !info.model} onclick={toggle}>
    <span>{selected || 'Reasoning'}</span>
  </button>
  {#if open}
    <div bind:this={panel} {id} class="ds-menu reasoning-panel" role="dialog" aria-label="Reasoning settings" tabindex="-1"
      use:floating={{ anchor: trigger, side: 'top', align: 'end' }}
      onkeydown={event => { if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); close(true); } }}>
      {#if loading}<p role="status">Loading reasoning levels…</p>
      {:else if !levels.length && !failure}<p>No reasoning levels available.</p>
      {:else if levels.length}
        <label for={`${id}-level`}>Reasoning level: <strong>{selected || 'Default'}</strong></label>
        <input id={`${id}-level`} type="range" min="0" max={levels.length - 1} step="1"
          value={Math.max(0, levels.indexOf(selected))} aria-valuetext={selected}
          disabled={!ready || levels.length === 1} aria-busy={saving}
          oninput={event => { preview = levels[+event.currentTarget.value]; }}
          onchange={event => { void select(+event.currentTarget.value); }} />
        <div class="reasoning-levels" aria-hidden="true"><span>{levels[0]}</span><span>{levels.length > 1 ? levels.at(-1) : ''}</span></div>
      {/if}
      {#if failure}<p class="model-menu-error" role="alert">{failure}</p>{/if}
    </div>
  {/if}
</div>

<style>
  .reasoning-picker { flex: none; }
  .reasoning-panel { min-width: 13rem; padding: var(--space-3); }
  input { display: block; width: 100%; }
  .reasoning-levels { display: flex; justify-content: space-between; }
</style>
