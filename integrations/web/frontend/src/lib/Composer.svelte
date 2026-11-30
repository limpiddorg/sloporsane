<script lang="ts">
  import Button from './Button.svelte';
  import Notice from './Notice.svelte';
  let { id, label, value = $bindable(''), mode = 'sane', disabled = false,
    busy = false, error = '', hint = 'Enter inserts a new line. Use Send to submit.', onsubmit }: {
    id: string;
    label: string;
    value?: string;
    mode?: 'sane' | 'slop';
    disabled?: boolean;
    busy?: boolean;
    error?: string;
    hint?: string;
    onsubmit?: (value: string) => void;
  } = $props();
</script>

<form class="composer" onsubmit={(event) => {
  event.preventDefault();
  if (!disabled && !busy) onsubmit?.(value);
}}>
  <label for={id}>{label}</label>
  <textarea {id} data-composer bind:value {disabled} rows="3" aria-invalid={!!error}
    aria-describedby="{id}-hint{error ? ` ${id}-error` : ''}"></textarea>
  <div class="composer-actions">
    <span class="mode-label {mode}">{mode === 'sane' ? 'Sane' : 'Slop'}</span>
    <p id="{id}-hint" class="secondary">{hint}</p>
    <Button type="submit" variant="primary" {disabled} loading={busy}>{busy ? 'Sending…' : 'Send'}</Button>
  </div>
  {#if error}<div id="{id}-error"><Notice tone="error" title={error} /></div>{/if}
</form>
