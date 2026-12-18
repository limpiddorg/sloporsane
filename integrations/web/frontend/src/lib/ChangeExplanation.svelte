<script lang="ts">
  import type { Snippet } from 'svelte';
  import type { DaemonConnection } from './daemon';
  import SafeContent from './SafeContent.svelte';
  import { renderMarkdown } from './markdown';
  import Icon from './ui/Icon.svelte';
  import LoadingBuoy from './ui/LoadingBuoy.svelte';
  import { collapse } from './ui/motion';

  let { connection, sessionId, turnId, disabled, children }: {
    connection: DaemonConnection; sessionId: string; turnId: string; disabled: boolean; children: Snippet;
  } = $props();
  const id = $props.id();
  let loading = $state(false), open = $state(false);
  let text = $state(''), error = $state('');

  async function explain() {
    if (text) { open = !open; return; }
    if (disabled || loading) return;
    loading = true; error = '';
    try {
      const reply = await connection.request('changes.explain', { sessionId, turnId });
      if (reply.type !== 'changes.explained' || reply.sessionId !== sessionId || reply.turnId !== turnId ||
          typeof reply.text !== 'string' || !reply.text.trim()) throw new Error('No matching explanation received. Try again.');
      text = reply.text;
    } catch (failure) { error = failure instanceof Error ? failure.message : String(failure); }
    finally { loading = false; }
  }
</script>

<div class="explanation-footer type-metadata">
  <button type="button" onclick={explain} disabled={disabled && !text && !loading}
    aria-busy={loading || undefined} aria-disabled={loading || undefined}
    aria-expanded={loading || text ? open : undefined} aria-controls={open ? id : undefined}>
    {#if loading || text}<span class="disclosure-chevron" class:expanded={open}><Icon name="chevronRight" size="sm" /></span>{/if}
    <span>Explain changes</span>
    {#if loading}<LoadingBuoy />{/if}
  </button>
  {@render children()}
</div>
{#if error}<p class="secondary" role="alert">{error}</p>{/if}
{#if open}<div {id} transition:collapse><div class="ds-disclosure-body"><SafeContent html={renderMarkdown(text)} /></div></div>{/if}

<style>
  .explanation-footer { display: flex; align-items: center; gap: var(--space-3); justify-content: space-between; padding-top: var(--space-2); }
  .explanation-footer :global(.message-footer) { padding-top: 0; overflow-wrap: anywhere; }
  button { display: inline-flex; align-items: center; gap: var(--space-1); flex: none; padding: 0; border: 0; background: none; font-weight: var(--font-weight-regular); color: inherit; text-decoration: underline; text-underline-offset: var(--space-1); }
  button:is(:hover, :focus-visible):not(:disabled) { color: var(--color-text-secondary); }
</style>
