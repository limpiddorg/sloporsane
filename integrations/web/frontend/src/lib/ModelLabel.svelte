<script lang="ts">
  import Icon from './ui/Icon.svelte';

  let { model, reasoning, levels }: { model?: string; reasoning?: string; levels?: string[] } = $props();
</script>

{#if model}<span class="name">{model.split('/').at(-1)}</span>{/if}
{#if reasoning}
  <span class="thinking">
    <Icon name="brain" size="sm" />
    <span class="level">
      <span>{reasoning}</span>
      {#each levels ?? [] as level}<span aria-hidden="true">{level}</span>{/each}
    </span>
    {#if levels}<Icon name="chevronDown" size="xs" />{/if}
  </span>
{/if}

<style>
  .name { min-width: 0; max-width: 100%; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .thinking { display: flex; align-items: center; gap: var(--space-1); max-width: 100%; text-transform: capitalize;
    font-size: var(--text-metadata); color: var(--color-text-secondary); }
  /* Size the label to the widest level without moving the icons on selection. */
  .level { display: grid; min-width: 0; margin-right: auto; }
  .level > span { grid-area: 1 / 1; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .level > [aria-hidden] { visibility: hidden; }
</style>
