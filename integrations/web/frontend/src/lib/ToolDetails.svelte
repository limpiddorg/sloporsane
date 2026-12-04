<script lang="ts">
  import Button from './Button.svelte';
  import Drawer from './Drawer.svelte';
  import { preserveComposerFocus } from './focus';
  import type { ActivityDetail } from './protocol';
  import type { WorkspaceMemory } from './workspace-memory.svelte';
  let { tool, scope, memory, onapprove, refusal = false }: {
    tool: Extract<ActivityDetail, { kind: 'tool' }>; scope: string; memory: WorkspaceMemory;
    onapprove: () => void; refusal?: boolean;
  } = $props();
  let key = $derived(`${scope}/${refusal ? 'refusal' : 'tool'}/${tool.id}`);
  let title = $derived(refusal ? `${tool.name} · ${tool.confidence}` : `${tool.name}${tool.label ? ` · ${tool.label}` : ''} · ${tool.status}`);
</script>

<Drawer id={key} {title} tone={refusal ? 'error' : 'neutral'} open={!!memory.drawers[key]} ontoggle={open => memory.drawers[key] = open}>
  <p class="secondary">Synthetic tool record · no action is executed</p>
  <h4>Arguments</h4><pre class="tool-text">{tool.arguments}</pre>
  <h4>Result</h4><pre class="tool-text">{tool.output}</pre>
  {#if refusal}
    <Button onpointerdown={preserveComposerFocus} onclick={onapprove}>Approve</Button>
    <p class="secondary">Preview only. Approval cannot change this historical record.</p>
  {/if}
</Drawer>
