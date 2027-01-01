<script lang="ts">
  import { tick, onMount } from 'svelte';
  import { on } from 'svelte/events';
  import { completionAt, skillCatalog } from './commands';
  import CommandHelp from './CommandHelp.svelte';
  import { floating } from './ui/overlays';
  import type { Payload } from './daemon';
  let { value = $bindable(''), info, target, review = false, literal = false, open = $bindable(false), quotes = [], unavailableCommands = [] }: {
    value?: string; info: Payload; target: string; review?: boolean; literal?: boolean; open?: boolean; quotes?: string[]; unavailableCommands?: string[];
  } = $props();
  let selected = $state(0), dismissed = $state(false);
  let focused = $state(false);
  let cursor = $state(0);
  const id = $props.id();
  let completion = $derived(literal || cursor < 0 ? null : completionAt(value, cursor, info, review));
  let quote = $derived(cursor < 0 ? null : /(?:^|\n)>\s*([^\n]*)$/.exec(value.slice(0, cursor)));
  let quoteOptions = $derived(quote ? quotes.filter(text => text.toLowerCase().includes(quote![1].toLowerCase())).slice(-8).reverse() : []);
  let options = $derived(completion?.options.filter(name => !unavailableCommands.includes(name)) ?? quoteOptions);
  let skills = $derived(skillCatalog(info));
  onMount(() => {
    const field = document.getElementById(target) as HTMLTextAreaElement;
    const sync = () => {
      focused = document.activeElement === field;
      cursor = field.selectionStart === field.selectionEnd ? field.selectionStart : -1;
    };
    // A native blur can fire while Svelte is removing the review composer.
    const events = ['focus', 'blur', 'input', 'click', 'selectionchange'] as const;
    const cleanups = events.map(event => on(field, event, sync));
    sync();
    return () => { for (const cleanup of cleanups) cleanup(); };
  });
  $effect(() => { options; selected = 0; });
  $effect(() => { value; cursor; dismissed = false; });
  $effect(() => { open = focused && options.length > 0 && !dismissed; });
  function popup(node: HTMLElement) {
    const field = document.getElementById(target);
    // Let mouse users inspect the preview without blurring the textarea.
    node.onmousedown = event => event.preventDefault();
    if (field) return floating(node, { anchor: field.closest('form') ?? field, side: 'top', matchWidth: true, maxHeight: 340 });
  }
  async function choose(index: number) {
    let position: number;
    if (completion) {
      const inserted = `/${options[index]} `;
      value = value.slice(0, completion.start) + inserted + value.slice(completion.end).replace(/^ /, '');
      position = completion.start + inserted.length;
    } else if (quote) {
      const start = value.lastIndexOf('\n', cursor - 1) + 1;
      const inserted = options[index].split('\n').map((line: string) => '> ' + line).join('\n') + '\n';
      value = value.slice(0, start) + inserted + value.slice(cursor); position = start + inserted.length;
    } else return;
    await tick();
    const field = document.getElementById(target) as HTMLTextAreaElement | null;
    field?.focus(); field?.setSelectionRange(position, position); cursor = position;
  }
  // The field keeps focus so Tab cycles suggestions without trapping menu focus.
  $effect(() => {
    const field = document.getElementById(target);
    if (!field) return;
    field.setAttribute('aria-expanded', String(open));
    if (open) { field.setAttribute('aria-controls', id); field.setAttribute('aria-activedescendant', `${id}-${selected}`); }
    else { field.removeAttribute('aria-controls'); field.removeAttribute('aria-activedescendant'); }
  });
  $effect(() => {
    if (!open) return;
    const selectedId = `${id}-${selected}`;
    void tick().then(() => {
      const item = document.getElementById(selectedId), list = item?.parentElement;
      if (!item || !list) return;
      const area = list.getBoundingClientRect(), row = item.getBoundingClientRect();
      // Scroll only the popup, never the composer or its surrounding conversation.
      if (row.top < area.top) list.scrollTop -= area.top - row.top;
      else if (row.bottom > area.bottom) list.scrollTop += row.bottom - area.bottom;
    });
  });
  export function handleKey(event: KeyboardEvent) {
    if (!open || event.isComposing || event.ctrlKey || event.metaKey || event.altKey) return false;
    if (['Tab', 'ArrowDown', 'ArrowUp'].includes(event.key)) {
      selected = (selected + (event.key === 'ArrowUp' || event.shiftKey ? -1 : 1) + options.length) % options.length;
    } else if (event.key === 'Escape') dismissed = true;
    else if (event.key === 'Enter' && !event.shiftKey) void choose(selected);
    else return false;
    event.preventDefault(); event.stopPropagation(); return true;
  }
</script>
{#if open && options.length}
  <div class="command-suggestions ds-menu" use:popup>
    <div role="listbox" aria-label="Commands" {id} class:quotes={!completion}>
      {#each options as option, index}
        {@const entry = completion && skills.get(option)}
        <button type="button" class="ds-menu-item" role="option" tabindex="-1" id={`${id}-${index}`} aria-selected={selected === index}
          aria-describedby={completion && selected === index ? `${id}-description` : undefined}
          class:divider={!!completion && !entry && index > 0 && skills.has(options[index-1])}
          onpointermove={event => { if (event.pointerType === 'mouse') selected = index; }} onclick={() => choose(index)}>
          {#if !completion}{option.slice(0, 180)}
          {:else if entry}
            <span><span class="skill-name">/{option}</span> <span class="secondary">{entry['argument-hint'] ?? ''}</span></span>
            <strong class="skill-name">Skill</strong>
          {:else}<span class="command-name">/{option}</span>{/if}
        </button>
      {/each}
    </div>
    {#if completion && options[selected]}
      {#key options[selected]}<CommandHelp name={options[selected]} skill={skills.get(options[selected])} descriptionId={`${id}-description`} />{/key}
    {/if}
  </div>
{/if}

<style>
  .command-suggestions { display: grid; container: commands / inline-size; grid-template-columns: repeat(2, minmax(0, 1fr)); overflow: hidden;
    --list-height: calc(7 * var(--menu-item-height) + var(--space-3)); }
  [role='listbox'] { min-height: 0; overflow: auto; overscroll-behavior: contain; max-height: var(--list-height); }
  .quotes { grid-column: 1 / -1; overflow-wrap: anywhere; }
  .ds-menu-item { font-size: var(--text-body); font-weight: var(--font-weight-medium); }
  .ds-menu-item[aria-selected='true'] { background: var(--color-selected); }
  .ds-menu-item strong { font-size: var(--text-description); font-weight: 700; }
  .divider { position: relative; margin-top: var(--space-3); }
  .divider::before { content: ''; position: absolute; inset: calc(-1 * var(--space-2)) var(--control-padding-x) auto; border-top: var(--border-width) solid var(--border-default); }
  @container commands (max-width: 499px) {
    [role='listbox'] { grid-column: 1 / -1; max-height: calc(4 * var(--menu-item-height) + var(--space-3)); }
  }
</style>
