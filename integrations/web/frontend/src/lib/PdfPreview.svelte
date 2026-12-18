<script lang="ts">
  import { onMount } from 'svelte';
  import type { PDFDocumentProxy, RenderTask } from 'pdfjs-dist';
  import worker from 'pdfjs-dist/build/pdf.worker.min.mjs?url';

  let { bytes, page, pageCount = $bindable() }: { bytes: Uint8Array; page: number; pageCount: number } = $props();
  let document = $state.raw<PDFDocumentProxy>();
  let width = $state(0), error = $state('');
  let viewport = $state<HTMLDivElement>();

  onMount(() => {
    let closed = false, destroy: (() => void) | undefined;
    void import('pdfjs-dist').then(async pdf => {
      if (closed) return;
      pdf.GlobalWorkerOptions.workerSrc = worker;
      const task = pdf.getDocument({ data: bytes.slice(), isEvalSupported: false, useWasm: false, maxImageSize: 16000000 });
      destroy = () => void task.destroy();
      const loaded = await task.promise;
      if (closed) return;
      document = loaded;
      pageCount = loaded.numPages;
    }).catch(() => error = 'Unable to open this PDF.');
    return () => { closed = true; destroy?.(); };
  });

  $effect(() => {
    if (!document || !width || !viewport) return;
    const target = width, number = page, container = viewport;
    let render: RenderTask | undefined, cancelled = false;
    error = '';
    void document.getPage(number).then(async sheet => {
      if (cancelled) return;
      const original = sheet.getViewport({ scale: 1 });
      const pixelWidth = Math.min(8192, target * devicePixelRatio, Math.sqrt(8000000 * original.width / original.height));
      const rect = sheet.getViewport({ scale: pixelWidth / original.width });
      if (!Number.isFinite(rect.height) || rect.height > 16384) throw new Error();
      const canvas = window.document.createElement('canvas');
      canvas.width = rect.width; canvas.height = rect.height;
      canvas.setAttribute('aria-label', `Page ${number}`);
      render = sheet.render({ canvas, viewport: rect });
      await render.promise;
      if (!cancelled) { container.replaceChildren(canvas); container.scrollTo(0, 0); }
    }).catch(() => {
      if (cancelled) return;
      container.replaceChildren();
      error = 'Unable to render this page.';
    });
    return () => { cancelled = true; render?.cancel(); };
  });
</script>

{#if error}<p role="alert">{error}</p>{/if}
{#if document}
  <div class="pages" bind:this={viewport} bind:clientWidth={width}></div>
{:else if !error}<p role="status">Loading PDF…</p>{/if}

<style>
  .pages { height: 100%; overflow: auto; }
  .pages :global(canvas) { display: block; width: 100%; }
</style>
