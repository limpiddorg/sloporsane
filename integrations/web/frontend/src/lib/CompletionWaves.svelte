<script lang="ts">
  import { onMount } from 'svelte';

  let { ondone }: { ondone: () => void } = $props();
  const duration = 4500;
  let layer: HTMLDivElement;
  let visible = $state(false);

  onMount(() => {
    // ReadingPane can restore a position above the reply. Don't scroll to it
    // or spend its highlight while the reader is still on older messages.
    const finish = ondone;
    let timer: ReturnType<typeof setTimeout>;
    const observer = new IntersectionObserver(entries => {
      if (!entries.some(entry => entry.isIntersecting)) return;
      observer.disconnect();
      visible = true;
      timer = setTimeout(finish, duration);
    });
    observer.observe(layer);
    return () => {
      observer.disconnect();
      clearTimeout(timer);
      if (visible) finish();
    };
  });
</script>

<div bind:this={layer} class="completion-waves" class:visible aria-hidden="true" style:--duration="{duration}ms">
  <svg viewBox="0 0 400 100" preserveAspectRatio="none">
    <path d="M0 50 Q25 20 50 50 T100 50 T150 50 T200 50 T250 50 T300 50 T350 50 T400 50 V110 H0 Z" vector-effect="non-scaling-stroke" />
  </svg>
  <svg viewBox="0 0 400 100" preserveAspectRatio="none">
    <path d="M0 76 Q20 50 40 76 T80 76 T120 76 T160 76 T200 76 T240 76 T280 76 T320 76 T360 76 T400 76 V110 H0 Z" vector-effect="non-scaling-stroke" />
  </svg>
</div>

<style>
  :global(.rich-content):has(> .completion-waves) { position: relative; isolation: isolate; }
  .completion-waves {
    position: absolute; inset: 0 calc(-1 * var(--space-3)) calc(-1 * var(--space-3));
    z-index: -1; pointer-events: none; overflow: hidden; border-radius: var(--radius-sm);
    margin: 0; color: var(--color-attention);
  }
  .visible {
    background: linear-gradient(100deg, color-mix(in srgb, currentColor 5%, transparent),
      color-mix(in srgb, currentColor 10%, transparent), color-mix(in srgb, currentColor 5%, transparent));
    animation: ebb 1100ms ease-out calc(var(--duration) - 1100ms) forwards;
  }
  svg { position: absolute; bottom: 0; left: 0; width: 240%; height: min(100%, 340px); display: none; }
  path { fill: currentColor; fill-opacity: .05; stroke: currentColor; stroke-opacity: .09; }
  .visible svg { display: block; animation: drift var(--duration) linear forwards; }
  .visible svg + svg { animation-direction: reverse; --travel: -35%; }
  @keyframes drift { to { transform: translateX(var(--travel, -50%)); } }
  @keyframes ebb { to { opacity: 0; } }
  @media (prefers-reduced-motion: reduce) {
    .visible { animation: none; background: color-mix(in srgb, currentColor 13%, transparent); }
    .visible svg, .visible svg + svg { animation: none; display: none; }
  }
</style>
