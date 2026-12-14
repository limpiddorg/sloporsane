<svg viewBox="-50 -50 100 100" fill="currentColor" aria-hidden="true">
  {#each [0,45,90,135,180,225,270,315] as angle}
    <path transform="rotate({angle})" d="M-2.8-9 L-3.5-31 Q-5-32-3-34 C-2-38-5-40-4.5-44 C-4-50 4-50 4.5-44 C5-40 2-38 3-34 Q5-32 3.5-31 L2.8-9Z" />
  {/each}
  <g fill="none" stroke="currentColor" stroke-width="8"><circle r="30"/><circle r="8"/></g>
</svg>
<style>
  svg { display: block; width: 100%; }
</style>
