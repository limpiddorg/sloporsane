<script lang="ts">
  import type { Mode } from './protocol';
  let { mode }: { mode: Mode } = $props();
</script>

<svg class="mode-glyph {mode}" viewBox="0 0 12 12" role="img" aria-label={mode === 'sane' ? 'Sane' : 'Slop'}>
  {#if mode === 'slop'}<path d="M6 1.8 10.6 10H1.4Z" />
  {:else}<path d="M5.2 1.6c1.7-.6 3.3.6 4.1 1.9.8 1.2 1.6 2.4 1.1 3.9-.6 1.8-2.6 3.3-4.6 3.1-1.6-.2-2.3-1.2-3.5-1.6C1 8.5.9 6.9 1.6 5.4c.7-1.6 1.9-3.2 3.6-3.8Z" />{/if}
</svg>

<style>
  .mode-glyph { width: 0.85em; height: 0.85em; margin-right: 0.35em; vertical-align: -0.1em; overflow: visible; }
  .mode-glyph path { stroke-width: 1.6; stroke-linejoin: round; }
  .sane path { fill: var(--color-sane); stroke: var(--color-sane); }
  .slop path { fill: var(--color-slop); stroke: var(--color-slop); }
</style>
