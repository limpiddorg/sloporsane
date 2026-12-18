<script lang="ts">
  import Choice from './ui/Choice.svelte';
  import Button from './Button.svelte';
  import type { DaemonConnection, Payload } from './daemon';

  let { connection, ready, info }: { connection: DaemonConnection; ready: boolean; info: Payload } = $props();
  let enabled = $derived<boolean>(info.subsessions_enabled);
  const savedDepth = $derived<number>(info.max_subsession_depth);
  let depth = $derived<number | undefined>(savedDepth);
  let busy = $state(false), error = $state('');
  const valid = $derived(depth !== undefined && Number.isSafeInteger(depth) && depth >= 1);

  async function save(fields: Payload) {
    busy = true;
    error = '';
    try { await connection.request('subsessions.configure', fields); }
    catch (failure) { error = String(failure); enabled = info.subsessions_enabled; }
    finally { busy = false; }
  }
</script>

<div class="settings-row settings-shortcuts">
  <div class="settings-copy"><h4>Subsessions</h4><p>Allow each agent to delegate up to eight tasks at once. Changes apply from the next turn.</p></div>
  <Choice kind="switch" label="Subsessions" bind:checked={enabled} disabled={!ready || busy} onchange={value => save({ enabled: value })} />
</div>
{#if enabled}
  <form class="settings-row" onsubmit={event => { event.preventDefault(); if (valid && ready && !busy) void save({ max_depth: depth }); }}>
    <div class="settings-copy"><label for="subsession-depth">Maximum subsessions depth</label>
      <p>{valid ? 'At 1, only the main agent can delegate.' : 'Enter a positive integer.'}</p>
    </div>
    <input id="subsession-depth" type="number" min="1" step="1" required bind:value={depth} disabled={!ready || busy} aria-invalid={!valid} />
    {#if depth !== savedDepth}<Button type="submit" disabled={!valid || !ready || busy}>Save</Button>{/if}
  </form>
{/if}
{#if error}<p role="alert">{error}</p>{/if}

<style>
  input { width: 7em; margin-inline-start: auto; }
</style>
