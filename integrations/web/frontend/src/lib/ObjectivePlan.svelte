<script lang="ts">
  import Button from './Button.svelte';
  import Drawer from './Drawer.svelte';
  import SafeContent from './SafeContent.svelte';
  import { preserveComposerFocus } from './focus';
  import type { ObjectivePlanView } from './protocol';
  import type { WorkspaceMemory } from './workspace-memory.svelte';
  let { plan, turn, memory, onimplementation, onunavailable }: {
    plan: ObjectivePlanView; turn: string; memory: WorkspaceMemory;
    onimplementation: () => void; onunavailable: () => void;
  } = $props();
  let key = $derived(`${turn}/objective/${plan.id}`);
</script>

<Drawer id={key} title={plan.title} tone="sane" open={!!memory.drawers[key]} ontoggle={open => memory.drawers[key] = open}>
  {#snippet actions()}
    {#if plan.branch}<Button onpointerdown={preserveComposerFocus} onclick={onimplementation}>Implementation</Button>{/if}
  {/snippet}
  {#if plan.stack}<p class="secondary">{plan.stack}</p>{/if}
  <SafeContent html={plan.html} />
  {#if !plan.branch}
    <div class="plan-actions"><Button onpointerdown={preserveComposerFocus} onclick={onunavailable}>Implementation plan</Button>
      <Button onpointerdown={preserveComposerFocus} onclick={onunavailable}>Implement (Auto plan)</Button></div>
    <p class="secondary">Preview only: starting construction is unavailable.</p>
  {/if}
</Drawer>
