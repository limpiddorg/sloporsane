<script lang="ts">
  import { onMount } from 'svelte';
  import { drawStroke, exportAnnotation, imagePoint, redraw, type Annotation, type Point } from './annotation';
  import Button from './Button.svelte';
  import Icon from './ui/Icon.svelte';
  import { modal } from './ui/overlays';

  let { source, filename, previous, onCancel, onSave }: {
    source: string; filename: string; previous?: Annotation;
    onCancel: () => void;
    onSave: (annotation: Annotation, file: File) => Promise<string | null>;
  } = $props();

  const colors = { Red: '#ff565b', Yellow: '#ffdd39', Green: '#2ce595', Blue: '#4ca3ff', Purple: '#b087ff', White: '#ffffff', Black: '#07090c' };
  const widths = { Thin: 2, Medium: 4.5, Thick: 7.5 };
  let color = $state(colors.Yellow), width = $state(widths.Medium);
  let dialog: HTMLDialogElement, canvas: HTMLCanvasElement;
  const image = new Image();
  let context = $state.raw<CanvasRenderingContext2D>();
  let history = $state.raw<Annotation>([]), cursor = $state(0);
  let drawing = $state.raw<{ pointer: number; color: string; width: number; points: Point[] }>();
  let saving = $state(false), error = $state<string | null>(null);
  let busy = $derived(!context || !!drawing || saving);

  onMount(() => {
    dialog.showModal();
    void load();
  });

  async function load() {
    image.src = source;
    try {
      await image.decode();
      if (!dialog?.open) return;
      const { naturalWidth, naturalHeight } = image;
      if (!naturalWidth || !naturalHeight) throw new Error();
      if (naturalWidth * naturalHeight > 40_000_000 || Math.max(naturalWidth, naturalHeight) > 16_384) {
        error = 'Choose an image up to 40 MP and 16384 px per side.';
        return;
      }
      canvas.width = naturalWidth;
      canvas.height = naturalHeight;
      const ctx = canvas.getContext('2d');
      if (!ctx) throw new Error();
      history = previous ?? [];
      cursor = history.length;
      redraw(ctx, image, history);
      context = ctx;
    } catch { error = 'Could not open this image for annotation.'; }
  }

  function begin(event: PointerEvent) {
    if (!context || busy || event.button !== 0 || !event.isPrimary) return;
    canvas.setPointerCapture(event.pointerId);
    const scale = canvas.width / canvas.getBoundingClientRect().width;
    drawing = { pointer: event.pointerId, color, width: width * scale, points: [imagePoint(event, canvas)] };
    drawStroke(context, drawing);
  }

  function move(event: PointerEvent) {
    if (!context || drawing?.pointer !== event.pointerId) return;
    const last = drawing.points[drawing.points.length - 1];
    const next = imagePoint(event, canvas);
    drawing.points.push(next);
    drawStroke(context, { ...drawing, points: [last, next] });
  }

  function finish(event: PointerEvent) {
    if (!context || drawing?.pointer !== event.pointerId) return;
    if (event.type === 'pointerup') move(event);
    const { color, width, points } = drawing;
    history = [...history.slice(0, cursor), { color, width, points }];
    cursor = history.length;
    drawing = undefined;
    redraw(context, image, history);
  }

  function step(direction: number) {
    if (!context || busy || cursor + direction < 0 || cursor + direction > history.length) return;
    cursor += direction;
    redraw(context, image, history.slice(0, cursor));
  }

  function shortcut(event: KeyboardEvent) {
    if (!(event.metaKey || event.ctrlKey) || event.key.toLowerCase() !== 'z') return;
    event.preventDefault();
    step(event.shiftKey ? 1 : -1);
  }

  async function save() {
    if (busy || !context) return;
    saving = true;
    error = null;
    try {
      if (context.isContextLost?.()) throw new Error('Drawing surface unavailable. Try again.');
      redraw(context, image, history.slice(0, cursor));
      const file = await exportAnnotation(canvas, filename);
      if (dialog?.open) error = await onSave(history.slice(0, cursor), file);
    } catch (reason) {
      error = reason instanceof Error && !(reason instanceof DOMException) ? reason.message : 'Could not export the annotated image.';
    } finally { saving = false; }
  }
</script>

<svelte:window onkeydown={shortcut} />
<dialog bind:this={dialog} use:modal aria-labelledby="annotation-title"
  oncancel={event => { event.preventDefault(); onCancel(); }}>
  <header>
    <h2 id="annotation-title"><Icon name="pencil" size="lg" />Annotate</h2>
    <span class="filename secondary" title={filename}>{filename}</span>
    <Button variant="ghost" onclick={onCancel}>Cancel</Button>
    <Button class="apply" disabled={busy} loading={saving} onclick={save}>
      {#if !saving}<Icon name="check" size="lg" />{/if}{previous ? 'Save changes' : 'Add to message'}
    </Button>
  </header>
  <div class="stage">
    {#if !context && !error}<span class="secondary" role="status">Loading image…</span>{/if}
    <canvas bind:this={canvas} hidden={!context} aria-label="Draw on the image with a mouse, pen or finger"
      style:--aspect={context ? context.canvas.width / context.canvas.height : 1}
      onpointerdown={begin} onpointermove={move} onpointerup={finish} onpointercancel={finish}
      onlostpointercapture={finish} oncontextmenu={event => event.preventDefault()}></canvas>
  </div>
  {#if error}<p class="field-error" role="alert">{error}</p>{/if}
  <div class="tools">
    <span class="pencil" title="Pencil"><Icon name="pencil" size="lg" /></span>
    <div class="colors" role="group" aria-label="Pencil color">
      {#each Object.entries(colors) as [label, value]}
        <button type="button" class="icon-control" title={label} aria-label={label} aria-pressed={color === value}
          style:--swatch={value} onclick={() => color = value}></button>
      {/each}
    </div>
    <div class="widths" role="group" aria-label="Stroke width">
      {#each Object.entries(widths) as [label, value]}
        <button type="button" class="icon-control" title={label} aria-label={label} aria-pressed={width === value}
          style:--size="{value * 2}px" onclick={() => width = value}></button>
      {/each}
    </div>
    <div class="history">
      <button type="button" class="icon-control" title="Undo (Ctrl/⌘ Z)" aria-label="Undo" disabled={busy || !cursor} onclick={() => step(-1)}><Icon name="undo" size="lg" /></button>
      <button type="button" class="icon-control" title="Redo (Ctrl/⌘ Shift Z)" aria-label="Redo" disabled={busy || cursor === history.length} onclick={() => step(1)}><Icon name="redo" size="lg" /></button>
    </div>
  </div>
</dialog>

<style>
  dialog {
    --control-height: 36px;
    width: min(1100px, 94vw); height: min(840px, 94dvh); max-height: none; max-width: none;
    padding: 0; margin: auto; overflow: hidden; overscroll-behavior: contain;
    background: var(--color-surface); color: var(--color-text-primary); box-shadow: var(--shadow-lg);
    border: 1px solid var(--border-strong); border-radius: var(--radius-xl);
  }
  dialog[open] { display: flex; flex-direction: column; }
  dialog::backdrop { background: rgb(8 11 14 / 80%); }
  header, h2, .tools, .tools > div { display: flex; align-items: center; gap: var(--space-4); }
  header { padding: var(--space-5) var(--space-6); }
  h2 { font-size: var(--text-prose-section); }
  .filename { min-width: 0; flex: 1; padding-left: var(--space-5); border-left: 1px solid var(--border-strong); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  header :global(.control) { flex: none; }
  header :global(.control.apply) { color: var(--color-on-accent); background: var(--color-sane); font-weight: var(--font-weight-semibold); --icon-stroke-width: 2.4; }
  header :global(.control.apply:hover:not(:disabled)) { filter: brightness(1.1); }
  .stage {
    flex: 1; min-height: 0; display: grid; place-items: center; container-type: size;
    border-block: 1px solid var(--border-default); background: var(--color-code);
    touch-action: none; user-select: none; -webkit-touch-callout: none;
  }
  canvas { width: min(100cqw, 100cqh * var(--aspect)); height: auto; cursor: crosshair; touch-action: none; }
  .field-error { text-align: center; padding: var(--space-3); overflow-wrap: anywhere; }
  .tools { justify-content: center; gap: var(--space-6); padding: var(--space-7) 0; }
  .pencil { display: grid; place-items: center; background: var(--color-selected); width: var(--control-height); height: var(--control-height); border-radius: var(--radius-sm); }
  .tools > div { gap: var(--space-2); }
  .tools > div::before { content: ''; height: var(--space-7); border-left: 1px solid var(--border-strong); margin-right: var(--space-5); }
  .colors button, .widths button { border-radius: 50%; padding: 0; }
  .colors button::before, .widths button::before {
    content: ''; width: var(--size, 23px); height: var(--size, 23px); background: var(--swatch, currentColor);
    border-radius: 50%; box-shadow: inset 0 0 0 1px var(--border-strong);
  }
  .colors [aria-pressed='true']::before { outline: 2px solid white; outline-offset: 3px; }
  .widths button[aria-pressed='true'] { background: var(--color-selected); }
  @media (pointer: coarse) {
    dialog { --control-height: var(--touch-target); }
  }
  @media (max-width: 710px), (max-height: 500px) {
    dialog {
      --control-height: var(--touch-target);
      width: 100vw; height: 100dvh; border: 0; border-radius: 0;
      padding: env(safe-area-inset-top) env(safe-area-inset-right) env(safe-area-inset-bottom) env(safe-area-inset-left);
    }
    header { padding: var(--space-3) var(--space-4); gap: var(--space-2); }
    .filename, h2 :global(.ds-icon), .tools > div::before { display: none; }
    h2 { margin-right: auto; }
    .tools { padding: var(--space-3) 0; gap: var(--space-3) var(--space-5); }
  }
  @media (max-width: 710px) {
    .tools { flex-wrap: wrap; padding-bottom: var(--space-5); }
    .colors { order: -1; width: 100%; justify-content: center; }
    .colors button { width: min(var(--touch-target), (100% - var(--space-7)) / 7); }
  }
  @media (max-width: 360px) {
    header { --control-padding-x: var(--space-2); }
  }
</style>
