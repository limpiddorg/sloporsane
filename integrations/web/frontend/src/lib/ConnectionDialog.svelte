<script lang="ts">
  import type { Snippet } from 'svelte';
  import type { LiveState } from './daemon';
  import Button from './Button.svelte';
  import LoadingBuoy from './ui/LoadingBuoy.svelte';
  import { resize } from './ui/motion';
  import { modal } from './ui/overlays';

  type Phase = LiveState['recovery'] | 'select';
  let { phase, error, onretry, onselect, onback, ondismiss, children }: {
    phase: Phase; error: string; onretry: () => void; onselect?: () => void; onback: () => void; children: Snippet;
    ondismiss?: () => void;
  } = $props();
  let dialog: HTMLDialogElement;
  let view = $state<Phase>(null);
  const pending = $derived(view === 'connecting' || view === 'restoring');
  const title = $derived(view === 'select' ? 'Daemon connection' : view === 'released' ? 'Disconnected' :
    view === 'connecting' ? 'Connecting to your daemon' : view === 'restoring' ? 'Restoring your conversation' : 'Connection lost');
  const message = $derived(view === 'expired' && !onselect ? 'Sign in again to reconnect to your portal.' :
    view === 'released' || view === 'failed' ? error : 'We couldn’t reach your daemon.');

  $effect(() => {
    const next = phase;
    if (!next) { dialog.close(); return; }
    // Keep the last card during exit paint. A fast handshake never takes focus.
    function show() {
      view = next;
      if (!dialog.open) dialog.showModal();
    }
    if (!dialog.open && (next === 'connecting' || next === 'restoring')) {
      const timer = setTimeout(show, 150);
      return () => clearTimeout(timer);
    }
    show();
  });
  $effect(() => {
    if (view && dialog.open) dialog.querySelector<HTMLElement>('select, button')?.focus({ preventScroll: true });
  });
  function cancel(event: Event) {
    // Synthetic screens have no transport that can complete recovery.
    if (import.meta.env.DEV && dialog.closest('.screen-gallery') && view !== 'select') return;
    event.preventDefault();
    if (view === 'select') onback();
    else if (!pending) ondismiss?.();
  }
</script>

<dialog class="ds-modal connection-dialog" aria-label={title} bind:this={dialog} use:modal oncancel={cancel}>
  <div class="ds-dialog-resize" use:resize={{ throttle: false }}><div class="ds-dialog-content">
    {#if view === 'select'}
      {@render children()}
    {:else if view}
      <LoadingBuoy dialog active={!!phase && pending} />
      <h2 aria-live="polite">{title}</h2>
      {#if !pending}
        <p role="alert" title={error}>{message}</p>
        <div class="connection-actions">
          <Button variant="primary" onclick={onretry}>{view === 'released' ? 'Reconnect' : 'Retry'}</Button>
          {#if onselect}<Button variant="ghost" onclick={onselect}>Select or add a daemon</Button>{/if}
          {#if ondismiss}<Button variant="ghost" onclick={ondismiss}>Back to conversation</Button>{/if}
        </div>
      {/if}
    {/if}
  </div></div>
</dialog>

<style>
  .connection-dialog {
    --modal-width: 340px;
    --viewport-gutter: var(--space-7);
    border-radius: var(--radius-lg);
    padding-top: calc(var(--modal-padding) + var(--space-1));
    text-align: center;
  }
  .connection-dialog:focus-visible { outline: none; }
  .connection-dialog::backdrop {
    backdrop-filter: blur(2px) grayscale(.45);
    background: radial-gradient(ellipse at center, color-mix(in srgb, var(--color-code) 70%, transparent), transparent 75%),
      color-mix(in srgb, var(--color-background) calc(var(--backdrop-opacity) * 100%), transparent);
  }
  .connection-dialog :global(h2) { font-size: 20px; text-wrap: balance; }
  .connection-dialog p { margin-top: var(--space-3); color: var(--color-text-secondary); overflow-wrap: anywhere; }
  .connection-actions { display: grid; margin-top: var(--space-7); gap: var(--control-padding-x); }
  .connection-dialog :global(.control) { min-height: var(--touch-target); font-size: var(--text-body); }
  .connection-dialog :global(.control.ghost) { border-color: var(--border-strong); }
</style>
