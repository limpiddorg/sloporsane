<script lang="ts">
  import Button from './Button.svelte';
  import Disclosure from './ui/Disclosure.svelte';
  import Icon from './ui/Icon.svelte';
  import LoadingBuoy from './ui/LoadingBuoy.svelte';
  import { collapse } from './ui/motion';
  import { statistics } from './statistics';
  import type { Payload } from './daemon';
  import type { SubsessionNode } from './subsessionDrawers';

  let { summary, sessionId, expandedSubsessions, expandedBranches, onread }: {
    sessionId: string; expandedSubsessions: Set<string>; expandedBranches: Set<string>;
    summary: Payload; onread: (id: string) => void;
  } = $props();
  const keyFor = (row: SubsessionNode) => `${sessionId}/${summary.turn}/${row.id}`;
  const roots: string[] = $derived(summary.items.map(keyFor));
  const open = $derived(roots.some(key => expandedSubsessions.has(key)));
  function toggleDrawer(value: boolean) {
    for (const key of roots) value ? expandedSubsessions.add(key) : expandedSubsessions.delete(key);
  }
  // A root joining an open drawer must stay open if it later splits off.
  $effect(() => { if (open) toggleDrawer(true); });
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

{#snippet details(row: SubsessionNode)}
  <span class="details">
    <span class="label"><span class="name" title={row.name}>{row.name}</span>{#if row.running}<LoadingBuoy />{/if}</span>
    <span class="statistics"><span class="separator">• </span>{metrics(row)}</span>
  </span>
{/snippet}

{#snippet branches(rows: SubsessionNode[], depth = 1)}
  {#each rows as row (row.id)}
    {@const key = keyFor(row)}
    {@const expanded = expandedBranches.has(key)}
    <div class="subsession">
      {#if row.children.length}
        <button type="button" class="ds-disclosure-toggle" aria-expanded={expanded}
          onclick={() => expanded ? expandedBranches.delete(key) : expandedBranches.add(key)}>
          <span class="disclosure-chevron" class:expanded><Icon name="chevronRight" size="sm" /></span>
          {@render details(row)}
        </button>
      {:else}
        {@render details(row)}
      {/if}
      <Button onclick={() => onread(row.id)}>Read</Button>
    </div>
    {#if expanded && row.children.length}
      <div class="children" class:compact={depth >= 5} transition:collapse>
        {@render branches(row.children, depth + 1)}
      </div>
    {/if}
  {/each}
{/snippet}

<Disclosure class="live-activity subsessions" {open} onchange={toggleDrawer}>
  {#snippet title()}
    Subsessions{#if summary.running}<LoadingBuoy />{/if}
    <span class="secondary">• {summary.items.length} {summary.items.length === 1 ? 'subsession' : 'subsessions'}</span>
    <span class="secondary statistics">• {metrics(summary)}</span>
  {/snippet}
  {@render branches(summary.items)}
</Disclosure>
<style>
  :global(.live-activity.subsessions .ds-disclosure-body) { margin-left: calc(var(--activity-indent, 0px) + var(--space-6)); padding-left: var(--space-6); }
  :global(.live-activity.subsessions > button .disclosure-title) { white-space: normal; }
  .statistics { display: inline-block; }
  .children:not(.compact) { margin-left: var(--space-4); padding-left: var(--space-5); border-left: var(--border-width) solid var(--border-subtle); }
  .subsession { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; gap: var(--space-2); padding-block: var(--space-1); font-size: var(--text-description); line-height: var(--leading-description); }
  .subsession .ds-disclosure-toggle { min-height: var(--control-height); padding-inline: var(--space-2); }
  .details { display: flex; align-items: center; min-width: 0; gap: var(--space-2); }
  .subsession > .details { padding-left: calc(var(--space-2) + var(--icon-sm) + var(--icon-label-gap)); }
  .label { display: flex; min-width: 0; align-items: center; gap: var(--space-2); }
  .name { text-overflow: ellipsis; white-space: nowrap; overflow: hidden; min-width: 3ch; color: var(--color-text-primary); }
  .subsession :global(.buoy-slot) { flex: none; margin: 0; color: var(--color-text-secondary); }
  .subsession .statistics { flex: none; color: var(--color-text-secondary); }
  @container workspace (max-width: 480px) {
    :global(.live-activity.subsessions .ds-disclosure-body) { padding-left: var(--space-4); }
    .children:not(.compact) { margin-left: var(--space-3); padding-left: var(--space-3); }
    .details { display: grid; grid-template-columns: minmax(0, 1fr); gap: 0; }
    .separator { display: none; }
  }
</style>
