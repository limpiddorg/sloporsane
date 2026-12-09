<script lang="ts">
  import { onMount, tick } from 'svelte';
  import Button from './Button.svelte';
  import { modal } from './ui/overlays';
  import { resize } from './ui/motion';
  import { confirmAction } from './ui/confirmation.svelte';
  import type { DaemonConnection, Payload } from './daemon';

  type Worktree = { path: string; branch?: string; bare?: boolean; prunable?: boolean; primary?: boolean;
    current?: boolean; opened?: boolean; deletable?: boolean };
  let { connection, info, mode, onclose }: {
    connection: DaemonConnection; info: Payload; mode: string; onclose: () => void;
  } = $props();
  let dialog: HTMLDialogElement;
  let entries = $state<Worktree[]>([]);
  let selected = $state('');
  let name = $state('');
  let creating = $state(false);
  let busy = $state(false);
  let changing = $state(false);
  let error = $state('');
  let disposed = false;
  let current = $derived(entries.find(item => item.path === selected));
  let writable = $derived(mode === 'slop' && !info.implementation_view && !info.active_implementation_id && !info.execution_workspace);

  onMount(() => {
    dialog.showModal(); void request('worktree.list');
    return () => { disposed = true; };
  });
  function close() {
    if (changing) return;
    dialog.close(); onclose();
  }
  async function beginCreation() {
    creating = true;
    await tick();
    dialog.querySelector<HTMLInputElement>('#worktree-name')?.focus();
  }
  async function request(type: string, fields: Payload = {}) {
    if (busy) return;
    error = ''; busy = true; changing = type !== 'worktree.list';
    try {
      const result = await connection.request(type, fields);
      if (disposed) return;
      if (result.type === 'worktree.switched') { changing = false; close(); return; }
      entries = (result.worktrees ?? []).filter((item: Worktree) => !item.bare && !item.prunable);
      selected = entries.find(item => item.current)?.path ?? entries[0]?.path ?? '';
    } catch (failure) { if (!disposed) error = failure instanceof Error ? failure.message : String(failure); }
    finally { busy = false; changing = false; }
  }
  async function remove() {
    const item = current;
    if (!writable || busy || !item?.deletable) return;
    if (await confirmAction(`Delete worktree?\nBranch: ${(item.branch ?? 'detached').replace(/^refs\/heads\//, '')}\n${item.path}`) && !disposed)
      await request('worktree.delete', { path: item.path });
  }
</script>

<dialog bind:this={dialog} use:modal class="ds-modal worktree-dialog" aria-labelledby="worktree-title"
  oncancel={event => { event.preventDefault(); if (creating && !changing) creating = false; else close(); }}>
  <div class="ds-dialog-resize" use:resize={{ throttle: false }}><div class="ds-dialog-content">
  <h2 id="worktree-title">Worktrees</h2>
  {#if error}<p role="alert">{error}</p>{/if}
  {#if busy}<p role="status">{changing ? 'Updating workspace…' : 'Loading worktrees…'}</p>{/if}
  {#if !writable}<p class="secondary">Creating, selecting and deleting worktrees requires Slop and no active Implement.</p>{/if}
  {#if creating}
    <form onsubmit={event => { event.preventDefault(); if (writable && name.trim()) void request('worktree.create', { name: name.trim() }); }}>
      <label for="worktree-name">Worktree name</label>
      <input id="worktree-name" bind:value={name} disabled={busy} />
      <p class="secondary">Create from committed HEAD. Local changes are not copied.</p>
      <div class="dialog-actions"><Button disabled={busy} onclick={() => creating = false}>Back</Button>
        <Button type="submit" disabled={busy || !writable || !name.trim()}>Create</Button></div>
    </form>
  {:else}
    <label for="worktree-list">Path · Branch · Status</label>
    <select id="worktree-list" aria-label="Worktrees" size="5" bind:value={selected} disabled={busy}
      onkeydown={event => { if (event.key === 'Enter' && writable && current) { event.preventDefault(); void request('worktree.switch', { path: selected }); } }}>
      {#each entries as item (item.path)}
        <option value={item.path}>{item.path} · {(item.branch ?? 'detached').replace(/^refs\/heads\//, '')}{item.current ? ' · Current' : item.opened ? ' · Opened in another session' : ''}</option>
      {/each}
    </select>
    <div class="dialog-actions">
      <Button disabled={busy || !writable} onclick={beginCreation}>New worktree</Button>
      <Button disabled={busy || !writable || !current} onclick={() => request('worktree.switch', { path: selected })}>Select</Button>
      <Button disabled={busy || !writable || !current?.deletable} onclick={remove}>Delete</Button>
      <Button disabled={busy} onclick={() => request('worktree.list')}>Refresh</Button>
    </div>
  {/if}
   <p class="secondary">Your conversation and inherited configuration are preserved.</p>
  <div class="dialog-actions"><Button disabled={changing} onclick={close}>Close</Button></div>
  </div></div>
</dialog>

<style>
  .worktree-dialog { width: min(46rem, calc(100vw - 2rem)); padding: var(--space-5); }
  select, input { width: 100%; margin-block: var(--space-2); }
  option { padding: var(--space-2); }
  .dialog-actions { flex-wrap: wrap; }
</style>
