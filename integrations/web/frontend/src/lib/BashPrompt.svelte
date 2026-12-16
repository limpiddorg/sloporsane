<script lang="ts">
  import { onMount, tick, untrack } from 'svelte';
  import Button from './Button.svelte';
  import Icon from './ui/Icon.svelte';
  import type { DaemonConnection, Payload } from './daemon';

  let { prompt, connection, disabled = false }: { prompt: Payload; connection: DaemonConnection; disabled?: boolean } = $props();
  const fields = untrack(() => Object.entries(prompt.fields as Record<string, boolean>));
  let index = $state(0), value = $state(''), busy = $state(false), error = $state('');
  let input = $state<HTMLInputElement>();
  // Keep values local to this prompt, never in the conversation draft or browser storage.
  let values: Record<string, string> = {};
  let disposed = false;
  let field = $derived(fields[index]);
  function clear() { values = {}; value = ''; if (input) input.value = ''; }
  export function cancel() { void answer(false); }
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
      await tick();
      if (document.activeElement === document.body) document.getElementById('live-draft')?.focus({ preventScroll: true });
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

<form class="chat-composer" aria-label="Bash prompt" onsubmit={event => { event.preventDefault(); void submit(); }} autocomplete="off">
  <header>
    <Icon name="terminal" /><h2 class="type-subsection">Bash prompt</h2>
    {#if fields.length > 1}<span class="secondary">Input {index + 1} of {fields.length}</span>{/if}
  </header>
  <div>
    <pre aria-label="Command template">{preview(prompt.command)}</pre>
    <div class="directory secondary">
      <Icon name="folder" size="sm" /><span aria-label="Working directory">{preview(prompt.workdir)}</span>
    </div>
  </div>
  {#if field}
    <label>
      <span class="type-control">{field[0]}{#if field[1]}{' '}<span class="secret">(secret)</span>{/if}</span>
      <input bind:this={input} bind:value type={field[1] ? 'password' : 'text'} aria-label={field[0]} disabled={disabled || busy}
        aria-describedby={field[1] ? 'bash-secret-warning' : undefined}
        autocomplete="off" spellcheck={false} autocapitalize="off" maxlength={4096}
        oncopy={event => { if (field[1]) event.preventDefault(); }} oncut={event => { if (field[1]) event.preventDefault(); }}
        onkeydown={event => { if (event.key === 'Enter' && (event.repeat || event.isComposing)) event.preventDefault(); }} />
    </label>
  {/if}
  {#if error}<p class="field-error" role="alert">{error}</p>{/if}
  <div class="composer-actions">
    {#if field?.[1]}<p id="bash-secret-warning" class="secondary">The model can see this value if the command prints it.</p>{/if}
    <div class="controls">
      <Button variant="ghost" disabled={disabled || busy} onclick={cancel}>Cancel</Button>
      <Button variant="primary" type="submit" disabled={disabled || busy}>{index + 1 === fields.length ? 'Run command' : 'Continue'}</Button>
    </div>
  </div>
</form>
<style>
  form {
    display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-4); padding: var(--space-4);
    max-height: 60dvh; overflow: auto; overscroll-behavior: contain; overflow-wrap: anywhere;
  }
  header, .directory { display: flex; align-items: center; gap: var(--icon-label-gap); }
  header { color: var(--color-tool); }
  h2 { color: var(--color-text-primary); margin-right: auto; }
  pre { padding: var(--space-3) var(--space-4); max-height: calc(5lh + 2 * var(--space-3)); white-space: pre-wrap; }
  .directory { margin-top: var(--space-2); align-items: flex-start; }
  .directory span { white-space: pre-wrap; font: var(--text-metadata)/var(--leading-metadata) var(--font-code); }
  label { display: grid; gap: var(--space-3); }
  label > span, input { font-family: var(--font-code); }
  input { min-width: 0; outline-offset: 0; }
  .secret { color: var(--color-slop); font-family: var(--font-text); }
  .composer-actions, .controls { justify-content: flex-end; }
</style>
