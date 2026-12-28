<script module lang="ts">
  import type { MemoryMode } from './protocol';

  const modes = [
    { value: 'off', label: 'Off', description: 'The model cannot read or change memories.' },
    { value: 'read_only', label: 'Read only', description: 'The model can read but not change memories.' },
    { value: 'read_write', label: 'Read & Write', description: 'The model can read, save, update and delete memories.' },
  ] as const;
  export function memoryChoice(mode?: string) {
    return modes.find(item => item.value === mode) ?? modes[0];
  }
  export { book };
</script>

<script lang="ts">
  import { onMount } from 'svelte';
  import Icon from './ui/Icon.svelte';
  import { modal } from './ui/overlays';

  let { mode, subtitle, ready = true, onselect, onclose, onmanage }: {
    mode?: string; subtitle: string; ready?: boolean;
    onselect: (mode: MemoryMode) => void | Promise<void>; onclose: () => void; onmanage?: () => void;
  } = $props();
  const current = $derived(memoryChoice(mode));
  let dialog: HTMLDialogElement;
  let busy = $state(false), error = $state('');

  onMount(() => dialog.showModal());

  async function select(memoryMode: MemoryMode) {
    busy = true; error = '';
    try {
      await onselect(memoryMode);
      dialog.close();
    } catch (reason) { error = reason instanceof Error ? reason.message : String(reason); }
    finally { busy = false; }
  }
</script>

{#snippet book(value: MemoryMode)}
  <svg aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6"
    stroke-linejoin="round" stroke-linecap="round" class:off={value === 'off'}>
    {#if value === 'off'}
      <path d="M2 2l20 20M2 6v12q6-1 10 2v-4m0-7V6q4-3 10-2v14M7 4q3 0 5 2" />
    {:else}
      <path d="M22 10V4Q16 3 12 6 8 3 2 4v14q6-1 10 2V6" />
      {#if value === 'read_only'}
        <path d="M13 17q5-9 10 0-5 9-10 0Z" /><circle cx="18" cy="17" r="1" />
      {:else}
        <path d="M14 22l1-4 6-6 2 2-6 7Z M19 14l2 2" />
      {/if}
    {/if}
  </svg>
{/snippet}

<dialog bind:this={dialog} use:modal class="ds-modal" class:conversation={!!onmanage} aria-label="Memory" {onclose} oncancel={event => { if (busy) event.preventDefault(); }}>
  <header><h2>Memory</h2><button class="icon-control" type="button" aria-label="Close memory" disabled={busy}
    onclick={() => dialog.close()}><Icon name="close" /></button></header>
  <p class="secondary">{subtitle}</p>
  <div aria-busy={busy}>
    {#each modes as item}
      <button class="option" type="button" aria-label={item.label} aria-pressed={current === item} disabled={busy || !ready || mode === undefined}
        onclick={() => select(item.value)}>
        {@render book(item.value)}
        <span>{item.label}{#if current === item}<small>Current</small>{/if}<span class="secondary">{item.description}</span></span>
      </button>
    {/each}
  </div>
  {#if error}<p role="alert">{error}</p>{/if}
  {#if onmanage}
    <footer><button class="option" type="button" disabled={busy} onclick={() => { dialog.close(); onmanage?.(); }}>
      <Icon name="book" />Manage memories<Icon name="chevronRight" size="sm" />
    </button></footer>
  {/if}
</dialog>

<style>
  svg { flex: none; width: var(--icon-lg); height: var(--icon-lg); color: var(--color-memory); }
  .conversation svg:not(.off) { color: var(--color-info); }
  svg.off { color: var(--color-text-muted); }
  dialog { --modal-width: 25rem; padding: var(--space-5); overflow-wrap: anywhere; }
  header, .option { display: flex; align-items: center; gap: var(--space-4); }
  header { justify-content: space-between; }
  .option { width: 100%; padding: var(--space-4); background: transparent; border: 0; border-radius: var(--radius-sm); text-align: left; color: inherit; }
  .option:hover:not(:disabled) { background: var(--color-hover); }
  .option[aria-pressed] { align-items: flex-start; }
  .option[aria-pressed=true] { background: var(--color-selected); }
  .option > span { flex: 1; }
  .secondary { display: block; margin-top: var(--space-2); font-size: var(--text-description); }
  small { float: right; color: var(--color-text-secondary); }
  footer { padding-top: var(--space-2); border-top: var(--border-width) solid var(--border-default); }
  footer :global(.ds-icon:last-child) { margin-left: auto; }
</style>
