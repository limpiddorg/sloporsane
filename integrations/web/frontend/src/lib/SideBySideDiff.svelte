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
  const sides = ['before', 'after'] as const;
  let sources = $derived(sides.map(side => typeof diff[side] === 'string' ? diff[side] as string : null));
  let complete = $derived(sources.every(source => source !== null));
  $effect(() => { colors = [[], []]; const stop = sources.map((source, index) => source === null ? () => {} : colorize(source, diff.path ?? '', lines => colors[index] = lines)); return () => stop.forEach(dispose => dispose()); });
  let comparison = $derived(splitDiff(sources[0] ?? '', sources[1] ?? '', complete ? diff.patch ?? '' : ''));
  function sync(source: HTMLPreElement) {
    for (const pane of panes) if (pane && pane !== source && pane.scrollTop !== source.scrollTop) pane.scrollTop = source.scrollTop;
  }
  async function copy(index: number) {
    try { await navigator.clipboard.writeText(sources[index]!); feedback[index] = 'Copied'; }
    catch { feedback[index] = 'Copy unavailable. Select the code to copy it.'; }
  }
  $effect(() => { diff; feedback = ['', '']; });
</script>

<div class="split-diff">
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
           <pre bind:this={panes[index]} class="split-code" aria-label={label} tabindex="0" onscroll={event => sync(event.currentTarget)}><code>{#each comparison.rows as row}{@const source = row[side]}<span class="split-code-line" class:added={complete && side === 'after' && source?.changed} class:removed={complete && side === 'before' && source?.changed} class:empty={!source}><span class="split-gutter" aria-hidden="true"><span>{source?.number ?? ''}</span><span>{complete && source?.changed ? side === 'before' ? '−' : '+' : ' '}</span></span><span class="split-source">{#if source && colors[index][source.number - 1] !== undefined}{@html colors[index][source.number - 1] || ' '}{:else}{source?.text || ' '}{/if}</span></span>{/each}</code></pre>
        {/if}
      </section>
    {/each}
  </div>
</div>
