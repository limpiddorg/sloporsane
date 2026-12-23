<script lang="ts">
  import Disclosure from '../ui/Disclosure.svelte';
  import SafeContent from '../SafeContent.svelte';
  import { renderMarkdown } from '../markdown';
  import { outputLabel } from './graph';
  import type { FlowRun } from './types';

  let { context }: { context: NonNullable<FlowRun['validationContext']> } = $props();
  const latest = $derived(context.outputs.at(-1));
</script>

{#snippet output(item: typeof context.outputs[number])}
  <strong>{item.agentName}</strong> · <span class:failure={item.status === 'failure'}>{outputLabel(item.status, item.humanValidation)}</span>
  <SafeContent html={renderMarkdown(item.output)} />
{/snippet}

<Disclosure title="Previous context">
  <article class="conversation-message">
    <strong>Original task</strong>
    <p class="plain-message">{context.task}</p>
    {#each context.outputs.slice(0, -1) as item}
      <div class="flow-input">{@render output(item)}</div>
    {/each}
  </article>
</Disclosure>
{#if latest}
  <article class="conversation-message">
    <strong>Model Output</strong> · {@render output(latest)}
  </article>
{/if}
