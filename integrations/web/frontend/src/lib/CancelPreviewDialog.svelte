<script lang="ts">
  import { onMount } from 'svelte';
  import Button from './Button.svelte';
  let { onconfirm, oncancel }: { onconfirm: () => void; oncancel: () => void } = $props();
  let dialog: HTMLDialogElement;
  onMount(() => {
    const previous = document.activeElement as HTMLElement | null;
    dialog.showModal();
    return () => { dialog.close(); previous?.focus({ preventScroll: true }); };
  });
</script>

<dialog bind:this={dialog} aria-labelledby="cancel-preview-heading" oncancel={event => { event.preventDefault(); oncancel(); }}>
  <h2 id="cancel-preview-heading">Cancel construction?</h2>
  <p>This preview cannot cancel work. Confirming only displays unavailable-action feedback; the fixture stays unchanged.</p>
  <div class="dialog-actions"><Button onclick={oncancel}>Keep inspecting</Button><Button onclick={onconfirm}>Confirm cancel (preview)</Button></div>
</dialog>
