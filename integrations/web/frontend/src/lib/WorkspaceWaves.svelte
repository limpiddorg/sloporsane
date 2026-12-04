<script lang="ts">
  import { onMount } from 'svelte';
  import still from '../assets/ascii-waves.webp';
  import { enabled, numeric, watchMotion } from './ui/motion';
  import { createWorkspaceSea, WAVE_FPS } from './workspace-sea';

  let canvas: HTMLCanvasElement;
  let unavailable = $state(false);
  onMount(() => {
    const sea = createWorkspaceSea(canvas);
    if (!sea) { unavailable = true; return; }
    let visible = false, running = false, elapsed = 8, last = 0, speed = 1;
    let raf = 0, timer: ReturnType<typeof setTimeout> | undefined;
    let resizeTimer: ReturnType<typeof setTimeout> | undefined, needsResize = true;
    function stop() {
      running = false; clearTimeout(timer); timer = undefined; cancelAnimationFrame(raf); raf = 0;
    }
    function schedule() {
      // A timer gates rAF, so idle displays do not wake a 60/120 Hz callback.
      timer = setTimeout(() => { timer = undefined; raf = requestAnimationFrame(frame); }, 1000 / WAVE_FPS);
    }
    function frame(now: number) {
      raf = 0;
      if (!running) return;
      elapsed += Math.min(.25, (now - last) / 1000) / speed;
      last = now; sea!.render(elapsed); schedule();
    }
    function refresh() {
      if (visible && !document.hidden && needsResize) {
        if (sea!.resize(canvas.clientWidth, canvas.clientHeight)) sea!.render(elapsed);
        needsResize = false;
      }
      speed = numeric(canvas, 'motion-duration-multiplier', 1);
      if (!visible || document.hidden || !enabled(canvas, 'workspace-waves') || !numeric(canvas, 'motion-loop-enabled', 1) || speed <= 0) {
        stop(); return;
      }
      if (!running) { running = true; last = performance.now(); schedule(); }
    }
    const intersection = new IntersectionObserver(entries => { visible = entries[0].isIntersecting; refresh(); });
    intersection.observe(canvas);
    // Coalesce sidebar/viewport resizing instead of rebuilding the grid every frame.
    const resize = new ResizeObserver(() => {
      needsResize = true; clearTimeout(resizeTimer); resizeTimer = setTimeout(refresh, 100);
    });
    resize.observe(canvas);
    const unsubscribe = watchMotion(refresh);
    return () => { stop(); clearTimeout(resizeTimer); resize.disconnect(); intersection.disconnect(); unsubscribe(); sea.dispose(); };
  });
</script>

<div class="workspace-waves" aria-hidden="true" style:background-image={unavailable ? `url(${still})` : undefined}>
  <canvas bind:this={canvas}></canvas>
</div>
