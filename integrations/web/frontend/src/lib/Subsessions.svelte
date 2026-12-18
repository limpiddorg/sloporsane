<script lang="ts">
  import Button from './Button.svelte';
  import Disclosure from './ui/Disclosure.svelte';
  import LoadingBuoy from './ui/LoadingBuoy.svelte';
  import { statistics } from './statistics';
  import type { Payload } from './daemon';

  let { summary, open, onchange, onread }: {
    summary: Payload; open: boolean; onchange: (open: boolean) => void; onread: (id: string) => void;
  } = $props();
  let delta = $state(0);
  $effect(() => {
    delta = 0;
    if (!summary.running) return;
    const received = performance.now();
    const timer = setInterval(() => delta = performance.now() - received, 250);
    return () => clearInterval(timer);
  });
  function metrics(row: Payload) {
    const elapsed = statistics(row.duration_ms + (row.running ? delta : 0), null);
    return `${elapsed} • ${row.messages} ${row.messages === 1 ? 'message' : 'messages'}`;
  }
</script>

<Disclosure class="live-activity subsessions" {open} {onchange}>
  {#snippet title()}
    Subsessions{#if summary.running}<LoadingBuoy />{/if}
    <span class="secondary">• {summary.items.length} {summary.items.length === 1 ? 'subsession' : 'subsessions'}</span>
    <span class="secondary statistics">• {metrics(summary)}</span>
  {/snippet}
  {#each summary.items as row (row.id)}
    {@const label = row.parentName ? `${row.parentName} › ${row.name}` : row.name}
    <div class="subsession">
      <span class="label"><span class="name" title={label}>{label}</span>{#if row.running}<LoadingBuoy />{/if}</span>
      <span class="statistics"><span class="separator">• </span>{metrics(row)}</span>
      <Button onclick={() => onread(row.id)}>Read</Button>
    </div>
  {/each}
</Disclosure>
<style>
  :global(.live-activity.subsessions .ds-disclosure-body) { margin-left: calc(var(--activity-indent, 0px) + var(--space-6)); padding-left: var(--space-6); }
  :global(.live-activity.subsessions > button .disclosure-title) { white-space: normal; }
  .statistics { display: inline-block; }
  .subsession { display: flex; align-items: center; gap: var(--space-2); padding-block: var(--space-1); font-size: var(--text-description); line-height: var(--leading-description); }
  .label { display: flex; min-width: 0; align-items: center; gap: var(--space-2); }
  .name { text-overflow: ellipsis; white-space: nowrap; overflow: hidden; min-width: 3ch; }
  .subsession :global(.buoy-slot) { flex: none; margin: 0; color: var(--color-text-secondary); }
  .subsession .statistics { margin-right: auto; color: var(--color-text-secondary); }
  .subsession :global(button) { flex: none; }
  @container workspace (max-width: 480px) {
    :global(.live-activity.subsessions .ds-disclosure-body) { padding-left: var(--space-4); }
    .subsession { display: grid; grid-template-columns: minmax(0, 1fr) auto; row-gap: 0; }
    .subsession :global(button) { grid-area: 1 / 2 / 3; }
    .separator { display: none; }
  }
</style>
