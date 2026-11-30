<script lang="ts">
  import type { Snippet } from 'svelte';
  import type { HTMLButtonAttributes } from 'svelte/elements';

  type Props = HTMLButtonAttributes & {
    children: Snippet;
    variant?: 'neutral' | 'primary' | 'sane' | 'slop';
    loading?: boolean;
  };
  let { children, variant = 'neutral', loading = false, disabled = false,
    type = 'button', class: className = '', ...attributes }: Props = $props();
</script>

<button {...attributes} {type} disabled={disabled || loading} aria-busy={loading || undefined}
  class="control {variant} {className}">
  {#if loading}<span class="spinner" aria-hidden="true"></span>{/if}
  {@render children()}
</button>
