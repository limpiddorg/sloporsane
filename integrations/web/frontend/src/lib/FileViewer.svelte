<script lang="ts">
  import { untrack } from 'svelte';
  import type { DaemonConnection } from './daemon';
  import Icon from './ui/Icon.svelte';
  import Button from './Button.svelte';
  import CodeBlock from './ui/CodeBlock.svelte';
  import SafeContent from './SafeContent.svelte';
  import PdfPreview from './PdfPreview.svelte';
  import { imagePath, videoPath, renderMarkdown } from './markdown';
  import { WorkspaceVideo } from './workspaceVideo';
  import VideoPlayer from './VideoPlayer.svelte';
  import ResizablePanel from './ui/ResizablePanel.svelte';
  import { modal } from './ui/overlays';

  let { connection, path, sessionId, fileKey, imageSource, compact, width = $bindable(), onclose,
    index = 0, count = 1, onNavigate, onAnnotate }: {
    connection: DaemonConnection; path: string; sessionId: string;
    compact: boolean; width?: number; onclose: () => void;
    fileKey?: string; imageSource?: string | (() => Promise<string>);
    index?: number; count?: number; onNavigate?: (index: number) => void;
    onAnnotate?: (source: string, name: string) => void;
  } = $props();
  const multiple = $derived(count > 1);
  const selection = $derived(`${index}:${path}`);
  let direction = $state(0);
  let swipe: Touch | undefined;
  let swipeOffset = $state(0);
  const name = $derived(path.split('/').at(-1)!);
  const image = $derived(imagePath.test(path));
  const video = $derived(imageSource === undefined && videoPath.test(path));
  const label = $derived(image ? 'image' : video ? 'video' : 'file');
  let stream = $state.raw<WorkspaceVideo>();
  let downloading = $state(false), downloadError = $state('');
  let mime = $state(''), text = $state('');
  let pdf = $state.raw<Uint8Array>();
  let page = $state(1), pageCount = $state(0);
  const helpId = $props.id();
  let source = $state(''), error = $state('');
  let viewport = $state<HTMLDivElement>();
  let viewWidth = $state(0), viewHeight = $state(0);
  let naturalWidth = $state(0), naturalHeight = $state(0);
  const ready = $derived(!!error || !!stream || (image ? naturalWidth > 0 : pdf ? pageCount > 0 : !!source));
  let zoom = $state(1), x = $state(0), y = $state(0);
  let drag = $state<{ id: number; x: number; y: number }>();
  const fit = $derived(naturalWidth ? Math.min(viewWidth / naturalWidth, viewHeight / naturalHeight) : 0);
  const maxX = $derived(Math.max(0, (fit * naturalWidth * zoom - viewWidth) / 2));
  const maxY = $derived(Math.max(0, (fit * naturalHeight * zoom - viewHeight) / 2));
  const clamp = (value: number, limit: number) => Math.max(-limit, Math.min(value, limit));
  const left = $derived(clamp(x, maxX)), top = $derived(clamp(y, maxY));

  function openDialog(node: HTMLDialogElement) { node.showModal(); }
  $effect(() => viewport?.focus({ preventScroll: true }));
  $effect.pre(() => {
    // Reset the content, not the dialog or dock, before exposing a new filename.
    selection;
    source = mime = text = error = '';
    stream = undefined; downloading = false; downloadError = '';
    pdf = undefined; page = 1; pageCount = 0;
    naturalWidth = naturalHeight = x = y = 0; zoom = 1;
    drag = undefined; cancelSwipe();
    // Reuse the thumbnail's authorized bytes or in-flight read. Never resolve a journal label as a path.
    let closed = false;
    if (image) {
      if (!imageSource) error = 'Image unavailable.';
      else if (typeof imageSource === 'string') source = imageSource;
      else void untrack(imageSource).then(data => { if (!closed) source = data; })
        .catch(reason => { if (!closed) error = reason.message; });
      return () => { closed = true; };
    }
    if (!fileKey) { error = 'Workspace file access unavailable.'; return; }
    if (video) {
      const controller = new AbortController();
      const media = new WorkspaceVideo(connection, sessionId, fileKey, path, controller.signal);
      void media.open().then(() => { if (!controller.signal.aborted) stream = media; })
        .catch(reason => { if (!controller.signal.aborted) error = reason.message; });
      return () => controller.abort();
    }
    const type = 'workspace.preview';
    void connection.request(type, { sessionId, fileKey, path }).then(result => {
      if (closed) return;
      const allowed = /^(application\/pdf|text\/(plain|markdown|html))$/;
      if (result.type !== type || !allowed.test(result.mime) || typeof result.data !== 'string' || /[^A-Za-z0-9+/=]/.test(result.data))
        throw new Error('Invalid preview response.');
      mime = result.mime;
      // Never create a same-origin HTML document, including the download URL.
      source = `data:application/octet-stream;base64,${result.data}`;
      const bytes = Uint8Array.from(atob(result.data), c => c.charCodeAt(0));
      if (mime === 'application/pdf') pdf = bytes;
      else {
        if (bytes.length > 1048576 && mime !== 'text/html') throw new Error('Text preview is limited to 1 MiB. Download to read the full file.');
        if (bytes.includes(0)) throw new Error('Expected a UTF-8 text file.');
        text = new TextDecoder('utf-8', { fatal: true }).decode(bytes);
      }
    }).catch(reason => { if (!closed) error = reason.message; });
    return () => { closed = true; };
  });

  async function downloadVideo() {
    const media = stream;
    if (!media || downloading) return;
    downloading = true; downloadError = '';
    try { await media.download(name); }
    catch (reason) { if (media === stream) downloadError = (reason as Error).message; }
    finally { if (media === stream) downloading = false; }
  }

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
  function navigate(step: number) {
    const next = index + step;
    if (next < 0 || next >= count || !onNavigate) return;
    direction = step;
    onNavigate(next);
  }
  function changePage(step: number) {
    page += step;
    if (multiple && (page === 1 || page === pageCount)) viewport?.focus({ preventScroll: true });
  }
  function documentInteraction(target: Element) {
    if (target.closest('video, select')) return true;
    if (!viewport?.contains(target)) return false;
    const range = window.getSelection();
    if (range && !range.isCollapsed && viewport.contains(range.anchorNode)) return true;
    if (target.closest('a, button, input, select, textarea, iframe, [contenteditable]')) return true;
    // Preserve native horizontal scrolling in code blocks and tables.
    for (let node: Element | null = target; node; node = node.parentElement) {
      if (node.scrollWidth > node.clientWidth && /auto|scroll/.test(getComputedStyle(node).overflowX)) return true;
      if (node === viewport) break;
    }
    return false;
  }
  function cancelSwipe() {
    swipe = undefined;
    swipeOffset = 0;
  }
  function touchStart(event: TouchEvent) {
    cancelSwipe();
    const target = event.target as Element;
    if (!multiple || zoom > 1 || event.touches.length !== 1 || (window.visualViewport?.scale ?? 1) > 1 ||
      target.closest('a, button') || documentInteraction(target)) return;
    swipe = event.touches[0];
  }
  function touchMove(event: TouchEvent) {
    if (!swipe) return;
    const touch = event.touches[0];
    if (event.touches.length !== 1) return cancelSwipe();
    const dx = touch.clientX - swipe.clientX, dy = Math.abs(touch.clientY - swipe.clientY);
    if (dy > Math.max(10, Math.abs(dx))) return cancelSwipe();
    const canMove = dx < 0 ? index + 1 < count : index > 0;
    swipeOffset = canMove && Math.abs(dx) > Math.max(10, 1.5 * dy) ? dx : 0;
  }
  function touchEnd(event: TouchEvent) {
    const start = swipe, end = event.changedTouches[0];
    cancelSwipe();
    if (!start || !end || event.touches.length || start.identifier !== end.identifier || zoom > 1 || documentInteraction(event.target as Element)) return;
    const dx = end.clientX - start.clientX, dy = end.clientY - start.clientY;
    if (Math.abs(dx) >= 48 && Math.abs(dx) > Math.abs(dy) * 1.5) navigate(dx < 0 ? 1 : -1);
  }
  function keydown(event: KeyboardEvent) {
    if (event.defaultPrevented || event.isComposing || event.ctrlKey || event.metaKey || event.altKey) return;
    const horizontal = event.key === 'ArrowLeft' || event.key === 'ArrowRight';
    if (multiple && horizontal && zoom === 1) {
      if (event.shiftKey || documentInteraction(event.target as Element)) return;
      event.preventDefault();
      navigate(event.key === 'ArrowRight' ? 1 : -1);
      return;
    }
    if (!naturalWidth || (!multiple && event.target !== viewport)) return;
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

{#snippet pagination(kind: 'file' | 'page', current: number, total: number, move: (step: number) => void)}
  <div class="pagination" role="group" aria-label={kind === 'file' ? 'Files' : 'PDF pages'}>
    <button class="icon-control" type="button" aria-label={`Previous ${kind}`} title={`Previous ${kind}`} disabled={current === 1} onclick={() => move(-1)}><Icon name="chevronLeft" /></button>
    <span aria-live="polite" aria-atomic="true">{kind === 'page' && multiple ? 'Page ' : ''}{current} / {total}</span>
    <button class="icon-control" type="button" aria-label={`Next ${kind}`} title={`Next ${kind}`} disabled={current === total} onclick={() => move(1)}><Icon name="chevronRight" /></button>
  </div>
{/snippet}

{#snippet viewer()}
  <!-- svelte-ignore a11y_no_noninteractive_element_interactions (Shortcuts are scoped to focused viewer controls.) -->
  <div class="viewer" role="group" onkeydown={keydown} ontouchstart={touchStart} ontouchmove={touchMove}
    ontouchend={touchEnd} ontouchcancel={cancelSwipe}>
    <header class:paginated={multiple || pageCount > 0} class:multiple>
      <h2 class="type-subsection" title={path}>{name}</h2>
      {#if multiple}
        {@render pagination('file', index + 1, count, navigate)}
      {:else if pageCount}
        {@render pagination('page', page, pageCount, changePage)}
      {/if}
      <div class="actions">
        {#if stream}
          <button type="button" class="icon-control" aria-label="Download video" title="Download video" disabled={downloading} onclick={downloadVideo}><Icon name="download" /></button>
        {:else if source && (!image || naturalWidth)}
          <a class="icon-control" aria-label={`Download ${label}`} title={`Download ${label}`} href={source} download={name}><Icon name="download" /></a>
        {/if}
        <button class="icon-control" type="button" aria-label={`Close ${label} viewer`} title="Close (Esc)" onclick={onclose}><Icon name="close" /></button>
      </div>
    </header>
    {#key selection}
      <div class="content" class:slide={multiple && direction !== 0 && ready} style:--direction={direction}
        style:transform={swipeOffset ? `translateX(calc(${swipeOffset}px * var(--motion-enabled)))` : undefined}>
        {#if image}
          {@render imagePreview()}
        {:else if video}
          {#if error}<p role="alert">{error}</p>
          {:else if stream}<VideoPlayer {stream} {name} playOnOpen={direction === 0} />
          {:else}<p role="status">Loading video…</p>{/if}
          {#if downloadError}<p role="alert">{downloadError}</p>{/if}
        {:else}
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
        {/if}
      </div>
    {/key}
    {#if multiple && pageCount}
      {@render pagination('page', page, pageCount, changePage)}
    {:else if image && naturalWidth && (multiple || onAnnotate)}
      <div class="image-actions">
        {#if multiple}
          <button type="button" class="control ghost fit" onclick={() => { scale(1 / zoom); viewport?.focus({ preventScroll: true }); }}>Fit</button>
        {/if}
        {#if onAnnotate && source && !error}
          <Button onclick={() => onAnnotate?.(source, name)}><Icon name="pencil" size="sm" />Annotate</Button>
        {/if}
      </div>
    {/if}
  </div>
{/snippet}

{#snippet imagePreview()}
    <span class="sr-only" id={helpId}>Zoom with the wheel or plus and minus keys. Drag or use arrow keys to pan. Press 0 to fit.{multiple ? ' When fitted, use Left and Right to switch files.' : ''}</span>
    <!-- svelte-ignore a11y_no_noninteractive_tabindex, a11y_no_noninteractive_element_interactions (The image viewport supports keyboard zoom and panning.) -->
    <div class="viewport" role="region" tabindex="0" aria-label="Image preview" aria-describedby={helpId}
      bind:this={viewport} bind:clientWidth={viewWidth} bind:clientHeight={viewHeight} use:wheelZoom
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
          onload={event => { if (event.currentTarget.isConnected) ({ naturalWidth, naturalHeight } = event.currentTarget as HTMLImageElement); }}
          onerror={event => { if (event.currentTarget.isConnected) error = 'This file could not be displayed as an image.'; }} />
      {:else}<p class="secondary" role="status">Loading image…</p>{/if}
    </div>
{/snippet}

{#if compact}
  <dialog aria-label={image ? 'Image viewer' : video ? 'Video viewer' : 'File viewer'} use:modal use:openDialog oncancel={event => { event.preventDefault(); onclose(); }}>
    {@render viewer()}
  </dialog>
{:else}
  <ResizablePanel label={`${label} viewer`} side="right" class="image-dock" bind:width>
    {@render viewer()}
  </ResizablePanel>
{/if}

<style>
  dialog { width: 100%; height: 100dvh; max-width: none; max-height: none; margin: 0; border: 0; padding: 0; background: var(--color-inspection); color: var(--color-text-primary); }
  .viewer { display: flex; flex-direction: column; height: 100%; gap: var(--space-3); padding: var(--space-4) var(--panel-padding) var(--panel-padding); container: viewer / inline-size; overflow: clip; }
  header { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; gap: var(--space-2); }
  header.paginated { grid-template-columns: minmax(0, 1fr) auto 1fr; }
  h2 { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .pagination, .actions { display: flex; align-items: center; gap: var(--space-2); }
  .pagination { font-size: var(--text-control); font-variant-numeric: tabular-nums; white-space: nowrap; }
  .actions { justify-self: end; }
  @container viewer (width < 320px) {
    header.multiple { margin-inline: calc(-1 * var(--space-3)); }
    header.multiple, header.multiple .pagination, header.multiple .actions { gap: 0; }
  }
  .viewer > .pagination, .image-actions { align-self: center; }
  .image-actions { display: flex; gap: var(--space-2); padding-bottom: env(safe-area-inset-bottom); }
  .fit { color: var(--color-added); }
  .content { display: flex; flex-direction: column; min-height: 0; flex: 1; }
  .slide { animation: file-in calc(var(--motion-medium) * var(--effective-motion)) var(--ease-standard); }
  @keyframes file-in { from { translate: calc(100% * var(--direction) * var(--motion-distance-multiplier)) 0; } }
  .viewport { flex: 1; min-height: 0; display: grid; place-items: center; grid-template: minmax(0, 1fr) / minmax(0, 1fr); overflow: clip; user-select: none; }
  img { width: 100%; height: 100%; object-fit: contain; pointer-events: none; }
  .document { flex: 1; min-height: 0; overflow: auto; overscroll-behavior: contain; }
  iframe { display: block; width: 100%; height: 100%; border: 0; background: white; }
  .zoomed { cursor: grab; touch-action: none; }
  .dragging { cursor: grabbing; }
  p[role="alert"] { color: var(--color-error); text-align: center; }
</style>
