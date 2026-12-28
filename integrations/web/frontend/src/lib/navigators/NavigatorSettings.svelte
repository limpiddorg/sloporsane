<script lang="ts">
  import { untrack } from 'svelte';
  import Button from '../Button.svelte';
  import Field from '../ui/Field.svelte';
  import Icon from '../ui/Icon.svelte';
  import type { Navigator, PanelProps } from './types';

  let { navigator, state: catalog, section, busy, oncommand, onselect }: Pick<PanelProps, 'state' | 'section' | 'busy' | 'oncommand' | 'onselect'> & {
    navigator?: Navigator;
  } = $props();
  const flows = $derived(section === 'flows');
  const links = $derived(flows || section === 'conavigators');
  const available = $derived(flows ? catalog.flows : catalog.navigators.filter(item => item.id !== navigator?.id));
  const original = $derived((flows ? navigator?.flowIds : navigator?.conavigatorIds) ?? []);
  const missing = $derived(original.filter(id => !available.some(item => item.id === id)));
  let name = $state(untrack(() => navigator?.name ?? ''));
  let prompt = $state(untrack(() => navigator?.prompt ?? ''));
  let revision = $state(untrack(() => navigator?.revision));
  let ids = $state(untrack(() => [...original]));
  const stale = $derived(revision !== navigator?.revision);
  const changed = $derived(links ? ids.length !== original.length || ids.some(id => !original.includes(id))
    : name !== navigator?.name || prompt !== navigator?.prompt);

  function reset() {
    revision = navigator?.revision;
    name = navigator?.name ?? '';
    prompt = navigator?.prompt ?? '';
    ids = [...original];
  }
  function save() {
    if (busy || stale || !changed) return;
    oncommand('save', {
      ...(navigator ? { navigatorId: navigator.id, revision } : {}), name: name.trim(), prompt,
      flowIds: flows ? ids : navigator?.flowIds ?? [],
      conavigatorIds: section === 'conavigators' ? ids : navigator?.conavigatorIds ?? [],
    });
  }
</script>

<form onsubmit={event => { event.preventDefault(); save(); }}>
  {#if links}
    <h1>{flows ? 'Flows' : 'Conavigators'}</h1>
    <p>Choose which {flows ? 'flows' : 'Navigators'} to link to {navigator?.name}.</p>
    {#each available as item (item.id)}
      <label class="item"><input type="checkbox" bind:group={ids} value={item.id} disabled={busy} />
        <Icon name={flows ? 'workflow' : 'link'} /><strong>{item.name}</strong><span>{item.id}</span></label>
    {:else}
      <p>{flows ? 'Create a flow in Flows to link it here.' : 'Create another Navigator to link it here.'}</p>
    {/each}
    {#each missing as id}
      <label class="item"><input type="checkbox" bind:group={ids} value={id} disabled={busy} /> Unavailable · {id}</label>
    {/each}
  {:else}
    <h1>{navigator ? 'Edit Navigator' : 'New Navigator'}</h1>
    <p>{navigator ? `Navigator / ${navigator.id}` : 'A permanent ID is assigned when you save.'}</p>
    <Field label="Name" bind:value={name} disabled={busy} required />
    <label class="ds-field">Instructions<textarea rows="9" bind:value={prompt} disabled={busy} required></textarea></label>
  {/if}
  {#if stale}<p role="alert">The saved revision changed. Reload it before editing again.</p>{/if}
  <div class="controls">
    {#if stale}<Button disabled={busy} onclick={reset}>Reload revision</Button>
    {:else if navigator}<Button disabled={busy} onclick={() => onselect(navigator!.id, 'voyages')}>Cancel</Button>{/if}
    <Button variant="primary" type="submit" disabled={busy || stale || !changed || !name.trim() || !prompt.trim()}>
      {navigator ? 'Save changes' : 'Create Navigator'}
    </Button>
  </div>
</form>

<style>
  form { display: grid; gap: var(--space-5); grid-template-columns: minmax(0, 1fr); }
  p, .item span { color: var(--color-text-secondary); }
  [role='alert'] { color: var(--color-attention); }
  textarea { resize: vertical; }
  .item { display: flex; align-items: center; gap: var(--space-4); cursor: pointer; border-bottom: 1px solid var(--border-default); padding-block: var(--space-5); }
  .item span { margin-left: auto; font-size: var(--text-control); }
  .controls { justify-content: flex-end; }
</style>
