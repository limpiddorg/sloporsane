<script lang="ts">
  import Button from '../Button.svelte';
  import Icon from './Icon.svelte';
  import { colorize } from '../colorize';
  let { code, label = 'Code', diff = false, path = '', numbered = false, copyable = true, snapshots }: {
    code: string; label?: string; diff?: boolean; path?: string; numbered?: boolean; copyable?: boolean;
    snapshots?: { before: string; after: string };
  } = $props();
  let colors = $state<string[]>([]);
  let before = $derived(snapshots?.before), after = $derived(snapshots?.after);
  $effect(() => { colors = []; if (path) return colorize(code, path, lines => colors = lines,
    before !== undefined && after !== undefined ? { before, after } : undefined); });
  let feedback = $state('');
  async function copy() { try { await navigator.clipboard.writeText(code); feedback = 'Copied'; } catch { feedback = 'Copy unavailable. Select the code to copy it.'; } }
  $effect(() => { code; feedback = ''; });
  let lines = $derived(code.split('\n'));
</script>
<div class="ds-code" class:numbered>
  <header><span>{label}</span>{#if copyable}<span role="status">{feedback}</span><Button variant="ghost" aria-label={`Copy ${label}`} onclick={copy}><Icon name="copy" size="sm" />Copy</Button>{/if}</header>
  <!-- svelte-ignore a11y_no_noninteractive_tabindex (Scrollable code is keyboard accessible.) -->
  <pre aria-label={label} tabindex="0"><code>{#if diff || path}{#each lines as line, index}<span class="ds-code-line" class:added={diff && line.startsWith('+') && !line.startsWith('+++')} class:removed={diff && line.startsWith('-') && !line.startsWith('---')}>{#if colors[index] !== undefined}{@html colors[index] || ' '}{:else}{line || ' '}{/if}</span>{/each}{:else}{code}{/if}</code></pre>
</div>
<style>
  .numbered pre { counter-reset: line; }
  .numbered .ds-code-line::before { counter-increment: line; content: counter(line); display: inline-block; min-width: 5ch; text-align: right; padding-right: var(--space-4); color: var(--color-text-secondary); user-select: none; }
</style>
