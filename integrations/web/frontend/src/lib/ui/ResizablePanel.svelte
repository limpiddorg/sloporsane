<script lang="ts">
  import type { Snippet } from 'svelte';
  import { numeric } from './motion';
  let { label, children }: { label: string; children: Snippet } = $props();
  let panel: HTMLDivElement, handle: HTMLButtonElement, dragging = $state(false), width = $state<number | undefined>();
  let origin = 0, initial = 0;
  function set(value: number) { width = Math.max(numeric(panel, 'panel-min-width'), Math.min(value, numeric(panel, 'panel-max-width'), innerWidth * .6)); }
</script>
<div class="ds-resizable" bind:this={panel} style:width={width ? `${width}px` : undefined} data-resizing={dragging}>
  <div class="ds-panel-scroll">{@render children()}</div>
  <button class="ds-resize-handle" bind:this={handle} type="button" aria-label={`Resize ${label}`} title="Drag or use Left and Right arrows"
    onpointerdown={event => { if (event.button !== 0) return; dragging = true; origin = event.clientX; initial = panel.getBoundingClientRect().width; handle.setPointerCapture(event.pointerId); }}
    onpointermove={event => { if (dragging) set(initial + event.clientX - origin); }} onpointerup={() => dragging = false} onlostpointercapture={() => dragging = false}
    onkeydown={event => { if (['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) { event.preventDefault();
      set(event.key === 'Home' ? numeric(panel, 'panel-min-width') : event.key === 'End' ? numeric(panel, 'panel-max-width') :
        panel.getBoundingClientRect().width + (event.key === 'ArrowLeft' ? -1 : 1) * numeric(panel, 'panel-resize-step')); } }}></button>
</div>
