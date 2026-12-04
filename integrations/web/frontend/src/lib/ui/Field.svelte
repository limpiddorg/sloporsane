<script lang="ts">
  import type { HTMLInputAttributes } from 'svelte/elements';
  let { label, hint = '', error = '', value = $bindable(''), ...attributes }: HTMLInputAttributes & {
    label: string; hint?: string; error?: string; value?: string;
  } = $props();
  const id = $props.id();
</script>
<label class="ds-field"><span>{label}</span><input {...attributes} bind:value aria-invalid={!!error} aria-describedby={hint || error ? id : undefined} />
  {#if hint || error}<span {id} class="type-description" class:field-error={!!error}>{error || hint}</span>{/if}
</label>
