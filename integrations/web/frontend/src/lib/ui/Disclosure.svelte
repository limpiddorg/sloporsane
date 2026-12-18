<script lang="ts">
  import type { Snippet } from 'svelte';
  import Icon from './Icon.svelte';
  import { collapse, resize } from './motion';
  let { title, open = $bindable(false), children, indicators, actions, class: className = '', onchange = () => {} }: {
    title: string | Snippet; open?: boolean; children: Snippet; indicators?: Snippet; actions?: Snippet; class?: string; onchange?: (open: boolean) => void;
  } = $props();
  const id = $props.id();
</script>
<section class="ds-disclosure {className}">
  <button type="button" class="ds-disclosure-toggle" aria-expanded={open} aria-controls={open ? id : undefined}
    onclick={() => { open = !open; onchange(open); }}><span class="disclosure-chevron" class:expanded={open}><Icon name="chevronRight" size="sm" /></span><span class="disclosure-title">{#if typeof title === 'string'}{title}{:else}{@render title()}{/if}</span>{#if indicators}{@render indicators()}{/if}</button>
  {@render actions?.()}
  {#if open}<div {id} transition:collapse><div class="ds-resize" use:resize><div class="ds-resize-content ds-disclosure-body">{@render children()}</div></div></div>{/if}
</section>
