<script lang="ts">
  import type { Snippet } from 'svelte';
  import type { HTMLButtonAttributes } from 'svelte/elements';
  import { loop } from './ui/motion';

  type Props = HTMLButtonAttributes & {
    children: Snippet;
    variant?: 'neutral' | 'primary' | 'ghost' | 'danger' | 'sane' | 'slop';
    loading?: boolean;
    implementGlow?: boolean;
  };
  let { children, variant = 'neutral', loading = false, disabled = false, implementGlow = false,
    type = 'button', class: className = '', ...attributes }: Props = $props();
</script>

<button {...attributes} {type} disabled={disabled || loading} aria-busy={loading || undefined}
  class="control {variant} {className}" class:has-implement-glow={implementGlow}>
  {#if implementGlow && !disabled && !loading}<span class="implement-glow" aria-hidden="true" use:loop={{ kind: 'glow', active: true }}><span class="implement-glow-halo"></span></span>{/if}
  {#if loading}<span class="spinner" aria-hidden="true" use:loop={{ kind: 'spinner', active: loading }}></span>{/if}
  {@render children()}
</button>
