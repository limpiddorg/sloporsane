<script lang="ts">
  import { onMount, tick } from 'svelte';
  import Button from './Button.svelte';
  import Icon from './ui/Icon.svelte';
  import { modal } from './ui/overlays';
  import { resize } from './ui/motion';
  import type { DaemonConnection, Payload, WorktreeCleanup } from './daemon';

  type Tree = { path: string; branch?: string; primary?: boolean; current?: boolean; external?: boolean;
    selectable?: boolean; opened?: boolean; lastUsed?: number; locked?: boolean; dirty?: boolean };
  type Conversation = { id: string; title: string; current: boolean; running: boolean; remove: boolean };
  type Plan = { targets: Tree[]; primary: Tree; conversations: Conversation[]; changed: boolean; requiresLoss: boolean; confirmation: string };
  let { connection, info, mode, cleanup, onclose, onerror }: {
    connection: DaemonConnection; info: Payload; mode: string; cleanup?: WorktreeCleanup;
    onclose: () => void; onerror?: (message: string) => void;
  } = $props();
  let dialog: HTMLDialogElement;
  let entries = $state<Tree[]>([]);
  let selected = $state<string[]>([]);
  let measurement = $state<Payload>({});
  let sizeError = $state('');
  let name = $state('');
  let creating = $state(false);
  let busy = $state(false);
  let changing = $state(false);
  let error = $state('');
  let notice = $state('');
  let plan = $state<Plan>();
  let warning = $state(false);
  let deleteSessions = $state(false);
  let disposed = false;
  let writable = $derived(mode === 'slop' && !info.implementation_archive);
  let switchable = $derived(writable && !info.implementation_view && !info.active_implementation_id && !info.execution_workspace && !info.execution_model);
  let ordinary = $derived(plan?.conversations.filter(c => !c.remove) ?? []);
  let deleting = $derived(plan?.conversations.filter(c => c.remove) ?? []);
  let repository = $derived(entries.find(e => e.primary)?.path.split('/').pop());
  let generation = 0;
  onMount(() => {
    dialog.showModal();
    if (cleanup) {
      selected = cleanup.paths;
      void request('worktree.preview', { paths: selected });
      void measure(++generation);
    } else void request('worktree.list');
    return () => { disposed = true; generation++; };
  });
  function branch(item: Tree) { return item.branch?.replace(/^refs\/heads\//, '') || 'detached'; }
  function status(item: Tree) {
    return [item.current && 'Current', item.primary && 'Primary', item.external && 'External', !item.current && item.opened && 'Open in another session', item.locked && 'Git locked'].filter(Boolean).join(' · ');
  }
  function age(item: Tree) {
    if (item.current) return 'Now';
    if (!item.lastUsed) return 'Never';
    const minutes = Math.floor((Date.now() - item.lastUsed) / 60000);
    if (minutes < 1) return 'Just now';
    if (minutes < 60) return `${minutes} min ago`;
    if (minutes < 1440) return `${Math.floor(minutes / 60)} h ago`;
    return minutes < 2880 ? 'Yesterday' : `${Math.floor(minutes / 1440)} days ago`;
  }
  function size(paths: string[]) {
    const sizes: Record<string, number | null> = measurement.sizes ?? {};
    const known = paths.filter(path => sizes[path] != null);
    const pending = !sizeError && (!measurement.sizes || measurement.scan);
    if (paths.length && !known.length) return pending && paths.some(path => sizes[path] === undefined) ? '…' : 'Unavailable';
    const n = known.reduce((sum, path) => sum + sizes[path]!, 0);
    const incomplete = known.length !== paths.length || known.some(path => measurement.partial?.includes(path) || measurement.cached?.includes(path));
    return (incomplete ? '≈' : '') + (n >= 1e9 ? `${(n / 1e9).toFixed(1)} GB` : `${Math.ceil(n / 1e6)} MB`);
  }
  async function measure(current: number) {
    sizeError = '';
    try {
      let scan: string | undefined;
      do {
        const reply = await connection.request('worktree.sizes', { progressive: true, scan, cleanup: cleanup?.cleanup });
        if (generation !== current) return;
        measurement = reply;
        scan = reply.scan;
      } while (scan);
    } catch (failure) {
      if (generation === current) sizeError = String(failure);
    }
  }
  function close() {
    if (!cleanup && !busy && (plan || creating)) { plan = undefined; creating = warning = false; name = error = ''; return; }
    dialog.close();
    // A peer has one preview. Close immediately, but wait for an outstanding reply before advancing.
    if (!cleanup || !busy) onclose();
  }
  async function request(type: string, fields: Payload = {}) {
    if (busy) return;
    const moved = deleteSessions ? 0 : ordinary.length;
    const removed = deleting.length + (deleteSessions ? ordinary.length : 0);
    if (type === 'worktree.remove') plan = undefined;
    busy = true; changing = type !== 'worktree.list'; error = notice = '';
    try {
      const result = await connection.request(type, { ...fields, cleanup: cleanup?.cleanup });
      if (disposed || !dialog.open) {
        if (result.error) onerror?.(result.error);
        if (result.changed) onerror?.('Worktrees changed. Nothing was deleted. Review the selection again.');
        return;
      }
      if (result.type === 'worktree.switched') { dialog.close(); onclose(); return; }
      if (result.type === 'worktree.previewed') {
        plan = result as Plan; deleteSessions = warning = false; busy = false;
        await tick(); dialog.querySelector<HTMLButtonElement>('#cancel-delete')?.focus(); return;
      }
      if (result.type === 'worktree.deleted') {
        if (cleanup) { error = result.error; if (!error) dialog.close(); return; }
        notice = `${result.deleted} deleted · ${size(selected.slice(0, result.deleted))} freed · ${moved} moved to Primary` + (removed ? ` · ${removed} sessions deleted` : '');
        error = result.error; selected = []; plan = undefined; warning = false;
      }
      entries = result.worktrees;
      void measure(++generation);
    } catch (failure) {
      if (disposed || !dialog.open) { if (changing && type !== 'worktree.preview') onerror?.(String(failure)); return; }
      error = String(failure); plan = undefined; warning = false;
    }
    finally {
      busy = changing = false;
      if (cleanup && !disposed && !dialog.open) onclose();
    }
  }
  async function confirm() {
    if (!plan) return;
    if (!warning && (plan.requiresLoss || deleteSessions)) {
      warning = true; await tick(); dialog.querySelector<HTMLButtonElement>('#cancel-delete')?.focus();
    } else await request('worktree.remove', { paths: selected, confirmation: plan.confirmation, acceptLoss: warning, deleteSessions });
  }
</script>

{#snippet trash(label: string, action: () => void)}
  <button class="trash" aria-label={label} title={label} disabled={!writable || busy} onclick={action}><Icon name="trash" /></button>
{/snippet}
<dialog bind:this={dialog} use:modal class="ds-modal worktree-dialog" class:compact={plan || creating || cleanup} aria-label="Worktrees"
  oncancel={e => { e.preventDefault(); close(); }}>
  <div class="ds-dialog-resize" use:resize={{ throttle: false }}><div class="ds-dialog-content">
  {#if plan}
    <h2 id="tree-heading">{warning ? 'Confirm permanent deletion' : `Delete ${selected.length} worktree${selected.length === 1 ? '' : 's'}?`}</h2>
    {#if cleanup}<p>The conversation was deleted. Cancel to keep its worktrees.</p>{/if}
    {#if warning}
      {#if plan.targets.some(t => t.dirty)}
        <h3>Discard uncommitted changes?</h3><p>Uncommitted changes in these worktrees will be permanently lost.</p>
        {#each plan.targets.filter(t => t.dirty) as target}<strong>{branch(target)}</strong><p class="secondary">{target.path}</p>{/each}
      {/if}
    {:else}
      {#if plan.changed}<p role="alert">The selection changed. Review the updated list before deleting.</p>{/if}
      <p class="secondary">{size(selected)} on disk. Git branches will be kept.</p>
      {#each plan.targets as item}<div class="detail"><span>{size([item.path])}</span><strong>{branch(item)}</strong><div class="secondary">{item.path}</div></div>{/each}
      {#if ordinary.length}
        <label class="delete-sessions"><input type="checkbox" bind:checked={deleteSessions} />Delete sessions on those worktrees</label>
      {:else}<p class="secondary">No conversations will move.</p>{/if}
    {/if}
    {#if ordinary.length && (!warning || deleteSessions)}
      {#if deleteSessions}<h3>These sessions and their history will be permanently deleted:</h3>
      {:else}
        <h3>{ordinary.length} conversation{ordinary.length === 1 ? '' : 's'} will move to <span class="tag">Primary</span></h3>
        <p class="secondary">{branch(plan.primary)} · {plan.primary.path}</p>
      {/if}
      {#each ordinary as item}<div class="conversation">{item.title}{#if item.current}<span class="tag">Current</span>{/if}</div>{/each}
    {/if}
    {#if deleting.length}<h3>Sessions with active implementations cannot move and will be permanently deleted with their history:</h3>{/if}
    {#each deleting as item}<div class="conversation">{item.title}{#if item.current}<span class="tag">Current</span>{/if}</div>{/each}
    {#if plan.conversations.some(c => c.running)}<p class="tag">Running tasks in affected conversations will be stopped.</p>{/if}
    <footer><Button id="cancel-delete" disabled={busy} onclick={close}>Cancel</Button>{@render trash(warning ? 'Confirm permanent deletion' : 'Confirm deletion', confirm)}</footer>
  {:else if cleanup}
    <h2 id="tree-heading">Worktrees created by the deleted conversation</h2>
    <footer><Button onclick={close}>Close</Button></footer>
  {:else if creating}
    <form onsubmit={e => { e.preventDefault(); if (name.trim()) void request('worktree.create', { name: name.trim() }); }}>
      <h2 id="tree-heading">New worktree</h2>
      <label for="worktree-name">Worktree name</label><input id="worktree-name" bind:value={name} disabled={busy} />
      <p class="secondary">Create {name ? `sos/${name}` : 'a branch'} from committed HEAD and switch to it. Local changes are not copied.</p>
      <footer><Button onclick={close}>{busy ? 'Close' : 'Cancel'}</Button><Button variant="primary" type="submit" disabled={busy || !switchable || !name.trim()}>Create</Button></footer>
    </form>
  {:else}
    <header><div><h2 id="tree-heading">Worktrees</h2>
      <div class="secondary">{repository ?? ''} · {entries.length} worktrees · {size(entries.map(e => e.path))} on disk</div></div>
      <Button disabled={!switchable || busy} onclick={async () => { creating = true; await tick(); dialog.querySelector<HTMLInputElement>('#worktree-name')?.focus(); }}><Icon name="plus" />New worktree</Button>
    </header>
    <p class="secondary">Switching worktrees automatically updates your working directory.</p>
    {#if !writable}<p class="secondary">Worktree actions require Slop.</p>{/if}
    <div class="grid columns"><span>Branch</span><span>Last used ↓</span><span>Size</span></div>
    <div class="rows">
      {#each entries as item (item.path)}
        <div class="row" class:marked={selected.includes(item.path)}>
          {#if item.selectable}<input type="checkbox" aria-label={`Select ${branch(item)}`} disabled={!writable || busy} value={item.path} bind:group={selected} />
          {:else}<Icon name="lock" size="sm" />{/if}
          <button class="grid" title={item.path} disabled={busy || !switchable} onclick={() => request('worktree.switch', { path: item.path })}>
            <span class="branch"><Icon name="branch" size="sm" />{branch(item)}<span class="tag">{status(item)}</span></span>
            <span class="secondary">{age(item)}</span><span title={measurement.errors?.[item.path]}>{size([item.path])}</span>
          </button>
        </div>
      {/each}
    </div>
    {#if sizeError}<p role="status">Disk usage: {sizeError}</p>{/if}
    <footer>
      {#if selected.length}<strong>{selected.length} selected · {size(selected)}</strong>
        <Button variant="ghost" disabled={busy} onclick={() => selected = []}>Clear selection</Button>
        {@render trash('Delete selected worktrees', () => request('worktree.preview', { paths: selected }))}
      {:else}<span class="secondary">{notice || 'Primary and external worktrees are protected.'}</span>{/if}
      {#if busy || !selected.length}<Button onclick={close}>Close</Button>{/if}
    </footer>
  {/if}
  {#if busy}<p role="status">{changing ? 'Updating workspace…' : 'Loading worktrees…'}</p>{/if}
  {#if error}<p role="alert">{error}</p>{/if}
  </div></div>
</dialog>

<style>
  dialog { --modal-width: 53rem; overflow-wrap: anywhere; font-variant-numeric: tabular-nums; }
  dialog.compact { --modal-width: 33rem; }
  header, footer, .branch, .row, .conversation { display: flex; align-items: center; gap: var(--space-4); }
  header, .conversation { justify-content: space-between; }
  header h2 { margin: 0; }
  h3, footer { margin-top: var(--space-5); }
  footer { justify-content: flex-end; flex-wrap: wrap; }
  footer strong, footer span { margin-right: auto; }
  .detail, .row { border-bottom: 1px solid var(--border-subtle); }
  .detail, .conversation { padding-block: var(--space-3); }
  .detail > span { float: right; }
  .conversation { color: var(--color-info); }
  .tag { color: var(--color-attention); font-size: var(--text-description); }
  .grid { display: grid; grid-template-columns: minmax(0, 1fr) 8rem 6rem; align-items: center; text-align: left; }
  .grid > :last-child { text-align: right; }
  .columns { padding: var(--space-3) var(--space-4) var(--space-3) var(--space-10); background: var(--color-inspection); color: var(--color-text-secondary); font-size: var(--text-description); }
  .rows { max-height: 48dvh; overflow: auto; }
  .row { padding-inline: var(--space-4); }
  .delete-sessions { display: flex; align-items: center; gap: var(--space-3); margin-top: var(--space-5); cursor: pointer; }
  input[type=checkbox] { margin: 0; flex: none; width: 1rem; height: 1rem; accent-color: var(--color-text-primary); }
  .row button { min-width: 0; flex: 1; background: none; color: inherit; border: 0; padding: var(--space-5) 0; }
  .row:hover { background: var(--color-hover); }
  .row.marked { background: var(--color-selected); }
  .branch { flex-wrap: wrap; gap: var(--space-3); }
  .trash { display: grid; place-items: center; border: 0; border-radius: var(--radius-sm); color: var(--color-slop); background: color-mix(in srgb, currentColor 14%, transparent); width: 2.4rem; height: 2.4rem; }
  .trash:hover { background: color-mix(in srgb, currentColor 22%, transparent); }
  [role=alert] { white-space: pre-line; color: var(--color-attention); }
  #worktree-name { display: block; width: 100%; margin-top: var(--space-3); }
  @media(max-width: 38rem) { .grid { grid-template-columns: 1fr 5rem; } .grid > :nth-child(2) { grid-row: 2; } .branch { display: block; } .tag { display: block; } }
</style>
