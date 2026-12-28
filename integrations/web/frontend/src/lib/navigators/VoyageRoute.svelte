<svg aria-hidden="true" viewBox="0 0 450 110" fill="none" stroke="currentColor">
  <g opacity=".13">
    {#each [0, 1, 2, 3, 4, 5, 6] as line}
      <path d="M2 {74 + line * 5} C80 {76 + line * 5} 125 {8 + line * 6} 195 {27 + line * 6} S330 {97 + line * 5} 447 {35 + line * 8}" />
    {/each}
  </g>
  <g stroke-width="1.5">
    <path d="M74 72 C136 68 148 7 222 33 S319 83 384 24" opacity=".65" />
    <g fill="var(--color-background)"><circle cx="74" cy="72" r="5" /><circle cx="222" cy="33" r="5" /></g>
    <circle cx="384" cy="24" r="23" stroke="none" fill="color-mix(in srgb, currentColor 12%, var(--color-background))" />
    <path d="M384 13 V23 H375 Z M388 16 V23 H393 Z M373 27 H395 L391 32 H377 Z" stroke-linejoin="round" />
  </g>
</svg>

<style>
  svg { width: 47%; flex: none; color: var(--color-info); }
  @container (max-width: 680px) { svg { display: none; } }
</style>
