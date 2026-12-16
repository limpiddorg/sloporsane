<script lang="ts">
  import { tick, onMount } from 'svelte';
  import { completionAt, nativeCommands } from './commands';
  import { floating } from './ui/overlays';
  import type { Payload } from './daemon';
  let { value = $bindable(''), info, target, review = false, literal = false, open = $bindable(false), quotes = [] }: {
    value?: string; info: Payload; target: string; review?: boolean; literal?: boolean; open?: boolean; quotes?: string[];
  } = $props();
  let selected = $state(0), dismissed = $state<string | null>(null);
  let focused = $state(false);
  let cursor = $state(0);
  const id = $props.id();
  let completion = $derived(literal ? null : completionAt(value, cursor, info, review));
  let quote = $derived(/(?:^|\n)>\s*([^\n]*)$/.exec(value.slice(0, cursor)));
  let quoteOptions = $derived(quote ? quotes.filter(text => text.toLowerCase().includes(quote![1].toLowerCase())).slice(-8).reverse() : []);
  let options = $derived(completion?.options ?? quoteOptions);
  let skill = $derived(!quote && (info.skills ?? []).find((item: Payload) => item.name === options[selected] && !nativeCommands.includes(item.name)));
  onMount(() => {
    const field = document.getElementById(target) as HTMLTextAreaElement;
    const sync = () => { if (field) { cursor = field.selectionStart; focused = document.activeElement === field; } };
    document.addEventListener('selectionchange', sync); field?.addEventListener('input', sync); field?.addEventListener('click', sync); sync();
    return () => { document.removeEventListener('selectionchange', sync); field?.removeEventListener('input', sync); field?.removeEventListener('click', sync); };
  });
  $effect(() => { value; selected = 0; });
  $effect(() => { open = focused && options.length > 0 && dismissed !== value; });
  function popup(node: HTMLElement) {
    const field = document.getElementById(target);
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
    } else if (event.key === 'Escape') dismissed = value;
    else if (event.key === 'Enter' && !event.shiftKey) void choose(selected);
    else return false;
    event.preventDefault(); event.stopPropagation(); return true;
  }
</script>
<svelte:window onfocusin={event => focused = (event.target as HTMLElement).id === target}
  onfocusout={event => { if ((event.target as HTMLElement).id === target) focused = false; }} />
{#if open}
  <div class="command-suggestions ds-menu" role="listbox" aria-label="Commands" {id} use:popup>
    {#each options as option, index}<button type="button" role="option" tabindex="-1" id={`${id}-${index}`} aria-selected={selected === index}
      onmousedown={event => event.preventDefault()} onclick={() => choose(index)}>
        {#if quote}{option.slice(0, 180)}{:else}
          {@const entry = (info.skills ?? []).find((item: Payload) => item.name === option && !nativeCommands.includes(item.name))}
          {#if entry}<span class="skill-name">/{option} {entry['argument-hint'] ?? ''} · Skill</span>{:else}/{option}{/if}
        {/if}</button>{/each}
    {#if skill}<div class="skill-help" role="presentation"><strong class="skill-name">{skill.name}</strong><p>{skill.description}</p>
      <p class="secondary">Source: {skill.source} {skill.license ? `· License: ${skill.license}` : ''}</p>
      {#if skill.compatibility}<p>{skill.compatibility}</p>{/if}
      <ol>{#each [...new Set([...(skill.arguments ?? []), ...Object.keys(skill['argument-descriptions'] ?? {})])] as argument}<li>{argument}: {skill['argument-descriptions']?.[argument] ?? ''}</li>{/each}</ol>
      {#each ['scripts', 'references', 'assets'] as category}<details><summary>{category}</summary>{#if skill[category + '_error']}<p>{skill[category + '_error']}</p>{:else}<pre>{(skill[category] ?? []).join('\n') || 'None'}</pre>{/if}</details>{/each}
      {#if skill.metadata}<pre>{JSON.stringify(skill.metadata, null, 2)}</pre>{/if}
    </div>{/if}
  </div>
{/if}
<style>.skill-help { padding: var(--space-3); } pre { white-space: pre-wrap; overflow-wrap: anywhere; }</style>
