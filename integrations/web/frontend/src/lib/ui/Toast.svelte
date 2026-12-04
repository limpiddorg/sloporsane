<script lang="ts">
  import { onMount } from 'svelte';
  import Button from '../Button.svelte';
  import Icon from './Icon.svelte';
  import { appear, milliseconds } from './motion';
  let { message, onclose, lifetime }: { message: string; onclose: () => void; lifetime?: number } = $props();
  let node: HTMLDivElement, timer: ReturnType<typeof setTimeout>, remaining = 0, start = 0;
  let hovered = false, focused = false, running = false, ready = false;
  function sync() {
    const shouldRun = ready && !hovered && !focused && !document.hidden && remaining > 0;
    if (shouldRun === running) return;
    if (running) { clearTimeout(timer); remaining = Math.max(0, remaining - (performance.now() - start)); }
    running = shouldRun;
    if (running) { start = performance.now(); timer = setTimeout(onclose, remaining); }
  }
  onMount(() => {
    remaining = lifetime ?? milliseconds(node, 'toast-default-lifetime'); ready = true; sync();
    document.addEventListener('visibilitychange', sync);
    return () => { clearTimeout(timer); document.removeEventListener('visibilitychange', sync); };
  });
</script>
<div class="ds-toast" bind:this={node} role="status" onpointerenter={() => { hovered = true; sync(); }} onpointerleave={() => { hovered = false; sync(); }}
  onfocusin={() => { focused = true; sync(); }} onfocusout={event => { focused = !!event.relatedTarget && node.contains(event.relatedTarget as Node); sync(); }} transition:appear={{ kind: 'toast' }}>
  <span>{message}</span><Button variant="ghost" aria-label="Dismiss notification" onclick={onclose}><Icon name="close" /></Button>
</div>
