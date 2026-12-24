<script lang="ts">
  import Button from '../Button.svelte';
  import Icon from '../ui/Icon.svelte';
  import FlowSignals from './FlowSignals.svelte';
  import ValidationActions from './ValidationActions.svelte';
  import { runNumberLabel, runStatusLabel, type FlowRun } from './types';

  let { run, task, disabled, canDecide, onDecide, onClear, onOpen }: {
    run: FlowRun; task?: string; disabled: boolean; canDecide: boolean;
    onDecide: (approved: boolean) => void; onClear: () => void; onOpen: () => void;
  } = $props();
  const name = $derived(`${run.agentName} ${runNumberLabel(run)}`);
  const details = $derived([run.manual && 'Manual', run.sourceName, (!run.sessionId && run.output) || task || `Task #${run.taskId}`].filter(Boolean).join(' · '));
  const label = $derived(`${name} · ${runStatusLabel(run)} · ${details}${run.sessionId ? '' : ' · No session'}`);

  let start: PointerEvent | undefined;
  let moved = false;
  function down(event: PointerEvent & { currentTarget: HTMLButtonElement }) {
    if (event.button !== 0 || !event.isPrimary) return cancel();
    start = event;
    moved = false;
    if (event.isTrusted) event.currentTarget.setPointerCapture(event.pointerId);
  }
  function cancel() {
    if (start) moved = true;
    start = undefined;
  }
  function move(event: PointerEvent) {
    if (event.pointerId !== start?.pointerId) return;
    const dx = Math.abs(event.clientX - start.clientX), dy = Math.abs(event.clientY - start.clientY);
    if (Math.max(dx, dy) > 8) moved = true;
    if (dy > Math.max(8, dx)) cancel();
  }
  function up(event: PointerEvent) {
    move(event);
    if (event.pointerId !== start?.pointerId) return;
    const dx = Math.abs(event.clientX - start.clientX), dy = Math.abs(event.clientY - start.clientY);
    start = undefined;
    if (event.pointerType === 'touch' && !disabled && !run.awaitingDecision && dx >= 48 && dx > 1.5 * dy) onClear();
  }
</script>

<div class="inbox-row" class:validation={run.awaitingDecision} role="group" aria-label={name}>
  <Button class="result" variant="ghost" title={label} aria-label={label} {disabled}
    aria-disabled={!run.sessionId || undefined} tabindex={run.sessionId ? 0 : -1}
    onpointerdown={down} onpointermove={move} onpointerup={up} onpointercancel={cancel} onlostpointercapture={cancel}
    onclick={event => { if (run.sessionId && (!moved || !event.detail)) onOpen(); }}>
    <FlowSignals {run} pending={run.awaitingDecision} />
    <span class="summary">
      <span class="title">
        <span class="clip">{name}</span>
        <strong class:pending={run.awaitingDecision} class:running={run.status === 'running'}
          class:failure={run.status === 'failure' || run.status === 'error'}>{runStatusLabel(run)}</strong>
      </span>
      <span class="details"><span class="clip">{details}</span>{#if !run.sessionId} · No session{/if}</span>
    </span>
    {#if run.sessionId}<Icon name="chevronRight" />{/if}
  </Button>
  {#if run.awaitingDecision}
    <ValidationActions disabled={disabled || !canDecide} {onDecide} />
  {:else}
    <Button {disabled} onclick={onClear}>Clear</Button>
  {/if}
</div>

<style>
  .inbox-row { display: flex; align-items: center; gap: var(--space-2); margin-top: var(--space-3); padding-right: var(--space-3); background: var(--color-surface); border-radius: var(--radius-sm); }
  .inbox-row :global(.result) { flex: 1; min-width: 0; padding: var(--space-4) var(--space-2); text-align: left; touch-action: pan-y pinch-zoom; user-select: none; }
  .inbox-row :global(.result[aria-disabled=true]) { cursor: default; background: transparent; }
  .summary { min-width: 0; display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-1); margin-right: auto; }
  .title, .details { display: flex; align-items: center; gap: var(--space-3); white-space: nowrap; }
  .title { flex-wrap: wrap; row-gap: var(--space-1); font-size: var(--text-body); }
  .clip { overflow: hidden; text-overflow: ellipsis; }
  strong { font-size: var(--text-control); color: var(--color-added); }
  strong.running { color: var(--color-text-secondary); }
  strong.pending { color: var(--color-tool); }
  strong.failure { color: var(--color-error); }
  .details { gap: var(--space-1); color: var(--color-text-secondary); font-weight: var(--font-weight-regular); }
  @container workspace (max-width: 570px) {
    .validation { flex-wrap: wrap; justify-content: flex-end; padding-bottom: var(--space-3); }
    .validation :global(.result) { flex-basis: 100%; padding-bottom: var(--space-2); }
    .inbox-row :global(.result) { gap: var(--space-2); }
  }
</style>
