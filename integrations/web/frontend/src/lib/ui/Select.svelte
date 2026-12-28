<script lang="ts">
  import { tick } from 'svelte';
  import Icon from './Icon.svelte';
  import { floating, menuKeys } from './overlays';
  import { reveal } from './motion';
  let { value = $bindable(''), options, label, disabled = false, variant = 'default', verdicts = false, onchange = () => {} }: {
    value?: string; options: { value: string; label: string }[]; label: string; disabled?: boolean; onchange?: (value: string) => void;
    variant?: 'default' | 'inline'; verdicts?: boolean;
  } = $props();
  let open = $state(false), root: HTMLDivElement;
  let trigger = $state<HTMLButtonElement>()!, list = $state<HTMLDivElement>()!;
  const id = $props.id();
  function close(restore = false) { open = false; if (restore) trigger.focus(); }
  async function show() { if (disabled) return; open = true; await tick();
    (list.querySelector<HTMLElement>('[aria-selected="true"]') ?? list.querySelector<HTMLElement>('button'))?.focus(); }
</script>
<svelte:window onpointerdown={event => { if (open && !root.contains(event.target as Node)) close(); }} />
<div class="ds-select" class:inline={variant === 'inline'} bind:this={root} onfocusout={event => { if (event.relatedTarget && !root.contains(event.relatedTarget as Node)) close(); }}>
  <button class="control" class:ghost={variant === 'inline'} bind:this={trigger} type="button" {disabled} aria-label={label} aria-haspopup="listbox" aria-expanded={open} aria-controls={open ? id : undefined}
    onclick={() => open ? close() : show()} onkeydown={event => { if (['ArrowDown', 'ArrowUp'].includes(event.key)) { event.preventDefault(); void show(); } }}>
    <span data-verdict={verdicts ? value : undefined}>{options.find(item => item.value === value)?.label ?? value}</span><Icon name="chevronDown" size="sm" />
  </button>
  {#if open}<div class="ds-menu" role="listbox" aria-label={label} {id} bind:this={list} tabindex="-1"
    use:floating={{ anchor: trigger, align: variant === 'inline' ? 'end' : 'start' }} use:menuKeys={close} transition:reveal>
    {#each options as option}<button class="ds-menu-item" type="button" role="option" tabindex="-1" aria-selected={value === option.value}
      onclick={() => { value = option.value; onchange(value); close(true); }}><span data-verdict={verdicts ? option.value : undefined}>{option.label}</span>{#if value === option.value}<Icon name="check" />{/if}</button>{/each}
  </div>{/if}
</div>
