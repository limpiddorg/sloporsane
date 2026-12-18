<script lang="ts">
  import { onDestroy } from 'svelte';
  import type { Snippet } from 'svelte';
  import { floating } from './overlays';
  import { appear, milliseconds } from './motion';
  let { label, children, align = 'start' }: { label: string; children: Snippet; align?: 'start' | 'end' } = $props();
  let open = $state(false), anchor = $state<HTMLSpanElement>()!, timer: ReturnType<typeof setTimeout>;
  const id = $props.id();
  function show() { clearTimeout(timer); timer = setTimeout(() => open = true, milliseconds(anchor, 'tooltip-delay')); }
  function close() { clearTimeout(timer); open = false; }
  onDestroy(close);
</script>
<svelte:window onkeydown={event => { if (event.key === 'Escape') close(); }} />
<span class="ds-tooltip-anchor" role="group" bind:this={anchor} onpointerenter={show} onpointerleave={close} onfocusin={show} onfocusout={close} aria-describedby={open ? id : undefined}>
  {@render children()}
  {#if open}<span class="ds-tooltip" {id} role="tooltip" use:floating={{ anchor, side: 'top', align }} transition:appear={{ kind: 'tooltip' }}>{label}</span>{/if}
</span>
