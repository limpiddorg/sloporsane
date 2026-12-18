<script lang="ts">
  import { tick } from 'svelte';
  import { floating, menuKeys } from './ui/overlays';
  import Icon from './ui/Icon.svelte';
  import type { DaemonConnection } from './daemon';
  import WalkthroughRange from './WalkthroughRange.svelte';
  import { description, created, type Commit, type Revision } from './walkthrough';

  let { label, disabled, tip, after, active = false, commit, revisions, selected, connection, choose, previous }: {
    label: string; disabled: boolean; tip: string; after?: string; active?: boolean; commit?: Commit;
    revisions?: Revision[]; selected?: Revision; connection: DaemonConnection;
    choose?: (value: Commit) => void; previous?: (value: Revision) => void;
  } = $props();
  let anchor = $state<HTMLButtonElement>();
  let menu = $state<HTMLDivElement>();
  let open = $state(false), loading = $state(false), more = $state(false);
  let commits = $state<Commit[]>([]);
  let query = $state(''), search = '', error = $state('');
  let serial = 0;
  function close(restore = false) {
    open = false; serial++;
    if (restore) anchor?.focus();
  }
  export async function show() {
    if (disabled) return;
    open = true; query = ''; commits = []; more = false; error = '';
    if (!revisions) void load();
    await tick();
    menu?.querySelector<HTMLElement>('input,[aria-checked=true]')?.focus();
  }
  async function load(offset = 0) {
    const request = ++serial;
    if (!offset) search = query.trim();
    loading = true; error = '';
    try {
      const page = await connection.request('walkthrough', {action:'history', base:tip, after, query:search, offset});
      if (request !== serial) return;
      commits = offset ? [...commits,...page.commits] : page.commits;
      more = page.more;
      if (!offset && menu) menu.scrollTop = 0;
    } catch (e) { if (request === serial) error = e instanceof Error ? e.message : String(e); }
    finally { if (request === serial) loading = false; }
  }
  function outside(e: Event) {
    if (open && !menu?.contains(e.target as Node) && !anchor?.contains(e.target as Node)) close();
  }
</script>

<svelte:window onpointerdown={outside} onfocusin={outside}/>
{#snippet item(text: string, detail: string)}
  <span class="item" title={text}><span>{text}</span><small>{detail}</small></span>
{/snippet}
{#snippet saved(entry: Revision)}
  <span class="item">Commit range<small><WalkthroughRange {entry}/> · {created(entry.created)}</small></span>
{/snippet}
<div class="field">
  <span class="secondary">{label}</span>
  <button class="control" class:active {disabled} bind:this={anchor} aria-label={label} aria-haspopup="menu" aria-expanded={open}
    onclick={() => open ? close() : show()}>
    {#if selected}{@render saved(selected)}
    {:else if commit}
      {@const value = description(commit,tip)}
      {@render item(value.label,value.detail)}
    {/if}
    <Icon name="chevronDown" size="sm"/>
  </button>
  {#if open && anchor}
    <div class="ds-menu" bind:this={menu} use:floating={{anchor,matchWidth:true,maxHeight:320}} use:menuKeys={close}>
      {#if !revisions}
        <form onsubmit={e => {e.preventDefault(); void load();}}>
          <input aria-label="Search commits" placeholder="Search messages or paste a commit hash" bind:value={query}
            onkeydown={e => {if (!['Escape','ArrowDown','ArrowUp','Tab'].includes(e.key)) e.stopPropagation();}}/>
        </form>
      {/if}
      <div role="menu" aria-label={label}>
        {#if revisions}
          {#each revisions as revision}
            <button class="ds-menu-item" role="menuitemradio" aria-checked={selected?.id === revision.id}
              onclick={() => {close(true); previous?.(revision);}}>
              {@render saved(revision)}
            </button>
          {/each}
        {:else}
          {#each commits as choice}
            {#if after || choice.hash !== tip}
              {@const value = description(choice,tip)}
              <button class="ds-menu-item" role="menuitemradio" aria-checked={choice.hash === commit?.hash}
                onclick={() => {close(true); choose?.(choice);}}>
                {@render item(value.label,value.detail)}
              </button>
            {/if}
          {/each}
          {#if more}<button role="menuitem" class="ds-menu-item" disabled={loading} onclick={() => load(commits.length)}>Load older commits</button>{/if}
        {/if}
      </div>
      {#if error}<p role="alert">{error}</p>
      {:else if loading}<p role="status">Loading…</p>
      {:else if !revisions && !commits.some(c => after || c.hash !== tip)}<p>No matching commits.</p>{/if}
    </div>
  {/if}
</div>

<style>
  .field { min-width:0; }
  .control { margin-top:var(--space-2); width:100%; justify-content:space-between; text-align:left; }
  .active { box-shadow:inset 0 0 0 1px var(--color-text-secondary); }
  .item { display:block; min-width:0; }
  .item span,small { display:block; white-space:nowrap; overflow:hidden; text-overflow:ellipsis; }
  .secondary,small { color:var(--color-text-secondary); font-size:var(--text-description); font-weight:400; }
  small { margin-top:var(--space-1); }
  input { width:100%; }
  form { position:sticky; top:0; background:var(--color-surface); padding-bottom:var(--space-2); }
  [aria-checked=true] { background:var(--color-selected); }
</style>
