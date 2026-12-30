<script module lang="ts">
  import type { Navigator, Note, PanelProps } from './types';
  export type Action = { type: 'note' | 'delete'; sessionId?: string; note?: Note }
    | { type: 'share'; peerId?: string; sessionId?: string };
</script>

<script lang="ts">
  import { untrack } from 'svelte';
  import Button from '../Button.svelte';
  import FeatureDialog from '../FeatureDialog.svelte';
  import Icon from '../ui/Icon.svelte';
  import Select from '../ui/Select.svelte';
  import { voyageTitle } from './types';

  let { action, navigator, state: catalog, error, busy, oncommand, onclose }: Pick<PanelProps, 'state' | 'error' | 'busy' | 'oncommand'> & {
    action: Action; navigator: Navigator; onclose: () => void;
  } = $props();
  const title = $derived({
    note: action.type === 'note' && action.note ? 'Edit note' : 'Add note', delete: 'Delete note?', share: 'Share message',
  }[action.type]);
  const deleting = $derived(action.type === 'delete');
  let peerId = $state(untrack(() => action.type === 'share' ? action.peerId ?? '' : ''));
  let voyageId = $state(untrack(() => action.type === 'share' ? action.sessionId ?? '' : ''));
  const peers = $derived(catalog.navigators.filter(item => !item.deleted && navigator.conavigatorIds.includes(item.id)));
  const peer = $derived(peers.find(item => item.id === peerId));
  let text = $state(untrack(() => action.type === 'note' ? action.note?.text ?? '' : ''));
  let submitted = $state(false);
  const valid = $derived.by(() => {
    if (deleting) return true;
    if (!text.trim()) return false;
    return action.type !== 'share' || (!!peer && navigator.voyages.some(v => v.sessionId === voyageId));
  });

  // Keep the draft on failure; never retry a mutation automatically.
  $effect(() => {
    if (submitted && !busy) {
      submitted = false;
      if (!error) onclose();
    }
  });

  function submit() {
    if (!valid || busy || submitted) return;
    submitted = true;
    const navigatorId = navigator.id;
    switch (action.type) {
      case 'note': case 'delete':
        oncommand('note', { navigatorId, sessionId: action.sessionId, id: action.note?.id, text: deleting ? '' : text });
        break;
      case 'share': oncommand('share', { navigatorId, sessionId: voyageId, peerId, text }); break;
    }
  }
</script>

<FeatureDialog {title} {busy} {onclose} showClose={false}>
  {#if action.type === 'delete'}
    <p>This removes the note from {action.sessionId ? 'this voyage' : navigator.name}.</p><p>{action.note?.text}</p>
  {:else if action.type === 'share'}
    {#if !action.sessionId}
      <Select label="Source voyage" bind:value={voyageId} disabled={busy} options={[
        { value: '', label: 'Choose a voyage' }, ...navigator.voyages.map(v => ({ value: v.sessionId, label: voyageTitle(v) }))]} />
      <Select label="Co-Navigator" bind:value={peerId} disabled={busy} options={[
        { value: '', label: 'Choose a Co-Navigator' }, ...peers.map(p => ({ value: p.id, label: p.name }))]} />
    {/if}
    <p>Send to {peer?.name ?? 'a Co-Navigator'} in a separate voyage. Only this message is shared.</p>
  {:else if action.type === 'note'}<p>{action.sessionId ? 'For this voyage only.' : `For all ${navigator.name} voyages.`} Never store secrets.</p>{/if}
  {#if !deleting}
    <label>{action.type === 'note' ? 'Note' : 'Message'}<textarea rows="5" bind:value={text} disabled={busy}></textarea></label>
  {/if}
  {#if error}<p role="alert">{error}</p>{/if}
  {#snippet actions()}
    <Button disabled={busy} onclick={onclose}>Cancel</Button>
    {#if deleting}
      <button class="icon-control trash" type="button" aria-label={title} disabled={busy} onclick={submit}><Icon name="trash" /></button>
    {:else}
      <Button variant="primary" disabled={busy || !valid} onclick={submit}>
        {action.type === 'share' ? 'Share' : 'Save note'}
      </Button>
    {/if}
  {/snippet}
</FeatureDialog>
