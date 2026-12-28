<script lang="ts">
  import { onDestroy } from 'svelte';
  import Button from '../Button.svelte';
  import { modal } from './overlays';
  import { resize } from './motion';
  import { confirmation, answerConfirmation } from './confirmation.svelte';
  let dialog: HTMLDialogElement;
  $effect(() => { if (confirmation.current && !dialog.open) dialog.showModal(); });
  function answer(value: boolean) { dialog.close(); answerConfirmation(value); }
  function closed() {
    // A queued close event from a previous dismissal must not reject a reopened confirmation.
    if (!dialog.open) answerConfirmation(false);
  }
  onDestroy(() => answerConfirmation(false));
</script>
<dialog class="ds-modal" aria-labelledby="confirmation-title" bind:this={dialog} use:modal oncancel={event => { event.preventDefault(); answer(false); }} onclose={closed}>
  <div class="ds-dialog-resize" use:resize={{ throttle: false }}><div class="ds-dialog-content">
  <h2 id="confirmation-title">Confirm action</h2><p>{confirmation.current?.message ?? ''}</p>
  <div class="dialog-actions"><Button onclick={() => answer(false)}>Cancel</Button><Button class={confirmation.current?.decision ?? 'primary'} onclick={() => answer(true)}>Continue</Button></div>
  </div></div>
</dialog>
<style>
  p { white-space: pre-line; overflow-wrap: anywhere; }
</style>
