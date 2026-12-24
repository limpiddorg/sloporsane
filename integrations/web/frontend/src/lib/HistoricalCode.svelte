<script lang="ts">
  import Button from './Button.svelte';
  import Icon from './ui/Icon.svelte';
  import { patchRows, splitDiff, type SplitRow } from './split-diff';
  import type { Payload } from './daemon';
  import { colorize } from './colorize';
  let { diff, hunk, unified }: { diff: Payload; hunk: number; unified: boolean } = $props();
  let panes = $state<(HTMLPreElement | undefined)[]>([]);
  let feedback = $state(['', '']);
  let colors = $state<string[][]>([[], []]);
  let full = $state(false);
  type Side = 'before' | 'after' | 'unified';
  let sides = $derived<Side[]>(unified ? ['unified'] : ['before', 'after']);
  let before = $derived(typeof diff.before === 'string' ? diff.before as string : null);
  let after = $derived(typeof diff.after === 'string' ? diff.after as string : null);
  let path = $derived(diff.path ?? '');
  let patch = $derived(diff.patch ?? '');
  let sources = $derived([before, after]);
  let large = $derived((before?.split('\n').length ?? 0) + (after?.split('\n').length ?? 0) > 4000);
  let complete = $derived(sources.every(source => source !== null));
  $effect(() => {
    colors = [[], []];
    const workers = [before, after].map((source, index) => source === null ? undefined : colorize(source, path, lines => colors[index] = lines));
    return () => workers.forEach(stop => stop?.());
  });
  let comparison = $derived(splitDiff(before ?? '', after ?? '', complete ? patch : '', large, unified));
  let raw = $derived(unified && (!complete || !comparison.aligned || !/^@@/m.test(patch)));
  let allRows = $derived(raw ? patchRows(patch) : comparison.rows);
  let bounded = $derived(raw ? allRows.length > 2000 : large && comparison.aligned);
  let plain = $derived(full || (!unified && large && !comparison.aligned));
  let fullLabel = $derived(unified ? 'Full historical patch' : 'Full historical files');
  let rows = $derived.by(() => {
    if (!bounded || allRows.length <= 2000) return allRows;
    // Keep the selected hunk reachable even beyond the initial row budget.
    const start = Math.max(0, Math.min(allRows.length - 2000, allRows.findIndex(row => row.hunk === hunk) - 3));
    return allRows.slice(start, start + 2000);
  });
  function sync(source: HTMLPreElement) {
    for (const pane of panes) if (pane && pane !== source && pane.scrollTop !== source.scrollTop) pane.scrollTop = source.scrollTop;
  }
  async function copy(index: number) {
    try { await navigator.clipboard.writeText(sources[index]!); feedback[index] = 'Copied'; }
    catch { feedback[index] = 'Copy unavailable. Select the code to copy it.'; }
  }
  $effect(() => { before; after; path; unified; feedback = ['', '']; });
  $effect(() => { hunk; unified; full = false; });
</script>

{#snippet line(row: SplitRow, side: Side)}
  {@const source = side === 'unified' ? row.after ?? row.before : row[side]}
  {@const removed = source?.changed && source === row.before}
  {@const active = source?.changed && row.hunk === hunk}
  {@const html = source?.number ? colors[source === row.before ? 0 : 1][source.number - 1] : undefined}
  <span class="split-code-line" class:ds-code-line={unified} class:added={source?.changed && !removed} class:removed class:empty={!source} class:active-hunk={active}>
    <span class="split-gutter" aria-hidden="true">{source?.number || ''}</span>
    <span class="sign" aria-hidden="true">{source?.changed ? removed ? '-' : '+' : ' '}</span><span class="split-source">{#if html !== undefined}{@html html || ' '}{:else}{source?.text || ' '}{/if}</span>
  </span>
{/snippet}

{#snippet content(side: Side, index: number)}
  {#if plain}{unified ? patch : sources[index]}
  {:else}
    {#each rows as row, rowIndex}
      {@const previous = rows[rowIndex - 1]}
      {#if row.after && previous?.after && row.after.number > previous.after.number + 1}
        <span class="split-code-line secondary">…</span>
      {/if}{@render line(row, side)}
    {/each}
  {/if}
{/snippet}

<div class="split-diff">
  {#if bounded}
    <div class="split-notice controls">
      <span class="secondary">{plain ? `${fullLabel} · plain text` : 'Hunks with context · up to 2,000 rows'}</span>
      <Button variant="ghost" onclick={() => full = !full}>{plain ? 'Show hunks' : fullLabel}</Button>
    </div>
  {/if}
  {#if !unified && (!complete || !comparison.aligned)}<p class="split-notice secondary" role="status">{complete ? 'Change alignment unavailable. Showing preserved files without markers.' : 'A historical file is unavailable. Showing recorded text only.'}</p>{/if}
  <div class="split-panes" class:unified>
    {#each sides as side, index (side)}
      {@const label = side === 'unified' ? 'Historical patch' : side === 'before' ? 'Before' : 'After'}
      <section class="split-pane" aria-label={`${label} snapshot`}>
        {#if !unified}
          <header><span>{label}</span><span class="split-copy-feedback" role="status">{feedback[index]}</span>
            <Button variant="ghost" aria-label={`Copy ${label}`} disabled={sources[index] === null} onclick={() => copy(index)}><Icon name="copy" size="sm" />Copy</Button>
          </header>
        {/if}
        {#if !unified && sources[index] === null}<p class="split-unavailable secondary">No historical text is available for this file.</p>
        {:else}
          <!-- svelte-ignore a11y_no_noninteractive_tabindex (Snapshot code scrolls with the keyboard.) -->
          <pre bind:this={panes[index]} class="split-code" aria-label={label} tabindex="0" onscroll={event => sync(event.currentTarget)}><code>{@render content(side, index)}</code></pre>
        {/if}
      </section>
    {/each}
  </div>
</div>

<style>
  .split-panes { border-radius: 0; }
  .unified { grid-template-columns: minmax(0, 1fr); }
  .split-code { padding-block: var(--space-5); }
  .unified .split-code > code { width: auto; }
  .ds-code-line { width: max-content; }
  .split-code code { font-size: var(--text-body); line-height: var(--leading-conversation); }
  .split-gutter { position: sticky; left: 0; min-width: 6ch; justify-content: flex-end; padding-right: 1.5ch; background: var(--color-code); font-size: var(--text-code); }
  .active-hunk .split-gutter { color: var(--color-info); background: #3a4655; box-shadow: inset 3px 0 currentColor; }
  .sign { width: 4ch; flex: none; padding-left: 1ch; user-select: none; }
  .split-source { color: var(--color-text-primary); }
</style>
