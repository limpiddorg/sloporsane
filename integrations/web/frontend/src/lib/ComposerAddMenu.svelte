<script lang="ts">
  import { tick } from 'svelte';
  import Icon from './ui/Icon.svelte';
  import { floating, menuKeys } from './ui/overlays';

  let { ready, readingFiles, onfiles, onmcps }: {
    ready: boolean; readingFiles: boolean; onfiles: () => void; onmcps: () => void;
  } = $props();
  let root: HTMLDivElement;
  let trigger = $state<HTMLButtonElement>()!;
  let menu = $state<HTMLDivElement>();
  let open = $state(false);
  const id = $props.id();

  function close(focus = false) {
    open = false;
    if (focus) trigger.focus();
  }
  async function toggle() {
    if (open) { close(); return; }
    open = true;
    await tick();
    menu?.querySelector<HTMLButtonElement>('button:not(:disabled)')?.focus();
  }
</script>

<svelte:window onpointerdown={event => { if (open && !root.contains(event.target as Node)) close(); }} />
<div bind:this={root} onfocusout={event => {
  if (open && event.relatedTarget && !root.contains(event.relatedTarget as Node)) close();
}}>
  <button bind:this={trigger} type="button" class="icon-control attach-control" aria-label="Add to conversation"
    aria-haspopup="menu" aria-expanded={open} aria-controls={open ? id : undefined} disabled={!ready}
    onclick={toggle} onkeydown={event => { if (!open && event.key === 'ArrowDown') { event.preventDefault(); void toggle(); } }}>
    <Icon name="plus" size="lg" />
  </button>
  {#if open}
    <div bind:this={menu} {id} class="ds-menu" role="menu" aria-label="Add to conversation"
      use:floating={{ anchor: trigger, side: 'top', align: 'start' }} use:menuKeys={close}>
      <button type="button" class="ds-menu-item" role="menuitem" tabindex="-1" disabled={!ready || readingFiles}
        onclick={() => { close(true); onfiles(); }}>Add files</button>
      <button type="button" class="ds-menu-item" role="menuitem" tabindex="-1" disabled={!ready}
        onclick={() => { close(true); onmcps(); }}>MCP servers</button>
    </div>
  {/if}
</div>
