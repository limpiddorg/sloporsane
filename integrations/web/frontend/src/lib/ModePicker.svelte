<script lang="ts">
  import { tick } from 'svelte';

  type Mode = 'sane' | 'slop';
  let { mode, disabled = false, onselect }: {
    mode: Mode; disabled?: boolean; onselect: (mode: Mode) => Promise<boolean>;
  } = $props();
  let trigger: HTMLButtonElement;
  let selecting = $state(false);

  async function toggle() {
    if (disabled || selecting) return;
    const restoreFocus = document.activeElement === trigger;
    selecting = true;
    try { await onselect(mode === 'sane' ? 'slop' : 'sane'); }
    finally {
      selecting = false;
      await tick();
      // Native disabled state may release focus while waiting for the daemon.
      // Never take it back from another control the user chose in the meantime.
      if (restoreFocus && !disabled && document.activeElement === document.body) trigger.focus();
    }
  }
</script>

<button bind:this={trigger} type="button" class="mode-pill mode-toggle {mode}" role="switch"
  aria-label="Slop mode" aria-checked={mode === 'slop'} aria-busy={selecting || undefined}
  title={`Switch to ${mode === 'sane' ? 'Slop' : 'Sane'}`} disabled={disabled || selecting} onclick={toggle}>
  {mode === 'sane' ? 'Sane' : 'Slop'}
</button>
