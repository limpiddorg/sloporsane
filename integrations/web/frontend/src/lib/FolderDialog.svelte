<script lang="ts">
  import { onMount, tick } from 'svelte';
  import Button from './Button.svelte';
  import Icon from './ui/Icon.svelte';
  import { modal } from './ui/overlays';
  import type { DaemonConnection, Payload } from './daemon';
  let { connection, workspace, mode, onclose, onerror }: { connection: DaemonConnection; workspace: string; mode: string; onclose: () => void; onerror: (message: string) => void } = $props();
  let dialog: HTMLDialogElement;
  let entries = $state<Payload>();
  let path = $state('');
  let name = $state('');
  let creating = $state(false);
  let busy = $state(false);
  const canSelect = $derived(!busy && !!entries && path === entries.path);
  let error = $state('');
  let list = $state<HTMLDivElement>();
  let disposed = false;
  onMount(() => { dialog.showModal(); void browse(workspace); return () => { disposed = true; }; });
  async function browse(target: string, type = 'workspace.browse', fields: Payload = {}) {
    if (busy || !target) return;
    if (error) connection.clearError();
    busy = true; error = '';
    try {
      const reply = await connection.request(type, { path: target, ...fields });
      if (disposed) return;
      if (reply.type === 'worktree.switched') { dialog.close(); onclose(); return; }
      entries = reply; path = reply.path; creating = false; name = '';
      if (list) list.scrollTop = 0;
    } catch (failure) {
      if (disposed && type !== 'workspace.browse') onerror(String(failure));
      else error = String(failure);
    }
    finally { busy = false; }
  }
  function cancel() {
    if (creating && !busy) { creating = false; name = ''; error = ''; }
    else { dialog.close(); onclose(); }
  }
</script>

<dialog bind:this={dialog} class="ds-modal" use:modal aria-labelledby="folder-heading" oncancel={e => { e.preventDefault(); cancel(); }}>
  <h2 id="folder-heading">{creating ? 'New folder' : 'Choose workspace'}</h2>
  {#if creating}
    <p class="secondary">{path}/</p>
    <form onsubmit={e => { e.preventDefault(); void browse(path, 'workspace.mkdir', { name }); }}>
      <input id="folder-name" aria-label="Folder name" placeholder="Folder name" bind:value={name} disabled={busy} />
      <Button onclick={cancel}>{busy ? 'Close' : 'Cancel'}</Button>
      <Button type="submit" variant="primary" disabled={busy || !name.trim()}>Create</Button>
    </form>
  {:else}
    <form onsubmit={e => { e.preventDefault(); void browse(path); }}>
      <Button aria-label="Parent folder" disabled={busy || !entries || entries.path === entries.parent} onclick={() => browse(entries?.parent)}><Icon name="arrowUp" /></Button>
      <input aria-label="Folder path" bind:value={path} disabled={busy} />
      <Button type="submit" disabled={busy || !path}>Go</Button>
    </form>
    <header><span class="secondary">{entries?.folders?.length ?? 0} folders · {entries?.files?.length ?? 0} files</span>
      <Button disabled={!canSelect || mode !== 'slop'} title={mode !== 'slop' ? 'Switch to Slop to create a folder' : ''}
        onclick={async () => { creating = true; await tick(); dialog.querySelector<HTMLInputElement>('#folder-name')?.focus(); }}><Icon name="plus" />New folder</Button></header>
    <div class="folders" bind:this={list}>
      {#each entries?.folders ?? [] as folder}
        <button disabled={busy} onclick={() => browse(`${entries?.path === '/' ? '' : entries?.path}/${folder}`)}><Icon name="folder" />{folder}<Icon name="chevronRight" /></button>
      {/each}
      {#each entries?.files ?? [] as file}<button disabled><Icon name="file" />{file}</button>{/each}
      {#if entries && !entries.folders.length && !entries.files.length}<p class="secondary">This folder is empty.</p>{/if}
    </div>
    <div class="dialog-actions">
      <Button onclick={cancel}>{busy ? 'Close' : 'Cancel'}</Button>
      <Button class="select-folder" disabled={!canSelect} onclick={() => browse(path, 'workspace.switch')}>Select</Button>
      <Button variant="primary" disabled={!canSelect} onclick={() => browse(path, 'workspace.switch', { set_as_default: true })}>Select and set as default</Button>
    </div>
  {/if}
  {#if error}<p role="alert">{error}</p>{/if}
</dialog>

<style>
  dialog { --modal-width: 41rem; overflow-wrap: anywhere; }
  form, header { display: flex; align-items: center; gap: var(--space-3); margin-block: var(--space-5); justify-content: space-between; }
  input { flex: 1; min-width: 0; font-family: var(--font-code); }
  .folders { height: min(18rem, 42dvh); overflow: auto; border-block: 1px solid var(--border-default); }
  .folders button { display: flex; align-items: center; width: 100%; gap: var(--space-4); padding: var(--space-4); border: none; background: none; color: inherit; border-radius: var(--radius-sm); text-align: left; }
  .folders button:enabled:hover { background: var(--color-selected); }
  .folders button :global(.ds-icon:last-child) { margin-left: auto; }
  .dialog-actions :global(.select-folder) { background: var(--color-selected); }
</style>
