<script lang="ts">
  import { tick } from 'svelte';
  import { Info } from '@lucide/svelte';
  import TabBar from './ui/TabBar.svelte';
  import HistoricalCode from './HistoricalCode.svelte';
  import SafeContent from './SafeContent.svelte';
  import Icon from './ui/Icon.svelte';
  import { plainMarkdown, renderMarkdown } from './markdown';
  import type { Payload } from './daemon';
  import { readingPositions } from './reading-positions';
  let { diff, hunk, position, total, onmove, jumpToHunk = $bindable(false), view = $bindable('unified'), positionKey = '', positions = new Map<string, number>() }: {
    diff: Payload; hunk: number; position: number; total: number; onmove: (direction: number) => void;
    jumpToHunk?: boolean; view?: string; positionKey?: string; positions?: Map<string, number>;
  } = $props();
  let expanded = $state(false);
  let panel: HTMLElement;
  const id = $props.id();
  let explanation = $derived(diff.hunk_explanations?.[hunk]?.trim() || diff.explanation || 'No explanation is available for this historical diff.');
  let description = $derived(plainMarkdown(explanation));
  let toggleLabel = $derived(expanded ? 'Collapse explanation' : 'Expand explanation');
  let key = $derived(`${positionKey}/${view}/${hunk}`);
  let copied = $state('');
  async function copyPatch() {
    try { await navigator.clipboard.writeText(diff.patch ?? ''); copied = 'Copied'; }
    catch { copied = 'Copy unavailable. Select the code to copy it.'; }
  }
  $effect(() => {
    const saved = positions.has(`${key}/${view === 'split' ? 'Before' : 'Historical patch'}`);
    if (!jumpToHunk && saved) return;
    // Restore the historical pane first, then reveal the changed lines without moving focus.
    let active = true;
    void tick().then(() => requestAnimationFrame(() => {
      if (!active) return;
      panel.querySelector<HTMLElement>('.active-hunk')?.scrollIntoView({ block: 'center', inline: 'nearest' });
      jumpToHunk = false;
    }));
    return () => { active = false; };
  });
</script>

<section class="live-code-view" aria-label="Historical diff" use:readingPositions={{ key, positions }}>
  <header class="diff-view-toolbar">
    <nav aria-label="Diff hunks">
      <button type="button" class="icon-control" aria-label="Previous hunk" title="Previous hunk" disabled={position <= 0} onclick={() => onmove(-1)}><Icon name="chevronLeft" /></button>
      <span aria-live="polite">{position + 1} / {total}</span>
      <button type="button" class="icon-control" aria-label="Next hunk" title="Next hunk" disabled={position + 1 >= total} onclick={() => onmove(1)}><Icon name="chevronRight" /></button>
    </nav>
    <span class="diff-path" title={diff.path}>{diff.path}</span>
    {#if view === 'unified'}
      {#if copied}<span role="status" class="secondary">{copied}</span>{/if}
      <button type="button" class="icon-control copy-patch" aria-label="Copy Historical patch" title="Copy Historical patch" onclick={copyPatch}><Icon name="copy" size="sm" /></button>
    {/if}
    <TabBar {id} panelId={`${id}-code`} label="Code view" value={view} onselect={next => view = next}
      items={[{ id: 'unified', label: 'Unified' }, { id: 'split', label: 'Side by side' }]} />
  </header>
  <div class="diff-explanation">
    <div class="diff-explanation-preview">
      <span class="ds-icon ds-icon-md" aria-hidden="true"><Info size="100%" strokeWidth="var(--icon-stroke-width)" /></span>
      <p class="diff-description" aria-label="Diff description" title={description}>{description}</p>
      <button type="button" class="icon-control diff-explanation-toggle" aria-label={toggleLabel} title={toggleLabel}
        aria-expanded={expanded} aria-controls={expanded ? `${id}-explanation` : undefined} onclick={() => expanded = !expanded}><Icon name="chevronDown" size="sm" /></button>
    </div>
    {#if expanded}{#key hunk}<div id={`${id}-explanation`} class="full-explanation"><SafeContent html={renderMarkdown(explanation)} /></div>{/key}{/if}
  </div>
  <div class="diff-layout-panel" bind:this={panel} role="tabpanel" id={`${id}-code`} aria-labelledby={`${id}-${view}`} tabindex="0">
    <HistoricalCode {diff} {hunk} unified={view === 'unified'} />
  </div>
</section>
<style>
  .live-code-view { container-type: inline-size; }
  .diff-view-toolbar { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-4); padding: var(--space-4) var(--space-6); background: var(--color-background); border-bottom: var(--border-width) solid var(--border-default); }
  nav { display: flex; align-items: center; gap: var(--space-2); background: var(--color-button); border-radius: var(--radius-sm); font: var(--text-code)/var(--leading-code) var(--font-code); white-space: nowrap; }
  .diff-path { flex: 1; min-width: 6ch; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--color-attention); font: var(--text-body)/var(--leading-body) var(--font-code); }
  .copy-patch { color: var(--color-text-secondary); }
  .diff-view-toolbar :global(.ds-tabbar) { gap: var(--space-1); }
  .diff-view-toolbar :global([role='tab']) { padding-inline: var(--control-padding-x); border: 0; border-radius: var(--radius-sm); font-weight: var(--font-weight-medium); }
  .diff-view-toolbar :global([role='tab'][aria-selected='true']) { background: var(--color-selected); }
  .diff-explanation { flex: none; padding: var(--space-3) var(--space-6); background: var(--color-surface); border-bottom: var(--border-width) solid var(--border-default); }
  .diff-explanation-preview { display: flex; align-items: center; gap: var(--space-4); color: var(--color-info); }
  .diff-description { flex: 1; min-width: 0; margin: 0; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; font-size: var(--text-subsection); line-height: var(--leading-subsection); color: var(--color-text-primary); }
  .diff-explanation-toggle[aria-expanded='true'] :global(.ds-icon) { transform: rotate(180deg); }
  .full-explanation { max-height: 25vh; overflow: auto; margin-left: var(--control-height-compact); color: var(--color-text-secondary); }
  .diff-layout-panel { padding-top: 0; }
  @container (max-width: 500px) {
    .diff-view-toolbar, .diff-explanation { padding: var(--space-2) var(--space-3); }
    .diff-view-toolbar { gap: var(--space-2); }
  }
</style>
