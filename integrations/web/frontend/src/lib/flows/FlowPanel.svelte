<script lang="ts">
  import Button from '../Button.svelte';
  import FeatureDialog from '../FeatureDialog.svelte';
  import Notice from '../Notice.svelte';
  import type { DaemonConnection } from '../daemon';
  import Disclosure from '../ui/Disclosure.svelte';
  import Icon from '../ui/Icon.svelte';
  import Tabs from '../ui/Tabs.svelte';
  import AgentIcon from './AgentIcon.svelte';
  import FlowEditor from './FlowEditor.svelte';
  import FlowGraph from './FlowGraph.svelte';
  import TriggerTree from './TriggerTree.svelte';
  import FlowSignals from './FlowSignals.svelte';
  import InboxResult from './InboxResult.svelte';
  import JobOutput from './JobOutput.svelte';
  import { flowVersionLabel, isUnreadResult, jobTabs, runNumberLabel, runStatusLabel, runStatusTone, type Flow, type FlowBatch, type FlowRun, type FlowState } from './types';

  let { state: live, flowId, initialAgentId, inbox, hidden, ready, canDecide, onDecide, connection, modelSelection, triggers, timers, humanValidation, switchSupport, onRequest, onExport, onOpenRun, onSelect, onBack, onMenu, error }: {
    connection: DaemonConnection; modelSelection: boolean; humanValidation: boolean; initialAgentId: string;
    state: FlowState; flowId: string | null; inbox?: { flow: Flow; alerts: FlowRun[] }[];
    hidden: boolean; onBack: () => void;
    ready: boolean; canDecide: (run: FlowRun) => boolean; onDecide: (run: FlowRun, approved: boolean) => void;
    triggers: boolean; timers: boolean; switchSupport: boolean; error: string;
    onRequest: (type: string, fields: Record<string, unknown>) => Promise<boolean>;
    onExport?: (flowId: string) => void;
    onOpenRun: (run: FlowRun) => void; onSelect: (flowId: string | null, agentId?: string) => void; onMenu: () => void;
  } = $props();

  let editing = $state(false), adding = $state(false);
  let agentId = $state(''), request = $state(''), busy = $state(false);
  let jobTab = $state('current');
  let selecting = $state(false), deleting = $state(false);
  let marked = $state<string[]>([]);
  let selectionError = $state('');
  let confirming = $state.raw<FlowBatch>();
  const flow = $derived(live.flows.find(item => item.id === flowId));
  const agents = $derived(new Map(flow?.stages.flat().filter(node => !node.input).map(agent => [agent.id, agent])));
  const selected = $derived(agents.get(agentId));
  const selectedAgentId = $derived(selected?.id);
  const tasks = $derived(live.tasks.filter(task => task.flowId === flowId).reverse());
  const runs = $derived(live.runs.filter(run => run.flowId === flowId).reverse());
  const notifyRunning = $derived(runs.some(run => run.status === 'running' && agents.get(run.agentId)?.notify));
  const agentRuns = $derived(selected ? runs.filter(run => run.agentId === selected.id)
    .sort((a, b) => Number(b.status === 'running') - Number(a.status === 'running')) : []);
  const tabs = $derived(selected ? jobTabs(selected, agentRuns) : []);
  const activeTab = $derived(tabs.find(tab => tab.id === jobTab));
  const visibleRuns = $derived(activeTab?.runs ?? []);
  const activity = $derived(selected ? agentRuns : tasks);
  const clearable = $derived(inbox?.flatMap(group => group.alerts.filter(canClear)) ?? []);
  const running = $derived(activity.filter(item => item.status === 'running').length);
  const batches = $derived(live.batches?.filter(batch => batch.flowId === flowId) ?? []);
  // Older daemons may still report batches for agents removed from the current graph.
  const selectedBatches = $derived(batches.filter(batch => selected
    ? batch.agentId === selected.id : !agents.has(batch.agentId)));
  const canConfirm = $derived.by(() => {
    const snapshot = confirming;
    return triggers && !!snapshot && selectedBatches.some(batch => batch.canTrigger && batch.agentId === snapshot.agentId &&
      batch.version === snapshot.version && batch.provider === snapshot.provider && batch.taskId === snapshot.taskId &&
      batch.runIds.length === snapshot.runIds.length && batch.runIds.every((id, i) => id === snapshot.runIds[i]));
  });
  // Compatibility queues include these same results. Deduplicate per recipient, not per flow.
  const legacyQueues = $derived.by(() => {
    const shown = new Map<string, Set<string>>();
    for (const { agentId, runIds } of batches) {
      const ids = shown.get(agentId) ?? new Set<string>();
      for (const id of runIds) ids.add(id);
      shown.set(agentId, ids);
    }
    return live.queues.filter(queue => queue.flowId === flowId).map(queue => {
      const ids = shown.get(queue.agentId);
      return ids ? { ...queue, runIds: queue.runIds.filter(id => !ids.has(id)) } : queue;
    }).filter(queue => queue.runIds.length);
  });
  const pendingCounts = $derived.by(() => {
    const counts = new Map<string, number>();
    for (const { agentId, runIds } of [...batches, ...legacyQueues]) counts.set(agentId, (counts.get(agentId) ?? 0) + runIds.length);
    return counts;
  });
  const queues = $derived.by(() => {
    if (!selected) return [];
    const pending = legacyQueues.filter(queue => queue.agentId === selected.id);
    if (!pending.length) return [];
    // Include empty sources for context, keeping the daemon's FIFO order within each source.
    const sources = new Map<string, string[]>(selected.rules.filter(rule => rule.event !== 'input').map(rule => [rule.agentId, []]));
    for (const { sourceId, runIds } of pending) sources.set(sourceId, runIds);
    return [...sources];
  });
  const requests = $derived(new Map(live.tasks.map(task => [task.id, task.request])));
  const byId = $derived(new Map(live.runs.map(run => [run.id, run])));
  // Pending deliveries reference an evaluation. Navigation still opens its original job.
  const pendingById = $derived.by(() => {
    const outputs = new Map<string, FlowRun>();
    for (const run of runs) {
      outputs.set(run.switchActivation || run.id, run);
      for (const { id, status, output, results } of run.switchHistory ?? []) {
        outputs.set(id, { ...run, status, output, results });
      }
    }
    return outputs;
  });
  const chosen = $derived.by(() => {
    if (!marked.length) return [];
    const ids = new Set(marked);
    return visibleRuns.filter(run => run.canDelete && ids.has(run.id));
  });
  const runsByTask = $derived.by(() => {
    const byTask = new Map<string, FlowRun[]>();
    for (const run of runs) {
      const group = byTask.get(run.taskId);
      if (group) group.push(run); else byTask.set(run.taskId, [run]);
    }
    return byTask;
  });

  $effect.pre(() => { flowId; editing = adding = false; agentId = initialAgentId; request = ''; confirming = undefined; });
  $effect.pre(() => { flowId; selectedAgentId; jobTab = 'current'; });
  $effect.pre(() => { if (!activeTab) jobTab = 'current'; });
  $effect.pre(() => { flowId; selectedAgentId; jobTab; editing; cancelSelection(); });
  $effect.pre(() => {
    if (chosen.length !== marked.length) marked = chosen.map(run => run.id);
    if (!chosen.length) deleting = false;
  });

  function selectNode(id: string) { agentId = id; }
  function label(value: string) { return value.charAt(0).toUpperCase() + value.slice(1); }
  function taskLabel(id: string) { return `#${id} ${requests.get(id) ?? ''}`; }
  function runSummary(run: FlowRun) {
    const source = run.humanValidation ? ` · ${run.sourceName} ·` : '';
    return `${runNumberLabel(run)}${run.manual ? ' · Manual ·' : ''}${source} ${requests.get(run.taskId) ?? ''}`;
  }
  function runTitle(run: FlowRun) { return `${run.agentName} · ${runSummary(run)}`; }
  function runLabel(run: FlowRun) { return `${runTitle(run)} · ${runStatusLabel(run)}`; }
  function batchLabel(batch: FlowBatch) {
    return `${batch.taskId ? `Task #${batch.taskId}` : 'Across tasks'} · Version ${batch.version} · ${batch.provider}`;
  }

  async function send(type: string, fields: Record<string, unknown>) {
    if (busy) return false;
    busy = true;
    try { return await onRequest(type, fields); }
    finally { busy = false; }
  }
  function canClear(run: FlowRun) { return !run.awaitingDecision && isUnreadResult(run); }
  async function clearNotifications(alerts: FlowRun[]) {
    // Iterate the inbox snapshot, not results arriving while we clear it.
    for (const run of alerts) {
      const current = byId.get(run.id);
      if (!current || !canClear(current) || current.flowId !== run.flowId || current.sessionId !== run.sessionId ||
        current.status !== run.status || current.output !== run.output) continue;
      if (!await send('flow.read', { runId: run.id, status: run.status })) break;
    }
  }
  function canOpenJob(run: FlowRun) { return !!run.sessionId || (!busy && canClear(run)); }
  function openJob(run: FlowRun) {
    if (run.sessionId) onOpenRun(run);
    else if (canClear(run)) void clearNotifications([run]);
  }
  function cancelSelection() { selecting = deleting = false; marked = []; selectionError = ''; }
  function closeDelete() { deleting = false; }
  async function deleteJobs() {
    // Each reply refreshes the flow. Keep only the remaining jobs on failure.
    selectionError = '';
    for (const { id } of chosen) {
      if (!chosen.some(run => run.id === id)) {
        selectionError = 'The selected jobs changed. Review the remaining selection.';
        return;
      }
      if (!await send('flow.delete', { runId: id })) return;
    }
    cancelSelection();
  }
  async function save(draft: Flow) {
    const saved = await send('flow.save', { flow: draft });
    if (saved && flowId === draft.id) { editing = false; agentId = ''; }
    return saved;
  }
  async function trigger() {
    if (!confirming || !canConfirm) return;
    const { flowId, agentId, runIds } = confirming;
    if (await send('flow.trigger', { flowId, agentId, runIds })) confirming = undefined;
  }
  function closeTask() { adding = false; request = ''; }
  async function submit() {
    const id = flowId;
    if (!request.trim()) return;
    const submitted = await send('flow.submit', { flowId, request: request.trim() });
    if (!submitted || flowId !== id) return;
    closeTask(); agentId = '';
  }
</script>

{#snippet menu()}
  <button class="icon-control menu" type="button" aria-label="Saved sessions" aria-controls="session-sidebar" onclick={onMenu}><Icon name="menu" /></button>
{/snippet}

{#snippet taskRuns(items: FlowRun[])}
  <div class="related" class:empty={!items.length}>
    <span class="secondary relation">Jobs</span>
    {#each items as item (item.id)}
      <Button title={runLabel(item)} aria-label={`Jobs ${runLabel(item)}`}
        disabled={!canOpenJob(item)} onclick={() => openJob(item)}>
        <FlowSignals run={item} />
        <span class="clip">{item.agentName}</span>
        <span class="secondary clip">{runNumberLabel(item)}{item.manual ? ' · Manual' : ''}</span>
        {#if item.humanValidation || item.switchNode || item.status === 'failure' || item.status === 'error'}
          <span class="flow-status" data-status={runStatusTone(item)}>{runStatusLabel(item)}</span>
        {/if}
      </Button>
    {:else}<span class="secondary">–</span>{/each}
  </div>
{/snippet}

{#key flowId}
  <section class="flow-panel" class:inbox={!!inbox} aria-label="Flow" {hidden}>
    {#if !hidden && (error || selectionError) && !adding && !deleting && !confirming}<Notice title={error || selectionError} tone="error" />{/if}
    {#if inbox && !hidden}
      {@const back = flowId === null ? 'Back to chat' : 'Back to flow'}
      <header class="inbox-header">
        <button type="button" class="icon-control" aria-label={back} title={back} disabled={busy || !ready} onclick={onBack}><Icon name="chevronLeft" /></button>
        <h1 class="type-section">Flow Inbox</h1>
        <Button disabled={busy || !ready || !clearable.length} onclick={() => clearNotifications(clearable)}>Clear all</Button>
      </header>
      <div class="activity">
        {#each inbox as { flow: source, alerts } (source.id)}
          <section aria-label={source.name}>
            <div class="activity-heading">
              <h2 class="type-subsection clip" title={source.name}>{source.name}</h2>
            </div>
            {#each alerts as run (`${run.id}:${run.status}`)}
              <InboxResult {run} task={requests.get(run.taskId)} disabled={busy || !ready} canDecide={canDecide(run)}
                onDecide={approved => onDecide(run, approved)} onClear={() => clearNotifications([run])} onOpen={() => onOpenRun(run)} />
            {/each}
          </section>
        {:else}<p class="empty-list" role="status">No notifications.</p>{/each}
      </div>
    {/if}
    {#if flowId === '' || (flow && editing)}
      <div hidden={!!inbox}>
        <FlowEditor flow={flow ?? null} {runs} {agentId} {connection} {modelSelection} {triggers} {timers} {humanValidation} {switchSupport}
          onSave={save} onCancel={() => { if (!flowId) onSelect(null); else editing = false; }} />
      </div>
    {:else if !inbox && flow}
      {@const version = flowVersionLabel(flow.version)}
      <header>
        {@render menu()}
        <h1 class="type-section">
          <span class="clip" title={flow.name}>{flow.name}</span>
          {#if version}<span class="secondary">{version}</span>{/if}
          <FlowSignals running={notifyRunning} />
        </h1>
        {#if onExport}
          <Button disabled={busy || !ready} aria-haspopup="dialog" onclick={() => onExport?.(flow.id)}>Export</Button>
        {/if}
        <Button disabled={busy} onclick={() => editing = true}><Icon name="pencil" size="sm" />Edit flow</Button>
        {#if !selected}
          <Button variant="primary" disabled={busy} aria-haspopup="dialog" onclick={() => adding = true}><Icon name="plus" />Add task</Button>
        {/if}
      </header>
      <div class="activity">
        <FlowGraph {flow} {runs} {pendingCounts} selected={agentId} onInput={selectNode} onSelect={selectNode} />
        <div class="activity-heading" role="group" aria-label="Flow activity">
          <div>
            <h2 class="type-subsection">{selected ? 'Jobs' : 'Tasks'} <span class="sub">{activity.length}</span></h2>
            {#if selecting}<span class="sub" aria-live="polite">{chosen.length} selected</span>{/if}
          </div>
          <span class="sub count" role="status" aria-label={`${running} running`}></span>
          {#if selected}
            {#if selecting}
              <Button variant="ghost" disabled={busy} onclick={cancelSelection}>Cancel</Button>
              <button type="button" class="icon-control trash" aria-label="Delete selected jobs" title="Delete selected jobs"
                aria-haspopup="dialog" disabled={busy || !chosen.length} onclick={() => deleting = true}><Icon name="trash" /></button>
            {:else}
              <Button class="select-jobs" disabled={busy || !visibleRuns.some(run => run.canDelete)} onclick={() => selecting = true}>Select</Button>
            {/if}
          {/if}
        </div>
        {#if selectedBatches.length}
          {#each selectedBatches as batch (`${batch.agentId}:${batch.runIds[0]}`)}
            {@const count = batch.runIds.length}
            <section class="queue batch" aria-label="Pending results for {batch.agentName}">
              <div class="queue-title">
                <strong>Pending results for {batch.agentName}</strong>
                <span class="secondary">{batchLabel(batch)}</span>
              </div>
              <TriggerTree group={batch.trigger} receivedAt={live.receivedAt} />
              {#if batch.hint}<p class="sub" role="status">{batch.hint}</p>{/if}
              <div class="batch-actions">
                <span class="sub">{count} pending · Oldest first</span>
                {#if triggers && batch.canTrigger && count}
                  <Button variant="primary" aria-haspopup="dialog" disabled={busy}
                    onclick={() => confirming = { ...batch, runIds: [...batch.runIds] }}>Trigger now with {count} {count === 1 ? 'result' : 'results'}</Button>
                {/if}
              </div>
              {#each batch.runIds as id (id)}
                {@const run = pendingById.get(id)}
                {#if run}
                  <Disclosure class="pending-job">
                    {#snippet title()}
                      <FlowSignals {run} />
                      <strong>{run.agentName} {runNumberLabel(run)}</strong>{run.manual ? ' · Manual' : ''} · <span class="flow-status" data-status={runStatusTone(run)}>{runStatusLabel(run)}</span> · Output
                    {/snippet}
                    {#snippet actions()}
                      <Button variant="ghost" title={runLabel(run)} aria-label="Open conversation: {runLabel(run)}"
                        disabled={!run.sessionId} onclick={() => onOpenRun(run)}>Conversation</Button>
                    {/snippet}
                    <JobOutput {run} />
                  </Disclosure>
                {/if}
              {/each}
            </section>
          {/each}
        {/if}
        {#if !selected}
          <div class="row tasks heading secondary"><span>Task</span><span>Status</span><span>Jobs</span></div>
          {#each tasks as task (task.id)}
            {@const items = runsByTask.get(task.id) ?? []}
            {@const target = items.find(run => run.status === 'running' && run.sessionId) ?? items.find(run => run.sessionId)}
            <div class="row tasks">
              {#if target}
                <Button variant="ghost" class="task" title={taskLabel(task.id)} onclick={() => onOpenRun(target)}><span class="clip">{taskLabel(task.id)}</span></Button>
              {:else}<span class="task clip" title={task.request}>{taskLabel(task.id)}</span>{/if}
              <span class="sub task-status"><FlowSignals running={task.status === 'running'} /><span class="flow-status" data-status={task.status}>{task.status === 'no runs' ? 'No jobs' : label(task.status)}</span></span>
              {@render taskRuns(items)}
            </div>
          {:else}<p class="empty-list">No tasks yet.</p>{/each}
        {:else}
          {#if queues.length}
            <section class="queue" aria-label="Waiting results">
              <div class="queue-title"><strong>Results waiting for {selected.name}</strong><span class="secondary">Oldest first</span></div>
              {#each queues as [sourceId, ids] (sourceId)}
                {@const source = agents.get(sourceId)}
                <div class="source">
                  <span class="name">
                    {#if source}<AgentIcon icon={source.icon} color={source.color} />{/if}
                    <span class="clip">{source?.name ?? pendingById.get(ids[0])?.agentName ?? sourceId}</span>
                  </span>
                  <span class="sub">{ids.length} waiting</span>
                  <div class="fifo">
                    {#each ids as id (id)}
                      {@const run = pendingById.get(id)}
                      {#if run}
                        <Button variant="ghost" title={runLabel(run)} aria-label={runLabel(run)}
                          disabled={!run.sessionId} onclick={() => onOpenRun(run)}><FlowSignals {run} />{runNumberLabel(run)}</Button>
                      {/if}
                    {/each}
                  </div>
                </div>
              {/each}
            </section>
          {/if}
          <Tabs label="Jobs" items={tabs} bind:value={jobTab}>
            <div class="row heading secondary"><span>{selected.humanValidation || selected.switchNode ? `${selected.name} / Task` : 'Agent / Task'}</span></div>
            {#each visibleRuns as run (run.id)}
              <div class="row">
                {#snippet content()}
                  <FlowSignals {run} reserve />
                  {#if run.humanValidation}
                    <span class="summary">
                      <span class="clip">{requests.get(run.taskId) || `Task #${run.taskId}`}</span>
                      <span class="clip sub">{runNumberLabel(run)} · {run.sourceName}</span>
                    </span>
                  {:else}
                    <span class="summary">
                      <span class="name clip">{run.agentName}</span>
                      <span class="clip sub">{runSummary(run)}</span>
                    </span>
                  {/if}
                  <span class="decision flow-status" data-status={runStatusTone(run)}>{runStatusLabel(run)}</span>
                {/snippet}
                {#if selecting}
                  <label class="control ghost run" title={runLabel(run)}>
                    <input type="checkbox" aria-label={`Select ${runLabel(run)}`}
                      disabled={busy || !run.canDelete} value={run.id} bind:group={marked} />
                    {@render content()}
                  </label>
                {:else}
                  <Button variant="ghost" class="run" title={runLabel(run)} aria-label={runLabel(run)}
                    disabled={!canOpenJob(run)} onclick={() => openJob(run)}>
                    {@render content()}
                  </Button>
                {/if}
              </div>
              {#if !run.sessionId}
                {#if run.switchNode && run.results?.length}<JobOutput {run} />
                {:else if run.output}<Notice tone="error" title={run.output} />{/if}
              {/if}
            {:else}<p class="empty-list" role="status">No jobs in this tab.</p>{/each}
          </Tabs>
        {/if}
      </div>
      {#if confirming}
        <FeatureDialog title="Trigger {confirming.agentName} now?" {busy} showClose={false} onclose={() => confirming = undefined}>
          <p class="secondary">{batchLabel(confirming)}</p>
          <p>The trigger is incomplete. This sends all pending results ({confirming.runIds.length}) in this batch and resets its counters.</p>
          {#if !canConfirm && !busy}<p role="alert">This batch changed. Cancel and review the pending results.</p>{/if}
          {#if error}<Notice title={error} tone="error" />{/if}
          {#snippet actions()}
            <Button variant="ghost" disabled={busy} onclick={() => confirming = undefined}>Cancel</Button>
            <Button variant="primary" disabled={!canConfirm} loading={busy} onclick={trigger}>Trigger now</Button>
          {/snippet}
        </FeatureDialog>
      {:else if deleting && chosen.length}
        {@const action = chosen.length === 1 ? 'Delete job' : `Delete ${chosen.length} jobs`}
        <FeatureDialog title="{action}?" {busy} showClose={false} onclose={closeDelete}>
          {#each chosen as run (run.id)}<p>{runTitle(run)} · <span data-verdict={runStatusTone(run)}>{runStatusLabel(run)}</span></p>{/each}
          {#if chosen.length === 1}
            <p class="secondary">This removes the job and its waiting results from the flow. The task and conversation history are kept.</p>
          {:else}
            <p class="secondary">This removes the jobs and their waiting results from the flow. Tasks and conversation histories are kept.</p>
          {/if}
          {#if error || selectionError}<Notice title={error || selectionError} tone="error" />{/if}
          {#snippet actions()}
            <Button variant="ghost" disabled={busy} onclick={closeDelete}>Cancel</Button>
            <button type="button" class="icon-control trash" aria-label={action} title={action} disabled={busy}
              onclick={deleteJobs}><Icon name="trash" /></button>
          {/snippet}
        </FeatureDialog>
      {:else if adding}
        <FeatureDialog title="Add task" {busy} showClose={false} onclose={closeTask}>
          <form id="flow-task" onsubmit={event => { event.preventDefault(); void submit(); }}>
            <label>What needs to be done?<textarea bind:value={request} disabled={busy} rows="4" required></textarea></label>
          </form>
          {#if error}<Notice title={error} tone="error" />{/if}
          {#snippet actions()}
            <Button variant="ghost" disabled={busy} onclick={closeTask}>Cancel</Button>
            <Button variant="primary" type="submit" form="flow-task" loading={busy} disabled={!request.trim()}>Add task</Button>
          {/snippet}
        </FeatureDialog>
      {/if}
    {:else if !inbox}
      <header>{@render menu()}<h1 class="type-section">Flow unavailable</h1><Button onclick={() => onSelect(null)}>Back</Button></header>
    {/if}
  </section>
{/key}

<style>
  .flow-panel { flex: 1; min-height: 0; min-width: 0; overflow: auto; overscroll-behavior: contain; }
  header, .activity-heading, .related, h1, .name, .queue-title, .batch-actions, .fifo { display: flex; align-items: center; gap: var(--space-3); min-width: 0; }
  header { width: 100%; max-width: 970px; margin-inline: auto; padding: var(--space-5) var(--space-7); }
  h1 { flex: 1; }
  h1 .secondary:not(.clip) { flex: none; }
  .menu { display: none; }
  .activity { max-width: 970px; margin: 0 auto var(--space-8); padding-inline: var(--space-7); }
  .inbox { display: flex; flex-direction: column; }
  .inbox .activity { width: 100%; margin-block: 0; padding-bottom: var(--space-8); overflow-y: auto; overscroll-behavior: contain; }
  .inbox section + section { margin-top: var(--space-7); }
  .clip { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; min-width: 0; }
  .sub, .empty-list { color: var(--color-text-secondary); font-size: var(--text-control); font-weight: var(--font-weight-regular); }
  .empty-list { padding: var(--panel-padding); }
  .decision { font-size: var(--text-control); max-width: 35%; text-align: right; white-space: normal; }
  .task-status { display: flex; align-items: center; gap: var(--space-2); }
  .activity-heading { margin-block: var(--space-5) var(--space-3); gap: var(--space-3); flex-wrap: wrap; min-height: var(--control-height); }
  .count { margin-left: auto; flex: none; }
  .activity :global(.ds-tabbar) { flex-wrap: wrap; row-gap: var(--space-1); }
  .activity :global([role='tab']) { max-width: 100%; overflow-wrap: anywhere; }
  .row { display: grid; align-items: center; grid-template-columns: minmax(0, 1fr); gap: var(--space-5); padding-block: var(--space-2); border-bottom: var(--border-width) solid var(--border-default); }
  .activity-heading :global(.select-jobs), .row label.run:has(:checked) { background: var(--color-selected); }
  .row label.run { cursor: pointer; }
  .row label.run:has(:disabled) { cursor: not-allowed; }
  .row input[type=checkbox] { margin: 0; flex: none; width: 1rem; height: 1rem; accent-color: var(--color-text-primary); }
  .row.tasks { grid-template-columns: minmax(0, 1fr) minmax(7rem, .4fr) minmax(0, 1.25fr); }
  .heading { padding-block: var(--space-3); }
  .heading span:first-child { padding-left: var(--space-3); }
  .row :global(.run), .row :global(.task) { padding: var(--space-2) var(--space-3); justify-content: flex-start; text-align: left; font-size: var(--text-body); line-height: var(--leading-body); min-width: 0; }
  .summary { min-width: 0; display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-1); margin-right: auto; }
  .summary .name { display: block; }
  .related { overflow-x: auto; gap: var(--space-2); }
  .related :global(button) { flex: none; font-weight: var(--font-weight-regular); padding-inline: var(--space-3); }
  .relation { display: none; }
  .queue { background: var(--color-surface); padding: var(--panel-padding); border-radius: var(--radius-sm); margin-block: var(--space-5); }
  .queue-title, .batch-actions { flex-wrap: wrap; justify-content: space-between; margin-bottom: var(--space-3); overflow-wrap: anywhere; }
  .batch-actions, .batch p { margin-top: var(--space-3); }
  .batch :global(.pending-job) { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; overflow-wrap: anywhere; }
  .batch :global(.pending-job > div) { grid-column: 1 / -1; }
  .source { display: grid; grid-template-columns: minmax(0, 7rem) 5rem minmax(0, 1fr); align-items: center; gap: var(--space-3); min-height: var(--control-height-large); }
  .fifo { overflow: auto; gap: var(--space-1); }
  .fifo :global(button) { flex: none; color: var(--color-text-secondary); padding-inline: var(--space-3); }
  .fifo :global(button:first-child) { background: color-mix(in srgb, var(--color-info) 10%, transparent); color: var(--color-info); }
  textarea { resize: vertical; }
  @media (max-width: 700px) { .menu { display: inline-flex; } }
  @container workspace (max-width: 680px) {
    header { padding: var(--space-3) var(--space-4); gap: var(--space-2); }
    h1 { font-size: var(--text-conversation); }
    header :global(.control) { padding-inline: var(--space-2); gap: var(--space-2); }
    .activity { margin-top: var(--space-2); padding-inline: var(--space-4); }
    .row { gap: var(--space-2); padding-block: var(--space-3); }
    .row.tasks { grid-template-columns: minmax(0, 1fr) auto; }
    .related, .fifo { grid-column: 1 / -1; }
    .heading, .related.empty { display: none; }
    .related { padding-left: var(--space-3); }
    .relation { display: block; min-width: 4.75rem; }
    .related :global(button) { padding-inline: var(--space-2); font-size: var(--text-description); gap: var(--space-2); }
    .source { grid-template-columns: minmax(0, 1fr) auto; }
  }
  @container workspace (max-width: 520px) {
    header { flex-wrap: wrap; justify-content: flex-end; }
    header:not(.inbox-header) h1 { flex-basis: calc(100% - var(--control-height) - var(--space-2)); }
    .row :global(.run:has(.decision)) { display: grid; grid-template-columns: auto minmax(0, 1fr); gap: var(--space-2); padding-inline: var(--space-1); }
    .row label.run:has(.decision) { grid-template-columns: auto auto minmax(0, 1fr); }
    .row .summary:has(+ .decision) { width: 100%; }
    .decision { grid-column: -2; text-align: left; max-width: none; }
  }
</style>
