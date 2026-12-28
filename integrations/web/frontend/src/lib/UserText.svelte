<script lang="ts">
  import type { userMarkup } from './userText';
  let { blocks }: { blocks: ReturnType<typeof userMarkup> } = $props();
</script>

{#each blocks as block}
  <span class:quote-line={block.quoted}>
    {#each block.parts as part}
      {#if part.style}<span class={part.style}>{part.text}</span>{:else}{part.text}{/if}
    {/each}
  </span>
{/each}

<style>
  .inline-quote { color: var(--color-attention); }
  .quote-line { display: inline-block; vertical-align: top; width: 100%; background: var(--palette-quote); }
  :global(.draft-ink) .quote-line { background: var(--palette-input-quote); }
</style>
