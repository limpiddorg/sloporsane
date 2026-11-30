<script lang="ts">
  import Button from './Button.svelte';
  import SafeContent from './SafeContent.svelte';
  import ReadingPane from './ReadingPane.svelte';
  import { preserveComposerFocus } from './focus';
  import type { WorkspaceMemory } from './workspace-memory.svelte';
  let { html, session, memory, onimplement }: { html: string; session: string; memory: WorkspaceMemory; onimplement: () => void } = $props();
</script>

<aside class="planning-pane" aria-label="Implementation plan">
  <h2>Implementation plan</h2>
  <ReadingPane viewKey={`${session}/planning-document`} positions={memory.reading} label="Implementation plan content" followLatest={false}>
    <SafeContent {html} />
    <div class="plan-actions"><Button onpointerdown={preserveComposerFocus} onclick={onimplement}>Implement</Button></div>
    <p class="secondary">Preview only: construction cannot start here.</p>
  </ReadingPane>
</aside>
