<script lang="ts">
  import { tick, type ComponentProps, type Snippet } from 'svelte';
  import { on } from 'svelte/events';
  import Icon from './Icon.svelte';
  import { floating, menuKeys } from './overlays';

  type Item = {
    label: string; group?: string; icon?: ComponentProps<typeof Icon>['name']; iconOnly?: boolean;
    checked?: boolean; disabled?: boolean; danger?: boolean; onselect: () => void;
  };
  let { label, title, class: className, children, disabled, items, itemContent, side, align }: {
    label: string; title?: string; class: string; children: Snippet; disabled: boolean; items: Item[];
    itemContent?: Snippet<[number]>;
    side?: 'top' | 'bottom'; align?: 'start' | 'end';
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
  $effect(() => {
    if (!open) return;
    if (disabled) { close(); return; }
    return on(window, 'pointerdown', event => { if (!root.contains(event.target as Node)) close(); });
  });
</script>

<div bind:this={root} onfocusout={event => {
  if (open && event.relatedTarget && !root.contains(event.relatedTarget as Node)) close();
}}>
  <button bind:this={trigger} type="button" class="icon-control {className}" aria-label={label} {title}
    aria-haspopup="menu" aria-expanded={open} aria-controls={open ? id : undefined} {disabled}
    onclick={toggle} onkeydown={event => { if (!open && event.key === 'ArrowDown') { event.preventDefault(); void toggle(); } }}>
    {@render children()}
  </button>
  {#if open}
    <div bind:this={menu} {id} class="ds-menu" role="menu" aria-label={label}
      use:floating={{ anchor: trigger, side, align }} use:menuKeys={close}>
      {#each items as item, index}
        {#if item.group && item.group !== items[index - 1]?.group}<div class="group secondary" role="presentation">{item.group}</div>{/if}
        <button type="button" class={item.iconOnly ? 'icon-control' : 'ds-menu-item'} class:danger={item.danger} class:trash={item.iconOnly && item.danger} tabindex="-1"
          role={item.checked === undefined ? 'menuitem' : 'menuitemradio'} aria-checked={item.checked} aria-label={itemContent || item.iconOnly ? item.label : undefined}
          title={item.iconOnly ? item.label : undefined}
          disabled={disabled || item.disabled} onclick={() => { close(true); item.onselect(); }}>
          {#if itemContent}{@render itemContent(index)}{:else if !item.iconOnly}<span>{item.label}</span>{/if}
          {#if item.checked || item.icon}<Icon name={item.checked ? 'check' : item.icon!} size="sm" />{/if}
        </button>
      {/each}
    </div>
  {/if}
</div>

<style>
  .group { padding: var(--space-2) var(--control-padding-x); font-size: var(--text-description); }
  .ds-menu-item.danger { color: var(--color-danger); }
</style>
