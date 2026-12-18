<script lang="ts">
  import { onMount } from 'svelte';
  import Button from './Button.svelte';
  import Icon from './ui/Icon.svelte';
  import { modal } from './ui/overlays';
  import type { DaemonConnection, Payload } from './daemon';
  import { renderWalkthrough } from '../walkthrough/viewer.js';
  import WalkthroughGraph from './WalkthroughGraph.svelte';
  import WalkthroughField from './WalkthroughField.svelte';
  import WalkthroughRange from './WalkthroughRange.svelte';
  import { created, description, downloadWalkthrough, type Commit, type Revision, type Preview } from './walkthrough';

  const tabs = [
    ['update','Update walkthrough','refresh'], ['range','Commit range','branch'],
    ['snapshot','Uncommitted changes','pencil'], ['saved','Saved walkthroughs','folder']
  ] as const;
  type Scope = typeof tabs[number][0];
  let { connection, onclose }: { connection: DaemonConnection; onclose: () => void } = $props();
  let dialog: HTMLDialogElement;
  let repository = $state(''), branch = $state('');
  let entries = $state<Revision[]>([]);
  let updates = $derived(entries.filter(entry => entry.compatible));
  let scope = $state<Scope>('range');
  let previous = $state<Revision>();
  let tip = $state<Commit>(), start = $state<Commit>(), end = $state<Commit>();
  let startField = $state<WalkthroughField>(), endField = $state<WalkthroughField>();
  let pickingEnd = $state(false);
  let preview = $state<Preview>();
  let busy = $state(''), error = $state('');
  let result = $state.raw<Payload>();
  let disposed = false;
  const local = $derived(scope === 'snapshot');
  const updating = $derived(scope === 'update');
  const revision = $derived(updating ? previous : undefined);
  const saved = $derived(scope === 'saved');
  const sources = $derived(preview?.conversations.slice().sort((a,b) => b.date-a.date) ?? []);
  const activities = $derived(sources.reduce((sum,c) => sum+c.activities,0));

  onMount(() => {
    dialog.showModal(); void request('list');
    return () => { disposed = true; };
  });
  async function request(action: 'list'|'preview'|'open'|'generate'|'update', entry?: Revision) {
    if (busy) return;
    busy = action; error = '';
    const params: Payload = {action};
    if (action === 'list') params.scope = 'range';
    else if (action === 'open' && entry) Object.assign(params,{id:entry.id,version:entry.version});
    else {
      params.scope = local ? 'snapshot' : 'range';
      if (!local) {
        params.end = end?.hash;
        if (revision) Object.assign(params,{id:revision.id,version:revision.version});
        else params.base = start?.hash;
      }
      if (action !== 'preview') params.confirmation = preview?.confirmation;
    }
    try {
      const reply = await connection.request('walkthrough', params);
      if (disposed) return;
      if (action === 'list') {
        repository = reply.repository; branch = reply.branch;
        entries = reply.entries; tip = reply.tip; start = reply.start; end = reply.tip;
        previous = updates[0];
        if (!saved) scope = previous ? 'update' : 'range';
      } else if (reply.preview) {
        if (reply.preview.head !== tip?.hash || reply.preview.branch !== branch) throw new Error('History changed. Reopen Walkthrough.');
        preview = reply.preview; error = reply.preview.error || '';
      } else result = reply;
    } catch (failure) {
      if (!disposed) { preview = undefined; error = failure instanceof Error ? failure.message : String(failure); }
    } finally { busy = ''; }
    if (action === 'list' && !disposed && !error) refresh();
  }
  function refresh() {
    error = '';
    if (!saved && tip && (local || revision || start)) void request('preview');
  }
  function select(value: Scope) {
    if (scope === value) return;
    preview = undefined; scope = value; end = tip; pickingEnd = false; refresh();
  }
  function chooseStart(commit: Commit, graph = false) {
    start = commit; end = tip; pickingEnd = graph; refresh();
  }
  function chooseEnd(commit: Commit) {
    end = commit; pickingEnd = false; refresh();
  }
  function pick(commit: Commit) {
    const position = (hash?: string) => preview?.graph.points.findIndex(p => p.hash === hash) ?? -1;
    if (updating || commit.hash === tip?.hash || (pickingEnd && position(commit.hash) > position(start?.hash))) chooseEnd(commit);
    else chooseStart(commit,true);
  }
  function back() {
    result = undefined; scope = 'saved'; preview = undefined; void request('list');
  }
  function close() { dialog.close(); onclose(); }
  function count(n: number, unit: string) {
    const plural = unit === 'activity' ? 'activities' : unit + 's';
    return `${n} ${n === 1 ? unit : plural}`;
  }
</script>

<dialog bind:this={dialog} use:modal class="ds-modal" class:reading={result} aria-label="Walkthrough"
  oncancel={event => {event.preventDefault(); close();}}>
  {#if result}
    {@const doc = result.document}
    <div class="toolbar">
      <Button disabled={!!busy} onclick={back}>Versions</Button>
      <span class="secondary"><WalkthroughRange entry={doc}/> · {created(doc.created)}</span>
      {#each [-1,1] as step}
        {@const adjacent = entries.find(e => e.id === doc.id && e.version === doc.version+step)}
        {#if adjacent}<Button disabled={!!busy} onclick={() => request('open',adjacent)}>{step < 0 ? 'Previous' : 'Next'}</Button>{/if}
      {/each}
      <Button disabled={!!busy} onclick={() => downloadWalkthrough(doc)}><Icon name="download" size="sm"/>Download HTML</Button>
      <Button onclick={close}>Close</Button>
    </div>
    {#if error}<p role="alert">{error}</p>{/if}
    {#key doc}<div class="reader"><div use:renderWalkthrough={doc}></div></div>{/key}
  {:else}
    <div class="ds-dialog-content">
      <header>
        <h2>{saved ? 'Saved walkthroughs' : 'Create'}</h2>
        <div class="secondary ellipsis" title={branch}>{repository} · {saved ? `${entries.length} ${entries.length === 1 ? 'entry' : 'entries'}` : branch || 'Detached HEAD'}</div>
      </header>
      <div class="tabs" role="tablist" aria-label="Walkthrough options">
        {#each tabs as [id,name,icon]}
          {#if id !== 'update' || updates.length}
            <button role="tab" aria-selected={scope === id} disabled={!!busy} onclick={() => select(id)}><Icon name={icon} size="sm"/>{name}</button>
          {/if}
        {/each}
      </div>
      {#if saved}
        <div>
          <div class="grid caption"><span>Walkthrough</span><span>Range</span><span>Created ↓</span></div>
          <div class="rows">
            {#each entries as entry}
              <button class="grid" disabled={!!busy} onclick={() => request('open',entry)}>
                <span class="kind"><Icon name={entry.scope === 'snapshot' ? 'pencil' : entry.version > 1 ? 'refresh' : 'branch'} size="sm"/>
                  {entry.scope === 'snapshot' ? 'Local snapshot' : entry.scope === 'legacy' ? 'Walkthrough' : 'Commit range'}
                </span>
                <span><WalkthroughRange {entry}/></span><span class="secondary">{created(entry.created)}</span>
              </button>
            {:else}{#if !busy}<p class="secondary">No saved walkthroughs yet.</p>{/if}{/each}
          </div>
        </div>
      {:else if tip}
        {#if local}
          <div class="latest secondary">Latest commit <span class="ellipsis" title={tip.subject}>{description(tip,tip.hash).label}</span> · {tip.date}</div>
        {:else if start || revision}
          <div class="selectors">
            {#if revision}
              <WalkthroughField label="Previous walkthrough" {connection} tip={tip.hash} disabled={!!busy} revisions={updates} selected={revision}
                previous={entry => {previous = entry; end = tip; refresh();}}/>
            {:else}
              <WalkthroughField bind:this={startField} label="Start after" {connection} tip={tip.hash} disabled={!!busy} commit={start} choose={chooseStart}/>
            {/if}
            <WalkthroughField bind:this={endField} label={updating ? 'New End Commit' : 'End at'} {connection} tip={tip.hash} disabled={!!busy}
              commit={end} after={revision?.head ?? start?.hash} active={pickingEnd} choose={chooseEnd}/>
          </div>
        {:else}<p class="secondary">No earlier commit. Choose uncommitted changes or open a saved walkthrough.</p>{/if}
        {#if preview}
          <WalkthroughGraph graph={preview.graph} branch={branch || 'Detached HEAD'} start={preview.base} end={preview.end}
            prior={revision?.head} {local} disabled={!!busy} {pick} browse={() => (updating || pickingEnd ? endField : startField)?.show()}/>
          {#if !error}
          <div class="stats">{count(preview.commits,'new commit')} · {count(preview.files,'file')} · {count(activities,'activity')}</div>
          {#if !preview.files || preview.unchanged}<p class="secondary">No new changes.</p>{/if}
          <div>
            <div class="caption">Conversations used for this walkthrough</div>
            <div class="sessions">
              {#each sources as source}
                <div class="session">
                  <span class="ellipsis" title={source.title}>{source.title || 'Untitled conversation'}</span>
                  <small title={created(source.date)}>{new Date(source.date*1000).toLocaleDateString('en-US',{month:'short',day:'numeric'})}</small>
                  <small>{count(source.activities,'activity')}</small>
                </div>
              {/each}
            </div>
          </div>
          {/if}
        {/if}
      {:else if !busy && !error}<p class="secondary">No commits yet.</p>{/if}
      {#if error}<p role="alert">{error}</p>{/if}
      <footer>
        {#if busy}<span role="status">{busy === 'generate' || busy === 'update' ? 'Generating walkthrough…' : 'Loading…'}</span>{/if}
        {#if error && !preview}<Button onclick={() => request('list')}>Reload</Button>{/if}
        <Button onclick={close}>{saved ? 'Close' : 'Cancel'}</Button>
        {#if !saved}
          <Button variant="primary" disabled={!!busy || !preview?.files || preview.unchanged} onclick={() => request(updating ? 'update' : 'generate')}>Create</Button>
        {/if}
      </footer>
    </div>
  {/if}
</dialog>

<style>
  dialog { --modal-width:53rem; font-variant-numeric:tabular-nums; overflow-wrap:anywhere; }
  h2 { margin:0; }
  .ellipsis { white-space:nowrap; overflow:hidden; text-overflow:ellipsis; }
  .secondary,small,.caption { color:var(--color-text-secondary); font-size:var(--text-description); }
  .tabs,footer,.toolbar,.kind,.session,.tabs button,.latest { display:flex; align-items:center; gap:var(--space-3); }
  .latest { white-space:nowrap; }
  footer span { margin-right:auto; }
  footer { justify-content:flex-end; }
  .tabs { background:var(--color-inspection); gap:2px; padding:var(--space-2); border-radius:var(--radius-sm); flex-wrap:wrap; }
  button { border:0; color:inherit; background:none; }
  .tabs button { justify-content:center; flex:1 0 auto; min-height:var(--control-height); font-size:var(--text-control); color:var(--color-text-secondary); border-radius:var(--radius-xs); }
  .tabs button[aria-selected=true] { color:var(--color-text-primary); font-weight:var(--font-weight-medium); background:var(--color-selected); }
  .tabs button:hover { color:var(--color-text-primary); }
  .selectors { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:var(--space-5); }
  .stats { margin-block:var(--space-4) var(--space-6); }
  .caption { padding:var(--space-3) var(--space-4); background:var(--color-inspection); }
  .sessions { max-height:120px; overflow:auto; scrollbar-width:thin; }
  .session { height:40px; padding-inline:var(--space-4); }
  .session span { color:var(--color-info); flex:1; }
  .session small:last-child { min-width:5rem; text-align:right; }
  .session+.session { border-top:1px solid var(--border-subtle); }
  .grid { display:grid; grid-template-columns:minmax(0,1fr) 16rem 12rem; align-items:center; text-align:left; }
  .grid > :last-child { text-align:right; }
  .rows { max-height:48dvh; overflow:auto; }
  .rows button { width:100%; padding:var(--space-5) var(--space-4); border-bottom:1px solid var(--border-subtle); }
  .rows button:hover { background:var(--color-hover); }
  .rows button > :nth-child(2) { font-size:var(--text-description); }
  [role=alert] { color:var(--color-attention); }
  dialog.reading[open] { display:flex; flex-direction:column; padding:0; width:100vw; height:100dvh; max-width:100vw; max-height:100dvh; border:0; border-radius:0; }
  .toolbar { padding:var(--space-2); flex-wrap:wrap; }
  .toolbar span { margin-right:auto; }
  .reader { flex:1; overflow:auto; margin:0; }
  @media(max-width:44rem) {
    .selectors,.grid { grid-template-columns:1fr; }
    .grid.caption { display:none; }
    .grid > :last-child { text-align:left; }
    .session { padding-inline:var(--space-2); gap:var(--space-2); }
    .session small:last-child { min-width:auto; }
  }
</style>
