<script lang="ts">
  import { onMount, tick } from 'svelte';
  import Button from './Button.svelte';
  import { modal } from './ui/overlays';
  import type { DaemonConnection, Payload } from './daemon';
  import { renderWalkthrough } from '../walkthrough/viewer.js';

  type Revision = {id: number; version: number; title: string};
  type Commit = {hash: string; date: string; subject: string};
  let { connection, onclose }: { connection: DaemonConnection; onclose: () => void } = $props();
  let dialog: HTMLDialogElement;
  let entries = $state<Revision[]>([]);
  let scope = $state('branch');
  let selected = $state(0);
  let current = $derived(entries[selected]);
  let target = $state('');
  let branch = $state('');
  let resume = $state<Revision & {base: string}>();
  let preview = $state<Payload>();
  let query = $state('');
  let search = $state('');
  let head = '';
  let commits = $state<Commit[]>([]);
  let more = $state(false);
  let historyList = $state<HTMLDivElement>();
  let base = $state('');
  let busy = $state('');
  let error = $state('');
  let result = $state.raw<Payload>();
  let disposed = false;

  onMount(() => {
    dialog.showModal(); void request('list');
    return () => { disposed = true; };
  });
  async function request(action: string, offset = 0) {
    if (busy) return;
    busy = ['generate', 'update'].includes(action) ? 'Generating walkthrough…' : 'Loading…';
    error = '';
    const revision = scope === 'existing' ? current : scope === 'resume' ? resume : undefined;
    const params: Payload = {action};
    if (action === 'history') Object.assign(params, {query: offset ? search : query.trim(), offset, base: offset ? head : ''});
    else if (action !== 'list') {
      Object.assign(params, {scope, base: base.trim()});
      if (revision) Object.assign(params, {id: revision.id, version: revision.version});
      if (preview) params.confirmation = preview.confirmation;
    }
    try {
      const reply = await connection.request('walkthrough', params);
      if (disposed) return;
      if (reply.document) result = reply;
      else if (reply.preview) preview = reply.preview;
      else if (reply.commits) {
        commits = offset ? [...commits, ...reply.commits] : reply.commits;
        more = reply.more; head = reply.head; search = params.query;
        await tick();
        if (!offset && historyList) historyList.scrollTop = 0;
      }
      else {
        entries = reply.entries;
        selected = 0;
        branch = reply.branch || 'Detached HEAD';
        resume = reply.resume;
        if (scope !== 'existing') scope = resume ? 'resume' : 'branch';
        target = reply.target;
        base = scope === 'branch' ? target : '';
      }
    } catch (failure) { if (!disposed) error = failure instanceof Error ? failure.message : String(failure); }
    finally { busy = ''; }
  }
  function back() {
    result = undefined; preview = undefined; scope = 'existing'; void request('list');
  }
  function chooseScope(value: string) {
    scope = value; base = scope === 'branch' ? target : ''; error = '';
    if (scope === 'since') { commits = []; more = false; query = ''; void request('history'); }
  }
  function navigate(event: KeyboardEvent, index: number) {
    if (event.key !== 'ArrowDown' && event.key !== 'ArrowUp') return;
    event.preventDefault();
    const next = index + (event.key === 'ArrowDown' ? 1 : -1);
    if (next < 0) dialog.querySelector<HTMLInputElement>('#search')?.focus();
    else historyList?.querySelectorAll('button')[next]?.focus();
  }
  function close() { dialog.close(); onclose(); }
</script>

<dialog bind:this={dialog} use:modal class="ds-modal walkthrough" class:reading={result} aria-label="Walkthrough"
  oncancel={event => { event.preventDefault(); if (preview && !result && !busy) { preview = undefined; error = ''; } else close(); }}>
  {#if result}
    <div class="toolbar">
      <Button onclick={back}>Versions</Button>
      {#if result.unchanged}<span role="status">No new changes.</span>{/if}
      <Button onclick={close}>Close</Button>
    </div>
    <div class="reader"><div use:renderWalkthrough={result.document}></div></div>
  {:else}
    <div class="ds-dialog-content">
      <h2>Walkthrough</h2>
      {#if preview}
        <p>Since <code>{preview.base.slice(0, 8)}</code> · {preview.subject}</p>
        <p>Commits: {preview.commits} · Changed files: {preview.files} · +{preview.added} −{preview.removed}</p>
        <p class="secondary">Includes uncommitted changes.</p>
        {#if preview.unchanged}<p>No new changes.</p>{/if}
      {:else}
      <label for="scope">Changes to explain</label>
      <select id="scope" bind:value={scope} disabled={!!busy} onchange={event => chooseScope(event.currentTarget.value)}>
        {#if resume}<option value="resume">Continue · {resume.title} · v{resume.version}</option>{/if}
        <option value="branch">Current branch</option>
        <option value="since">Since commit</option>
        <option value="local">Uncommitted changes</option>
        <option value="existing">Existing walkthrough</option>
      </select>
      {#if scope === 'resume' && resume}
        <p>{branch} · Since <code>{resume.base.slice(0, 8)}</code></p>
        <p class="secondary">Update the last walkthrough with changes since v{resume.version}.</p>
        {#if error || base}<label for="base">Confirm starting commit</label><input id="base" bind:value={base} disabled={!!busy} />{/if}
      {:else if scope === 'since'}
        <p class="secondary">{branch} · Includes uncommitted changes.</p>
        <form onsubmit={event => { event.preventDefault(); void request('history'); }}>
          <input id="search" aria-label="Search commits" placeholder="Search messages or paste a commit hash" bind:value={query}
            onkeydown={event => navigate(event, -1)} disabled={!!busy} />
          <Button type="submit" disabled={!!busy}>Search</Button>
        </form>
        <div class="commits" bind:this={historyList}>
          {#each commits as commit, index}
            <button disabled={!!busy} onkeydown={event => navigate(event, index)} onclick={() => { base = commit.hash; void request('preview'); }}>
              <code>{commit.hash.slice(0, 8)}</code><span>{commit.subject}</span><small>{commit.date}</small>
            </button>
          {/each}
          {#if more}<button disabled={!!busy} onkeydown={event => navigate(event, commits.length)} onclick={() => request('history', commits.length)}>Load older commits</button>{/if}
          {#if !commits.length && !busy && !error}<p class="secondary">No matching commits.</p>{/if}
        </div>
      {:else if scope === 'existing'}
        {#if entries.length}
          <label for="version">Saved version</label>
          <select id="version" bind:value={selected} disabled={!!busy} onchange={() => { base = ''; error = ''; }}>
            {#each entries as entry, index}<option value={index}>{entry.title} · v{entry.version}</option>{/each}
          </select>
          {#if current && entries.find(item => item.id === current.id) === current}
            <label for="base">Starting commit for update (blank keeps the original)</label>
            <input id="base" bind:value={base} disabled={!!busy} />
          {/if}
        {:else if !busy}<p class="secondary">No saved walkthroughs yet.</p>{/if}
      {:else if scope === 'branch'}
        <label for="base">Target branch</label>
        <input id="base" bind:value={base} disabled={!!busy} />
        <p class="secondary">Includes local changes.</p>
      {/if}
      {/if}
      {#if error}<p role="alert">{error}</p>{/if}
      {#if busy}<p role="status">{busy}</p>{/if}
      <div class="dialog-actions">
        {#if preview}
          <Button disabled={!!busy} onclick={() => { preview = undefined; error = ''; }}>Back</Button>
          <Button variant="primary" disabled={!!busy} onclick={() => request(scope === 'resume' ? 'update' : 'generate')}>
            {preview.unchanged ? 'Open saved version' : scope === 'resume' ? 'Update' : 'Generate'}
          </Button>
        {:else}
        <Button onclick={close}>Close</Button>
        {#if scope === 'resume'}
          <Button disabled={!!busy} onclick={() => request('preview')}>Preview</Button>
        {:else if scope === 'existing'}
          {#if current && entries.find(item => item.id === current.id) === current}
            <Button disabled={!!busy} onclick={() => request('update')}>Update</Button>
          {/if}
          <Button disabled={!!busy || !current} onclick={() => request('open')}>Open</Button>
        {:else if scope !== 'since'}
          <Button disabled={!!busy || (scope !== 'local' && !base.trim())} onclick={() => request('generate')}>Generate</Button>
        {/if}
        {/if}
      </div>
    </div>
  {/if}
</dialog>

<style>
  .walkthrough { width: min(36rem, calc(100vw - 2rem)); padding: var(--space-5); overflow-wrap: anywhere; }
  form { display: flex; align-items: center; gap: var(--space-2); }
  form input { min-width: 0; }
  .commits { max-height: min(19rem, 42dvh); overflow: auto; border-block: 1px solid var(--border-default); }
  .commits button { display: flex; align-items: baseline; gap: var(--space-3); padding: var(--space-3); width: 100%; background: none; color: inherit; border: 0; text-align: left; }
  .commits button:enabled:is(:hover, :focus) { background: var(--color-selected); }
  .commits span { flex: 1; }
  .commits small { white-space: nowrap; }
  @media (max-width: 32rem) { .commits button { flex-wrap: wrap; } .commits span { order: 1; flex-basis: 100%; } }
  select, input { width: 100%; margin-block: var(--space-2); }
  .walkthrough.reading[open] { display: flex; flex-direction: column; padding: 0; width: 100vw; height: 100dvh; max-width: 100vw; max-height: 100dvh; border: 0; border-radius: 0; }
  .toolbar { display: flex; justify-content: space-between; align-items: center; padding: var(--space-2); }
  .reader { flex: 1; overflow: auto; }
</style>
