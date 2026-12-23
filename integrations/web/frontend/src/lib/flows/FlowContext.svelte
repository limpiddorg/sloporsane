<script lang="ts">
  import Disclosure from '../ui/Disclosure.svelte';
  import SafeContent from '../SafeContent.svelte';
  import { renderMarkdown } from '../markdown';
  import { runStatusLabel, type FlowContextOutput, type FlowRun } from './types';

  let { validation, previous }: { validation?: FlowRun['validationContext']; previous: FlowContextOutput[] } = $props();
  const outputs = $derived(validation?.outputs.slice(0, -1) ?? previous);
  const latest = $derived(validation?.outputs.at(-1));
</script>

{#snippet output(item: FlowContextOutput)}
  <strong>{item.agentName}</strong> · <span class:failure={item.status === 'failure'}>{runStatusLabel(item)}</span>
  <SafeContent html={renderMarkdown(item.output)} />
{/snippet}

<Disclosure title="Previous context">
  <article class="conversation-message">
    {#if validation}
      <strong>Original task</strong>
      <p class="plain-message">{validation.task}</p>
    {/if}
    {#each outputs as item}
      <div class="flow-input">{@render output(item)}</div>
    {/each}
  </article>
</Disclosure>
{#if latest}
  <article class="conversation-message">
    <strong>Model Output</strong> · {@render output(latest)}
  </article>
{/if}

<style>
  .flow-input:first-child { margin-top: 0; padding-top: 0; border-top: 0; }
</style>
