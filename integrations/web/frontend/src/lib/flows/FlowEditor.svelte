<script lang="ts">
  import { tick, untrack } from 'svelte';
  import Button from '../Button.svelte';
  import FeatureDialog from '../FeatureDialog.svelte';
  import MemoryPicker, { book, memoryChoice } from '../MemoryPicker.svelte';
  import ModelsDialog from '../ModelsDialog.svelte';
  import ReasoningPicker from '../ReasoningPicker.svelte';
  import type { DaemonConnection } from '../daemon';
  import type { MemoryMode } from '../protocol';
  import Choice from '../ui/Choice.svelte';
  import Icon from '../ui/Icon.svelte';
  import IconMenu from '../ui/IconMenu.svelte';
  import PacePicker from '../ui/PacePicker.svelte';
  import AgentIcon, { agentColors, agentIcons } from './AgentIcon.svelte';
  import FlowGraph from './FlowGraph.svelte';
  import TriggerTree from './TriggerTree.svelte';
  import { canInheritModel, conditionName, disconnect, hasTimer, newCondition, newCrewmateCheck, newHumanValidation, newNode, newSwitch,
    outputLabel, removeCondition, replacePolicy, toggleConnection, withInput } from './graph';
  import { isAgent, nodeMemoryMode, type Agent, type Flow, type FlowRun } from './types';

  let { flow, menu, ready, runs, agentId, connection, modelSelection, defaultMemoryMode, triggers, timers, humanValidation, crewmateCheckSupport, switchSupport, onSave, onCancel }: {
    crewmateCheckSupport: boolean;
    menu: import('svelte').Snippet; ready: boolean;
    connection: DaemonConnection; modelSelection: boolean; humanValidation: boolean; switchSupport: boolean;
    defaultMemoryMode?: MemoryMode;
    flow: Flow | null; runs: FlowRun[]; agentId?: string; triggers: boolean; timers: boolean;
    onSave: (flow: Flow) => Promise<boolean>; onCancel: () => void;
  } = $props();
  const fields = [
    ['instructions', 'Instructions'], ['criterion', 'What counts as success?'],
    ['onSuccess', 'Output on success'], ['onFailure', 'Output on failure'],
  ] as const;
  const modes = [{ value: 'slop', label: 'Slop' }, { value: 'sane', label: 'Sane' }];

  function draftNodes(flow: Flow | null) {
    if (!flow) return [newNode(true), newNode()];
    const nodes = withInput($state.snapshot(flow.stages).flat());
    // Capture legacy preferences once, before either channel can be edited.
    for (const node of nodes) {
      if (!isAgent(node)) continue;
      node.notifyRunning ??= false;
      node.notifySuccess ??= false;
      node.notifyFailure ??= false;
      node.notify ??= false;
      node.inboxRunning ??= false;
      node.inboxSuccess ??= node.notifySuccess;
      node.inboxFailure ??= node.notifyFailure;
    }
    return nodes;
  }

  // Keep the draft independent of live run and notification updates until the save is acknowledged.
  const draft = $state<Flow>(untrack(() => ({
    id: flow?.id ?? '', name: flow?.name ?? '', graph: true,
    switchSupport: flow?.stages.flat().some(node => node.switchNode) || undefined,
    crewmateCheckSupport: flow?.stages.flat().some(node => node.crewmateCheck) || undefined,
    stages: [draftNodes(flow)],
  })));
  const agents = $derived(draft.stages[0]);
  const byId = $derived(new Map(agents.map(node => [node.id, node])));
  let selected = $state(untrack(() => agentId && byId.has(agentId) ? agentId : (agents.find(node => !node.input) ?? agents[0]).id));
  const agent = $derived(byId.get(selected)!);
  const selection = $derived(agent.selection);
  const canInherit = $derived(canInheritModel(agent, byId));
  const verdicts = $derived(agent.rules.filter(rule => rule.event !== 'input'));
  let form: HTMLFormElement;
  let nameInput = $state<HTMLInputElement>();
  let settings = $state(false), saving = $state(false), error = $state('');
  let choosing = $state(false), icon = $state(''), color = $state('');
  let models = $state(false);
  let memoryAgent = $state<Agent>();

  function chooseModel(provider: string, model: string, contextLimit?: number) {
    const reasoning = provider === selection?.provider && model === selection.model ? selection.reasoning : undefined;
    agent.selection = { provider, model, contextLimit, reasoning };
  }

  function edit(id: string) {
    selected = id;
    settings = true;
  }
  async function insert(node: Agent) {
    agents.push(node);
    if (node.switchNode) draft.switchSupport = true;
    if (node.crewmateCheck) draft.crewmateCheckSupport = true;
    edit(node.id);
    await tick();
    nameInput?.select();
  }
  function remove() {
    const index = agents.indexOf(agent);
    agents.splice(index, 1);
    for (const node of agents) disconnect(node, selected);
    selected = agents[Math.min(index, agents.length - 1)].id;
    settings = false;
  }
  async function invalid(field: string, message: string, id = selected) {
    selected = id;
    settings = field !== 'flowName';
    await tick();
    const input = form.elements.namedItem(field);
    if (input instanceof HTMLInputElement || input instanceof HTMLTextAreaElement) {
      input.setCustomValidity(message);
      input.reportValidity();
      input.setCustomValidity('');
    }
  }
  async function save() {
    if (saving || !ready) return;
    if (settings) { settings = false; return; }
    error = '';
    const result = $state.snapshot(draft);
    if (defaultMemoryMode) result.memorySupport = true;
    else if (result.stages[0].some(node => node.memoryMode)) {
      error = 'This daemon does not support agent memory. Reconnect to a compatible daemon before saving.';
      return;
    }
    if (result.switchSupport && !switchSupport) {
      error = 'This daemon does not support Switch nodes. Reconnect to a compatible daemon before saving.';
      return;
    }
    if (result.crewmateCheckSupport && !crewmateCheckSupport) {
      error = 'This daemon does not support Crewmate Check. Reconnect to a compatible daemon before saving.';
      return;
    }
    if (!humanValidation && result.stages[0].some(node => node.humanValidation)) {
      error = 'This daemon does not support human validation. Reconnect to a compatible daemon before saving.';
      return;
    }
    if (!modelSelection && result.stages[0].some(node => node.selection)) {
      error = 'This daemon does not support agent model selection. Reconnect to a compatible daemon before saving.';
      return;
    }
    if (!triggers && result.stages[0].some(node => node.trigger)) {
      error = 'This daemon does not support flow triggers. Reconnect to a compatible daemon before saving.';
      return;
    }
    if (!timers && result.stages[0].some(node => node.trigger && hasTimer(node.trigger))) {
      error = 'This daemon does not support flow timers. Reconnect to a compatible daemon before saving.';
      return;
    }
    result.name = result.name.trim();
    if (!result.name) return invalid('flowName', 'Enter a flow name.');
    for (const node of result.stages[0]) {
      node.scope = 'flow'; // Older daemons may have supplied a task-scoped node.
      node.name = node.name.trim();
      if (!node.name) return invalid('agentName', 'Enter a node name.', node.id);
      if (node.input) continue;
      if (node.switchNode) {
        if (!node.conditions?.length || node.conditions.length > 4) {
          error = 'A Switch needs 1 to 4 conditions.';
          return;
        }
        for (const [i, row] of node.conditions.entries()) {
          row.name = row.name.trim();
          row.criterion = row.criterion.trim();
          if (!row.name) return invalid(`conditionName${i}`, 'Enter a condition name.', node.id);
          if (!row.criterion) return invalid(`criterion${i}`, 'Describe when this condition is satisfied.', node.id);
        }
        continue;
      }
      if (node.humanValidation || node.crewmateCheck) {
        if (node.humanValidation) node.humanValidationEnabled ??= true;
        if (node.crewmateCheck && !node.instructions.trim()) return invalid('instructions', 'Enter review instructions.', node.id);
        if (!node.rules.length) {
          selected = node.id;
          error = `Connect an agent’s Success or Failure output to ${node.name}.`;
          return;
        }
        continue;
      }
      for (const [field] of fields) {
        if (!node[field].trim()) return invalid(field, 'Required for every agent.', node.id);
      }
    }
    if (!agents.some(node => node.rules.some(rule => rule.event === 'input'))) {
      error = agents.some(node => node.switchNode) ? 'Connect an input node to an agent or Switch.' : 'Connect an input node to an agent.';
      return;
    }
    if (modelSelection) {
      const missing = agents.find(node => !node.input && !node.humanValidation && !node.crewmateCheck && !node.selection && !canInheritModel(node, byId));
      if (missing) {
        edit(missing.id);
        await tick();
        form.querySelector<HTMLButtonElement>('.model-choice')?.focus();
        return;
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
    {@render menu()}
    <input class="title" name="flowName" aria-label="Flow name" placeholder="Flow name" bind:value={draft.name} required disabled={saving} />
    <span class="context">/ {draft.id ? 'Edit flow' : 'New flow'}</span>
    <IconMenu class="add-node" label="Add node" title="Add node" disabled={saving} items={[
      { label: 'Input', onselect: () => insert(newNode(true)) },
      { label: 'Agent', onselect: () => insert(newNode()) },
      ...(flow?.crewmateId && crewmateCheckSupport ? [{ label: 'Crewmate Check', onselect: () => insert(newCrewmateCheck()) }] : []),
      ...(!flow?.crewmateId && humanValidation ? [{ label: 'Human validation', onselect: () => insert(newHumanValidation()) }] : []),
      ...(switchSupport ? [{ label: 'Switch', onselect: () => insert(newSwitch()) }] : []),
    ]}>
      <Icon name="plus" /><span class="add-label">Add node</span>
    </IconMenu>
    <Button variant="ghost" onclick={onCancel} disabled={saving}>Cancel</Button>
    <Button type="submit" variant="primary" disabled={!ready} loading={saving}>Save flow</Button>
  </header>
  {#if error}<p role="alert">{error}</p>{/if}
  <div inert={saving}>
    <FlowGraph flow={draft} {selected} {runs} onSelect={edit} {defaultMemoryMode} onMemory={node => memoryAgent = node}
      onConnect={(port, id) => { toggleConnection(byId.get(id)!, port, triggers); selected = id; error = ''; }} />
    {#if settings}
      {#snippet checkTitle()}<span class="row check-title"><AgentIcon icon="compass" color="cyan" />Crewmate Check</span>{/snippet}
      <FeatureDialog title="Node settings" titleDetail={agent.crewmateCheck ? checkTitle : undefined} wide showClose={false} onclose={() => settings = false}>
      <section class="editor" aria-label="Node settings">
        {#if agent.humanValidation}
          <div>
            <Choice label="Enable" checked={agent.humanValidationEnabled !== false} onchange={checked => agent.humanValidationEnabled = checked} />
            <p class="secondary">When disabled, this node succeeds immediately without human validation or notification.</p>
          </div>
        {/if}
        <div class="field">
          <label for="flow-agent-name">Name</label>
          <div class="row">
            {#if !agent.switchNode && !agent.crewmateCheck}
              <button type="button" class="control picker" aria-label="Choose icon and color" title="Choose icon and color"
                onclick={() => { icon = agent.icon; color = agent.color; choosing = true; }}>
                <AgentIcon icon={agent.icon} color={agent.color} size="lg" /><Icon name="chevronDown" size="xs" />
              </button>
            {/if}
            <input id="flow-agent-name" name="agentName" bind:this={nameInput} bind:value={agent.name} maxlength="42" required />
          </div>
        </div>
        {#if agent.humanValidation || agent.crewmateCheck}
          <section class="conditions" aria-label="When to trigger">
            <span class="caption">When to trigger</span>
            {#each verdicts as rule}
              {@const source = byId.get(rule.agentId)!}
              <div class="row upstream">
                <AgentIcon icon={source.icon} color={source.color} />
                <span>{source.name.trim() || 'Unnamed'} / <span data-verdict={rule.event}>{outputLabel(rule.event)}</span></span>
              </div>
            {:else}
              {#if agent.humanValidation}<p class="secondary">Connect an agent’s Success or Failure output to this node.</p>{/if}
            {/each}
            {#if agent.humanValidation && agent.humanValidationEnabled !== false}
              <p class="secondary">Each matching result creates a separate job for you to approve or reject.</p>
            {/if}
          </section>
          {#if agent.crewmateCheck}
            <label class="field">Review instructions<textarea name="instructions" rows="2" required bind:value={agent.instructions}></textarea></label>
          {:else}
            <div class="field">
              <Choice label="Push notifications" checked={!!agent.notifyArrival} onchange={checked => agent.notifyArrival = checked} />
              <p class="secondary">When a decision is needed, it appears in Inbox even if push is off.</p>
            </div>
          {/if}
        {:else if !agent.input}
          {#if !agent.switchNode}
            <div class="row mode">
              <span class="caption">Mode</span>
              <PacePicker label="Agent mode" options={modes} bind:value={agent.mode} />
              <span class="secondary">{agent.mode === 'slop' ? 'This agent can make changes, subject to your permissions.' : 'This agent has read-only access.'}</span>
            </div>
          {/if}
          {@const memory = nodeMemoryMode(agent, defaultMemoryMode)}
          {#if modelSelection || memory}
            <div class="model-settings" role="group" aria-label={memory ? 'Agent settings' : 'Model and thinking'}>
              {#if modelSelection}
                <div class="field">
                  <span class="caption" id="flow-model-label">{canInherit ? 'Model' : 'Model required'}</span>
                  <div class="row">
                    <Button class="model-choice" aria-haspopup="dialog" aria-label="Select model" aria-describedby="flow-model-label" onclick={() => models = true}>
                      <span title={selection?.model}>{selection?.model ?? (canInherit ? 'Same as input node' : 'Select model')}</span><Icon name="chevronDown" size="xs" />
                    </Button>
                    {#if selection && canInherit}<Button variant="ghost" title="Same as input node" onclick={() => delete agent.selection}>Reset</Button>{/if}
                  </div>
                  {#if selection}<span class="secondary">{selection.provider}{#if !agent.switchNode} · {selection.contextLimit ? `${selection.contextLimit.toLocaleString('en-US')} tokens` : 'Default context'}{/if}</span>{/if}
                </div>
              {/if}
              {#if modelSelection && selection}
                {#key JSON.stringify([selection.provider, selection.model])}
                  <div class="thinking">
                    <ReasoningPicker {connection} info={selection} ready ondraft={reasoning => selection!.reasoning = reasoning} />
                  </div>
                {/key}
              {/if}
              {#if memory}
                {@const label = memoryChoice(memory).label}
                <div class="field">
                  <span class="caption">Memory</span>
                  <button type="button" class="control memory-choice" aria-haspopup="dialog" aria-label="Memory: {label}"
                    onclick={() => memoryAgent = agent}>
                    {@render book(memory)}{label}<Icon name="chevronDown" size="xs" />
                  </button>
                  <span class="secondary">For new jobs only</span>
                </div>
              {/if}
            </div>
          {/if}
          {#if agent.switchNode}
            {@const conditions = agent.conditions!}
            <section class="conditions" aria-label="Conditions">
              <div class="row counter">
                <span class="caption">Conditions</span>
                <button type="button" class="icon-control" aria-label="Decrease conditions" disabled={conditions.length <= 1}
                  onclick={() => removeCondition(agents, agent, conditions.at(-1)!.id)}>−</button>
                <output aria-label="Conditions">{conditions.length}/4</output>
                <button type="button" class="icon-control" aria-label="Increase conditions" disabled={conditions.length >= 4}
                  onclick={() => conditions.push(newCondition())}><Icon name="plus" /></button>
              </div>
              {#each conditions as row, i (row.id)}
                <div class="switch-condition" role="group" aria-label="Condition {i + 1}">
                  <label class="field">Name<input name="conditionName{i}" bind:value={row.name} required /></label>
                  {#if conditions.length > 1}
                    <button type="button" class="trash" aria-label="Remove condition {i + 1}" title="Remove condition"
                      onclick={() => removeCondition(agents, agent, row.id)}><Icon name="trash" /></button>
                  {/if}
                  <label class="field">Satisfied when<textarea name="criterion{i}" bind:value={row.criterion} rows="2" required></textarea></label>
                </div>
              {/each}
            </section>
          {/if}
        {/if}
        {#if isAgent(agent)}
          {#each fields as [field, label]}
            <label class="field">{label}
              <textarea name={field} rows={field === 'instructions' ? 3 : 2} required bind:value={agent[field]}
                placeholder={field === 'instructions' ? 'What should this agent do for each task?' : undefined}></textarea>
            </label>
          {/each}
          <div role="group" aria-labelledby="flow-push">
            <h3 class="type-subsection" id="flow-push">Push notifications</h3>
            <div class="checks">
              <Choice label="Running" bind:checked={agent.notifyRunning} />
              <Choice label="Success" verdict="success" bind:checked={agent.notifySuccess} />
              <Choice label="Failure" verdict="failure" bind:checked={agent.notifyFailure} />
            </div>
          </div>
          <div role="group" aria-labelledby="flow-inbox">
            <h3 class="type-subsection" id="flow-inbox">Receive in Inbox</h3>
            <div class="checks">
              <Choice label="Running" bind:checked={agent.inboxRunning} />
              <Choice label="Success" verdict="success" bind:checked={agent.inboxSuccess} />
              <Choice label="Failure" verdict="failure" bind:checked={agent.inboxFailure} />
            </div>
          </div>
          <div class="activity-setting">
            <Choice label="Show activity while running" bind:checked={agent.notify} />
          </div>
          {#if triggers}
            <section class="conditions" aria-label="When to trigger">
              <span class="caption">When to trigger</span>
              {#if !verdicts.length}
                <p class="secondary">Connect an output from another node to add a condition.</p>
              {/if}
              {#if agent.trigger}
                <TriggerTree bind:group={agent.trigger} agents={byId} rules={verdicts} timers={timers && !!verdicts.length} />
              {:else if verdicts.length}
                {#each verdicts.filter(rule => rule.event === 'condition') as rule}
                  {@const source = byId.get(rule.agentId)}
                  <div class="upstream">{source?.name} / {conditionName(source, rule.conditionId)}</div>
                {/each}
                <p class="secondary">Existing policy: {agent.policy}{agent.policy === 'minimum' ? ` ${agent.minimum}` : ''}.
                  Replacing it starts with OR and keeps result counts. Each launch sends all pending results and resets the counters.
                  {#if verdicts.some(rule => rule.required)}Required sources will become optional.{/if}
                  {#if verdicts.some(rule => rule.event === 'contains')}Text filters will be removed and either verdict will count.{/if}
                </p>
                <Button onclick={() => replacePolicy(agent)}>Replace policy</Button>
              {/if}
            </section>
          {/if}
        {/if}
      </section>
      {#snippet actions()}
        {#if agents.length > 1}
          <button type="button" class="trash" aria-label="Remove node" title="Remove node" onclick={remove}><Icon name="trash" /></button>
        {/if}
        <Button variant="primary" onclick={() => settings = false}>Done</Button>
      {/snippet}
      </FeatureDialog>
    {/if}
  </div>
</form>

{#if memoryAgent && defaultMemoryMode}
  {@const target = memoryAgent}
  <MemoryPicker mode={target.memoryMode ?? defaultMemoryMode} subtitle="New jobs for {target.name.trim() || 'Unnamed'}"
    onselect={mode => { target.memoryMode = mode; }} onclose={() => memoryAgent = undefined} />
{/if}

{#if models && modelSelection}
  <ModelsDialog {connection} info={{ ...selection, context_limit: selection?.contextLimit }} modelOnly={agent.switchNode} ondraft={chooseModel} onclose={() => models = false} />
{/if}

{#if choosing}
  <FeatureDialog title="Node icon" onclose={() => choosing = false}>
    <div class="icons">
      {#each agentIcons as key}
        <button type="button" class="control ghost" aria-label={key} title={key} aria-pressed={icon === key} onclick={() => icon = key}>
          <AgentIcon icon={key} {color} size="lg" />
        </button>
      {/each}
    </div>
    <div class="row swatches">
      {#each Object.entries(agentColors) as [key, tint]}
        <button type="button" class="control ghost" aria-label={key} title={key} aria-pressed={color === key} onclick={() => color = key}>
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
  .check-title { font-size: var(--text-body); font-weight: var(--font-weight-medium); }
  .checks { flex-wrap: wrap; column-gap: var(--space-7); margin-top: var(--space-3); }
  .activity-setting { border-top: var(--border-width) solid var(--border-subtle); padding-top: var(--space-5); }
  header { padding-block: var(--space-5); }
  header :global(.add-node) { width: auto; padding-inline: var(--control-padding-x); white-space: nowrap; background: var(--color-button); }
  .flow-editor .title, #flow-agent-name { min-width: 0; flex: 1; padding-block: var(--space-3); font-size: var(--text-subsection); font-weight: var(--font-weight-medium); }
  .flow-editor input.title { flex: 0 1 16rem; font-size: var(--text-body); background: var(--color-surface); }
  .context { margin-right: auto; font-size: var(--text-control); color: var(--color-text-secondary); }
  .editor { min-width: 0; display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-5); }
  .row :global(.control) { flex-shrink: 0; }
  .trash { flex: none; display: grid; place-items: center; border: 0; border-radius: var(--radius-sm); color: var(--color-slop);
    background: color-mix(in srgb, currentColor 14%, transparent); width: var(--control-height); height: var(--control-height); }
  .trash:hover { background: color-mix(in srgb, currentColor 22%, transparent); }
  .field, .caption { color: var(--color-text-secondary); font-size: var(--text-control); }
  .mode { flex-wrap: wrap; }
  .model-settings { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 13rem), 1fr)); gap: var(--space-4); align-items: start; }
  .memory-choice :global(.ds-icon) { margin-left: auto; }
  .model-settings :global(.model-choice) { min-width: 0; flex-shrink: 1; }
  .model-settings :global(.model-choice span) { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .model-settings .secondary { overflow-wrap: anywhere; }
  .thinking { font-size: var(--text-description); }
  .thinking :global(label) { display: flex; font-size: inherit; }
  .conditions { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-3); }
  .conditions :global(.control) { justify-self: start; }
  .counter .caption { margin-right: auto; }
  .counter button { font-size: var(--text-section); }
  .switch-condition { display: grid; align-items: end; grid-template-columns: minmax(0, 1fr) auto; gap: var(--space-3); }
  .switch-condition label:last-child { grid-column: 1 / -1; }
  .upstream { overflow-wrap: anywhere; }
  .field { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-2); }
  .field .picker { padding: var(--space-2); gap: var(--space-2); align-self: stretch; }
  .field textarea { resize: vertical; padding: var(--space-3) var(--space-4); background: var(--color-surface); font-size: var(--text-body); line-height: var(--leading-body); }
  .editor :global(.ds-choice) { display: flex; overflow-wrap: anywhere; }
  .icons { display: grid; grid-template-columns: repeat(8, minmax(0, 1fr)); gap: var(--space-2); }
  .icons button, .swatches button { padding: var(--space-2); }
  .icons button { min-height: var(--control-height-large); }
  .swatches button { width: var(--control-height); }
  .swatches span { width: var(--icon-md); height: var(--icon-md); border-radius: var(--radius-full); }
  .icons button[aria-pressed=true], .swatches button[aria-pressed=true] { background: var(--color-selected); }
  [role=alert] { color: var(--color-error); background: var(--color-on-accent); overflow-wrap: anywhere; }
  @container workspace (max-width: 680px) {
    .flow-editor { padding-inline: var(--space-4); }
    .flow-editor .title { flex: 1; font-size: var(--text-body); }
    .context, .add-label { display: none; }
    .row { gap: var(--space-2); }
    .icons { grid-template-columns: repeat(6, minmax(0, 1fr)); }
    .checks { column-gap: var(--space-4); }
    .field textarea[name=instructions] { min-height: 8rem; }
  }
</style>
