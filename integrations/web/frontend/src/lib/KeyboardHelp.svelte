<script lang="ts">
  import { onMount } from 'svelte';
  import type { KeyHint } from './keyboard';
  let { items }: { items: KeyHint[] } = $props();
  let overlay = $state<'dialog' | 'menu' | null>(null);
  let focused = $state<HTMLElement>();
  onMount(() => {
    const update = () => {
      overlay = document.querySelector('[popover]:popover-open') ? 'menu' : document.querySelector('dialog[open]') ? 'dialog' : null;
      focused = document.activeElement as HTMLElement;
    };
    document.addEventListener('focusin', update);
    document.addEventListener('toggle', update, true);
    return () => { document.removeEventListener('focusin', update); document.removeEventListener('toggle', update, true); };
  });
  let controlHints = $derived<KeyHint[] | null>(!focused?.closest('.live-shell') ? null :
    focused.closest('[role="tablist"]') ? [['←/→', 'Tabs'], ['Tab', 'Focus']] :
    focused.closest('button, a') && !focused.closest('.implementation-workspace, .live-permission') ? [['Tab', 'Focus'], ['Enter', 'Activate']] : null);
  let visible: KeyHint[] = $derived(overlay === 'menu' ? [['↑/↓', 'Choose'], ['Enter', 'Select'], ['Esc', 'Close']] :
    overlay === 'dialog' ? [['Tab', 'Focus'], ['Enter', 'Activate'], ['Esc', 'Close']] : controlHints ?? items);
</script>
<footer class="keyboard-help" aria-label="Keyboard shortcuts">
  {#each visible as [key, label]}<span><kbd>{key}</kbd> {label}</span>{/each}
</footer>
