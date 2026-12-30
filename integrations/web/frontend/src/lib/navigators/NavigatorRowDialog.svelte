<script lang="ts">
  import { untrack } from 'svelte';
  import Button from '../Button.svelte';
  import Field from '../ui/Field.svelte';
  import Icon from '../ui/Icon.svelte';
  import NavigatorDialog from './NavigatorDialog.svelte';
  import type { Navigator } from './types';

  let { navigator, current, deleting, ready, onconfirm, onclose }: {
    navigator: Navigator; current?: Navigator; deleting: boolean; ready: boolean;
    onconfirm: (fields: Record<string, unknown>) => Promise<string | undefined>; onclose: () => void;
  } = $props();
  const impact = $props.id();
  const title = $derived(deleting ? `Delete “${navigator.name}”?` : 'Edit Navigator');
  let dialog: NavigatorDialog;
  let name = $state(untrack(() => navigator.name));
  let prompt = $state(untrack(() => navigator.prompt));
  let submitting = $state(false);
  let error = $state<string>();
  const stale = $derived(current?.deleted || current?.revision !== navigator.revision);
  const valid = $derived(deleting || (name.trim() && prompt.trim() && (name.trim() !== navigator.name || prompt !== navigator.prompt)));
  const disabled = $derived(submitting || !ready || stale || !valid);

  async function submit() {
    if (disabled) return;
    submitting = true;
    error = undefined;
    // The confirmation and its links belong to the revision the user saw, not a later refresh.
    const target = { navigatorId: navigator.id, revision: navigator.revision };
    error = await onconfirm(deleting ? target : { ...target, name: name.trim(), prompt,
      flowIds: navigator.flowIds, conavigatorIds: navigator.conavigatorIds });
    if (error) submitting = false;
    else dialog.close();
  }
</script>

<NavigatorDialog bind:this={dialog} {title} {onclose} busy={submitting} describedBy={deleting ? impact : undefined}>
  <form autocomplete="off" onsubmit={event => { event.preventDefault(); if (!deleting) void submit(); }}>
    {#if deleting}
      <div id={impact}>
        <p>This will remove the Navigator from the active list and stop future automation.</p>
        <p>Voyages, history and all other linked data will be kept.</p>
      </div>
    {:else}
      <Field label="Name" bind:value={name} required disabled={submitting} />
      <label class="ds-field">Main mission<textarea rows="6" bind:value={prompt} required disabled={submitting}></textarea></label>
    {/if}
    {#if error}<p role="alert">{error}</p>{/if}
    {#if stale && !submitting}
      <p role="alert">{current && !current.deleted ? 'The saved revision changed. Close and reopen to review it.' : 'This Navigator is no longer active.'}</p>
    {/if}
    <footer class="controls">
      <Button data-initial-focus disabled={submitting} onclick={() => dialog.close()}>Cancel</Button>
      {#if deleting}
        <button type="button" class="icon-control trash" title="Delete Navigator" aria-label={`Delete Navigator: ${navigator.name}`}
          {disabled} onclick={submit}><Icon name="trash" /></button>
      {:else}
        <Button type="submit" variant="primary" {disabled}>Save changes</Button>
      {/if}
    </footer>
  </form>
</NavigatorDialog>

<style>
  form { display: grid; gap: var(--space-5); grid-template-columns: minmax(0, 1fr); }
  form :global(.ds-field) { gap: var(--space-3); font-size: var(--text-subsection); }
  textarea { resize: vertical; }
  p + p { margin-top: var(--space-3); color: var(--color-text-secondary); }
  [role='alert'] { color: var(--color-attention); }
  footer { justify-content: flex-end; }
</style>
