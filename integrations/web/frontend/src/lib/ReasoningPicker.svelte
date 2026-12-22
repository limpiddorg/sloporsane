<script lang="ts">
  import { onMount } from 'svelte';
  import Icon from './ui/Icon.svelte';
  import type { DaemonConnection, Payload } from './daemon';

  let { connection, info, ready, ondraft }: {
    connection: DaemonConnection; info: Payload; ready: boolean; ondraft?: (reasoning?: string) => void;
  } = $props();
  let loading = $state(false), saving = $state(false), failure = $state('');
  let preview = $state<string>();
  let latest = 0;
  let draftLevels = $state<string[]>([]);
  const levels: string[] = $derived(ondraft ? draftLevels : info.reasoning_levels ?? []);
  const selected = $derived(preview ?? info.reasoning ?? '');
  const fallback = $derived(ondraft ? 'Inherit from task' : 'Default');
  const id = $props.id();

  onMount(async () => {
    if (!info.model || info.reasoning_levels != null) return;
    loading = true;
    try {
      if (ondraft) {
        const { provider, model } = info;
        const result = await connection.request('reasoning.list', { provider, model });
        if (result.provider !== provider || result.model !== model) throw new Error('Reasoning levels do not match this model.');
        if (result.levels?.length) draftLevels = ['', ...result.levels];
      } else await connection.request('reasoning.list');
    }
    catch (error) { failure = error instanceof Error ? error.message : String(error); }
    finally { loading = false; }
  });
  async function select(index: number) {
    const reasoning = levels[index];
    if (ready && ondraft) { ondraft(reasoning || undefined); preview = undefined; return; }
    if (!ready || !reasoning || (!saving && reasoning === info.reasoning)) { preview = undefined; return; }
    const request = ++latest;
    failure = ''; preview = reasoning; saving = true;
    try { await connection.request('reasoning.set', { provider: info.provider, model: info.model, reasoning }); }
    catch (error) { if (request === latest) failure = error instanceof Error ? error.message : String(error); }
    finally { if (request === latest) { saving = false; preview = undefined; } }
  }
</script>

{#if loading}<p role="status">Loading reasoning levels…</p>
{:else if !levels.length && !failure}<p class="secondary">No reasoning levels available.</p>
{:else if levels.length}
  <label for={id}><Icon name="brain" size="sm" /> Thinking <strong>{selected || fallback}</strong></label>
  <input {id} type="range" min="0" max={levels.length - 1} step="1" aria-label="Thinking"
    value={Math.max(0, levels.indexOf(selected))} aria-valuetext={selected || fallback}
    disabled={!ready || levels.length === 1} aria-busy={saving}
    oninput={event => { preview = levels[+event.currentTarget.value]; }}
    onchange={event => { void select(+event.currentTarget.value); }} />
  <div class="levels" aria-hidden="true"><span>{levels[0] || fallback}</span><span>{levels.length > 1 ? levels.at(-1) : ''}</span></div>
{/if}
{#if failure}<p class="model-menu-error" role="alert">{failure}</p>{/if}

<style>
  label, .levels { display: flex; align-items: center; gap: var(--space-2); }
  strong { margin-left: auto; text-transform: capitalize; }
  input { display: block; width: 100%; margin: var(--space-3) 0 var(--space-1); padding: 0; cursor: pointer; }
  .levels { justify-content: space-between; font-size: var(--text-metadata); color: var(--color-text-secondary); text-transform: capitalize; }
</style>
