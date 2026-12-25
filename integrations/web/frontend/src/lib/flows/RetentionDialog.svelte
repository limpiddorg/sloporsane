<script lang="ts">
  import { untrack } from 'svelte';
  import Button from '../Button.svelte';
  import FeatureDialog from '../FeatureDialog.svelte';
  import Notice from '../Notice.svelte';
  import type { DaemonConnection } from '../daemon';
  import Icon from '../ui/Icon.svelte';
  import Select from '../ui/Select.svelte';
  import type { FlowRetention } from './types';

  let { connection, ready, saved, automaticError, onclose }: {
    connection: DaemonConnection; ready: boolean; saved: FlowRetention; automaticError?: string; onclose: () => void;
  } = $props();
  type Duration = Pick<FlowRetention, 'amount' | 'unit'>;
  const units = [{ value: 'days', label: 'Days' }, { value: 'months', label: 'Months' }];
  // The manual threshold stays independent, including while its confirmation is open.
  let manual = $state<Duration>(untrack(() => ({ amount: saved.amount, unit: saved.unit })));
  let edits = $state<FlowRetention>();
  const draft = $derived(edits ?? saved);
  const changed = $derived(draft.automatic !== saved.automatic || draft.amount !== saved.amount || draft.unit !== saved.unit);
  let confirming = $state(false), busy = $state(false), error = $state('');
  let deleted = $state<number>();

  function duration({ amount, unit }: Duration) {
    return `${amount} ${amount === 1 ? unit.slice(0, -1) : unit}`;
  }
  function valid({ amount }: Duration) { return Number.isInteger(amount) && amount >= 1 && amount <= 9999; }
  function edit(fields: Partial<FlowRetention>) {
    edits = { ...draft, ...fields };
    if (!changed) edits = undefined;
  }
  function cancel() { confirming = false; error = ''; }
  async function save() {
    if (!ready || busy || !changed || !valid(draft)) return;
    busy = true; error = '';
    try {
      const { amount, unit, automatic } = draft;
      await connection.request('flow.retention', { amount, unit, automatic });
      edits = undefined;
    } catch (failure) { error = failure instanceof Error ? failure.message : String(failure); }
    finally { busy = false; }
  }
  async function purge() {
    if (!ready || busy || !confirming || !valid(manual)) return;
    busy = true; error = ''; deleted = undefined;
    try {
      const { amount, unit } = manual;
      const reply = await connection.request('flow.purge', { amount, unit, confirmed: true });
      if (!Number.isSafeInteger(reply.deleted) || reply.deleted < 0) throw new Error('The daemon did not confirm the deletion count.');
      deleted = reply.deleted;
      confirming = false;
    } catch (failure) { error = failure instanceof Error ? failure.message : String(failure); }
    finally { busy = false; }
  }
</script>

{#snippet fields(label: string, value: Duration, update: (next: Duration) => void)}
  <input type="number" min="1" max="9999" step="1" inputmode="numeric" required disabled={busy}
    aria-label={label} aria-invalid={!valid(value)} value={value.amount}
    oninput={event => update({ amount: event.currentTarget.valueAsNumber, unit: value.unit })} />
  <Select label="{label} unit" options={units} value={value.unit} disabled={busy}
    onchange={unit => update({ amount: value.amount, unit: unit as Duration['unit'] })} />
{/snippet}

{#if confirming}
  <FeatureDialog title="Delete conversations?" {busy} showClose={false} onclose={cancel}>
    <p>Permanently delete job conversations inactive for more than {duration(manual)} across all persistent flows? This cannot be undone.</p>
    <p class="secondary">Active conversations and those still needed by other jobs are kept.</p>
    {#if error}<Notice title={error} tone="error" />{/if}
    {#snippet actions()}
      <Button disabled={busy} onclick={cancel}>Cancel</Button>
      <button type="button" class="icon-control trash" aria-label="Delete conversations" title="Delete conversations"
        disabled={!ready || busy} onclick={purge}><Icon name="trash" /></button>
    {/snippet}
  </FeatureDialog>
{:else}
  <FeatureDialog title="Job conversations" {busy} {onclose}>
    <p class="secondary">All persistent flows. Age is based on the last activity in each conversation.</p>
    <section>
      <p>Delete older than</p>
      <div class="duration">
        {@render fields('Delete older than', manual, next => { manual = next; deleted = undefined; })}
        <button type="button" class="icon-control trash" aria-label="Delete conversations" title="Delete conversations"
          aria-haspopup="dialog" disabled={!ready || busy || !valid(manual)}
          onclick={() => { error = ''; confirming = true; }}><Icon name="trash" /></button>
      </div>
      {#if !valid(manual)}<p role="alert">Enter a whole number from 1 to 9999.</p>{/if}
      {#if deleted !== undefined}
        <p class="secondary" role="status">{deleted === 0 ? 'No conversations to delete.' : `Deleted ${deleted} job ${deleted === 1 ? 'conversation' : 'conversations'}.`}</p>
      {/if}
    </section>
    <section>
      <label class="ds-choice">Delete automatically older than
        <input type="checkbox" disabled={busy} checked={draft.automatic} onchange={event => edit({ automatic: event.currentTarget.checked })} />
      </label>
      <div class="duration">
        {@render fields('Automatic deletion age', draft, edit)}
        <Button variant="primary" disabled={!ready || !changed || !valid(draft)} loading={busy} onclick={save}>Save</Button>
      </div>
      {#if !valid(draft)}<p role="alert">Enter a whole number from 1 to 9999.</p>{/if}
      <p role="status"><span class="secondary">Saved:</span> {saved.automatic ? `On · ${duration(saved)}` : 'Off'}</p>
      <p class="secondary">Automatic deletion runs at the start of each job.</p>
    </section>
    {#if automaticError}<Notice title={automaticError} tone="error" />{/if}
    {#if error}<Notice title={error} tone="error" />{/if}
  </FeatureDialog>
{/if}

<style>
  .secondary { font-size: var(--text-body); line-height: var(--leading-body); }
  section + section { border-top: var(--border-width) solid var(--border-strong); padding-top: var(--space-4); }
  section > p:first-child, section > label.ds-choice { font-size: var(--text-body); font-weight: var(--font-weight-medium); }
  section > label.ds-choice { display: flex; justify-content: space-between; }
  .duration {
    display: grid; align-items: center; grid-template-columns: minmax(4rem, 1fr) minmax(0, 2.15fr) 4.25rem;
    gap: var(--space-4); margin-block: var(--space-3); --color-control: var(--color-background);
  }
  .duration .trash { justify-self: center; }
  .duration input, .duration :global(.ds-select > button) { min-width: 0; min-height: max(2.25rem, var(--control-height)); font-size: var(--text-body); }
  .duration :global(.ds-select > button) { background: var(--color-control); border-color: var(--border-strong); font-weight: var(--font-weight-regular); }
  .duration :global(.primary:disabled) { color: var(--color-text-secondary); background: var(--color-selected); opacity: 1; }
  @media (max-width: 380px) { .duration { gap: var(--space-2); grid-template-columns: 4rem minmax(0, 1fr) 3.5rem; } }
</style>
