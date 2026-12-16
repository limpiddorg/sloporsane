<script lang="ts">
  import { loop } from './motion';

  let { active = true, dialog = false }: { active?: boolean; dialog?: boolean } = $props();
</script>

<span class="buoy-slot" class:dialog aria-hidden="true">
  <span class="loading-buoy" use:loop={{ kind: 'buoy', active }}></span>
</span>

<style>
  .buoy-slot {
    display: inline-grid;
    position: relative;
    width: 32px;
    height: 24px;
    margin-inline: var(--space-2);
    place-items: center;
    vertical-align: middle;
  }
  .dialog {
    display: grid;
    width: 50px;
    height: 50px;
    margin-inline: auto;
    color: var(--color-text-secondary);
  }
  .loading-buoy {
    position: absolute;
    width: 100%;
    aspect-ratio: 4 / 3;
    background: currentColor;
    mask: url('../../assets/d8.png') 0% 0% / 1000% 2000% no-repeat;
  }
</style>
