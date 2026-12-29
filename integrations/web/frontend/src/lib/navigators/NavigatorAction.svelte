<script module lang="ts">
  import type { Listener, Navigator, Note, PanelProps } from './types';
  export type Action = { type: 'note' | 'delete'; sessionId?: string; note?: Note }
    | { type: 'listen' } | { type: 'unlisten' | 'trigger'; listener: Listener }
    | { type: 'share'; peerId?: string; sessionId?: string };
</script>

<script lang="ts">
  import { untrack } from 'svelte';
  import Button from '../Button.svelte';
  import FeatureDialog from '../FeatureDialog.svelte';
  import Field from '../ui/Field.svelte';
  import Icon from '../ui/Icon.svelte';
  import Select from '../ui/Select.svelte';
  import { voyageTitle } from './types';

  let { action, navigator, state: catalog, error, busy, oncommand, onclose }: Pick<PanelProps, 'state' | 'error' | 'busy' | 'oncommand'> & {
    action: Action; navigator: Navigator; onclose: () => void;
  } = $props();
  const revision = untrack(() => navigator.revision);
  const title = $derived({
    note: action.type === 'note' && action.note ? 'Edit note' : 'Add note', delete: 'Delete note?', listen: 'Add listener',
    unlisten: 'Remove listener?', trigger: 'Trigger webhook?', share: 'Share message',
  }[action.type]);
  const deleting = $derived(action.type === 'delete' || action.type === 'unlisten');
  let peerId = $state(untrack(() => action.type === 'share' ? action.peerId ?? '' : ''));
  let voyageId = $state(untrack(() => action.type === 'share' ? action.sessionId ?? '' : ''));
  const peers = $derived(catalog.navigators.filter(item => navigator.conavigatorIds.includes(item.id)));
  const peer = $derived(peers.find(item => item.id === peerId));
  const sources = $derived(peers
    .flatMap(item => item.voyages.map(v => ({ value: v.sessionId, label: `${item.name} / ${voyageTitle(v)}` }))));
  const targets = $derived([{ value: '', label: 'New voyage' }, ...navigator.voyages.map(v => ({ value: v.sessionId, label: `Resume ${voyageTitle(v)}` }))]);
  let kind = $state('interval');
  let minutes = $state(60);
  let name = $state('');
  let text = $state(untrack(() => action.type === 'note' ? action.note?.text ?? '' : ''));
  let sourceSessionId = $state('');
  let targetSessionId = $state('');
  let submitted = $state(false);
  const valid = $derived.by(() => {
    if (deleting || action.type === 'trigger') return true;
    if (!text.trim()) return false;
    if (action.type === 'share') return !!peer && navigator.voyages.some(v => v.sessionId === voyageId);
    if (action.type !== 'listen') return true;
    if (!name.trim()) return false;
    if (kind === 'interval') return Number.isInteger(minutes) && minutes > 0;
    if (kind === 'voyage') return sources.some(item => item.value === sourceSessionId);
    return true;
  });

  // Keep the draft and the original revision on failure; never retry a mutation automatically.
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
      case 'listen':
        oncommand('listen', { navigatorId, revision, listener: { kind, name: name.trim(), text,
          ...(kind === 'interval' ? { minutes } : kind === 'voyage' ? { sourceSessionId } : {}),
          ...(targetSessionId ? { targetSessionId } : {}) } });
        break;
      case 'unlisten': oncommand('unlisten', { navigatorId, revision, id: action.listener.id }); break;
      case 'trigger': oncommand('trigger', { navigatorId, id: action.listener.id }); break;
      case 'share': oncommand('share', { navigatorId, sessionId: voyageId, peerId, text }); break;
    }
  }
</script>

<FeatureDialog {title} {busy} {onclose} showClose={false}>
  {#if action.type === 'listen'}
    <Field label="Name" bind:value={name} disabled={busy} />
    <div class="ds-field">When
      <Select label="When" bind:value={kind} disabled={busy} options={[
        { value: 'interval', label: 'On a schedule' }, { value: 'voyage', label: 'A linked voyage ends' },
        { value: 'webhook', label: 'Webhook' },
      ]} />
    </div>
    {#if kind === 'interval'}
      <label>Interval in minutes<input type="number" min="1" step="1" bind:value={minutes} disabled={busy} /></label>
    {:else if kind === 'voyage'}
      {#if sources.length}
        <Select label="Voyage to watch" bind:value={sourceSessionId} disabled={busy} options={[{ value: '', label: 'Choose a voyage' }, ...sources]} />
      {:else}<p>Link a Conavigator with a voyage to watch for completion.</p>{/if}
    {:else}<p>Triggered through the authenticated daemon API. No public endpoint is created.</p>{/if}
    <div class="ds-field">Action<Select label="Action" bind:value={targetSessionId} disabled={busy} options={targets} /></div>
  {:else if action.type === 'delete'}
    <p>This removes the note from {action.sessionId ? 'this voyage' : navigator.name}.</p><p>{action.note?.text}</p>
  {:else if action.type === 'unlisten'}
    <p>Stop listening for “{action.listener.name}”?</p>
  {:else if action.type === 'trigger'}
    <p>Run “{action.listener.name}” now? This will {action.listener.targetSessionId ? 'resume its voyage' : 'start a new voyage'}.</p>
    <p>{action.listener.text}</p>
  {:else if action.type === 'share'}
    {#if !action.sessionId}
      <Select label="Source voyage" bind:value={voyageId} disabled={busy} options={[
        { value: '', label: 'Choose a voyage' }, ...navigator.voyages.map(v => ({ value: v.sessionId, label: voyageTitle(v) }))]} />
      <Select label="Conavigator" bind:value={peerId} disabled={busy} options={[
        { value: '', label: 'Choose a Conavigator' }, ...peers.map(p => ({ value: p.id, label: p.name }))]} />
    {/if}
    <p>Send to {peer?.name ?? 'a Conavigator'} in a separate voyage. Only this message is shared.</p>
  {:else if action.type === 'note'}<p>{action.sessionId ? 'For this voyage only.' : `For all ${navigator.name} voyages.`} Never store secrets.</p>{/if}
  {#if !deleting && action.type !== 'trigger'}
    <label>{action.type === 'note' ? 'Note' : 'Message'}<textarea rows="5" bind:value={text} disabled={busy}></textarea></label>
  {/if}
  {#if error}<p role="alert">{error}</p>{/if}
  {#snippet actions()}
    <Button disabled={busy} onclick={onclose}>Cancel</Button>
    {#if deleting}
      <button class="icon-control trash" type="button" aria-label={title} disabled={busy} onclick={submit}><Icon name="trash" /></button>
    {:else}
      <Button variant="primary" disabled={busy || !valid} onclick={submit}>
        {action.type === 'share' ? 'Share' : action.type === 'trigger' ? 'Trigger' : action.type === 'listen' ? 'Add listener' : 'Save note'}
      </Button>
    {/if}
  {/snippet}
</FeatureDialog>
