<script lang="ts">
  import { tick, untrack } from 'svelte';
  import Button from '../Button.svelte';
  import FeatureDialog from '../FeatureDialog.svelte';
  import Choice from '../ui/Choice.svelte';
  import Disclosure from '../ui/Disclosure.svelte';
  import Icon from '../ui/Icon.svelte';
  import PacePicker from '../ui/PacePicker.svelte';
  import Select from '../ui/Select.svelte';
  import AgentIcon, { agentColors, agentIcons } from './AgentIcon.svelte';
  import FlowGraph from './FlowGraph.svelte';
  import type { Agent, Flow, Rule } from './types';

  let { flow, agentId, onSave, onCancel }: {
    flow: Flow | null; agentId?: string; onSave: (flow: Flow) => Promise<boolean>; onCancel: () => void;
  } = $props();
  const fields = [
    ['instructions', 'Instructions'], ['criterion', 'What counts as success?'],
    ['onSuccess', 'Output on success'], ['onFailure', 'Output on failure'],
  ] as const;
  const outcomes = [
    { value: 'success', label: 'Success' }, { value: 'failure', label: 'Failure' },
    { value: 'finished', label: 'Success or failure' }, { value: 'contains', label: 'Output contains…' },
  ];
  const scopes = [{ value: 'task', label: 'The same task' }, { value: 'flow', label: 'Across tasks' }];
  const modes = [{ value: 'slop', label: 'Slop' }, { value: 'sane', label: 'Sane' }];

  function newAgent(): Agent {
    return {
      id: crypto.randomUUID(), name: 'New agent', mode: 'slop', icon: 'bot', color: 'mist', instructions: '',
      criterion: 'The task meets all requirements in my instructions.',
      onSuccess: 'Summarize the result and supporting evidence.',
      onFailure: 'Explain the blocker and what is needed next.',
      notify: false, notifySuccess: false, notifyFailure: false,
      scope: 'task', policy: 'all', minimum: 1, rules: [],
    };
  }
  function newRule(source: Agent): Rule {
    return { agentId: source.id, event: 'success', count: 1, match: '', required: false };
  }

  // Keep the draft independent of live run and notification updates until the save is acknowledged.
  const draft = $state<Flow>(untrack(() => flow ? $state.snapshot(flow) : { id: '', name: '', paused: false, stages: [[newAgent()]] }));
  let selected = $state(untrack(() => draft.stages.flat().find(a => a.id === agentId)?.id ?? draft.stages[0][0].id));
  const stage = $derived(draft.stages.findIndex(column => column.some(a => a.id === selected)));
  const agent = $derived(draft.stages[stage].find(a => a.id === selected)!);
  const sources = $derived(draft.stages[stage - 1] ?? []);
  const policies = $derived(sources.length === 2
    ? [{ value: 'any', label: 'Either rule' }, { value: 'all', label: 'Both rules' }]
    : [{ value: 'any', label: 'Any rule' }, { value: 'all', label: 'All rules' }, { value: 'minimum', label: 'Choose how many' }]);
  let form: HTMLFormElement;
  let nameInput = $state<HTMLInputElement>();
  let expanded = $state(false), saving = $state(false), error = $state('');
  let choosing = $state(false), icon = $state(''), color = $state('');

  // A rule belongs to an edge, not to an agent's position within the preceding stage.
  function syncRules() {
    draft.stages.forEach((column, i) => {
      const previous = draft.stages[i - 1] ?? [];
      for (const node of column) {
        node.rules = previous.map(source => node.rules.find(rule => rule.agentId === source.id) ?? newRule(source));
        if (!previous.length) node.scope = 'task';
        if (previous.length < 2 || (previous.length < 3 && node.policy === 'minimum')) node.policy = 'all';
        node.minimum = Math.min(node.minimum, previous.length || 1);
      }
    });
  }
  syncRules();

  function select(id: string) {
    selected = id;
    expanded = false;
  }
  async function insert(position?: number) {
    const node = newAgent();
    if (position === undefined) draft.stages[stage].push(node);
    else draft.stages.splice(position, 0, [node]);
    syncRules();
    select(node.id);
    await tick();
    nameInput?.select();
  }
  function remove() {
    const index = stage;
    draft.stages[index] = draft.stages[index].filter(a => a.id !== selected);
    if (!draft.stages[index].length) draft.stages.splice(index, 1);
    syncRules();
    select(draft.stages[Math.min(index, draft.stages.length - 1)][0].id);
  }
  function reset() {
    agent.rules = sources.map(newRule);
    agent.policy = 'all';
    agent.minimum = 1;
    agent.scope = 'task';
  }
  function summary() {
    if (!sources.length) return 'Starts when a task arrives';
    const names = sources.map(a => a.name.trim() || 'Unnamed');
    if (agent.policy === 'minimum') {
      const required = names.filter((_, i) => agent.rules[i].required);
      return `Wait for at least ${agent.minimum ?? '…'} of ${sources.length} rules` + (required.length ? `, including ${required.join(' and ')}` : '');
    }
    const conditions = agent.rules.map(({ event, count, match }, i) => {
      const result = {
        success: count === 1 ? 'success' : 'successes', failure: count === 1 ? 'failure' : 'failures',
        finished: count === 1 ? 'completed run' : 'completed runs', contains: count === 1 ? 'result' : 'results',
      }[event];
      return `${count ?? '…'} ${result} from ${names[i]}` + (event === 'contains' ? ` containing “${match}”` : '');
    });
    return 'Wait for ' + conditions.join(agent.policy === 'any' ? ' or ' : ' and ');
  }
  const ruleText = $derived(summary() + (sources.length ? (agent.scope === 'task' ? ' for the same task' : ' across tasks') : ''));

  async function invalid(field: string, message: string, id = selected, rules = false) {
    selected = id;
    expanded = rules;
    await tick();
    const input = form.elements.namedItem(field);
    if (input instanceof HTMLInputElement || input instanceof HTMLTextAreaElement) {
      input.setCustomValidity(message);
      input.reportValidity();
      input.setCustomValidity('');
    }
  }
  async function save() {
    if (saving) return;
    error = '';
    const result = $state.snapshot(draft);
    result.name = result.name.trim();
    if (!result.name) return invalid('flowName', 'Enter a flow name.');
    for (const node of result.stages.flat()) {
      node.name = node.name.trim();
      if (!node.name) return invalid('agentName', 'Enter an agent name.', node.id);
      for (const [field] of fields) {
        if (!node[field].trim()) return invalid(field, 'Required for every agent.', node.id);
      }
      for (const [i, rule] of node.rules.entries()) {
        if (!Number.isSafeInteger(rule.count) || rule.count < 1) {
          return invalid(`count-${i}`, 'Enter a positive whole number.', node.id, true);
        }
        if (node.scope === 'task' && rule.count > 1 && result.stages.flat().find(source => source.id === rule.agentId)?.scope === 'task') {
          return invalid(`count-${i}`, 'Choose Across tasks to collect more than one result from this agent.', node.id, true);
        }
        if (rule.event === 'contains' && !rule.match.trim()) return invalid(`match-${i}`, 'Enter the text to find.', node.id, true);
        if (rule.event !== 'contains') rule.match = '';
        if (node.policy !== 'minimum') rule.required = false;
      }
      if (node.policy !== 'minimum') node.minimum = 1;
      if (!Number.isInteger(node.minimum) || node.minimum < 1 || node.minimum > (node.rules.length || 1)) {
        return invalid('minimum', `Enter a whole number from 1 to ${node.rules.length}.`, node.id, true);
      }
    }
    saving = true;
    try { await onSave(result); }
    catch (failure) { error = String(failure); }
    finally { saving = false; }
  }
</script>

<form class="flow-editor" bind:this={form} novalidate onsubmit={event => { event.preventDefault(); void save(); }}>
  <header class="row">
    <input class="title" name="flowName" aria-label="Flow name" placeholder="Flow name" bind:value={draft.name} required disabled={saving} />
    <span class="context">/ {draft.id ? 'Edit flow' : 'New flow'}</span>
    <Button variant="ghost" onclick={onCancel} disabled={saving}>Cancel</Button>
    <Button type="submit" variant="primary" loading={saving}>Save flow</Button>
  </header>
  {#if error}<p role="alert">{error}</p>{/if}
  <div inert={saving}>
    <FlowGraph flow={draft} {selected} onSelect={select} onInsert={insert} />
    {#key selected}
      <section class="editor" aria-label="Agent settings">
        <div class="row">
          <h2>Agent</h2>
          <Button variant="ghost" onclick={() => insert()}><Icon name="parallel" />Add parallel agent</Button>
          {#if draft.stages.length > 1 || draft.stages[0].length > 1}
            <button type="button" class="trash" aria-label="Remove agent" title="Remove agent" onclick={remove}><Icon name="trash" /></button>
          {/if}
        </div>
        <div class="field">
          <label for="flow-agent-name">Name</label>
          <div class="row">
            <button type="button" class="control picker" aria-label="Choose icon and color" title="Choose icon and color"
              onclick={() => { icon = agent.icon; color = agent.color; choosing = true; }}>
              <AgentIcon icon={agent.icon} color={agent.color} size="lg" /><Icon name="chevronDown" size="xs" />
            </button>
            <input id="flow-agent-name" name="agentName" bind:this={nameInput} bind:value={agent.name} maxlength="42" required />
          </div>
        </div>
        <div class="row mode">
          <span class="caption">Mode</span>
          <PacePicker label="Agent mode" options={modes} bind:value={agent.mode} />
          <span class="secondary">{agent.mode === 'slop' ? 'This agent can make changes, subject to your permissions.' : 'This agent has read-only access.'}</span>
        </div>
        {#each fields as [field, label]}
          <label class="field">{label}
            <textarea name={field} rows={field === 'instructions' ? 3 : 2} required bind:value={agent[field]}
              placeholder={field === 'instructions' ? 'What should this agent do for each task?' : undefined}></textarea>
          </label>
        {/each}
        <div role="group" aria-label="Notify me">
          <div class="caption">Notify me</div>
          <div class="checks">
            <Choice label="Running" bind:checked={agent.notify} />
            <Choice label="Success" bind:checked={agent.notifySuccess} />
            <Choice label="Failure" bind:checked={agent.notifyFailure} />
          </div>
        </div>
        <Disclosure title="Start rules" class="start-rules" bind:open={expanded}>
          {#snippet indicators()}
            {#if !expanded}<span class="preview" title={ruleText}>{ruleText}</span>{/if}
          {/snippet}
          {#if sources.length}
            <div class="row">
              <h3>When to start {agent.name.trim() || 'this agent'}</h3>
              <Button variant="ghost" onclick={reset}>Reset rules</Button>
            </div>
            <div class="rules">
              <span class="secondary">Agent</span><span class="secondary">Expected result</span><span class="secondary">Count</span>
              {#each agent.rules as rule, i (rule.agentId)}
                {@const source = sources[i]}
                {@const name = source.name.trim() || 'Unnamed'}
                <div class="row" title={name}><AgentIcon icon={source.icon} color={source.color} /><span class="source">{name}</span></div>
                <Select label="Outcome from {name}" options={outcomes} bind:value={rule.event} />
                <input name="count-{i}" type="number" min="1" required aria-label="Results from {name}" bind:value={rule.count} />
                {#if rule.event === 'contains'}
                  <input class="match" name="match-{i}" required aria-label="Expected output from {name}" placeholder="Text to find in {name} output" bind:value={rule.match} />
                {/if}
              {/each}
            </div>
            {#if sources.length > 1}
              <div class="row policy"><strong>Rules needed to start</strong><PacePicker label="Rules needed to start" options={policies} bind:value={agent.policy} /></div>
            {/if}
            {#if agent.policy === 'minimum'}
              <label class="row minimum">At least <input name="minimum" type="number" min="1" max={sources.length} required aria-label="Minimum rules" bind:value={agent.minimum} /> of {sources.length} rules</label>
              <div class="checks" role="group" aria-label="Always require">
                <span class="caption">Always require</span>
                {#each agent.rules as rule, i (rule.agentId)}<Choice label={sources[i].name.trim() || 'Unnamed'} bind:checked={rule.required} />{/each}
              </div>
            {/if}
            <div class="row scope"><strong>Count results from</strong><Select label="Count results from" options={scopes} bind:value={agent.scope} /></div>
            <p aria-live="polite">{ruleText}.</p>
            {#if agent.scope === 'task' && agent.rules.some(rule => rule.count > 1)}
              <p class="secondary">Choose Across tasks to combine results from different tasks.</p>
            {/if}
            <p class="secondary">This agent takes the oldest matching results first and uses each one only once.</p>
          {:else}
            <p>Each new task starts this agent.</p>
          {/if}
        </Disclosure>
        {#if draft.id}<p class="secondary">Notifications apply immediately after saving. Other changes apply to new tasks only.</p>{/if}
      </section>
    {/key}
  </div>
</form>

{#if choosing}
  <FeatureDialog title="Agent icon" onclose={() => choosing = false}>
    <div class="icons">
      {#each agentIcons as key}
        <button type="button" class="control ghost" aria-label={key} title={key} aria-pressed={icon === key} onclick={() => icon = key}>
          <AgentIcon icon={key} {color} size="lg" />
        </button>
      {/each}
    </div>
    <div class="row swatches">
      {#each Object.entries(agentColors) as [key, tint]}
        <button type="button" class="control ghost" title={key} aria-label={key} aria-pressed={color === key} onclick={() => color = key}>
          <span style:background={tint}></span>
        </button>
      {/each}
    </div>
    {#snippet actions()}
      <Button variant="primary" onclick={() => { agent.icon = icon; agent.color = color; choosing = false; }}>Apply</Button>
    {/snippet}
  </FeatureDialog>
{/if}

<style>
  .flow-editor { max-width: 970px; margin-inline: auto; padding: 0 var(--space-7) var(--space-8); }
  .row, .checks { display: flex; align-items: center; gap: var(--space-3); min-width: 0; }
  .checks { flex-wrap: wrap; column-gap: var(--space-7); }
  header { padding-block: var(--space-5); }
  .flow-editor .title, #flow-agent-name { min-width: 0; flex: 1; padding-block: var(--space-3); font-size: var(--text-subsection); font-weight: var(--font-weight-medium); }
  .flow-editor .title { flex: 0 1 16rem; font-size: var(--text-section); background: transparent; }
  .context { margin-right: auto; font-size: var(--text-control); color: var(--color-text-secondary); }
  .editor { max-width: 748px; margin: var(--space-7) auto; display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-5); }
  .row :global(.control) { flex-shrink: 0; }
  .row :is(h2,h3) { margin-right: auto; overflow-wrap: anywhere; }
  .trash { flex: none; display: grid; place-items: center; border: 0; border-radius: var(--radius-sm); color: var(--color-slop);
    background: color-mix(in srgb, currentColor 14%, transparent); width: var(--control-height); height: var(--control-height); }
  .trash:hover { background: color-mix(in srgb, currentColor 22%, transparent); }
  .field, .caption { color: var(--color-text-secondary); font-size: var(--text-control); }
  .mode { flex-wrap: wrap; }
  .field { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-2); }
  .field .picker { padding: var(--space-2); gap: var(--space-2); align-self: stretch; }
  .field textarea { resize: vertical; padding: var(--space-3) var(--space-4); background: var(--color-surface); font-size: var(--text-body); line-height: var(--leading-body); }
  .editor :global(.start-rules) { border-top: 1px solid var(--border-default); }
  .editor :global(.ds-disclosure-toggle) { min-height: var(--touch-target); padding-inline: 0; color: var(--color-text-primary); font-size: var(--text-body); }
  .editor :global(.disclosure-title) { flex-shrink: 0; }
  .editor :global(.ds-disclosure-body) { border-top: 1px solid var(--border-default); padding: var(--space-4) var(--space-2); overflow-wrap: anywhere; }
  .preview, .source { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .preview { margin-left: auto; color: var(--color-text-muted); font-size: var(--text-control); }
  .rules { display: grid; grid-template-columns: minmax(0, 1fr) minmax(150px, 1fr) 76px; gap: var(--space-3) var(--space-4); align-items: center; }
  .rules input { min-width: 0; width: 100%; }
  .match { grid-column: 2 / -1; }
  .scope, .policy { flex-wrap: wrap; justify-content: space-between; padding-block: var(--space-3); border-top: 1px solid var(--border-default); font-size: var(--text-control); }
  .scope :global(.ds-select) { min-width: 10rem; }
  .minimum input { width: 5rem; }
  .checks :global(.ds-choice) { overflow-wrap: anywhere; }
  .icons { display: grid; grid-template-columns: repeat(8, minmax(0, 1fr)); gap: var(--space-2); }
  .icons button, .swatches button { padding: var(--space-2); }
  .icons button { min-height: var(--control-height-large); }
  .swatches button { width: var(--control-height); }
  .swatches span { width: var(--icon-md); height: var(--icon-md); border-radius: var(--radius-full); }
  .icons button[aria-pressed=true], .swatches button[aria-pressed=true] { background: var(--color-selected); }
  [role=alert] { color: var(--color-error); overflow-wrap: anywhere; }
  @container workspace (max-width: 680px) {
    .flow-editor { padding-inline: var(--space-4); }
    .flow-editor .title { flex: 1; font-size: var(--text-body); }
    .context { display: none; }
    .row { gap: var(--space-2); }
    .rules { grid-template-columns: minmax(0, 1fr) 144px 54px; column-gap: var(--space-2); }
    .rules input[type=number] { padding-inline: var(--space-2); }
    .match { grid-column: 1 / -1; }
    .policy :global(.pace-choice) { padding-inline: var(--space-3); }
    .icons { grid-template-columns: repeat(6, minmax(0, 1fr)); }
    .checks { column-gap: var(--space-4); }
    .field textarea[name=instructions] { min-height: 8rem; }
  }
</style>
