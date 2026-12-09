<script lang="ts">
  import { onMount, type Snippet } from 'svelte';
  import { numeric } from './motion';
  let { label, children, side = 'left', class: className = '', width = $bindable<number | undefined>() }: {
    label: string; children: Snippet; side?: 'left' | 'right'; class?: string; width?: number;
  } = $props();
  let panel: HTMLDivElement, handle: HTMLButtonElement, dragging = $state(false);
  let origin = 0, initial = 0;
  function set(value: number) {
    const available = (panel.parentElement?.clientWidth ?? innerWidth) - numeric(panel, 'panel-sibling-min-width');
    const maximum = Math.max(0, Math.min(numeric(panel, 'panel-max-width'), available, innerWidth * .6));
    width = Math.max(Math.min(numeric(panel, 'panel-min-width'), maximum), Math.min(value, maximum));
  }
  onMount(() => {
    const observer = new ResizeObserver(() => { if (width !== undefined) set(width); });
    if (panel.parentElement) observer.observe(panel.parentElement);
    return () => observer.disconnect();
  });
</script>
<div class="ds-resizable {className}" class:panel-right={side === 'right'} bind:this={panel} style:width={width ? `${width}px` : undefined} data-resizing={dragging}>
  <div class="ds-panel-scroll">{@render children()}</div>
  <button class="ds-resize-handle" bind:this={handle} type="button" aria-label={`Resize ${label}`} title="Drag or use Left and Right arrows"
    onpointerdown={event => { if (event.button !== 0) return; dragging = true; origin = event.clientX; initial = panel.getBoundingClientRect().width; handle.setPointerCapture(event.pointerId); }}
    onpointermove={event => { if (dragging) set(initial + (event.clientX - origin) * (side === 'right' ? -1 : 1)); }} onpointerup={() => dragging = false} onlostpointercapture={() => dragging = false}
    onkeydown={event => { if (['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) { event.preventDefault();
      set(event.key === 'Home' ? numeric(panel, 'panel-min-width') : event.key === 'End' ? numeric(panel, 'panel-max-width') :
        panel.getBoundingClientRect().width + (event.key === 'ArrowLeft' ? -1 : 1) * (side === 'right' ? -1 : 1) * numeric(panel, 'panel-resize-step')); } }}></button>
</div>
