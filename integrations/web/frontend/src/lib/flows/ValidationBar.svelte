<script lang="ts">
  import Button from '../Button.svelte';
  import Icon from '../ui/Icon.svelte';
  import ValidationActions from './ValidationActions.svelte';
  import { runStatusLabel, type FlowRun } from './types';

  let { run, disabled, fromInbox, withText, onDecide, onBack }: {
    run: FlowRun; disabled: boolean; fromInbox: boolean; withText?: boolean; onDecide: (approved: boolean) => void; onBack: () => void;
  } = $props();
</script>

{#if run.awaitingDecision}
  <div class="validation-bar" role="group" aria-label="Human validation">
    <strong>Awaiting your decision</strong>
    <ValidationActions {disabled} {withText} {onDecide} />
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
  .decided { color: var(--color-added); background: var(--color-surface); border-radius: var(--radius-sm); padding-inline: var(--space-4); }
  .rejected { color: var(--color-error); }
  @container workspace (max-width: 550px) {
    .validation-bar:not(.decided) strong { flex-basis: 100%; }
    .validation-bar:not(.decided) :global(button) { flex: 1; }
  }
</style>
