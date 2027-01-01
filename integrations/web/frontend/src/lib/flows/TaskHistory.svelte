<script lang="ts">
  import Button from '../Button.svelte';
  import Icon from '../ui/Icon.svelte';
  import FlowSignals from './FlowSignals.svelte';
  import { runNumberLabel, runStatusLabel, runStatusTone, type FlowRun } from './types';

  let { items, runLabel, canOpenJob, openJob }: {
    items: FlowRun[]; runLabel: (run: FlowRun) => string;
    canOpenJob: (run: FlowRun) => boolean; openJob: (run: FlowRun) => void;
  } = $props();

  // Parents are in arrival order. A join can consume older results in addition
  // to the result that triggered its siblings. Roots share the task input.
  const steps = $derived.by(() => {
    const groups: FlowRun[][] = [];
    for (const run of items) {
      const group = groups.at(-1);
      const first = group?.[0];
      if (group && first && !first.manual && !run.manual && first.flowVersion === run.flowVersion &&
          first.parents.at(-1) === run.parents.at(-1) &&
          (run.parents.length || (!run.previousContext?.length && !first.previousContext?.length)) &&
          !group.some(job => job.agentId === run.agentId)) {
        group.push(run);
      } else groups.push([run]);
    }
    return groups;
  });

  // Follow arrivals only at the live end. Pin earlier steps by job, not position.
  let pinned = $state<string>();
  const last = $derived(steps.length - 1);
  const index = $derived.by(() => {
    const found = pinned ? steps.findIndex(group => group[0].id === pinned) : -1;
    return found < 0 ? last : found;
  });
  function go(to: number) { pinned = to === last ? undefined : steps[to][0].id; }
</script>

<div class="history" role="group" aria-label="Job history">
  {#if last > 0}
    <div class="controls">
      <button type="button" class="icon-control" disabled={!index} aria-label="First step" title="First step" onclick={() => go(0)}><Icon name="chevronFirst" /></button>
      <button type="button" class="icon-control" disabled={!index} aria-label="Previous step" title="Previous step" onclick={() => go(index - 1)}><Icon name="chevronLeft" /></button>
      <span class="secondary" aria-live="polite">{index + 1} of {steps.length}</span>
      <button type="button" class="icon-control" disabled={index === last} aria-label="Next step" title="Next step" onclick={() => go(index + 1)}><Icon name="chevronRight" /></button>
      <button type="button" class="icon-control" disabled={index === last} aria-label="Latest step" title="Latest step" onclick={() => go(last)}><Icon name="chevronLast" /></button>
    </div>
  {/if}
  <div class="jobs">
    {#each steps[index] as run (run.id)}
      <Button variant="ghost" title={runLabel(run)} aria-label={`Jobs ${runLabel(run)}`}
        disabled={!canOpenJob(run)} onclick={() => openJob(run)}>
        <FlowSignals {run} reserve />
        <span class="clip">{run.agentName}</span>
        <span class="secondary">{runNumberLabel(run)}{run.manual ? ' · Manual' : ''}</span>
        {#if run.humanValidation || run.crewmateCheck || run.switchNode || run.status === 'failure' || run.status === 'error'}
          <span class="flow-status" data-status={runStatusTone(run)}>{runStatusLabel(run)}</span>
        {/if}
        {#if run.output}<span class="clip secondary output">{run.output}</span>{/if}
        {#if run.crewmateCheck && run.diveId}<span class="original">Open original dive</span><Icon name="chevronRight" size="sm" />
        {:else if run.sessionId}<Icon name="arrowRight" size="sm" />{/if}
      </Button>
    {/each}
  </div>
</div>

<style>
  .history, .controls { display: flex; align-items: center; }
  .history { min-width: 0; gap: var(--space-3); background: var(--color-surface); border-radius: var(--radius-sm); padding: var(--space-3); }
  .controls { color: var(--color-text-secondary); border-right: var(--border-width) solid var(--border-default); padding-right: var(--space-3); }
  .controls span { white-space: nowrap; text-align: center; min-width: 4em; font-variant-numeric: tabular-nums; }
  .jobs { flex: 1; display: grid; grid-template-columns: minmax(0, 1fr); min-width: 0; }
  .jobs :global(button) { justify-content: flex-start; text-align: left; min-width: 0; padding-inline: var(--space-2); }
  .jobs :global(.ds-icon) { margin-left: auto; }
  .original { color: var(--color-info); }
  .clip { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .output { flex: 1; }
  @container workspace (max-width: 680px) {
    .history { flex-direction: column; align-items: stretch; gap: var(--space-1); }
    .controls { justify-content: space-between; padding-right: 0; border-right: none; }
    .controls button { width: var(--touch-target); height: var(--touch-target); }
    .jobs :global(button) { flex-wrap: wrap; min-height: var(--touch-target); gap: var(--space-2); }
    .output { display: none; }
  }
</style>
