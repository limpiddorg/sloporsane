<script lang="ts">
  import { tick } from 'svelte';
  import Icon from './ui/Icon.svelte';
  import ResizablePanel from './ui/ResizablePanel.svelte';
  import { modal } from './ui/overlays';
  import Spyglass from './Spyglass.svelte';
  import { enabled } from './ui/motion';
  import { FRAME_INTERVAL_MS, type DesktopFrame, type DesktopPoint } from './desktop.svelte';

  let { id, frame, compact, width = $bindable(), onclose }: {
    id: string; frame?: DesktopFrame; compact: boolean; width?: number; onclose: () => void;
  } = $props();
  let fullscreen = $state(false);
  let toggle = $state<HTMLButtonElement>();
  function show(node: HTMLDialogElement) { node.showModal(); }
  function exitFullscreen() {
    fullscreen = false;
    void tick().then(() => toggle?.focus({ preventScroll: true }));
  }

  // Keep the pulse clock outside the panel/dialog so changing layout never replays a click.
  let pulses: (DesktopPoint & { start: number })[] = [];
  let rings = $state.raw<(DesktopPoint & { radius: number; opacity: number })[]>([]);
  $effect(() => {
    if (!frame) { pulses = []; rings = []; return; }
    if (!frame.clicks.length && !pulses.length) return;
    const moving = enabled(document.documentElement);
    const duration = moving ? 400 : 150;
    const now = performance.now();
    const groups = new Map<string, { point: DesktopPoint; count: number }>();
    for (const point of frame.clicks) {
      const key = `${point.x},${point.y}`;
      const group = groups.get(key);
      if (group) group.count++;
      else groups.set(key, { point, count: 1 });
    }
    // Keep double clicks distinct, but start every pulse before the next frame arrives.
    const usualSpacing = moving ? 140 : duration + 80;
    for (const { point, count } of groups.values()) {
      const spacing = count > 1 ? Math.min(usualSpacing, FRAME_INTERVAL_MS / (count - 1)) : 0;
      for (let i = 0; i < count; i++) pulses.push({ ...point, start: now + i * spacing });
    }
    let animation: number;
    function draw() {
      const time = performance.now();
      pulses = pulses.filter(pulse => time - pulse.start < duration);
      rings = pulses.filter(pulse => time >= pulse.start).map(({ x, y, start }) => {
        const progress = (time - start) / duration;
        return { x, y, radius: moving ? 24 - 16 * (1 - progress) ** 1.5 : 18,
          opacity: moving ? 1 - progress ** 1.65 : 1 };
      });
      if (pulses.length) animation = requestAnimationFrame(draw);
    }
    draw();
    return () => cancelAnimationFrame(animation);
  });
</script>

{#snippet viewer()}
  <section {id} aria-label="Agent desktop">
    <header>
      <Spyglass />
      <h2 class="type-subsection">Agent desktop</h2>
      {#if frame}<span class="live" role="status">Live</span>{/if}
      <div class="actions">
        {#if !compact}
          {@const label = fullscreen ? 'Exit full screen' : 'Full screen'}
          <button bind:this={toggle} type="button" class="icon-control" aria-label={label} title={label}
            onclick={() => fullscreen ? exitFullscreen() : fullscreen = true}><Icon name={fullscreen ? 'restore' : 'expand'} /></button>
        {/if}
        <button type="button" class="icon-control" aria-label="Close desktop viewer" title="Close desktop viewer" onclick={onclose}><Icon name="close" /></button>
      </div>
    </header>
    <div class="details secondary">View only{#if frame}<span>{frame.width} × {frame.height}</span>{/if}</div>
    <div class="screen">
      {#if frame}
        <div class="frame" style:--aspect={frame.width / frame.height}>
          <img src={`data:image/png;base64,${frame.data}`} alt="Live agent desktop" decoding="sync" draggable="false" onerror={onclose} />
          <svg aria-hidden="true" fill="none" stroke="var(--color-attention)">
            {#if frame.pointer}
              {@const { x, y } = frame.pointer}
              <circle cx="{x}%" cy="{y}%" r="13" stroke="#111820" stroke-width="1.25" opacity=".25" />
              <circle class="halo" cx="{x}%" cy="{y}%" r="8.5" stroke-width="9" opacity=".27" />
              <circle cx="{x}%" cy="{y}%" r="7" stroke-width="6" opacity=".12" />
            {/if}
            {#each rings as { x, y, radius, opacity }}
              <g class="pulse" {opacity}>
                <circle cx="{x}%" cy="{y}%" r={radius} stroke="#111820" stroke-width="4" opacity=".65" />
                <circle cx="{x}%" cy="{y}%" r={radius} stroke-width="2.2" />
              </g>
            {/each}
          </svg>
        </div>
      {:else}<p class="secondary" role="status">Loading desktop…</p>{/if}
    </div>
  </section>
{/snippet}

{#if compact || fullscreen}
  <dialog aria-label="Agent desktop" use:modal use:show oncancel={event => {
    event.preventDefault();
    if (compact) onclose(); else exitFullscreen();
  }}>
    {@render viewer()}
  </dialog>
{:else}
  <ResizablePanel label="desktop viewer" side="right" class="image-dock" bind:width>
    {@render viewer()}
  </ResizablePanel>
{/if}

<style>
  dialog { width: 100%; height: 100dvh; max-width: none; max-height: none; margin: 0; border: 0; padding: 0; background: var(--color-inspection); color: var(--color-text-primary); }
  section { display: flex; flex-direction: column; height: 100%; gap: var(--space-3); padding: var(--space-4) var(--panel-padding) var(--panel-padding); }
  header, .details, .actions, .live { display: flex; align-items: center; gap: var(--space-3); }
  .actions { margin-left: auto; gap: var(--space-2); }
  .details, .live { font-size: var(--text-control); }
  .details { justify-content: space-between; font-variant-numeric: tabular-nums; }
  .live { color: var(--color-connected); gap: var(--space-2); }
  .live::before { content: ''; width: var(--space-3); height: var(--space-3); border-radius: 50%; background: currentColor; }
  .screen { display: grid; container-type: size; place-items: center; flex: 1; min-height: 0; background: var(--color-code); }
  .frame { position: relative; width: min(100cqw, 100cqh * var(--aspect)); aspect-ratio: var(--aspect); overflow: hidden; pointer-events: none; user-select: none; }
  img, svg { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: contain; }
</style>
