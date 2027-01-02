<script lang="ts">
  import { onDestroy } from 'svelte';
  import Button from '../Button.svelte';
  import Icon from '../ui/Icon.svelte';

  let { label, value }: { label: string; value: string } = $props();
  let input: HTMLInputElement;
  let feedback = $state('Copy');
  let timer: ReturnType<typeof setTimeout>;
  async function copy() {
    try { await navigator.clipboard.writeText(value); feedback = 'Copied'; }
    catch { input?.select(); feedback = 'Copy manually'; }
    clearTimeout(timer);
    timer = setTimeout(() => feedback = 'Copy', 2000);
  }
  onDestroy(() => clearTimeout(timer));
</script>

<div class="controls">
  <input readonly aria-label={label} {value} autocomplete="off" spellcheck="false" bind:this={input} />
  <Button onclick={copy}><Icon name="copy" /><span aria-live="polite">{feedback}</span></Button>
</div>

<style>
  input { flex: 1; min-width: 0; font-family: var(--font-code); }
</style>
