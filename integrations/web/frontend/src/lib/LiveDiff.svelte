<script lang="ts">
  import TabBar from './ui/TabBar.svelte';
  import CodeBlock from './ui/CodeBlock.svelte';
  import SideBySideDiff from './SideBySideDiff.svelte';
  import SafeContent from './SafeContent.svelte';
  import Icon from './ui/Icon.svelte';
  import { plainMarkdown, renderMarkdown } from './markdown';
  import type { Payload } from './daemon';
  import { readingPositions } from './reading-positions';
  let { diff, view = $bindable('unified'), positionKey = '', positions = new Map<string, number>() }: { diff: Payload; view?: string; positionKey?: string; positions?: Map<string, number> } = $props();
  let expanded = $state(false);
  const id = $props.id();
  let explanation = $derived(diff.explanation || diff.hunk_explanations?.join('\n\n') || 'No explanation is available for this historical diff.');
  let description = $derived(plainMarkdown(explanation));
  let toggleLabel = $derived(expanded ? 'Collapse explanation' : 'Expand explanation');
</script>

<section class="live-code-view" aria-label="Historical diff" use:readingPositions={{ key: `${positionKey}/${view}`, positions }}>
  <header class="diff-view-toolbar">
    <div class="diff-explanation-preview">
      <p class="diff-description" aria-label="Diff description" title={description}>{description}</p>
      <button type="button" class="icon-control diff-explanation-toggle" aria-label={toggleLabel} title={toggleLabel}
        aria-expanded={expanded} aria-controls={expanded ? `${id}-explanation` : undefined} onclick={() => expanded = !expanded}><Icon name="chevronDown" size="sm" /></button>
    </div>
    <TabBar {id} panelId={`${id}-code`} label="Code view" value={view} onselect={next => view = next}
      items={[{ id: 'unified', label: 'Unified' }, { id: 'split', label: 'Side by side' }]} />
  </header>
  {#if expanded}<div id={`${id}-explanation`} class="full-explanation"><SafeContent html={renderMarkdown(explanation)} /></div>{/if}
  <div class="diff-layout-panel" role="tabpanel" id={`${id}-code`} aria-labelledby={`${id}-${view}`} tabindex="0">
    {#if view === 'unified'}<CodeBlock label="Historical patch" code={diff.patch ?? ''} path={diff.path ?? ''}
      snapshots={typeof diff.before === 'string' && typeof diff.after === 'string' ? { before: diff.before, after: diff.after } : undefined} diff />
    {:else}<SideBySideDiff {diff} />{/if}
  </div>
</section>
<style>
  .diff-explanation-toggle[aria-expanded='true'] :global(.ds-icon) { transform: rotate(180deg); }
  .full-explanation { max-height: 35vh; overflow: auto; padding: var(--space-4); border-bottom: 1px solid var(--border-strong); }
</style>
