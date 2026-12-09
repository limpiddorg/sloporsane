<script lang="ts">
  import Button from './Button.svelte';
  import Icon from './ui/Icon.svelte';
  import { splitDiff } from './split-diff';
  import type { Payload } from './daemon';
  import { colorize } from './colorize';
  let { diff }: { diff: Payload } = $props();
  let panes = $state<(HTMLPreElement | undefined)[]>([]);
  let feedback = $state(['', '']);
  let colors = $state<string[][]>([[], []]);
  let full = $state(false);
  const sides = ['before', 'after'] as const;
  let before = $derived(typeof diff.before === 'string' ? diff.before as string : null);
  let after = $derived(typeof diff.after === 'string' ? diff.after as string : null);
  let path = $derived(diff.path ?? '');
  let patch = $derived(diff.patch ?? '');
  let sources = $derived([before, after]);
  let large = $derived((before?.split('\n').length ?? 0) + (after?.split('\n').length ?? 0) > 4000);
  let complete = $derived(sources.every(source => source !== null));
  $effect(() => { colors = [[], []]; const stop = [before, after].map((source, index) => source === null ? () => {} : colorize(source, path, lines => colors[index] = lines)); return () => stop.forEach(dispose => dispose()); });
  let comparison = $derived(splitDiff(before ?? '', after ?? '', complete ? patch : '', large));
  let plain = $derived(full || (large && !comparison.aligned));
  let rows = $derived(large ? comparison.rows.slice(0, 2000) : comparison.rows);
  function sync(source: HTMLPreElement) {
    for (const pane of panes) if (pane && pane !== source && pane.scrollTop !== source.scrollTop) pane.scrollTop = source.scrollTop;
  }
  async function copy(index: number) {
    try { await navigator.clipboard.writeText(sources[index]!); feedback[index] = 'Copied'; }
    catch { feedback[index] = 'Copy unavailable. Select the code to copy it.'; }
  }
  $effect(() => { before; after; path; feedback = ['', '']; full = false; });
</script>

<div class="split-diff">
  {#if large}<div class="split-notice controls"><span class="secondary">{plain ? 'Full historical files · plain text' : 'Hunks with context · up to 2,000 rows'}</span><Button variant="ghost" onclick={() => full = !plain}>{plain ? 'Show hunks' : 'Full historical files'}</Button></div>{/if}
  {#if !complete || !comparison.aligned}<p class="split-notice secondary" role="status">{complete ? 'Change alignment unavailable. Showing preserved files without markers.' : 'A historical file is unavailable. Showing recorded text only.'}</p>{/if}
  <div class="split-panes">
    {#each sides as side, index}
      {@const label = side === 'before' ? 'Before' : 'After'}
      <section class="split-pane" aria-label={`${label} snapshot`}>
        <header><span>{label}</span><span class="split-copy-feedback" role="status">{feedback[index]}</span>
          <Button variant="ghost" aria-label={`Copy ${label}`} disabled={sources[index] === null} onclick={() => copy(index)}><Icon name="copy" size="sm" />Copy</Button>
        </header>
        {#if sources[index] === null}<p class="split-unavailable secondary">No historical text is available for this file.</p>
        {:else}
          <!-- svelte-ignore a11y_no_noninteractive_tabindex (Snapshot code scrolls with the keyboard.) -->
           <pre bind:this={panes[index]} class="split-code" aria-label={label} tabindex="0" onscroll={event => sync(event.currentTarget)}><code>{#if plain}{sources[index]}{:else}{#each rows as row, rowIndex}{@const source = row[side]}{#if rowIndex && source && rows[rowIndex - 1][side] && source.number > rows[rowIndex - 1][side]!.number + 1}<span class="split-code-line secondary">…</span>{/if}<span class="split-code-line" class:added={complete && side === 'after' && source?.changed} class:removed={complete && side === 'before' && source?.changed} class:empty={!source}><span class="split-gutter" aria-hidden="true"><span>{source?.number ?? ''}</span><span>{complete && source?.changed ? side === 'before' ? '−' : '+' : ' '}</span></span><span class="split-source">{#if source && colors[index][source.number - 1] !== undefined}{@html colors[index][source.number - 1] || ' '}{:else}{source?.text || ' '}{/if}</span></span>{/each}{/if}</code></pre>
        {/if}
      </section>
    {/each}
  </div>
</div>
