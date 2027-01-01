<script lang="ts">
  import { untrack } from 'svelte';
  import Button from '../Button.svelte';
  import Field from '../ui/Field.svelte';
  import Icon from '../ui/Icon.svelte';
  import CrewmateDialog from './CrewmateDialog.svelte';
  import type { Crewmate } from './types';

  let { crewmate, current, deleting, ready, onconfirm, onclose }: {
    crewmate: Crewmate; current?: Crewmate; deleting: boolean; ready: boolean;
    onconfirm: (fields: Record<string, unknown>) => Promise<string | undefined>; onclose: () => void;
  } = $props();
  const impact = $props.id();
  const title = $derived(deleting ? `Delete ${crewmate.name} permanently?` : 'Edit Crewmate');
  let dialog: CrewmateDialog;
  let name = $state(untrack(() => crewmate.name));
  let prompt = $state(untrack(() => crewmate.prompt));
  let submitting = $state(false);
  let error = $state<string>();
  const stale = $derived(current?.revision !== crewmate.revision);
  const valid = $derived(deleting || (name.trim() && prompt.trim() && (name.trim() !== crewmate.name || prompt !== crewmate.prompt)));
  const disabled = $derived(submitting || !ready || stale || !valid);

  async function submit() {
    if (disabled) return;
    submitting = true;
    error = undefined;
    // The confirmation and its links belong to the revision the user saw, not a later refresh.
    const target = { crewmateId: crewmate.id, revision: crewmate.revision };
    error = await onconfirm(deleting ? { ...target, permanent: true } : { ...target, name: name.trim(), prompt,
      flowIds: crewmate.flowIds, cocrewmateIds: crewmate.cocrewmateIds });
    if (error) submitting = false;
    else dialog?.close();
  }
</script>

<CrewmateDialog bind:this={dialog} {title} {onclose} busy={submitting} describedBy={deleting ? impact : undefined}>
  <form autocomplete="off" onsubmit={event => { event.preventDefault(); if (!deleting) void submit(); }}>
    {#if deleting}
      <div id={impact}>
        <p>This will permanently delete this Crewmate, its dives, sessions, memories, logbook, triggers, and the flows and jobs it owns.</p>
        <p>Linked user flows and project files will be kept.</p>
        <p>This cannot be undone.</p>
      </div>
    {:else}
      <Field label="Name" bind:value={name} required disabled={submitting} />
      <label class="ds-field">Main mission<textarea rows="6" bind:value={prompt} required disabled={submitting}></textarea></label>
    {/if}
    {#if error}<p role="alert">{error}</p>{/if}
    {#if stale && !submitting}
      <p role="alert">The saved revision changed. Close and reopen to review it.</p>
    {/if}
    <footer class="controls">
      <Button data-initial-focus disabled={submitting} onclick={() => dialog.close()}>Cancel</Button>
      {#if deleting}
        <button type="button" class="icon-control trash" title="Delete permanently" aria-label={`Delete ${crewmate.name} permanently`}
          {disabled} onclick={submit}><Icon name="trash" /></button>
      {:else}
        <Button type="submit" variant="primary" {disabled}>Save changes</Button>
      {/if}
    </footer>
  </form>
</CrewmateDialog>

<style>
  form { display: grid; gap: var(--space-5); grid-template-columns: minmax(0, 1fr); }
  form :global(.ds-field) { gap: var(--space-3); font-size: var(--text-subsection); }
  textarea { resize: vertical; }
  p + p { margin-top: var(--space-3); color: var(--color-text-secondary); }
  p:last-child { color: var(--color-slop); }
  [role='alert'] { color: var(--color-attention); }
  footer { justify-content: flex-end; }
</style>
