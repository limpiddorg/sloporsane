<script lang="ts">
  import type { Snippet } from 'svelte';
  import { tick } from 'svelte';
  import Button from '../Button.svelte';
  import { floating, menuKeys } from './overlays';
  import { reveal } from './motion';
  let { label, children, context = false }: { label: string; children: Snippet<[() => void]>; context?: boolean } = $props();
  let open = $state(false), root: HTMLDivElement;
  let anchor = $state<HTMLDivElement>()!, content = $state<HTMLDivElement>()!;
  let point = $state<{ x: number; y: number } | undefined>();
  function close(restore = false) { open = false; if (restore) anchor.querySelector('button')?.focus(); }
  async function show(event?: MouseEvent) { if (event) { event.preventDefault(); point = { x: event.clientX, y: event.clientY }; } else point = undefined;
    open = true; await tick(); content.querySelector<HTMLElement>('button, input')?.focus(); }
</script>
<svelte:window onpointerdown={event => { if (open && !root.contains(event.target as Node)) close(); }} />
<div class="ds-popover-anchor" bind:this={root} onfocusout={event => { if (event.relatedTarget && !root.contains(event.relatedTarget as Node)) close(); }}>
  <div bind:this={anchor}><Button aria-haspopup={context ? 'menu' : 'dialog'} aria-expanded={open} onclick={() => open ? close() : show()} oncontextmenu={context ? show : undefined}>{label}</Button></div>
  {#if open}<div class="ds-popover" role={context ? 'menu' : 'dialog'} aria-label={label} tabindex="-1" bind:this={content} use:floating={{ anchor, point }} use:menuKeys={close} transition:reveal>{@render children(() => close(true))}</div>{/if}
</div>
