<script lang="ts">
  import TabBar from './ui/TabBar.svelte';
  import CodeBlock from './ui/CodeBlock.svelte';
  import SideBySideDiff from './SideBySideDiff.svelte';
  import SafeContent from './SafeContent.svelte';
  import Button from './Button.svelte';
  import { plainMarkdown, renderMarkdown } from './markdown';
  import type { Payload } from './daemon';
  import { readingPositions } from './reading-positions';
  let { diff, view = $bindable('unified'), explanation = $bindable(true), positionKey = '', positions = new Map<string, number>() }: { diff: Payload; view?: string; explanation?: boolean; positionKey?: string; positions?: Map<string, number> } = $props();
  let expanded = $state(false);
  const id = $props.id();
  let description = $derived(plainMarkdown(diff.explanation || diff.hunk_explanations?.join('\n\n') || 'No explanation is available for this historical diff.'));
</script>

<section class="live-code-view" aria-label="Historical diff" use:readingPositions={{ key: `${positionKey}/${view}`, positions }}>
  <header class="diff-view-toolbar">
    {#if explanation}<p class="diff-description" aria-label="Diff description" title={description}>{description}</p>{/if}
    <Button variant="ghost" onclick={() => explanation = !explanation}>{explanation ? 'Hide explanation' : 'Show explanation'}</Button>
    {#if explanation}<Button variant="ghost" onclick={() => expanded = !expanded}>{expanded ? 'Collapse explanation' : 'Read full explanation'}</Button>{/if}
    <TabBar {id} panelId={`${id}-code`} label="Code view" value={view} onselect={next => view = next}
      items={[{ id: 'unified', label: 'Unified' }, { id: 'split', label: 'Side by side' }]} />
  </header>
  {#if explanation && expanded}<div class="full-explanation"><SafeContent html={renderMarkdown(diff.explanation || diff.hunk_explanations?.join('\n\n') || 'No explanation is available for this historical diff.')} /></div>{/if}
  <div class="diff-layout-panel" role="tabpanel" id={`${id}-code`} aria-labelledby={`${id}-${view}`} tabindex="0">
    {#if view === 'unified'}<CodeBlock label="Historical patch" code={diff.patch ?? ''} path={diff.path ?? ''}
      snapshots={typeof diff.before === 'string' && typeof diff.after === 'string' ? { before: diff.before, after: diff.after } : undefined} diff />
    {:else}<SideBySideDiff {diff} />{/if}
  </div>
</section>
<style>.full-explanation { max-height: 35vh; overflow: auto; padding: var(--space-4); border-bottom: 1px solid var(--border-strong); }</style>
