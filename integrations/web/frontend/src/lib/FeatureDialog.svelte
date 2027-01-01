<script lang="ts">
  import { onMount, type Snippet } from 'svelte';
  import Button from './Button.svelte';
  import { modal } from './ui/overlays';
  import { resize } from './ui/motion';
  let { title, titleDetail, onclose, onescape, children, actions, busy = false, wide = false, anchored = false, showClose = true }: {
    titleDetail?: Snippet;
    title: string; onclose: () => void; onescape?: () => void; children: Snippet; actions?: Snippet; busy?: boolean; wide?: boolean; anchored?: boolean; showClose?: boolean;
  } = $props();
  let dialog: HTMLDialogElement;
  onMount(() => dialog.showModal());
</script>
<dialog bind:this={dialog} use:modal class="ds-modal feature-dialog" class:wide class:anchored aria-label={title}
  oncancel={event => { event.preventDefault(); if (!busy) (onescape ?? onclose)(); }}>
  <div class="ds-dialog-resize" use:resize={{ throttle: false }}><div class="ds-dialog-content">
  <h2 class:details={!!titleDetail}>{title}{@render titleDetail?.()}</h2>
  <div class="feature-body">{@render children()}</div>
  <footer><div class="feature-actions">{@render actions?.()}</div>{#if showClose}<Button disabled={busy} onclick={onclose}>Close</Button>{/if}</footer>
  </div></div>
</dialog>
<style>
  .details { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: var(--space-2); }
  .feature-dialog { width: min(38rem, calc(100vw - 2rem)); max-height: calc(100dvh - 2rem); overflow: auto; padding: var(--space-5); }
  .feature-dialog.wide { width: min(46rem, calc(100vw - 2rem)); }
  .feature-dialog.anchored { --dialog-top: min(20dvh, 12rem); margin-block: var(--dialog-top) 0; max-height: calc(100dvh - var(--dialog-top) - 1rem); }
  .feature-body { display: grid; gap: var(--space-4); min-width: 0; }
  footer { display: flex; align-items: center; justify-content: space-between; gap: var(--space-3); }
  .feature-actions { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-2); }
  .feature-body :global(label) { display: grid; gap: var(--space-2); font-size: var(--text-control); }
  .feature-body :global(input:not([type=radio]):not([type=checkbox])), .feature-body :global(select), .feature-body :global(textarea) { width: 100%; }
  .feature-body :global(.actions) { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2); }
  .feature-body :global(pre) { white-space: pre-wrap; overflow-wrap: anywhere; max-height: 16rem; overflow: auto; }
  .feature-body :global(p), .feature-body :global(a) { overflow-wrap: anywhere; }
  .feature-body :global(select[size]) { font-size: var(--text-body); }
  .feature-body :global(option) { padding: var(--space-2); }
</style>
