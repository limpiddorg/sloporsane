<script lang="ts">
  import type { HTMLTextareaAttributes } from 'svelte/elements';
  import type { Payload } from './daemon';
  import { draftMarkup } from './commands';

  let { value = $bindable(''), info, literal = false, review = false, ...attributes }:
    HTMLTextareaAttributes & { value?: string; info?: Payload; literal?: boolean; review?: boolean } = $props();
  let size = $state<DOMRectReadOnly>();
  let top = $state(0), left = $state(0);
  let composing = $state(false), atEnd = $state(true);
  let markup = $derived(info && !literal && !composing ? draftMarkup(value, info, review) : null);
</script>

<!-- Only paint over the native field. Its value, selection, undo stack and sizing stay native. -->
<div class="command-draft">
  <textarea {...attributes} bind:value bind:contentRect={size}
    onscroll={({ currentTarget }) => { top = currentTarget.scrollTop; left = currentTarget.scrollLeft; }}
    onselectionchange={({ currentTarget }) => atEnd = currentTarget.selectionStart === currentTarget.value.length}
    oncompositionstart={() => composing = true} oncompositionend={() => composing = false}></textarea>
  {#if markup?.tokens.length && size?.width}
    <div class="draft-ink" aria-hidden="true" style:width="{size.width}px">
      <div style:transform="translate({-left}px, {-top}px)">
        {#each markup.tokens as token, i}
          {@const previous = i ? markup.tokens[i-1].end : 0}
          {value.slice(previous, token.start)}<span class={token.skill ? 'skill-name' : 'command-name'}>{value.slice(token.start, token.end)}</span>
        {/each}{value.slice(markup.tokens.at(-1)!.end)}{#if markup.hint && atEnd}<span class="draft-hint">{markup.hint}</span>{/if}
      </div>
    </div>
  {/if}
</div>

<style>
  .command-draft { position: relative; min-width: 0; }
  textarea { display: block; }
  .draft-ink { position: absolute; inset: 0; box-sizing: content-box; pointer-events: none; user-select: none; white-space: pre-wrap; overflow-wrap: break-word; overflow: hidden; }
  textarea:has(+ .draft-ink) { color: transparent; caret-color: var(--color-text-primary); }
  textarea:has(+ .draft-ink)::selection { color: transparent; }
  .draft-hint { color: var(--color-text-muted); padding-inline-start: var(--space-2); }
  textarea:not(:focus) + .draft-ink .draft-hint { display: none; }
  @media (forced-colors: active), print {
    .draft-ink { display: none; }
    textarea:has(+ .draft-ink), textarea:has(+ .draft-ink)::selection { color: var(--color-text-primary); }
  }
</style>
