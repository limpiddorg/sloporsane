<script lang="ts">
  import { onMount } from 'svelte';
  import { enabled, watchMotion } from './ui/motion';

  let { ondone }: { ondone: () => void } = $props();
  const duration = 3000;
  const fade = 1100;
  let layer: HTMLDivElement;
  let visible = $state(false);
  let moving = $state(false);
  let elapsed = $state(0);
  const progress = $derived(elapsed / duration);
  const remaining = $derived(Math.min(1, (duration - elapsed) / fade));

  onMount(() => {
    const finish = ondone;
    let timer: ReturnType<typeof setTimeout>;
    let frame = 0;
    const motion = () => { moving = enabled(layer); };
    const unsubscribe = watchMotion(motion);
    // Observe the text, not the extra paint in its gutters. ReadingPane may
    // restore an older position, and edge contact alone isn't visible yet.
    const observer = new IntersectionObserver(entries => {
      const area = entries.at(-1)?.intersectionRect;
      if (!layer?.isConnected || document.hidden || !area?.width || !area.height) return;
      observer.disconnect();
      visible = true;
      motion();
      const start = performance.now();
      // A single clock keeps both currents and the fade in sync. Reduced motion
      // suppresses CSS animations globally, but still needs the same fade.
      function paint(now: number) {
        elapsed = Math.min(duration, now - start);
        if (elapsed < duration) frame = requestAnimationFrame(paint);
      }
      frame = requestAnimationFrame(paint);
      timer = setTimeout(finish, duration);
    }, { threshold: Number.EPSILON });
    observer.observe(layer.parentElement!);
    return () => {
      observer.disconnect();
      unsubscribe();
      cancelAnimationFrame(frame);
      clearTimeout(timer);
      if (visible) finish();
    };
  });
</script>

<div bind:this={layer} class="completion-waves" class:visible hidden={!visible} aria-hidden="true"
  style:opacity={remaining * remaining * (3 - 2 * remaining)}>
  {#if visible && moving}
    <svg viewBox="0 0 400 100" preserveAspectRatio="none" style:transform="translateX({45 * (progress - 1)}%)">
      <path d="M0 53 Q25 18 50 53 T100 53 T150 53 T200 53 T250 53 T300 53 T350 53 T400 53 V110 H0 Z" />
      <path class="glint" d="M10 42 Q25 28 40 42 M110 42 Q125 28 140 42 M210 42 Q225 28 240 42 M310 42 Q325 28 340 42" />
    </svg>
    <svg viewBox="0 0 400 100" preserveAspectRatio="none" style:transform="translateX({-51 * progress}%)">
      <path d="M0 74 Q20 44 40 74 T80 74 T120 74 T160 74 T200 74 T240 74 T280 74 T320 74 T360 74 T400 74 V110 H0 Z" />
      <path class="glint" d="M8 64 Q20 53 32 64 M88 64 Q100 53 112 64 M168 64 Q180 53 192 64 M248 64 Q260 53 272 64 M328 64 Q340 53 352 64" />
    </svg>
  {/if}
</div>

<style>
  :global(.rich-content):has(> .completion-waves) { position: relative; isolation: isolate; }
  .completion-waves {
    position: absolute; inset: 0 calc(-1 * var(--space-3)) calc(-1 * var(--space-3));
    z-index: -1; pointer-events: none; overflow: hidden; border-radius: var(--radius-sm);
    margin: 0; color: var(--palette-depth);
  }
  .visible { background: color-mix(in srgb, currentColor 13%, transparent); }
  .visible:has(svg) {
    background: linear-gradient(100deg, color-mix(in srgb, currentColor 6%, transparent),
      color-mix(in srgb, currentColor 12%, transparent), color-mix(in srgb, currentColor 6%, transparent));
  }
  svg { position: absolute; bottom: 0; left: 0; width: 240%; height: min(100%, 96px); }
  path { fill: currentColor; fill-opacity: .1; }
  .glint { fill: none; stroke: currentColor; stroke-opacity: .22; stroke-width: 2; stroke-linecap: round; vector-effect: non-scaling-stroke; }
</style>
