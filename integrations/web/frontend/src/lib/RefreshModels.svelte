<script lang="ts">
  import Icon from './ui/Icon.svelte';
  let { loading, disabled = false, onclick }: { loading: boolean; disabled?: boolean; onclick: () => void } = $props();
</script>

<button type="button" class="icon-control" title="Refresh models" aria-label="Refresh models"
  aria-busy={loading} disabled={loading || disabled} {onclick}><Icon name="refresh" /></button>

<style>
  button { align-self: stretch; height: auto; }
  @media (prefers-reduced-motion: no-preference) {
    button[aria-busy='true'] :global(.ds-icon) { animation: rotate 1s linear infinite; }
  }
  @keyframes rotate { to { transform: rotate(360deg); } }
</style>
