<script lang="ts">
  import { onMount } from 'svelte';
  import Button from '../Button.svelte';
  import FeatureDialog from '../FeatureDialog.svelte';
  import Notice from '../Notice.svelte';
  import type { DaemonConnection } from '../daemon';

  let { flowId, connection, ready, onclose, onImported }: {
    flowId: string; connection: DaemonConnection; ready: boolean;
    onclose: () => void; onImported: (id: string) => void;
  } = $props();
  const exporting = $derived(!!flowId);
  const limit = 512 * 1024;
  let field: HTMLTextAreaElement;
  let value = $state(''), error = $state(''), busy = $state(false), copied = $state(false);
  const submitting = $derived(!exporting && busy);

  onMount(() => { if (exporting) void share(); });

  async function share() {
    if (busy || !ready) return;
    busy = true;
    error = '';
    try {
      if (exporting) {
        const { blueprint } = await connection.request('flow.export', { flowId });
        if (typeof blueprint !== 'string' || !blueprint.trim()) throw new Error('Missing flow string.');
        value = blueprint;
      } else {
        const blueprint = value.trim();
        if (!blueprint) return;
        if (blueprint.length > limit || new TextEncoder().encode(blueprint).length > limit) {
          error = 'The flow string exceeds 512 KiB.';
          return;
        }
        const { flowId: id } = await connection.request('flow.import', { blueprint });
        if (!id || !connection.state.flows.flows.some(flow => flow.id === id))
          throw new Error('The daemon did not confirm the imported flow.');
        onImported(id);
        onclose();
      }
    } catch (failure) {
      error = failure instanceof Error ? failure.message : String(failure);
    } finally { busy = false; }
  }

  async function copy() {
    error = '';
    copied = false;
    try { await navigator.clipboard.writeText(value); copied = true; }
    catch {
      field?.select();
      error = 'Clipboard unavailable. Copy the selected flow string manually.';
    }
  }
</script>

<FeatureDialog title={exporting ? 'Export flow' : 'Import flow'} busy={submitting} {onclose} showClose={false}>
  <p>{exporting
    ? 'This string includes instructions and settings. It is not encrypted.'
    : 'Paste a flow string to create a new flow in this workspace. No tasks will start.'}</p>
  <label>Flow string
    <textarea class="flow-string" bind:this={field} bind:value rows="4" readonly={exporting || busy} oninput={() => error = ''}
      autocomplete="off" autocapitalize="none" spellcheck="false"></textarea>
  </label>
  {#if error}<Notice title={error} tone="error" />{/if}
  {#snippet actions()}
    <Button disabled={submitting} onclick={onclose}>{exporting ? 'Close' : 'Cancel'}</Button>
    {#if exporting && value}
      <Button variant="primary" onclick={copy} aria-live="polite">{copied ? 'Copied' : 'Copy'}</Button>
    {:else if exporting}
      <Button variant="primary" loading={busy} disabled={!ready} onclick={share}>{busy ? 'Exporting' : 'Retry'}</Button>
    {:else}
      <Button variant="primary" loading={busy} disabled={!ready || !value.trim()} onclick={share}>Import</Button>
    {/if}
  {/snippet}
</FeatureDialog>

<style>
  p { color: var(--color-text-secondary); }
  textarea.flow-string {
    background: var(--color-background);
    padding: var(--space-3) var(--space-4);
    line-height: var(--leading-body);
    resize: vertical;
  }
</style>
