<script lang="ts">
  import Disclosure from '../ui/Disclosure.svelte';
  import type { Snippet } from 'svelte';
  import SafeContent from '../SafeContent.svelte';
  import { renderMarkdown } from '../markdown';
  import { runStatusLabel, runStatusTone, type FlowContextOutput, type FlowRun } from './types';

  let { validation, previous = [], children }: {
    validation?: FlowRun['validationContext']; previous?: FlowContextOutput[]; children?: Snippet<[FlowContextOutput]>;
  } = $props();
  const outputs = $derived(validation?.outputs.slice(0, -1) ?? previous);
  const latest = $derived(validation?.outputs.at(-1));
</script>

{#snippet output(item: FlowContextOutput)}
  <strong>{item.agentName}</strong> · <span data-verdict={runStatusTone(item)}>{runStatusLabel(item)}</span>
  {#if children}
    {@render children(item)}
  {:else}
    <SafeContent html={renderMarkdown(item.output)} />
  {/if}
{/snippet}

<Disclosure title="Previous context" class="previous-context">
  <article class="conversation-message">
    {#if validation}
      <strong>Original task</strong>
      <p class="plain-message">{validation.task}</p>
    {/if}
    {#each outputs as item, index}
      <div class="flow-input" data-preview-turn={`context-${index}`}>{@render output(item)}</div>
    {/each}
  </article>
</Disclosure>
{#if latest}
  <article class="conversation-message" data-preview-turn="model-output">
    <strong>Model Output</strong> · {@render output(latest)}
  </article>
{/if}

<style>
  :global(.previous-context) { margin-bottom: var(--space-3); }
  :global(.previous-context .ds-disclosure-body) { padding: 0 0 0 var(--space-6); }
  :global(.previous-context) .conversation-message { border-bottom: var(--border-width) solid var(--border-subtle); }
  .conversation-message > strong { color: var(--color-text-primary); }
  .flow-input { padding-top: var(--space-4); margin-top: var(--space-4); }
  .flow-input:first-child { margin-top: 0; padding-top: 0; border-top: 0; }
</style>
