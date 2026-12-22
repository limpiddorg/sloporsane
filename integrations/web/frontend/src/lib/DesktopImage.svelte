<script lang="ts">
  import { onMount } from 'svelte';
  import Button from './Button.svelte';
  import FileViewer from './FileViewer.svelte';
  import { registerScreenshot } from './turnFiles';
  import type { DaemonConnection } from './daemon';

  let { connection, sessionId, id, grouped = false, onunavailable }: {
    connection: DaemonConnection; sessionId: string; id: string; grouped?: boolean;
    onunavailable: (id: string) => () => void;
  } = $props();
  let container: HTMLDivElement;
  let source = $state('');
  let failed = $state(false), open = $state(false);
  let pending: Promise<void> | undefined;
  $effect(() => {
    if (failed) return onunavailable(id);
  });
  function load() {
    return pending ??= read().finally(() => pending = undefined);
  }
  async function screenshot() {
    if (!source) await load();
    if (failed || !source) throw new Error('Shared screenshot unavailable.');
    return source;
  }
  async function read() {
    failed = false; source = '';
    try {
      const reply = await connection.request('desktop.image', { sessionId, id });
      const image = reply.image;
      if (reply.type !== 'desktop.image' || (reply.sessionId !== undefined && reply.sessionId !== sessionId) || image?.id !== id ||
          image.mime !== 'image/png' || typeof image.data !== 'string' || !image.data.startsWith('iVBORw0KGgo') || /[^A-Za-z0-9+/=]/.test(image.data))
        throw new Error('Invalid shared screenshot.');
      const preview = new Image();
      preview.src = `data:image/png;base64,${image.data}`;
      try { await preview.decode(); }
      catch { source = preview.src; failed = true; return; }
      if (preview.naturalWidth !== image.width || preview.naturalHeight !== image.height) throw new Error('Invalid screenshot size.');
      source = preview.src;
    } catch { failed = true; }
  }
  // Pages only carry references. Read the saved bytes when the preview approaches the viewport.
  onMount(() => {
    const observer = new IntersectionObserver(entries => {
      if (!entries.some(entry => entry.isIntersecting)) return;
      observer.disconnect();
      if (!source && !failed) void load();
    }, { rootMargin: '240px' });
    observer.observe(container);
    return () => observer.disconnect();
  });
</script>

<div bind:this={container} data-desktop-preview={grouped && !failed ? '' : undefined} use:registerScreenshot={screenshot}>
  {#if failed}
    {#if source}
      <span role="alert">Preview unavailable.</span> <a href={source} download="desktop.png">Open PNG</a>
    {:else}<span role="alert">Shared screenshot unavailable.</span>{/if}
    <Button onclick={load}>Retry</Button>
  {:else if source}
    <button type="button" aria-label="Open shared desktop screenshot" aria-haspopup="dialog" data-open-screenshot={grouped ? '' : undefined} onclick={() => { if (!grouped) open = true; }}>
      <img src={source} alt="Shared desktop screenshot" onerror={() => failed = true} />
    </button>
    {#if open}
      <FileViewer {connection} {sessionId} compact path="Desktop screenshot.png" imageSource={source} onclose={() => open = false} />
    {/if}
  {:else}<span class="secondary" role="status">Loading shared screenshot…</span>{/if}
</div>

<style>
  div { margin-block: var(--space-3); }
  button { display: block; padding: 0; border: 0; background: none; cursor: zoom-in; max-width: 100%; }
  img { display: block; max-width: min(100%, 28rem); max-height: 18rem; border-radius: var(--radius-sm); border: var(--border-width) solid var(--border-default); }
</style>
