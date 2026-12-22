<script lang="ts">
  import { enabled, watchMotion } from './ui/motion';

  function motion(node: SVGSVGElement) {
    const update = () => node.classList.toggle('moving', enabled(node, 'motion-loop'));
    update();
    return { destroy: watchMotion(update) };
  }
</script>

<svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true" use:motion>
  <g class="scope">
    <g transform="rotate(-32 12 12)">
      <path d="M.5 9.5h2v5h-2zm3 1H7v3H3.5zm4.5-1h5v5H8zm6-1.5h6v8h-6zm7-1h2.5v10H21z" />
      <path d="M9 10.5h3m3-1h4" stroke="var(--color-code)" opacity=".45" />
    </g>
    <path class="glint" d="M21 0q.4 2.6 3 3-2.6.4-3 3-.4-2.6-3-3 2.6-.4 3-3" />
  </g>
</svg>

<style>
  svg { width: var(--icon-lg); height: var(--icon-lg); color: var(--color-attention); flex: none; overflow: visible; }
  svg:global(.moving) .scope { transform-origin: 3px 17px; animation: scan calc(4s * var(--effective-motion)) ease-in-out infinite; }
  svg:global(.moving) .glint { transform-origin: 21px 3px; animation: glint calc(4s * var(--effective-motion)) ease-in-out infinite; }
  @keyframes scan { 45%, 60% { transform: rotate(-5deg); } }
  @keyframes glint {
    0%, 40%, 68%, 100% { opacity: 0; transform: scale(.3); }
    53% { opacity: 1; transform: scale(1.1); }
  }
</style>
