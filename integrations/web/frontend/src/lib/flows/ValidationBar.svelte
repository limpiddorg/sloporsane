<script lang="ts">
  import Button from '../Button.svelte';
  import Icon from '../ui/Icon.svelte';
  import { runStatusLabel, type FlowRun } from './types';

  let { run, disabled, fromInbox, onDecide, onBack }: {
    run: FlowRun; disabled: boolean; fromInbox: boolean; onDecide: (approved: boolean) => void; onBack: () => void;
  } = $props();
</script>

{#if run.awaitingDecision}
  <div class="validation-bar" role="group" aria-label="Human validation">
    <strong>Awaiting your decision</strong>
    <Button class="reject" {disabled} onclick={() => onDecide(false)}><Icon name="close" />Reject</Button>
    <Button class="approve" {disabled} onclick={() => onDecide(true)}><Icon name="check" />Approve</Button>
  </div>
{:else if run.status === 'success' || run.status === 'failure'}
  <div class="validation-bar decided" class:rejected={run.status === 'failure'}>
    <strong role="status"><Icon name={run.status === 'success' ? 'check' : 'close'} />{runStatusLabel(run)}</strong>
    <Button onclick={onBack}><Icon name="chevronLeft" />{fromInbox ? 'Back to Inbox' : 'Back to jobs'}</Button>
  </div>
{/if}

<style>
  .validation-bar, strong { display: flex; align-items: center; gap: var(--space-2); }
  .validation-bar {
    flex-wrap: wrap; justify-content: flex-end; color: var(--color-tool); padding-block: var(--space-3);
    border-top: var(--border-width) solid var(--border-default);
  }
  strong { margin-right: auto; }
  .validation-bar :global(.reject) { background: color-mix(in srgb, var(--color-slop) 14%, transparent); color: var(--color-error); }
  .validation-bar :global(.approve) { background: var(--color-added); color: var(--color-background); }
  .decided { color: var(--color-added); background: var(--color-surface); border-radius: var(--radius-sm); padding-inline: var(--space-4); }
  .rejected { color: var(--color-error); }
  @container workspace (max-width: 550px) {
    .validation-bar:not(.decided) strong { flex-basis: 100%; }
    .validation-bar:not(.decided) :global(button) { flex: 1; }
  }
</style>
