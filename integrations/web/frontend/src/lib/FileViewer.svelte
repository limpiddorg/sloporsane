<script lang="ts">
  import { onMount } from 'svelte';
  import type { DaemonConnection } from './daemon';
  import Icon from './ui/Icon.svelte';
  import CodeBlock from './ui/CodeBlock.svelte';
  import SafeContent from './SafeContent.svelte';
  import PdfPreview from './PdfPreview.svelte';
  import { imagePath, renderMarkdown } from './markdown';
  import ResizablePanel from './ui/ResizablePanel.svelte';
  import { modal } from './ui/overlays';

  let { connection, path, sessionId, fileKey, screenshot, compact, width = $bindable(), onclose }: {
    connection: DaemonConnection; path: string; sessionId: string;
    compact: boolean; width?: number; onclose: () => void;
    fileKey?: string; screenshot?: string;
  } = $props();
  const name = $derived(path.split('/').at(-1)!);
  const image = $derived(imagePath.test(path));
  const label = $derived(image ? 'image' : 'file');
  let mime = $state(''), text = $state('');
  let pdf = $state.raw<Uint8Array>();
  let page = $state(1), pageCount = $state(0);
  const helpId = $props.id();
  let source = $state(''), error = $state('');
  let viewport = $state<HTMLDivElement>();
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
    viewport?.focus({ preventScroll: true });
    // Shared screenshots are journal bytes, never relative workspace files.
    if (screenshot !== undefined) { source = screenshot; return; }
    if (!fileKey) { error = 'Workspace file access unavailable.'; return; }
    const type = image ? 'workspace.image' : 'workspace.preview';
    void connection.request(type, { sessionId, fileKey, path }).then(result => {
      const allowed = image ? /^image\/(png|jpeg|gif|webp|avif|svg\+xml)$/ : /^(application\/pdf|text\/(plain|markdown|html))$/;
      if (result.type !== type || !allowed.test(result.mime) || typeof result.data !== 'string' || /[^A-Za-z0-9+/=]/.test(result.data))
        throw new Error('Invalid preview response.');
      mime = result.mime;
      // Never create a same-origin HTML or SVG document, including the download URL.
      source = `data:${image ? mime : 'application/octet-stream'};base64,${result.data}`;
      if (image) return;
      const bytes = Uint8Array.from(atob(result.data), c => c.charCodeAt(0));
      if (mime === 'application/pdf') pdf = bytes;
      else {
        if (bytes.length > 1048576 && mime !== 'text/html') throw new Error('Text preview is limited to 1 MiB. Download to read the full file.');
        if (bytes.includes(0)) throw new Error('Expected a UTF-8 text file.');
        text = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
      }
    }).catch(reason => error = reason.message);
  });

  function sandbox(frame: HTMLIFrameElement) {
    function ready(event: MessageEvent) {
      if (event.source !== frame.contentWindow || event.origin !== 'null' || event.data !== 'sos:preview-ready' || !event.ports[0]) return;
      window.removeEventListener('message', ready);
      event.ports[0].postMessage(text);
      event.ports[0].close();
    }
    window.addEventListener('message', ready);
    frame.src = '/assets/preview.html';
    return { destroy: () => window.removeEventListener('message', ready) };
  }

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
    <header class:paginated={pageCount > 0}>
      <h2 class="type-subsection" title={path}>{name}</h2>
      {#if pageCount}
        <div class="pagination" role="group" aria-label="PDF pages">
          <button class="icon-control" type="button" aria-label="Previous page" title="Previous page" disabled={page === 1} onclick={() => page--}><Icon name="chevronLeft" /></button>
          <span aria-live="polite" aria-atomic="true">{page} / {pageCount}</span>
          <button class="icon-control" type="button" aria-label="Next page" title="Next page" disabled={page === pageCount} onclick={() => page++}><Icon name="chevronRight" /></button>
        </div>
      {/if}
      <div class="actions">
        {#if source && (!image || naturalWidth)}
          <a class="icon-control" aria-label={`Download ${label}`} title={`Download ${label}`} href={source} download={name}><Icon name="download" /></a>
        {/if}
        <button class="icon-control" type="button" aria-label={`Close ${label} viewer`} title="Close (Esc)" onclick={onclose}><Icon name="close" /></button>
      </div>
    </header>
    {#if !image}
      <!-- svelte-ignore a11y_no_noninteractive_tabindex (Scrollable document) -->
      <div class="document" role="region" tabindex="0" aria-label="File preview" bind:this={viewport}>
        {#if error}<p role="alert">{error}</p>
        {:else if !source}<p role="status">Loading file…</p>
        {:else if pdf}<PdfPreview bytes={pdf} {page} bind:pageCount />
        {:else if !text}<p>Empty file</p>
        {:else if mime === 'text/html'}<iframe title="HTML preview" sandbox="allow-scripts" referrerpolicy="no-referrer" use:sandbox></iframe>
        {:else if mime === 'text/markdown'}<SafeContent html={renderMarkdown(text)} />
        {:else}<CodeBlock code={text} {path} label={name} numbered />{/if}
      </div>
    {:else}
    <span class="sr-only" id={helpId}>Zoom with the wheel or plus and minus keys. Drag or use arrow keys to pan. Press 0 to fit.</span>
    <!-- svelte-ignore a11y_no_noninteractive_tabindex, a11y_no_noninteractive_element_interactions (The image viewport supports keyboard zoom and panning.) -->
    <div class="viewport" role="region" tabindex="0" aria-label="Image preview" aria-describedby={helpId}
      bind:this={viewport} bind:clientWidth={viewWidth} bind:clientHeight={viewHeight} use:wheelZoom onkeydown={keydown}
      class:zoomed={zoom > 1} class:dragging={!!drag}
      onpointerdown={event => {
        if (zoom === 1 || event.button !== 0 || !event.isPrimary) return;
        event.currentTarget.setPointerCapture(event.pointerId);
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
    {/if}
  </div>
{/snippet}

{#if compact}
  <dialog aria-label={image ? 'Image viewer' : 'File viewer'} use:modal use:openDialog oncancel={event => { event.preventDefault(); onclose(); }}>
    {@render viewer()}
  </dialog>
{:else}
  <ResizablePanel label={`${label} viewer`} side="right" class="image-dock" bind:width>
    {@render viewer()}
  </ResizablePanel>
{/if}

<style>
  dialog { width: 100%; height: 100dvh; max-width: none; max-height: none; margin: 0; border: 0; padding: 0; background: var(--color-inspection); color: var(--color-text-primary); }
  .viewer { display: flex; flex-direction: column; height: 100%; gap: var(--space-3); padding: var(--space-4) var(--panel-padding) var(--panel-padding); }
  header { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; gap: var(--space-2); }
  header.paginated { grid-template-columns: minmax(0, 1fr) auto 1fr; }
  h2 { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .pagination, .actions { display: flex; align-items: center; gap: var(--space-2); }
  .pagination { font-size: var(--text-control); font-variant-numeric: tabular-nums; white-space: nowrap; }
  .actions { justify-self: end; }
  .viewport { flex: 1; min-height: 0; display: grid; place-items: center; grid-template: minmax(0, 1fr) / minmax(0, 1fr); overflow: clip; user-select: none; }
  img { width: 100%; height: 100%; object-fit: contain; pointer-events: none; }
  .document { flex: 1; min-height: 0; overflow: auto; overscroll-behavior: contain; }
  iframe { display: block; width: 100%; height: 100%; border: 0; background: white; }
  .zoomed { cursor: grab; touch-action: none; }
  .dragging { cursor: grabbing; }
  p[role="alert"] { color: var(--color-error); text-align: center; }
</style>
