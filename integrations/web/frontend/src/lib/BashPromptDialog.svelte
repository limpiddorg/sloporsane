<script lang="ts">
  import { onMount, tick, untrack } from 'svelte';
  import FeatureDialog from './FeatureDialog.svelte';
  import Button from './Button.svelte';
  import type { DaemonConnection, Payload } from './daemon';

  let { prompt, connection, disabled = false }: { prompt: Payload; connection: DaemonConnection; disabled?: boolean } = $props();
  const fields = untrack(() => Object.entries(prompt.fields as Record<string, boolean>));
  let index = $state(0), value = $state(''), busy = $state(false), error = $state('');
  let input = $state<HTMLInputElement>();
  // These values belong only to this mounted dialog, never the chat or browser storage.
  let values: Record<string, string> = {};
  let disposed = false;
  let field = $derived(fields[index]);
  function clear() { values = {}; value = ''; if (input) input.value = ''; }
  onMount(() => () => { disposed = true; clear(); });
  $effect(() => {
    if (!disabled && !busy) void tick().then(() => { if (!disposed) input?.focus(); });
  });
  function preview(text: string) {
    return text.replace(/[\u0000-\u0009\u000b-\u001f\u007f-\u009f\u202a-\u202e\u2066-\u2069]/g,
      character => `\\u${character.charCodeAt(0).toString(16).padStart(4, '0')}`);
  }
  async function answer(accepted: boolean) {
    if (busy || disabled) return;
    busy = true; error = '';
    const reply = accepted ? { ...values } : undefined;
    clear();
    try {
      const response = connection.request(accepted ? 'bash_prompt.reply' : 'bash_prompt.reject', {
        questionId: prompt.questionId, ...(reply ? { values: reply } : {}) });
      if (reply) for (const name of Object.keys(reply)) delete reply[name];
      await response;
    } catch (failure) { if (!disposed) { index = 0; error = String(failure); } }
    finally {
      if (reply) for (const name of Object.keys(reply)) delete reply[name];
      if (!disposed) { busy = false; await tick(); input?.focus(); }
    }
  }
  async function submit() {
    if (busy || disabled || !field) return;
    if (value.includes('\0') || new TextEncoder().encode(value).length > 4096) {
      error = `${field[0]} exceeds input limits (4 KiB, no null bytes).`; return;
    }
    values[field[0]] = value; value = ''; error = '';
    if (index + 1 === fields.length) await answer(true);
    else { index++; await tick(); input?.focus(); }
  }
</script>

<FeatureDialog title="Bash prompt" showClose={false} {busy} onclose={() => answer(false)}>
  <pre class="command" style:max-height="5lh" aria-label="Command template">{preview(prompt.command)}</pre>
  <p class="secondary" aria-label="Working directory">{preview(prompt.workdir)}</p>
  <form onsubmit={event => { event.preventDefault(); void submit(); }} autocomplete="off">
    {#if field}
      <label><span>{field[0]}{#if field[1]}<span class="secret"> (secret)</span>{/if}</span>
        <input bind:this={input} bind:value type={field[1] ? 'password' : 'text'} aria-label={field[0]} disabled={disabled || busy}
          autocomplete="off" spellcheck={false} autocapitalize="off" maxlength={4096}
          oncopy={event => { if (field[1]) event.preventDefault(); }} oncut={event => { if (field[1]) event.preventDefault(); }}
          onkeydown={event => { if (event.key === 'Enter' && (event.repeat || event.isComposing)) event.preventDefault(); }} />
      </label>
      {#if field[1]}<p class="secret">The model will not see this value in the command, but it can see it if the command prints it.</p>{/if}
    {/if}
    {#if error}<p role="alert">{error}</p>{/if}
    <div class="actions">
      <Button type="submit" disabled={disabled || busy}>{index + 1 === fields.length ? 'Run command' : 'Continue'}</Button>
      <Button variant="ghost" disabled={disabled || busy} onclick={() => answer(false)}>Cancel</Button>
    </div>
  </form>
  <p class="secondary">Enter Confirm · Esc Cancel</p>
</FeatureDialog>
<style>
  .command { border-inline: 1px solid var(--color-text-secondary); padding-inline: var(--space-3); }
  form { display: grid; gap: var(--space-4); }
  .secret { color: var(--color-slop); }
</style>
