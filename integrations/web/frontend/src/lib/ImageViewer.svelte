<script lang="ts">
  import { onMount } from 'svelte';
  import type { DaemonConnection } from './daemon';
  import Icon from './ui/Icon.svelte';
  import ResizablePanel from './ui/ResizablePanel.svelte';
  import { modal } from './ui/overlays';

  let { connection, path, sessionId, fileKey, compact, width = $bindable(), onclose }: {
    connection: DaemonConnection; path: string; sessionId: string; fileKey: string;
    compact: boolean; width?: number; onclose: () => void;
  } = $props();
  const name = $derived(path.split('/').at(-1)!);
  const helpId = $props.id();
  let source = $state(''), error = $state('');
  let viewport: HTMLDivElement;
  let viewWidth = $state(0), viewHeight = $state(0);
  let naturalWidth = $state(0), naturalHeight = $state(0);
  let zoom = $state(1), x = $state(0), y = $state(0);
  let drag = $state<{ id: number; x: number; y: number }>();
  const fit = $derived(naturalWidth ? Math.min(viewWidth / naturalWidth, viewHeight / naturalHeight) : 0);
  const maxX = $derived(Math.max(0, (fit * naturalWidth * zoom - viewWidth) / 2));
  const maxY = $derived(Math.max(0, (fit * naturalHeight * zoom - viewHeight) / 2));
  const clamp = (value: number, limit: number) => Math.max(-limit, Math.min(value, limit));
  const left = $derived(clamp(x, maxX)), top = $derived(clamp(y, maxY));

  function openDialog(node: HTMLDialogElement) { node.showModal(); }
  onMount(() => {
    viewport.focus({ preventScroll: true });
    void connection.request('workspace.image', { sessionId, fileKey, path }).then(result => {
      if (result.type !== 'workspace.image' || !/^image\/(png|jpeg|gif|webp|avif|svg\+xml)$/.test(result.mime) ||
          typeof result.data !== 'string' || /[^A-Za-z0-9+/=]/.test(result.data)) throw new Error('Invalid image response.');
      // Keep SVG inert as an image, never inline markup or a same-origin document.
      source = `data:${result.mime};base64,${result.data}`;
    }).catch(reason => error = reason.message);
  });

  function scale(factor: number, anchorX = 0, anchorY = 0) {
    const next = Math.max(1, Math.min(16, zoom * factor));
    const ratio = next / zoom;
    const dx = (left - anchorX) * ratio + anchorX, dy = (top - anchorY) * ratio + anchorY;
    zoom = next;
    x = clamp(dx, maxX); y = clamp(dy, maxY);
  }
  function wheelZoom(node: HTMLElement) {
    function wheel(event: WheelEvent) {
      if (!naturalWidth || !event.deltaY) return;
      event.preventDefault();
      const rect = node.getBoundingClientRect();
      scale(event.deltaY < 0 ? 1.2 : 1 / 1.2, event.clientX - rect.left - rect.width / 2, event.clientY - rect.top - rect.height / 2);
    }
    node.addEventListener('wheel', wheel, { passive: false });
    return { destroy: () => node.removeEventListener('wheel', wheel) };
  }
  function keydown(event: KeyboardEvent) {
    if (!naturalWidth || event.ctrlKey || event.metaKey || event.altKey) return;
    switch (event.key) {
      case '+': case '=': scale(1.2); break;
      case '-': scale(1 / 1.2); break;
      case '0': scale(1 / zoom); break;
      case 'ArrowLeft': x = clamp(left + 40, maxX); break;
      case 'ArrowRight': x = clamp(left - 40, maxX); break;
      case 'ArrowUp': y = clamp(top + 40, maxY); break;
      case 'ArrowDown': y = clamp(top - 40, maxY); break;
      default: return;
    }
    event.preventDefault();
  }
</script>

{#snippet viewer()}
  <div class="viewer">
    <header>
      <h2 class="type-subsection" title={path}>{name}</h2>
      {#if naturalWidth && !error}
        <a class="icon-control" aria-label="Download image" title="Download image" href={source} download={name}><Icon name="download" /></a>
      {/if}
      <button class="icon-control" type="button" aria-label="Close image viewer" title="Close (Esc)" onclick={onclose}><Icon name="close" /></button>
    </header>
    <span class="sr-only" id={helpId}>Zoom with the wheel or plus and minus keys. Drag or use arrow keys to pan. Press 0 to fit.</span>
    <!-- svelte-ignore a11y_no_noninteractive_tabindex, a11y_no_noninteractive_element_interactions (The image viewport supports keyboard zoom and panning.) -->
    <div class="viewport" role="region" tabindex="0" aria-label="Image preview" aria-describedby={helpId}
      bind:this={viewport} bind:clientWidth={viewWidth} bind:clientHeight={viewHeight} use:wheelZoom onkeydown={keydown}
      class:zoomed={zoom > 1} class:dragging={!!drag}
      onpointerdown={event => {
        if (zoom === 1 || event.button !== 0 || !event.isPrimary) return;
        viewport.setPointerCapture(event.pointerId);
        drag = { id: event.pointerId, x: event.clientX - left, y: event.clientY - top };
      }}
      onpointermove={event => {
        if (drag?.id !== event.pointerId) return;
        x = clamp(event.clientX - drag.x, maxX); y = clamp(event.clientY - drag.y, maxY);
      }} onlostpointercapture={() => drag = undefined}>
      {#if error}<p role="alert">{error}</p>
      {:else if source}
        <img src={source} alt={name} draggable="false" style:transform={`translate(${left}px, ${top}px) scale(${zoom})`}
          onload={event => { ({ naturalWidth, naturalHeight } = event.currentTarget as HTMLImageElement); }}
          onerror={() => error = 'This file could not be displayed as an image.'} />
      {:else}<p class="secondary" role="status">Loading image…</p>{/if}
    </div>
  </div>
{/snippet}

{#if compact}
  <dialog aria-label="Image viewer" use:modal use:openDialog oncancel={event => { event.preventDefault(); onclose(); }}>
    {@render viewer()}
  </dialog>
{:else}
  <ResizablePanel label="image viewer" side="right" class="image-dock" bind:width>
    {@render viewer()}
  </ResizablePanel>
{/if}

<style>
  dialog { width: 100%; height: 100dvh; max-width: none; max-height: none; margin: 0; border: 0; padding: 0; background: var(--color-inspection); color: var(--color-text-primary); }
  .viewer { display: flex; flex-direction: column; height: 100%; gap: var(--space-3); padding: var(--space-4) var(--panel-padding) var(--panel-padding); }
  header { display: flex; align-items: center; gap: var(--space-2); }
  h2 { flex: 1; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .viewport { flex: 1; min-height: 0; display: grid; place-items: center; grid-template: minmax(0, 1fr) / minmax(0, 1fr); overflow: clip; user-select: none; }
  img { width: 100%; height: 100%; object-fit: contain; pointer-events: none; }
  .zoomed { cursor: grab; touch-action: none; }
  .dragging { cursor: grabbing; }
  p[role="alert"] { color: var(--color-error); text-align: center; }
</style>
