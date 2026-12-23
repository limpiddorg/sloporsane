<script lang="ts">
  import Disclosure from '../ui/Disclosure.svelte';
  import type { Snippet } from 'svelte';
  import { outputLabel } from './graph';
  import type { FlowRun } from './types';

  type Context = NonNullable<FlowRun['validationContext']>;
  let { context, children }: { context: Context; children: Snippet<[Context['outputs'][number]]> } = $props();
  const latest = $derived(context.outputs.at(-1));
</script>

{#snippet output(item: typeof context.outputs[number])}
  <strong>{item.agentName}</strong> · <span class:failure={item.status === 'failure'}>{outputLabel(item.status, item.humanValidation)}</span>
  {@render children(item)}
{/snippet}

<Disclosure title="Previous context">
  <article class="conversation-message">
    <strong>Original task</strong>
    <p class="plain-message">{context.task}</p>
    {#each context.outputs.slice(0, -1) as item, index}
      <div class="flow-input" data-preview-turn={`context-${index}`}>{@render output(item)}</div>
    {/each}
  </article>
</Disclosure>
{#if latest}
  <article class="conversation-message" data-preview-turn="model-output">
    <strong>Model Output</strong> · {@render output(latest)}
  </article>
{/if}
