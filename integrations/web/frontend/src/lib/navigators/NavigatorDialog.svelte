<script lang="ts">
  import { onMount, type Snippet } from 'svelte';
  import { modal } from '../ui/overlays';
  import Icon from '../ui/Icon.svelte';

  let { title, onclose, children, wide = false, busy = false, describedBy }: {
    title: string; onclose: () => void; children: Snippet; wide?: boolean; busy?: boolean; describedBy?: string;
  } = $props();
  let dialog: HTMLDialogElement;
  export function close() { dialog.close(); }
  onMount(() => {
    dialog.showModal();
    dialog.querySelector<HTMLElement>('input, [data-initial-focus]')?.focus();
  });
</script>

<dialog bind:this={dialog} use:modal class="ds-modal" class:wide aria-label={title} aria-describedby={describedBy} {onclose}
  oncancel={event => { if (busy) event.preventDefault(); }}
  onpointerdown={event => {
    if (busy || event.target !== dialog) return;
    const box = dialog.getBoundingClientRect();
    if (event.clientX < box.left || event.clientX > box.right || event.clientY < box.top || event.clientY > box.bottom) {
      event.preventDefault();
      dialog.close();
    }
  }}>
  <header>
    <h2>{title}</h2>
    <button class="icon-control" type="button" aria-label="Close" disabled={busy} onclick={close}><Icon name="close" /></button>
  </header>
  {@render children()}
</dialog>

<style>
  dialog[open] { display: flex; flex-direction: column; padding-top: 0; overflow-wrap: anywhere; }
  dialog.wide { width: min(44.5rem, calc(100vw - 2 * var(--viewport-gutter))); }
  header { display: flex; align-items: center; justify-content: space-between; gap: var(--space-3); padding: var(--space-5) var(--modal-padding); margin-inline: calc(-1 * var(--modal-padding)); border-bottom: 1px solid var(--border-default); }
  h2 { font-size: var(--text-section); }
</style>
