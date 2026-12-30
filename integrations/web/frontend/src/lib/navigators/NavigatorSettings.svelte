<script lang="ts">
  import { untrack } from 'svelte';
  import Button from '../Button.svelte';
  import Field from '../ui/Field.svelte';
  import Icon from '../ui/Icon.svelte';
  import { sectionLabel, type Navigator, type PanelProps } from './types';

  let { navigator, state: catalog, section, busy, oncommand, onselect, onopenflow, onback }:
    Pick<PanelProps, 'state' | 'section' | 'busy' | 'oncommand' | 'onselect' | 'onopenflow' | 'onback'> & {
    navigator?: Navigator;
  } = $props();
  const flows = $derived(section === 'flows');
  const links = $derived(flows || section === 'conavigators');
  const owned = $derived(catalog.flows.filter(flow => flow.navigatorId === navigator?.id));
  const available = $derived(flows ? catalog.flows.filter(flow => !flow.navigatorId)
    : catalog.navigators.filter(item => !item.deleted && item.id !== navigator?.id));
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
    if (busy || stale || !changed || navigator?.deleted) return;
    oncommand('save', {
      ...(navigator ? { navigatorId: navigator.id, revision } : {}), name: name.trim(), prompt,
      flowIds: flows ? ids : navigator?.flowIds ?? [],
      conavigatorIds: section === 'conavigators' ? ids : navigator?.conavigatorIds ?? [],
    });
  }
</script>

<form class:profile={!links} onsubmit={event => { event.preventDefault(); save(); }}>
  {#if navigator?.deleted}
    <h1>{sectionLabel(section)}</h1>
    {#if links}
      {@const linked = flows ? navigator.revisions.at(-1)?.flows ?? []
        : catalog.navigators.filter(peer => navigator?.conavigatorIds.includes(peer.id))}
      {#each linked as item (item.id)}
        <div class="item"><strong>{item.name}</strong><span>{item.id}</span></div>
      {:else}<p>No links.</p>{/each}
    {:else}
      <strong>{navigator.name}</strong><p class="plain-message">{navigator.prompt}</p>
    {/if}
  {:else if links}
    {#if flows}
      <div class="heading">
        <h1>Flows</h1>
        {#if onback}
          <button type="button" class="link" disabled={busy} onclick={onback}>Back to voyage <Icon name="chevronRight" size="sm" /></button>
        {/if}
      </div>
      <h2>Owned by this Navigator</h2>
      <p>Available in every voyage of this Navigator, separate from your own flows.</p>
      {#each owned as flow (flow.id)}
        <div class="item owned">
          <Icon name="workflow" /><strong>{flow.name}</strong>
          {#if flow.humanValidationCount !== undefined}
            <span>{flow.humanValidationCount} human validation{flow.humanValidationCount === 1 ? '' : 's'}</span>
          {/if}
          <button type="button" class="link" disabled={busy} onclick={() => onopenflow(flow.id)}>Open flow <Icon name="chevronRight" size="sm" /></button>
        </div>
      {:else}
        <p>This Navigator doesn’t own any flows yet.</p>
      {/each}
      <h2>Your flows</h2>
      <p>Link a flow without changing who owns it.</p>
    {:else}
      <h1>Co-Navigators</h1>
      <p>Choose which Navigators to link to {navigator?.name}.</p>
    {/if}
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
    <h1>{navigator ? 'Profile' : 'New Navigator'}</h1>
    <Field label="Name" bind:value={name} disabled={busy} required />
    <label class="ds-field">Description
      <span class="type-description">Describe the Navigator’s role, responsibilities and overall mission.</span>
      <textarea rows="6" aria-label="Description" bind:value={prompt} disabled={busy} required></textarea>
    </label>
  {/if}
  {#if !navigator?.deleted}
    {#if stale}<p role="alert">The saved revision changed. Reload it before editing again.</p>{/if}
    <div class="controls">
      <Button variant="primary" type="submit" disabled={busy || stale || !changed || !name.trim() || !prompt.trim()}>
        {navigator ? 'Save changes' : 'Create Navigator'}
      </Button>
      {#if stale}<Button disabled={busy} onclick={reset}>Reload revision</Button>
      {:else if navigator}<Button disabled={busy} onclick={() => onselect(navigator!.id, 'voyages')}>Cancel</Button>
      {:else if onback}<Button disabled={busy} onclick={onback}>Cancel</Button>
      {:else}<Button disabled={busy || (!name && !prompt)} onclick={reset}>Clear</Button>{/if}
    </div>
  {/if}
  {#if !links && navigator}
    <div class="profile-links">
      {#each ['memory', 'conavigators', 'flows'] as key}
        <button type="button" class="link" onclick={() => onselect(navigator!.id, key)}>{sectionLabel(key)} <Icon name="chevronRight" size="sm" /></button>
      {/each}
    </div>
    <button type="button" class="link" onclick={() => onselect(navigator!.id, 'history')}>Review revision history <Icon name="chevronRight" size="sm" /></button>
  {/if}
</form>

<style>
  form { display: grid; gap: var(--space-5); grid-template-columns: minmax(0, 1fr); }
  .profile { max-width: 47rem; gap: var(--space-8); }
  .profile h1 { margin-bottom: var(--space-5); }
  .profile :global(.ds-field) { gap: var(--space-4); font-size: var(--text-subsection); }
  .profile-links { display: flex; flex-wrap: wrap; gap: var(--space-3) var(--space-10); border-top: 1px solid var(--border-default); padding-top: var(--space-7); }
  p, .item span { color: var(--color-text-secondary); }
  [role='alert'] { color: var(--color-attention); }
  textarea { resize: vertical; }
  .heading, .link, .item { display: flex; align-items: center; gap: var(--space-4); }
  .heading { justify-content: space-between; flex-wrap: wrap; }
  h2 { margin-top: var(--space-6); font-size: var(--text-prose-section); }
  .link { background: transparent; padding: 0; border: 0; gap: var(--space-2); color: var(--color-info); min-height: var(--control-height); }
  .link:hover { text-decoration: underline; }
  .item { border-bottom: 1px solid var(--border-default); padding-block: var(--space-5); }
  label.item { cursor: pointer; }
  p + .item { border-top: 1px solid var(--border-default); }
  .item + .item { margin-top: calc(-1 * var(--space-5)); }
  .item strong { flex: 1; }
  .item span { font-size: var(--text-control); }
  .owned > :global(.ds-icon) { color: var(--color-info); }
  .owned .link { margin-left: var(--space-9); }
  @container (max-width: 520px) {
    .owned { display: grid; grid-template-columns: auto 1fr auto; gap: var(--space-2); }
    .owned span { grid-row: 2; grid-column: 2 / -1; }
    .owned .link { margin-left: 0; }
  }
  .controls { justify-content: flex-end; }
  .profile .controls { justify-content: flex-start; }
</style>
