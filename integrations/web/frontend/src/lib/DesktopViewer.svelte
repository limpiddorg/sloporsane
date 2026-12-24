<script lang="ts">
  import { tick } from 'svelte';
  import Icon from './ui/Icon.svelte';
  import ResizablePanel from './ui/ResizablePanel.svelte';
  import { modal } from './ui/overlays';
  import Spyglass from './Spyglass.svelte';
  import type { DesktopFrame } from './desktop.svelte';

  let { id, frame, compact, width = $bindable(), onclose }: {
    id: string; frame?: DesktopFrame; compact: boolean; width?: number; onclose: () => void;
  } = $props();
  let fullscreen = $state(false);
  let toggle = $state<HTMLButtonElement>();
  function show(node: HTMLDialogElement) { node.showModal(); }
  function exitFullscreen() {
    fullscreen = false;
    void tick().then(() => toggle?.focus({ preventScroll: true }));
  }
</script>

{#snippet viewer()}
  <section {id} aria-label="Agent desktop">
    <header>
      <Spyglass />
      <h2 class="type-subsection">Agent desktop</h2>
      {#if frame}<span class="live" role="status">Live</span>{/if}
      <div class="actions">
        {#if !compact}
          {@const label = fullscreen ? 'Exit full screen' : 'Full screen'}
          <button bind:this={toggle} type="button" class="icon-control" aria-label={label} title={label}
            onclick={() => fullscreen ? exitFullscreen() : fullscreen = true}><Icon name={fullscreen ? 'restore' : 'expand'} /></button>
        {/if}
        <button type="button" class="icon-control" aria-label="Close desktop viewer" title="Close desktop viewer" onclick={onclose}><Icon name="close" /></button>
      </div>
    </header>
    <div class="details secondary">View only{#if frame}<span>{frame.width} × {frame.height}</span>{/if}</div>
    <div class="screen">
      {#if frame}
        <img src={`data:image/png;base64,${frame.data}`} alt="Live agent desktop" draggable="false" onerror={onclose} />
      {:else}<p class="secondary" role="status">Loading desktop…</p>{/if}
    </div>
  </section>
{/snippet}

{#if compact || fullscreen}
  <dialog aria-label="Agent desktop" use:modal use:show oncancel={event => {
    event.preventDefault();
    if (compact) onclose(); else exitFullscreen();
  }}>
    {@render viewer()}
  </dialog>
{:else}
  <ResizablePanel label="desktop viewer" side="right" class="image-dock" bind:width>
    {@render viewer()}
  </ResizablePanel>
{/if}

<style>
  dialog { width: 100%; height: 100dvh; max-width: none; max-height: none; margin: 0; border: 0; padding: 0; background: var(--color-inspection); color: var(--color-text-primary); }
  section { display: flex; flex-direction: column; height: 100%; gap: var(--space-3); padding: var(--space-4) var(--panel-padding) var(--panel-padding); }
  header, .details, .actions, .live { display: flex; align-items: center; gap: var(--space-3); }
  .actions { margin-left: auto; gap: var(--space-2); }
  .details, .live { font-size: var(--text-control); }
  .details { justify-content: space-between; font-variant-numeric: tabular-nums; }
  .live { color: var(--color-connected); gap: var(--space-2); }
  .live::before { content: ''; width: var(--space-3); height: var(--space-3); border-radius: 50%; background: currentColor; }
  .screen { display: grid; grid-template: minmax(0, 1fr) / minmax(0, 1fr); place-items: center; flex: 1; min-height: 0; background: var(--color-code); }
  img { width: 100%; height: 100%; object-fit: contain; pointer-events: none; user-select: none; }
</style>
