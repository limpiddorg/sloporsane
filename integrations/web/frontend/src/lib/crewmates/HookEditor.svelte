<script module lang="ts">
  export type Editor = { kind: 'mentions'; grant?: boolean } | { kind: 'add' } | { kind: 'remove'; name: string } | { kind: 'disconnect' };
</script>

<script lang="ts">
  import { onMount, type Snippet } from 'svelte';
  import { Braces } from '@lucide/svelte';
  import Button from '../Button.svelte';
  import Field from '../ui/Field.svelte';
  import Icon from '../ui/Icon.svelte';
  import Select from '../ui/Select.svelte';
  import CopyField from './CopyField.svelte';
  import CrewmateDialog from './CrewmateDialog.svelte';
  import { HookConflict, type HookAction, type HookReply, type Hooks, type Option } from './hooks';

  let { editor, crewmate, slack, slackIcon, request, onclose }: {
    editor: Editor; crewmate: string; slack: Hooks['slack']; slackIcon: Snippet;
    request: (action: HookAction) => Promise<HookReply>; onclose: () => void;
  } = $props();
  let dialog: CrewmateDialog;
  let busy = $state(false), error = $state('');
  let name = $state(''), sender = $state(''), conversation = $state(''), secret = $state('');
  const identifier = { required: true, maxlength: 128, pattern: '[A-Za-z0-9_\\-]+', title: 'Use letters, numbers, underscores or hyphens.' };
  let channels = $state.raw<Option[]>([]), people = $state.raw<Option[]>([]);
  const names = $derived.by(() => {
    const counts = new Map<string, number>();
    for (const person of people) counts.set(person.name, (counts.get(person.name) ?? 0) + 1);
    return counts;
  });
  let channel = $state(''), senders = $state<string[]>([]), replies = $state(false);
  const title = $derived(editor.kind === 'mentions' ? `Slack · ${slack.workspace}` : editor.kind === 'disconnect'
    ? 'Disconnect Slack?' : editor.kind === 'remove' ? `Remove ${editor.name}?` : 'Custom source');
  const valid = $derived(editor.kind === 'mentions' ? !!channel && senders.length > 0 && senders.length <= 128
    : editor.kind !== 'add' || !!(name && sender && conversation));

  onMount(() => {
    if (editor.kind === 'mentions') void options(slack.channel?.id, true);
  });

  async function options(id?: string, initial = false) {
    if (busy) return;
    busy = true;
    error = '';
    channel = id ?? '';
    people = []; senders = []; replies = false;
    try {
      const result = await request({ action: 'options', channel: id });
      channels = result.channels ?? [];
      if (id && channels.some(item => item.id === id)) {
        people = result.people ?? [];
        if (initial && editor.kind === 'mentions') {
          senders = people.filter(p => slack.people?.some(allowed => allowed.id === p.id)).map(p => p.id);
          replies = !!(editor.grant || slack.replies);
        }
      } else channel = '';
    } catch {
      channel = '';
      error = 'Could not load Slack channels and members. Check that @SOS is still in the channel.';
    }
    finally { busy = false; }
  }

  async function submit() {
    if (busy || !valid || secret) return;
    busy = true;
    error = '';
    try {
      switch (editor.kind) {
        case 'mentions': await request({ action: 'save', channel, senders, replies }); break;
        case 'remove': await request({ action: 'remove', name: editor.name }); break;
        case 'disconnect': await request({ action: 'disconnect' }); break;
        case 'add': {
          const result = await request({ action: 'add', name, sender, conversation });
          if (!result.secret) throw new Error('Missing signing secret.');
          secret = result.secret;
          return;
        }
      }
      dialog.close();
    } catch (failure) {
      if (failure instanceof HookConflict && editor.kind === 'add') error = 'Choose an unused name or remove an existing source.';
      else if (failure instanceof HookConflict && editor.kind === 'mentions') error = 'Check the Slack connection. If another Crewmate uses this channel, choose a different channel or disconnect Slack from that Crewmate first.';
      else error = 'Could not confirm changes. Refresh the profile before trying again.';
    }
    finally { busy = false; }
  }
</script>

<svelte:window onpagehide={() => { if (secret) dialog.close(); }} />
<CrewmateDialog bind:this={dialog} {title} {busy} onclose={() => { secret = ''; onclose(); }}>
  {#snippet icon()}
    {#if editor.kind === 'mentions' || editor.kind === 'disconnect'}{@render slackIcon()}
    {:else}<Braces size={20} strokeWidth={1.5} color="var(--color-info)" />{/if}
  {/snippet}
  <form autocomplete="off" onsubmit={event => { event.preventDefault(); void submit(); }}>
    {#if editor.kind === 'mentions'}
      <p>Choose who can reach {crewmate} by mentioning @SOS in Slack.</p>
      <div class="ds-field">
        Channel
        <span class="hint">Invite @SOS first. Only channels where @SOS is a member appear here.</span>
        <Select label="Channel" value={channel || 'Choose a channel'} options={channels.map(c => ({ label: `#${c.name}`, value: c.id }))}
          disabled={busy || !channels.length} onchange={id => options(id)} />
      </div>
      {#if busy && !people.length}<p role="status">Loading Slack options…</p>
      {:else if !channels.length || (error && !channel)}
        {#if !error}<p class="hint">No invited channels yet.</p>{/if}
        <Button disabled={busy} onclick={() => options()}>Refresh channels</Button>
      {:else if channel}
        <fieldset>
          <legend>Allowed people</legend>
          <div class="controls people">
            {#each people as person (person.id)}
              <label class="ds-choice" title={person.id}>
                <input type="checkbox" bind:group={senders} value={person.id} disabled={busy} />
                {person.name}{#if names.get(person.name) !== 1} ({person.id}){/if}
              </label>
            {:else}<p class="hint">No eligible people in this channel.</p>{/each}
          </div>
          {#if senders.length > 128}<p role="alert">Select up to 128 people.</p>{/if}
        </fieldset>
      {/if}
      <label class="separator ds-choice ds-switch">
        <span><strong>Allow replies in the original thread</strong>
          <span class="hint">Slack MCP can post one public reply per mention without your review. No other Slack tools are enabled.</span>
        </span>
        <input type="checkbox" role="switch" bind:checked={replies} disabled={busy || !channel} />
      </label>
    {:else if editor.kind === 'disconnect'}
      <p>Stop mentions and thread replies for {crewmate} in {slack.workspace}. The app will stay installed in Slack.</p>
    {:else if editor.kind === 'remove'}
      <p>Stop receiving messages from this source and revoke its signing secret. Other sources will keep working.</p>
    {:else if secret}
      <p role="status">Save this signing secret for {name} in your service’s secret manager. You won’t see it again. Never paste it into chat.</p>
      <CopyField label="Signing secret" value={secret} />
    {:else}
      <p>Send signed JSON to {crewmate}’s existing webhook URL. Incoming messages only.</p>
      <Field label="Source name" bind:value={name} placeholder="builds" {...identifier} disabled={busy} />
      <div class="pair">
        <Field label="Allowed sender" bind:value={sender} placeholder="ci" {...identifier} disabled={busy} />
        <Field label="Allowed conversation" bind:value={conversation} placeholder="release" {...identifier} disabled={busy} />
      </div>
      <div class="separator">
        <strong class="controls"><Icon name="lock" /> Signing secret</strong>
        <span class="hint">Generated for this source and shown only once, when you add it.</span>
      </div>
    {/if}
    {#if error}<p role="alert">{error}</p>{/if}
    <footer class="controls">
      {#if secret}
        <Button variant="primary" onclick={() => dialog.close()}>Done</Button>
      {:else}
        <Button variant="ghost" disabled={busy} onclick={() => dialog.close()}>Cancel</Button>
        {#if editor.kind === 'remove'}
          <button type="submit" class="icon-control trash" aria-label={`Remove source: ${editor.name}`} disabled={busy}><Icon name="trash" /></button>
        {:else}
          <Button type="submit" variant="primary" disabled={busy || !valid}>
            {editor.kind === 'add' ? 'Add source' : editor.kind === 'disconnect' ? 'Disconnect' : slack.channel ? 'Save changes' : 'Enable mentions'}
          </Button>
        {/if}
      {/if}
    </footer>
  </form>
</CrewmateDialog>

<style>
  form { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--leading-control); }
  form :global(.ds-field) { gap: var(--space-3); font-size: var(--text-body); }
  form :global(.ds-field input) { min-width: 0; }
  .pair { display: grid; gap: var(--space-4); grid-template-columns: repeat(auto-fit, minmax(min(12rem, 100%), 1fr)); }
  .separator { padding-top: var(--space-5); border-top: 1px solid var(--border-default); }
  .hint { display: block; color: var(--color-text-secondary); font-size: var(--text-control); line-height: var(--leading-code); }
  .ds-switch { font-size: var(--text-body); gap: var(--space-6); }
  .ds-switch .hint { margin-top: var(--space-2); }
  .ds-switch input { flex: none; }
  .ds-switch input:checked { background: var(--color-info); border-color: transparent; }
  .ds-switch input:checked::after { background: var(--color-on-accent); }
  fieldset { margin: 0; padding: 0; border: 0; min-width: 0; }
  legend { padding: 0 0 var(--space-3); }
  .people { max-height: 28dvh; overflow-y: auto; }
  .people label { flex: 1 1 9rem; min-width: 0; padding: var(--space-2) var(--control-padding-x); border: 1px solid transparent; border-radius: var(--radius-sm); background: var(--color-button); }
  .people label:has(:checked) { background: var(--color-selected); border-color: var(--border-focus); }
  .people input { flex: none; }
  [role='alert'] { color: var(--color-attention); }
  footer { justify-content: flex-end; padding-top: var(--space-2); }
</style>
