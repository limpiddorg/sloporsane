<script lang="ts">
  import { onMount } from 'svelte';
  import FeatureDialog from './FeatureDialog.svelte';
  import Button from './Button.svelte';
  import type { DaemonConnection, Payload } from './daemon';
  let { connection, sessions, workspace, navigate, onclose }: {
    connection: DaemonConnection; sessions: Payload[]; workspace: string; navigate: (id: string) => Promise<boolean>; onclose: () => void;
  } = $props();
  let selected = $state(''), preview = $state(''), error = $state(''), busy = $state(false), query = $state('');
  let epoch = 0;
  let groups = $derived([
    { title: 'This workspace', rows: sessions.filter(item => item.workspace === workspace) },
    { title: 'Other workspaces', rows: sessions.filter(item => item.workspace !== workspace) },
  ].map(group => ({ ...group, rows: group.rows.filter(item => `${item.title} ${item.workspace}`.toLowerCase().includes(query.toLowerCase())).sort((a, b) => b.updatedAt - a.updatedAt) })));
  onMount(() => { void connection.request('session.list').catch(failure => error = String(failure)); return () => { epoch++; }; });
  async function select(id: string) {
    selected = id; preview = 'Loading…'; const current = ++epoch;
    try { const result = await connection.request('session.preview', { sessionId: id }); if (epoch === current) preview = result.text || 'No user request yet'; }
    catch (failure) { if (epoch === current) error = String(failure); }
  }
  async function resume() { busy = true; if (await navigate(selected)) onclose(); busy = false; }
</script>
<FeatureDialog title="Resume Session" {busy} {onclose} wide>
  {#if error}<p role="alert">{error}</p>{/if}
  <label>Search sessions<input type="search" bind:value={query} /></label>
  <div class="sessions" role="radiogroup" aria-label="Title · Last activity">
    {#each groups as group}{#if group.rows.length}<section aria-label={group.title}><h3>{group.title}</h3>
      {#each group.rows as session (session.id)}<label class="session-choice" class:selected={selected === session.id}>
        <input type="radio" name="resume-session" value={session.id} disabled={busy} checked={selected === session.id} onchange={() => select(session.id)} />
        <span><strong>{session.title || 'Untitled session'}</strong><small>{session.workspace}</small></span>
        <time datetime={new Date(session.updatedAt).toISOString()} title={new Date(session.updatedAt).toLocaleString()}>{new Date(session.updatedAt).toLocaleDateString(undefined, { month: 'short', day: 'numeric' })}</time>
      </label>{/each}
    </section>{/if}{/each}
  </div>
  {#if selected}<div class="request-preview"><h3>Last user request</h3><p>{preview}</p></div>{/if}
  {#snippet actions()}<Button disabled={!selected || busy} onclick={resume}>Resume</Button>{/snippet}
</FeatureDialog>
<style>
  .sessions { max-height: 18rem; overflow: auto; overflow-anchor: none; margin: 0; padding: 0; border: 0; }
  h3 { font-size: var(--text-description); color: var(--color-text-secondary); margin-bottom: var(--space-2); }
  section + section { margin-top: var(--space-4); }
  .sessions .session-choice { position: relative; display: flex; align-items: center; gap: var(--space-3); padding: var(--space-3); border-radius: var(--radius-sm); cursor: pointer; }
  .session-choice:hover, .session-choice.selected { background: var(--color-control); }
  .session-choice:has(:focus-visible) { outline: var(--focus-ring-width) solid var(--border-focus); outline-offset: -2px; }
  .session-choice input { width: 100%; height: 100%; opacity: 0; position: absolute; inset: 0; margin: 0; cursor: pointer; }
  .session-choice span { flex: 1; min-width: 0; }
  .session-choice strong { display: block; font-size: var(--text-body); font-weight: var(--font-weight-medium); }
  small, time { color: var(--color-text-secondary); font-size: var(--text-description); }
  small { display: block; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  time { flex: none; }
  .request-preview { background: var(--color-control); border-radius: var(--radius-sm); padding: var(--space-3); }
  .request-preview p { white-space: pre-wrap; max-height: 9rem; overflow: auto; font-size: var(--text-body); }
</style>
