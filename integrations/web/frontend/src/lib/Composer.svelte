<script lang="ts">
  import type { Snippet } from 'svelte';
  import Button from './Button.svelte';
  import Notice from './Notice.svelte';
  let { id, label, value = $bindable(''), mode = 'sane', disabled = false,
    busy = false, busyLabel = 'Sending…', submitDisabled = false, error = '', hint = 'Enter inserts a new line. Use Send to submit.', secondaryActions, onsubmit, onkeydown }: {
    id: string;
    label: string;
    value?: string;
    mode?: 'sane' | 'slop' | null;
    disabled?: boolean;
    busy?: boolean;
    busyLabel?: string;
    submitDisabled?: boolean;
    error?: string;
    hint?: string;
    secondaryActions?: Snippet;
    onsubmit?: (value: string) => void;
    onkeydown?: (event: KeyboardEvent) => void;
  } = $props();
</script>

<form class="composer" onsubmit={(event) => {
  event.preventDefault();
   if (!disabled && !busy && !submitDisabled) onsubmit?.(value);
}}>
  <label for={id}>{label}</label>
  <textarea {id} data-composer bind:value {disabled} {onkeydown} rows="3" aria-invalid={!!error}
    aria-describedby={[hint && `${id}-hint`, error && `${id}-error`].filter(Boolean).join(' ') || undefined}></textarea>
  <div class="composer-actions">
    {#if mode}<span class="mode-label {mode}">{mode === 'sane' ? 'Sane' : 'Slop'}</span>{/if}
    {#if hint}<p id="{id}-hint" class="secondary">{hint}</p>{/if}
    {@render secondaryActions?.()}
    <Button type="submit" variant="primary" disabled={disabled || submitDisabled} loading={busy}>{busy ? busyLabel : 'Send'}</Button>
  </div>
  {#if error}<div id="{id}-error"><Notice tone="error" title={error} /></div>{/if}
</form>
