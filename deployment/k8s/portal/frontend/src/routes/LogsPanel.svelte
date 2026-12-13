<script>
  import { page } from '$app/state';

  let { dashboard, capacity, check } = $props();
  let runtime = $derived(dashboard.runtime);
  let last = $derived(runtime?.last_exit);
  let stopped = $derived(dashboard.status === 'Stopped');
  let previous = $derived(page.url.searchParams.get('source') === 'previous');
  let source = $derived(previous ? 'previous' : 'current');
  let noPrevious = $derived(previous && runtime?.restart_count === 0 && !last);
  let retry = $state(0);
  let requestKey = $derived(`${source}:${runtime?.started_at}:${last?.finished_at}:${runtime?.restart_count}:${retry}`);
  let snapshot = $state.raw(null);
  let entries = $derived(snapshot?.key === requestKey ? snapshot.entries : null);
  let error = $derived(snapshot?.key === requestKey ? snapshot.error : '');
  let paused = $state(false);
  let follow = $state(true);
  let visibility = $state();
  let viewport = $state();
  let search = $state('');
  let level = $state('');
  let query = $derived(search.trim().toLowerCase());
  let filtered = $derived(entries?.filter(entry => (!level || entry.level === level) &&
    (!query || `${timestamp(entry.timestamp)} ${entry.level} ${entry.message}`.toLowerCase().includes(query))) ?? []);

  function timestamp(value) {
    return new Date(value).toISOString().slice(0, 19).replace('T', ' ');
  }

  function uptime(start) {
    if (!start) return 'Unavailable';
    const minutes = Math.floor((Date.now() - Date.parse(start)) / 60000);
    if (minutes < 1) return '< 1 min';
    if (minutes < 60) return `${minutes} min`;
    const hours = Math.floor(minutes / 60);
    return hours < 24 ? `${hours}h ${minutes % 60}m` : `${Math.floor(hours / 24)}d ${hours % 24}h`;
  }

  $effect(() => {
    // A routine dashboard refresh must not reset the reader's position.
    if (snapshot?.key !== requestKey) {
      paused = false;
      follow = true;
    }
  });

  $effect(() => {
    if (stopped || noPrevious || paused || visibility === 'hidden') return;
    const key = requestKey;
    const url = `/api/daemon/logs?source=${source}`;
    const controller = new AbortController();
    const { signal } = controller;
    let timer;

    async function refresh() {
      try {
        const response = await fetch(url, { signal });
        if (signal.aborted) return;
        const rows = await (await check(response)).json();
        if (!signal.aborted) snapshot = { key, entries: rows };
      } catch (failure) {
        if (signal.aborted) return;
        snapshot = { key, error: failure instanceof TypeError ? 'Could not reach the portal.' : failure.message };
      }
      if (!previous && !signal.aborted) timer = setTimeout(refresh, 5000);
    }

    refresh();
    return () => { controller.abort(); clearTimeout(timer); };
  });

  $effect(() => {
    if (follow && viewport && filtered.length) viewport.scrollTop = viewport.scrollHeight;
  });
</script>

<svelte:document bind:visibilityState={visibility} />

<section class="card" aria-labelledby="logs-title">
  <div class="card-heading">
    <h1 id="logs-title">Daemon logs</h1>
    <nav aria-label="Log source" data-sveltekit-noscroll>
      <a href="/logs" aria-current={!previous ? 'page' : undefined}>Current</a>
      <a href="/logs?source=previous" aria-current={previous ? 'page' : undefined}>Previous</a>
    </nav>
  </div>
  {#if !stopped}
    <dl>
      <div><dt>Uptime</dt><dd>{uptime(runtime?.started_at)}</dd></div>
      <div><dt>Restarts</dt><dd>{runtime?.restart_count ?? 'Unavailable'}</dd></div>
      <div>
        <dt>RAM</dt>
        {#if dashboard.memory_used}
          <dd>{capacity(dashboard.memory_used)} <span>/ {dashboard.memory_limit ? capacity(dashboard.memory_limit) : 'No limit'}</span></dd>
        {:else}
          <dd>{dashboard.memory_limit ? `${capacity(dashboard.memory_limit)} limit` : 'No limit'}</dd>
          <dd class="detail">Usage unavailable</dd>
        {/if}
      </div>
      <div>
        <dt>Last exit</dt>
        {#if last}
          <dd class:failed={last.exit_code !== 0}>{last.reason} <span>· Exit {last.exit_code}</span></dd>
          {#if last.finished_at}<dd class="detail"><time datetime={last.finished_at}>{timestamp(last.finished_at)} UTC</time></dd>{/if}
        {:else}
          <dd>{runtime?.restart_count === 0 ? 'None' : 'Unavailable'}</dd>
        {/if}
      </div>
    </dl>
  {/if}
  {#if stopped}
    <p class="empty">The daemon is stopped. Logs are only available while the pod exists. <a href="/">Back to Overview</a></p>
  {:else if noPrevious}
    <p class="empty">No previous run. The daemon has not restarted in this pod.</p>
  {:else}
    <div class="filters">
      <div class="search">
        <svg width="17" height="17" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="1.5" stroke-linecap="round" aria-hidden="true"><circle cx="6.75" cy="6.75" r="4.75" /><path d="m10.25 10.25 4 4" /></svg>
        <input type="search" aria-label="Search logs" placeholder="Search logs" bind:value={search} />
      </div>
      <select aria-label="Log level" bind:value={level}>
        <option value="">All levels</option>
        <option value="info">Info</option>
        <option value="warning">Warning</option>
        <option value="error">Error</option>
      </select>
      {#if !previous}
        <button class="button" disabled={!entries} onclick={() => paused = !paused}>
          <svg width="14" height="14" viewBox="0 0 16 16" fill="currentColor" aria-hidden="true">
            {#if paused}<path d="M4 2v12l10-6Z" />{:else}<rect x="3" y="2" width="3.5" height="12" rx="1"/><rect x="9.5" y="2" width="3.5" height="12" rx="1"/>{/if}
          </svg>
          {paused ? 'Resume' : 'Pause'}
        </button>
      {/if}
    </div>
    {#if error}
      <div class="notice" role="status">{error} <button class="quiet" onclick={() => retry++}>Try again</button></div>
    {:else}
      <!-- svelte-ignore a11y_no_noninteractive_tabindex (The log viewport must be keyboard scrollable.) -->
      <div class="console" role="region" aria-label="Daemon log entries" tabindex="0" bind:this={viewport}
           onscroll={() => { if (viewport.scrollTop + viewport.clientHeight < viewport.scrollHeight - 2) follow = false; }}>
        {#each filtered as entry}
          <div class="entry">
            <time datetime={entry.timestamp}>{timestamp(entry.timestamp)}</time>
            <span class="level" data-level={entry.level}>{entry.level}</span>
            <span>{entry.message}</span>
          </div>
        {:else}
          <div class="placeholder" role="status">{!entries ? 'Loading logs…' : entries.length ? 'No entries match your filters.' : 'No daemon events to display.'}</div>
        {/each}
      </div>
    {/if}
    {#if entries}
      <footer>
        <div>
          {#if !previous}<strong class:live={!paused}>{paused ? 'Paused' : 'Live'}</strong> · {/if}
          {filtered.length}{filtered.length !== entries.length ? ` of ${entries.length}` : ''} {entries.length === 1 ? 'entry' : 'entries'} · UTC
        </div>
        {#if !previous}<label><input type="checkbox" bind:checked={follow} /> Auto-scroll</label>{/if}
      </footer>
    {/if}
  {/if}
</section>

<style>
  h1 { margin: 0; font-size: 1.65rem; letter-spacing: -.04em; }
  nav { display: flex; padding: .2rem; background: var(--ocean-wash); border-radius: .65rem; }
  nav a { padding: .45rem .8rem; color: var(--muted); font-size: .85rem; font-weight: 700; text-decoration: none; border-radius: .5rem; }
  nav a:hover { background: white; }
  nav a[aria-current] { background: var(--blue); color: white; }
  dl { display: grid; grid-template-columns: 1fr 1fr 1.65fr 1.7fr; gap: .85rem; padding-block: 1.1rem; border-block: 1px solid var(--line); font-variant-numeric: tabular-nums; }
  dt, .detail, footer, dd span { color: var(--muted); font-size: .82rem; font-weight: 500; }
  dd { margin: .15rem 0 0; font-size: .94rem; font-weight: 700; overflow-wrap: anywhere; }
  dd span { display: inline-block; }
  dd.failed { color: #a42546; }
  .detail { font-size: .76rem; text-wrap: balance; }
  .filters, footer { display: flex; align-items: center; flex-wrap: wrap; gap: .65rem; }
  .filters { margin-bottom: .85rem; }
  .search { flex: 1 1 12rem; min-width: 0; position: relative; }
  .search svg { position: absolute; left: .75rem; top: 50%; transform: translateY(-50%); color: var(--muted); pointer-events: none; }
  input[type='search'], select { background: white; color: inherit; border: 1px solid #c9d8e6; border-radius: .6rem; padding: .42rem .7rem; font: inherit; font-size: .88rem; height: 2.45rem; }
  input[type='search'] { width: 100%; padding-left: 2.25rem; }
  .console { background: #101820; color: #edf3f6; border-radius: .65rem; padding: .85rem 1rem; height: clamp(15rem, 100dvh - 33rem, 36rem); overflow: auto; font: .81rem/1.6 var(--mono); }
  .entry { display: grid; grid-template-columns: auto 7ch 1fr; gap: 1rem; padding-block: .16rem; overflow-wrap: anywhere; }
  .entry time, .placeholder { color: #a2b8c9; }
  .level { color: var(--foam); text-transform: capitalize; }
  .level[data-level='warning'] { color: var(--sand); }
  .level[data-level='error'] { color: #ff9baa; }
  footer { margin-top: .75rem; justify-content: space-between; }
  strong::before { content: ''; display: inline-block; margin-right: .4rem; width: .5rem; height: .5rem; border-radius: 50%; background: currentColor; }
  strong.live { color: #007044; }
  label { display: flex; align-items: center; gap: .4rem; font-size: inherit; cursor: pointer; }
  input[type='checkbox'] { margin: 0; accent-color: var(--blue); }
  @media (max-width: 940px) {
    dl { grid-template-columns: 1fr 1fr; }
    .entry { grid-template-columns: 1fr auto; gap: 0 .5rem; padding-block: .4rem; }
    .entry span:last-child { grid-column: 1 / -1; }
  }
  @media (max-width: 520px) {
    .search { flex-basis: 100%; }
    select { flex: 1; }
    .console { padding: .65rem; font-size: .75rem; }
  }
  @media (max-width: 380px) {
    dl > div:nth-child(n + 3) { grid-column: 1 / -1; display: grid; grid-template-columns: 1fr auto; }
    dd { margin: 0; }
    .detail { grid-column: 1 / -1; text-align: right; }
  }
</style>
