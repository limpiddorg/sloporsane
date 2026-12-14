<script lang="ts">
  import Helm from './Helm.svelte';
  import { duration, loop } from './motion';

  function centerHelm(node: HTMLElement) {
    const matrix = new DOMMatrixReadOnly(getComputedStyle(node).transform);
    const angle = Math.atan2(matrix.b, matrix.a) * 180 / Math.PI;
    return { duration: duration(node, 'helm-settle-duration', 'helm'),
      css: (t: number) => `transform:rotate(${t * angle}deg);opacity:${t}` };
  }
</script>

<span class="helm-slot">
  <span class="helm" aria-hidden="true" use:loop={{ kind: 'helm', active: true }} out:centerHelm>
    <Helm />
  </span>
</span>

<style>
  .helm-slot { display: inline-grid; position: relative; width: 24px; height: 24px; margin-inline: var(--space-2); place-items: center; vertical-align: middle; }
  .helm { position: absolute; inset: 0; }
</style>
