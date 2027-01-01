<script lang="ts">
  import Button from '../Button.svelte';
  import Icon from '../ui/Icon.svelte';
  import ValidationActions from './ValidationActions.svelte';
  import { needsDecision, runStatusLabel, type FlowRun } from './types';

  let { run, disabled, fromInbox, withText, onDecide, onBack }: {
    run?: FlowRun; disabled: boolean; fromInbox?: boolean; withText?: boolean; onDecide: (approved: boolean) => void; onBack?: () => void;
  } = $props();
</script>

{#if !run || needsDecision(run)}
  <div class="validation-bar" class:dive={!run} role="group" aria-label="Human validation">
    <strong>{run ? 'Awaiting your decision' : 'Human validation'}</strong>
    <ValidationActions dive={!run} {disabled} {withText} {onDecide} />
  </div>
{:else if run.status === 'success' || run.status === 'failure'}
  <div class="validation-bar decided" class:rejected={run.status === 'failure'}>
    <strong role="status"><Icon name={run.status === 'success' ? 'check' : 'close'} />{runStatusLabel(run)}</strong>
    <Button onclick={onBack}><Icon name="chevronLeft" />{fromInbox ? 'Back to Inbox' : 'Back to jobs'}</Button>
  </div>
{/if}

<style>
  .validation-bar, strong { display: flex; align-items: center; gap: var(--space-3); }
  .validation-bar {
    flex-wrap: wrap; justify-content: flex-end; padding: var(--space-4) var(--space-5);
    background: var(--color-surface); border-radius: var(--radius-sm);
  }
  strong { margin-right: auto; }
  .validation-bar:not(.decided) :global(button) { min-width: 7rem; }
  .decided { color: var(--color-success); }
  .rejected { color: var(--color-failure); }
  .rejected strong { background: var(--color-on-accent); }
  @container workspace (max-width: 550px) {
    .validation-bar:not(.decided) strong { flex-basis: 100%; }
    .validation-bar:not(.decided) :global(button) { flex: 1; }
  }
  @container workspace (max-width: 400px) {
    .dive { padding: var(--space-3); }
    .dive :global(button) { font-size: var(--text-description); padding-inline: var(--space-2); gap: var(--space-2); }
  }
  @container workspace (max-width: 335px) {
    .dive :global(.ds-icon) { display: none; }
  }
</style>
