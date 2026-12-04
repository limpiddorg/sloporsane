<script lang="ts">
  import { onMount, tick, untrack } from 'svelte';
  import Button from './Button.svelte';
  import { preserveComposerFocus } from './focus';
  import type { DiffView, SyntaxLines } from './protocol';
  import type { WorkspaceMemory } from './workspace-memory.svelte';
  let { diff, scope, memory, explanations, canToggle = true, disabled = false, loadSyntax, ontoggle }: {
    diff: DiffView; scope: string; memory: WorkspaceMemory; explanations: boolean; canToggle?: boolean; disabled?: boolean;
    loadSyntax: (key: string) => Promise<SyntaxLines>; ontoggle: () => void;
  } = $props();
  let viewport: HTMLDivElement;
  let active = '';
  let restoring = false;
  let syntaxError = $state('');
  let loading = $state(false);
  let spans = $derived(memory.syntax[diff.syntax]);
  function remember() {
    if (viewport && active && !restoring) memory.codeScroll.set(active, { top: viewport.scrollTop, left: viewport.scrollLeft });
  }
  $effect.pre(() => {
    const key = `${scope}/${diff.syntax}/${diff.hunk}`;
    untrack(() => {
      if (active === key) return;
      remember();
      active = key;
      restoring = true;
      void tick().then(() => {
        if (!viewport || active !== key) return;
        const saved = memory.codeScroll.get(key);
        const first = viewport.querySelector<HTMLElement>('.code-row');
        const line = first?.getBoundingClientRect().height ?? 21;
        viewport.scrollTop = saved?.top ?? Math.max(0, diff.center - 3) * line;
        viewport.scrollLeft = saved?.left ?? 0;
        restoring = false;
      });
    });
  });
  $effect(() => {
    const key = diff.syntax;
    let cancelled = false;
    untrack(() => {
      syntaxError = '';
      loading = !memory.syntax[key];
      if (loading) void loadSyntax(key).then(lines => {
        if (!cancelled) memory.syntax[key] = lines;
      }).catch(error => {
        if (!cancelled) syntaxError = error instanceof Error ? error.message : 'Syntax unavailable.';
      }).finally(() => { if (!cancelled) loading = false; });
    });
    return () => { cancelled = true; };
  });
  onMount(() => () => remember());
</script>

<div class="historical-code">
  <div class="code-heading">
    <strong title={diff.path}>{diff.path.length > 64 ? `${diff.path.slice(0, 28)}…${diff.path.slice(-29)}` : diff.path}</strong>
    <Button disabled={disabled || !canToggle} aria-pressed={explanations} onpointerdown={preserveComposerFocus} onclick={ontoggle}>E Toggle explanation</Button>
  </div>
  {#if explanations}<div class="diff-explanation" aria-label="Diff explanation">{diff.explanation || 'No explanation was recorded for this historical diff.'}</div>{/if}
  <p class="code-status secondary">Historical snapshot · {loading ? 'Preparing syntax…' : syntaxError ? 'Plain text · syntax unavailable' : 'Syntax ready'} · + added / − removed</p>
  <!-- svelte-ignore a11y_no_noninteractive_tabindex (Historical code is a native keyboard-scrollable, selectable region.) -->
  <div class="code-viewport" role="region" aria-label="Historical code" tabindex="0" bind:this={viewport} onscroll={remember}>
    <pre class="code-lines"><code>{#each diff.rows as row, index (index)}<span class="code-row {row.kind}" class:active-hunk={row.kind !== 'context' && index >= diff.center && index < (diff.end ?? diff.rows.length)}><span class="code-gutter" aria-hidden="true"><span class="line-number">{row.number ?? ''}</span><span class="diff-sign">{row.kind === 'added' ? '+' : row.kind === 'removed' ? '−' : ' '}</span></span><span class="code-text">{#if spans?.[index]}{#each spans[index] as span}<span class="syntax-{span.role}">{span.text}</span>{/each}{:else}{row.text || ' '}{/if}</span></span>{/each}</code></pre>
  </div>
</div>
