<script lang="ts">
  import type { DaemonConnection, Payload } from './daemon';
  import Button from './Button.svelte';
  import FeatureDialog from './FeatureDialog.svelte';
  import Icon from './ui/Icon.svelte';
  import PacePicker from './ui/PacePicker.svelte';

  type Summary = { id: string; scope: string; title: string; description: string; date: string; sourceSession: string };
  type Memory = Summary & { content: string };
  let { connection, ready, repository }: { connection: DaemonConnection; ready: boolean; repository?: string } = $props();
  const scopes = [{ value: 'global', label: 'Global' }, { value: 'repository', label: 'Repository' }];
  let selection = $state.raw({ scope: 'global', id: '' });
  const { scope, id } = $derived(selection);
  let memories = $state.raw<Summary[]>([]);
  let detail = $state.raw<Memory>();
  let draft = $state<Memory>();
  let confirming = $state(false), busy = $state(false), error = $state('');
  let loading = $state(false);
  let section: HTMLElement;
  const location = $derived(scope === 'global' ? 'All repositories and workspaces' : `${repository || 'Current repository'} · All worktrees`);
  function date(value: string) {
    return new Date(value).toLocaleDateString(undefined, { day: 'numeric', month: 'short', year: 'numeric' });
  }
  function confirmedMemory(reply: Payload, type: string): Memory {
    const item = reply.memory;
    if (reply.type !== type || item?.id !== id || item.scope !== scope || typeof item.content !== 'string')
      throw new Error('The daemon did not return the requested memory.');
    return item;
  }

  $effect(() => {
    if (!ready) return;
    const { scope, id } = selection;
    let active = true;
    loading = true; error = '';
    const request = id ? connection.request('memory.read', { id }) : connection.request('memory.list', { scope });
    void request.then(reply => {
      if (!active) return;
      if (id) detail = confirmedMemory(reply, 'memory.detail');
      else if (reply.type === 'memory.listed' && reply.scope === scope && Array.isArray(reply.memories)) memories = reply.memories;
      else throw new Error('Could not load memories.');
    }).catch(reason => {
      if (active) error = reason instanceof Error ? reason.message : String(reason);
    }).finally(() => { if (active) loading = false; });
    return () => { active = false; loading = false; };
  });

  function show(id = '', nextScope = scope) {
    selection = { scope: nextScope, id };
    detail = undefined; error = '';
    section?.parentElement?.scrollTo(0, 0);
  }
  async function change() {
    if (!detail || !ready || busy) return;
    busy = true; error = '';
    try {
      if (draft) {
        const { title, description, content } = draft;
        const reply = await connection.request('memory.update', { id, title, description, content });
        detail = confirmedMemory(reply, 'memory.saved'); draft = undefined;
        section?.parentElement?.scrollTo(0, 0);
      } else if (confirming) {
        const reply = await connection.request('memory.delete', { id });
        if (reply.type !== 'memory.deleted' || reply.id !== id) throw new Error('The daemon did not confirm deletion.');
        confirming = false; show();
      }
    } catch (reason) { error = reason instanceof Error ? reason.message : String(reason); }
    finally { busy = false; }
  }
</script>

<section bind:this={section} class="settings-section" aria-label="Memory">
  {#if !ready}<p class="secondary">Memory is unavailable while SOS is reconnecting or busy.</p>{/if}
  {#if draft}
    <h3>Edit memory</h3>
    <p class="secondary">{location}</p>
    <label>Title<input bind:value={draft.title} disabled={busy} /></label>
    <label>Summary<textarea rows="2" bind:value={draft.description} disabled={busy}></textarea></label>
    <label>Content<textarea rows="6" bind:value={draft.content} disabled={busy}></textarea></label>
    <p class="secondary">Updates this memory for all sessions.</p>
    {#if error}<p role="alert">{error}</p>{/if}
    <div class="actions">
      <Button disabled={busy} onclick={() => { draft = undefined; error = ''; }}>Cancel</Button>
      <Button variant="primary" loading={busy} disabled={!ready} onclick={change}>Save</Button>
    </div>
  {:else}
    <PacePicker label="Memory scope" options={scopes} bind:value={() => scope, value => show('', value)} disabled={!ready || confirming} />
    {#if id}
      <div class="actions">
        <Button onclick={() => show()}>Back</Button>
        {#if detail && !loading}
          <Button disabled={!ready || busy} onclick={() => draft = { ...detail! }}>Edit</Button>
          <button class="icon-control trash" type="button" title="Delete memory" aria-label="Delete memory" disabled={!ready || busy}
            onclick={() => confirming = true}><Icon name="trash" /></button>
        {/if}
      </div>
    {:else}<p class="secondary">{location}</p>{/if}
    {#if loading && !confirming}<p role="status">Loading {id ? 'memory' : 'memories'}…</p>
    {:else if error && !confirming}
      <p role="alert">{error}</p>
      <Button disabled={!ready} onclick={() => show(id)}>Retry</Button>
    {:else if detail}
      <h3>{detail.title}</h3>
      <p class="secondary">{location} · <time datetime={detail.date}>{date(detail.date)}</time>{#if detail.sourceSession} · Session: {detail.sourceSession}{/if}</p>
      <p>{detail.description}</p>
      <p class="plain-message">{detail.content}</p>
      {#if confirming}
        <FeatureDialog title="Delete memory?" {busy} showClose={false} onclose={() => { confirming = false; error = ''; }}>
          <p>“{detail.title}” will be deleted for all sessions {scope === 'global' ? 'in all workspaces' : `and worktrees in ${repository || 'this repository'}`}.</p>
          <p class="secondary">This cannot be undone. Conversation history stays intact.</p>
          {#if error}<p role="alert">{error}</p>{/if}
          {#snippet actions()}
            <Button disabled={busy} onclick={() => { confirming = false; error = ''; }}>Cancel</Button>
            <button type="button" class="icon-control trash" title="Delete memory" aria-label="Delete memory" disabled={busy || !ready}
              onclick={change}><Icon name="trash" /></button>
          {/snippet}
        </FeatureDialog>
      {/if}
    {:else if ready}
      {#each memories as item (item.id)}
        <button type="button" class="memory-row" onclick={() => show(item.id)}>
          <span><strong>{item.title}</strong><span>{item.description}</span><small><time datetime={item.date}>{date(item.date)}</time></small></span>
          <Icon name="chevronRight" size="sm" />
        </button>
      {:else}<p class="secondary">No memories yet.</p>{/each}
    {/if}
  {/if}
</section>

<style>
  section { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-5); overflow-wrap: anywhere; }
  .secondary { font-size: var(--text-control); }
  section :global(.pace-picker) { width: 100%; padding: var(--space-1); border-radius: var(--radius-sm); }
  section :global(.pace-choice.control) { border-radius: var(--radius-sm); padding-inline: var(--space-3); }
  section :global(.pace-choice:has(:checked)) { background: var(--color-selected); box-shadow: none; }
  .memory-row { display: flex; align-items: center; gap: var(--space-3); border: var(--border-width) solid var(--border-subtle); border-radius: var(--radius-sm); padding: var(--space-5); text-align: left; color: var(--color-text-secondary); background: var(--color-inspection); font-size: var(--text-control); }
  .memory-row:hover { background: var(--color-hover); }
  .memory-row > span { flex: 1; display: grid; gap: var(--space-2); }
  strong { color: var(--color-text-primary); font-size: var(--text-body); font-weight: var(--font-weight-medium); }
  small { margin-top: var(--space-3); font-size: var(--text-metadata); }
  .actions { display: flex; justify-content: flex-end; align-items: center; gap: var(--space-3); }
  .actions:has(.trash) :global(button:first-child), .actions :global(button:only-child) { margin-right: auto; }
  label { display: grid; gap: var(--space-2); font-size: var(--text-control); }
  label input, label textarea { width: 100%; min-width: 0; resize: vertical; padding: var(--space-4); background: var(--color-inspection); }
</style>
