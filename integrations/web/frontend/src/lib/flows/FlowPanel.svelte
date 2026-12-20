<script lang="ts">
  import Button from '../Button.svelte';
  import FeatureDialog from '../FeatureDialog.svelte';
  import ModeGlyph from '../ModeGlyph.svelte';
  import Notice from '../Notice.svelte';
  import Icon from '../ui/Icon.svelte';
  import IconMenu from '../ui/IconMenu.svelte';
  import LoadingBuoy from '../ui/LoadingBuoy.svelte';
  import AgentIcon from './AgentIcon.svelte';
  import FlowEditor from './FlowEditor.svelte';
  import FlowGraph from './FlowGraph.svelte';
  import { runNumberLabel, type Flow, type FlowRun, type FlowState } from './types';

  let { state: live, flowId, onRequest, onOpenRun, onSelect, onMenu, error }: {
    state: FlowState; flowId: string; error: string;
    onRequest: (type: string, fields: Record<string, unknown>) => Promise<boolean>;
    onOpenRun: (run: FlowRun) => void; onSelect: (flowId: string | null) => void; onMenu: () => void;
  } = $props();

  let editing = $state(false), adding = $state(false);
  let view = $state<'all' | 'runs' | 'tasks'>('all');
  let agentId = $state(''), request = $state(''), busy = $state(false);
  let deleteId = $state('');
  const flow = $derived(live.flows.find(item => item.id === flowId));
  const agents = $derived(new Map(flow?.stages.flat().filter(node => !node.input).map(agent => [agent.id, agent])));
  const selected = $derived(agents.get(agentId));
  const activeView = $derived(view === 'runs' && !selected ? 'all' : view);
  const tasks = $derived(live.tasks.filter(task => task.flowId === flowId).reverse());
  const runs = $derived(live.runs.filter(run => run.flowId === flowId).reverse());
  const alerts = $derived(runs.filter(run => run.unread));
  const notifyRunning = $derived(runs.some(run => run.status === 'running' && agents.get(run.agentId)?.notify));
  const agentRuns = $derived(selected ? runs.filter(run => run.agentId === selected.id) : []);
  const visible = $derived((activeView === 'runs' ? agentRuns : runs).slice()
    .sort((a, b) => Number(b.status === 'running') - Number(a.status === 'running')));
  const running = $derived(visible.filter(run => run.status === 'running').length);
  const queues = $derived.by(() => {
    if (activeView !== 'runs' || !selected) return [];
    const pending = live.queues.filter(queue => queue.flowId === flowId && queue.agentId === selected.id);
    if (!pending.some(queue => queue.runIds.length)) return [];
    // Include empty sources for context, keeping the daemon's FIFO order within each source.
    const sources = new Map<string, string[]>(selected.rules.filter(rule => rule.event !== 'input').map(rule => [rule.agentId, []]));
    for (const { sourceId, runIds } of pending) sources.set(sourceId, runIds);
    return [...sources];
  });
  const requests = $derived(new Map(tasks.map(task => [task.id, task.request])));
  const byId = $derived(new Map(runs.map(run => [run.id, run])));
  const deleting = $derived(byId.get(deleteId));
  const links = $derived.by(() => {
    const children = new Map<string, FlowRun[]>(), byTask = new Map<string, FlowRun[]>();
    function add(index: Map<string, FlowRun[]>, id: string, run: FlowRun) {
      const group = index.get(id);
      if (group) group.push(run); else index.set(id, [run]);
    }
    // A selected agent can trigger runs on other tasks.
    for (const run of runs) {
      add(byTask, run.taskId, run);
      for (const parent of run.parents) add(children, parent, run);
    }
    return { children, byTask };
  });

  $effect.pre(() => { flowId; editing = adding = false; agentId = request = deleteId = ''; view = 'all'; });
  $effect.pre(() => { if (deleteId && !deleting?.canDelete) deleteId = ''; });

  function selectAgent(id: string) { agentId = id; view = 'runs'; }
  function selectInput(id: string) { agentId = id; view = 'tasks'; }
  function label(value: string) { return value.charAt(0).toUpperCase() + value.slice(1); }
  function taskLabel(id: string) { return `#${id} ${requests.get(id) ?? ''}`; }
  function runSummary(run: FlowRun) { return `${runNumberLabel(run)} ${requests.get(run.taskId) ?? ''}`; }
  function runLabel(run: FlowRun) { return `${run.agentName} · ${runSummary(run)} · ${label(run.status)}`; }

  async function send(type: string, fields: Record<string, unknown>) {
    if (busy) return false;
    busy = true;
    try { return await onRequest(type, fields); }
    finally { busy = false; }
  }
  async function save(draft: Flow) {
    const saved = await send('flow.save', { flow: draft });
    if (saved && flowId === draft.id) { editing = false; agentId = ''; view = 'all'; }
    return saved;
  }
  async function submit() {
    const id = flowId;
    if (!request.trim()) return;
    const submitted = await send('flow.submit', { flowId, request: request.trim() });
    if (!submitted || flowId !== id) return;
    request = ''; adding = false; agentId = ''; view = flow?.paused ? 'tasks' : 'all';
  }
</script>

{#snippet menu()}
  <button class="icon-control menu" type="button" aria-label="Saved sessions" aria-controls="session-sidebar" onclick={onMenu}><Icon name="menu" /></button>
{/snippet}

{#snippet signal(status: FlowRun['status'])}
  <span class="session-signal" aria-hidden="true">
    {#if status === 'running'}<LoadingBuoy />
    {:else if status === 'queued'}<Icon name="clock" />
    {:else}<span class="session-sprite anchor"></span>{/if}
  </span>
{/snippet}

{#snippet related(title: string, items: FlowRun[], task = false)}
  <div class="related" class:empty={!items.length}>
    <span class="secondary relation">{title}</span>
    {#each items as item (item.id)}
      {@const agent = agents.get(item.agentId)}
      <Button title={runLabel(item)} aria-label={`${title} ${runLabel(item)}`} disabled={!item.sessionId} onclick={() => onOpenRun(item)}>
        {#if task || item.status === 'running' || item.status === 'queued'}{@render signal(item.status)}
        {:else if agent}<AgentIcon icon={agent.icon} color={agent.color} />{/if}
        <span class="clip">{item.agentName}</span>
        <span class="secondary clip">{runNumberLabel(item)}</span>
        {#if item.status === 'failure' || item.status === 'error'}<span class="failure">{label(item.status)}</span>{/if}
      </Button>
    {:else}<span class="secondary">–</span>{/each}
  </div>
{/snippet}

{#key flowId}
  <section class="flow-panel" aria-label="Flow">
    {#if error && !adding && !deleting}<Notice title={error} tone="error" />{/if}
    {#if !flowId || (flow && editing)}
      <FlowEditor flow={flow ?? null} {runs} {agentId} onSave={save} onCancel={() => { if (!flowId) onSelect(null); else editing = false; }} />
    {:else if flow}
      {@const pauseLabel = flow.paused ? 'Resume flow' : 'Pause flow'}
      <header>
        {@render menu()}
        <h1 class="type-section"><button class="title" title="Show all runs" onclick={() => view = 'all'}>
          <span class="clip">{flow.name}</span>
          {#if notifyRunning}{@render signal('running')}{/if}
          {#if alerts.length}<span role="img" aria-label="Unread results" style:color={alerts.some(run => run.status !== 'success') ? 'var(--color-tool)' : 'var(--color-skill)'}><Icon name="bell" /></span>{/if}
        </button></h1>
        <Button class="icon-control" variant="ghost" title={pauseLabel} aria-label={pauseLabel} disabled={busy}
          onclick={() => send('flow.pause', { flowId, paused: !flow.paused })}>
          <Icon name={flow.paused ? 'play' : 'pause'} />
        </Button>
        <Button disabled={busy} onclick={() => editing = true}><Icon name="pencil" size="sm" />Edit flow</Button>
        {#if !selected}
          <Button variant="primary" disabled={busy} aria-haspopup="dialog" onclick={() => adding = true}><Icon name="plus" />Add task</Button>
        {/if}
      </header>
      <div class="activity">
        <FlowGraph {flow} {runs} selected={agentId} onInput={selectInput} onSelect={selectAgent} />
        {#each alerts as run (run.id)}
          <Button class="result" title={runLabel(run)} aria-label={`Unread ${runLabel(run)}`} onclick={() => run.sessionId ? onOpenRun(run) : send('flow.read', { runId: run.id })}>
            <span style:color={run.status === 'success' ? 'var(--color-skill)' : 'var(--color-tool)'}><Icon name="bell" /></span>
            <span class="clip">{run.agentName}</span><strong class:failure={run.status !== 'success'}>{label(run.status)}</strong>
            <span class="clip sub">{runSummary(run)}</span><Icon name="chevronRight" />
          </Button>
        {/each}
        <div class="views" role="group" aria-label="Flow activity">
          <div class="tabs">
            <Button variant="ghost" aria-pressed={activeView === 'all'} onclick={() => view = 'all'}>All Runs <span class="sub">{runs.length}</span></Button>
            <Button variant="ghost" aria-pressed={activeView === 'runs'} disabled={!selected} title={selected ? `Show ${selected.name} runs` : 'Select an agent to see its runs'}
              onclick={() => view = 'runs'}>Runs {#if selected}<span class="sub">{agentRuns.length}</span>{/if}</Button>
            <Button variant="ghost" aria-pressed={activeView === 'tasks'} onclick={() => view = 'tasks'}>Tasks <span class="sub">{tasks.length}</span></Button>
          </div>
          <span class="sub count" role="status">{#if flow.paused}Paused{running ? ' · ' : ''}{/if}{#if running || !flow.paused}{running} running{/if}</span>
        </div>
        {#if activeView === 'tasks'}
          <div class="row tasks heading secondary"><span>Task</span><span>Status</span><span>Runs</span></div>
          {#each tasks as task (task.id)}
            {@const items = links.byTask.get(task.id) ?? []}
            {@const target = items.find(run => run.status === 'running' && run.sessionId) ?? items.find(run => run.sessionId)}
            <div class="row tasks">
              {#if target}
                <Button variant="ghost" class="task" title={taskLabel(task.id)} onclick={() => onOpenRun(target)}><span class="clip">{taskLabel(task.id)}</span></Button>
              {:else}<span class="task clip" title={task.request}>{taskLabel(task.id)}</span>{/if}
              <span class="sub">{label(task.status)}</span>
              {@render related('Runs', items, true)}
            </div>
          {:else}<p class="empty-list">No tasks yet.</p>{/each}
        {:else}
          {#if selected && queues.length}
            <section class="queue" aria-label="Waiting results">
              <div class="queue-title"><strong>Results waiting for {selected.name}</strong><span class="secondary">{selected.scope === 'flow' ? 'Across tasks · ' : ''}Oldest first</span></div>
              {#each queues as [sourceId, ids] (sourceId)}
                {@const source = agents.get(sourceId)}
                <div class="source">
                  <span class="name">
                    {#if source}<AgentIcon icon={source.icon} color={source.color} />{/if}
                    <span class="clip">{source?.name ?? byId.get(ids[0])?.agentName ?? sourceId}</span>
                  </span>
                  <span class="sub">{ids.length} waiting</span>
                  <div class="fifo">
                    {#each ids as id (id)}
                      {@const run = byId.get(id)}
                      {#if run}<Button variant="ghost" title={runLabel(run)} aria-label={runLabel(run)} disabled={!run.sessionId} onclick={() => onOpenRun(run)}>{runNumberLabel(run)}</Button>{/if}
                    {/each}
                  </div>
                </div>
              {/each}
            </section>
          {/if}
          <div class="row heading secondary"><span>Agent / Task</span><span>Triggered</span></div>
          {#each visible as run (run.id)}
            <div class="row">
              <Button variant="ghost" class="run" title={runLabel(run)} aria-label={runLabel(run)} disabled={!run.sessionId} onclick={() => onOpenRun(run)}>
                {@render signal(run.status)}
                <span class="summary">
                  <span class="name"><span class="clip">{run.agentName}</span>
                    {#if run.status === 'failure' || run.status === 'error'}<strong class="failure">{label(run.status)}</strong>
                    {:else if run.status === 'queued'}<span class="sub">Queued</span>{/if}
                  </span>
                  <span class="clip sub">{runSummary(run)}</span>
                </span>
              </Button>
              {@render related('Triggered', links.children.get(run.id) ?? [])}
              <div class="run-actions">
                <IconMenu class="more-run" label={`More actions: ${runLabel(run)}`} title="Run actions" align="end"
                  disabled={busy || !run.canDelete} items={[
                    { label: 'Delete run', icon: 'trash', danger: true, onselect: () => deleteId = run.id },
                  ]}><Icon name="more" /></IconMenu>
              </div>
            </div>
            {#if !run.sessionId && run.output}<Notice tone="error" title={run.output} />{/if}
          {:else}<p class="empty-list">No runs yet.</p>{/each}
        {/if}
      </div>
      {#if deleting?.canDelete}
        <FeatureDialog title="Delete run?" {busy} showClose={false} onclose={() => deleteId = ''}>
          <p>{runLabel(deleting)}</p>
          <p class="secondary">This removes the run and its waiting results from the flow. The task and conversation history are kept.</p>
          {#if error}<Notice title={error} tone="error" />{/if}
          {#snippet actions()}
            <Button disabled={busy} onclick={() => deleteId = ''}>Cancel</Button>
            <button type="button" class="icon-control trash" aria-label="Delete run" title="Delete run" disabled={busy}
              onclick={() => send('flow.delete', { runId: deleteId })}><Icon name="trash" /></button>
          {/snippet}
        </FeatureDialog>
      {:else if adding}
        <FeatureDialog title="Add task" {busy} onclose={() => { adding = false; request = ''; }}>
          <form id="flow-task" onsubmit={event => { event.preventDefault(); void submit(); }}>
            <label>What needs to be done?<textarea bind:value={request} disabled={busy} rows="4" required></textarea></label>
            <div class="agent-modes">
              {#each agents.values() as agent (agent.id)}
                <p><span aria-hidden="true"><ModeGlyph mode={agent.mode} /></span>{agent.name} · {label(agent.mode)}</p>
              {/each}
            </div>
            <p class="secondary">Sane agents have read-only access. Slop agents can make changes, subject to your permissions.</p>
          </form>
          {#if error}<Notice title={error} tone="error" />{/if}
          {#snippet actions()}<Button variant="primary" type="submit" form="flow-task" loading={busy} disabled={!request.trim()}>Add task</Button>{/snippet}
        </FeatureDialog>
      {/if}
    {:else}
      <header>{@render menu()}<h1 class="type-section">Flow unavailable</h1><Button onclick={() => onSelect(null)}>Back</Button></header>
    {/if}
  </section>
{/key}

<style>
  .flow-panel { flex: 1; min-height: 0; min-width: 0; overflow: auto; overscroll-behavior: contain; }
  .session-signal :global(.buoy-slot) { color: var(--color-text-secondary); }
  header, .views, .related, .title, .name, .queue-title, .fifo { display: flex; align-items: center; gap: var(--space-3); min-width: 0; }
  header { padding: var(--space-4) var(--space-6); }
  h1 { min-width: 0; flex: 1; }
  .menu { display: none; }
  .title { max-width: 100%; padding: 0; background: none; color: inherit; border: 0; letter-spacing: inherit; }
  .title:hover { color: var(--color-text-secondary); }
  .activity { max-width: 970px; margin: var(--space-4) auto var(--space-8); padding-inline: var(--space-7); }
  .clip { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; min-width: 0; }
  .sub, .empty-list { color: var(--color-text-secondary); font-size: var(--text-control); font-weight: var(--font-weight-regular); }
  .empty-list { padding: var(--panel-padding); }
  .activity :global(.result) { width: 100%; margin-top: var(--space-3); padding: var(--space-3) var(--space-4); }
  .activity :global(.result strong) { color: var(--color-added); }
  .activity :global(.result .sub) { margin-right: auto; }
  .failure, .activity :global(.result strong.failure) { color: var(--color-error); }
  .views { margin-block: var(--space-5) var(--space-3); gap: var(--space-2); flex-wrap: wrap; }
  .tabs { display: flex; gap: var(--space-2); overflow-x: auto; }
  .views :global([aria-pressed='true']) { background: var(--color-selected); }
  .views :global(.control) { white-space: nowrap; }
  .count { margin-left: auto; flex: none; }
  .row { display: grid; align-items: center; grid-template-columns: minmax(0, 1.25fr) minmax(0, 1fr) var(--control-height); gap: var(--space-5); padding-block: var(--space-2); border-bottom: var(--border-width) solid var(--border-default); }
  .trash { color: var(--color-slop); background: color-mix(in srgb, currentColor 14%, transparent); }
  .trash:hover { background: color-mix(in srgb, currentColor 22%, transparent); }
  .row.tasks { grid-template-columns: minmax(0, 1fr) minmax(0, .4fr) minmax(0, 1.25fr); }
  .heading { padding-block: var(--space-3); }
  .heading span:first-child { padding-left: var(--space-3); }
  .row :global(.run), .row :global(.task) { padding: var(--space-2) var(--space-3); justify-content: flex-start; text-align: left; font-size: var(--text-body); line-height: var(--leading-body); min-width: 0; }
  .summary { min-width: 0; display: grid; gap: var(--space-1); }
  .related { flex-wrap: wrap; gap: var(--space-2); }
  .related :global(button) { font-weight: var(--font-weight-regular); padding-inline: var(--space-3); }
  .relation { display: none; }
  .queue { background: var(--color-surface); padding: var(--panel-padding); border-radius: var(--radius-sm); margin-block: var(--space-5); }
  .queue-title { flex-wrap: wrap; justify-content: space-between; margin-bottom: var(--space-3); overflow-wrap: anywhere; }
  .source { display: grid; grid-template-columns: minmax(0, 7rem) 5rem minmax(0, 1fr); align-items: center; gap: var(--space-3); min-height: var(--control-height-large); }
  .fifo { overflow: auto; gap: var(--space-1); }
  .fifo :global(button) { flex: none; color: var(--color-text-secondary); padding-inline: var(--space-3); }
  .fifo :global(button:first-child) { background: color-mix(in srgb, var(--color-info) 10%, transparent); color: var(--color-info); }
  textarea { resize: vertical; }
  #flow-task { display: grid; gap: var(--space-3); }
  .agent-modes { font-size: var(--text-control); }
  @media (max-width: 700px) { .menu { display: inline-flex; } }
  @container workspace (max-width: 680px) {
    header { padding: var(--space-3) var(--space-4); gap: var(--space-2); }
    h1 { font-size: var(--text-conversation); }
    header :global(.control), .views :global(.control) { padding-inline: var(--space-2); gap: var(--space-2); }
    .activity { margin-top: var(--space-2); padding-inline: var(--space-4); }
    .row, .row.tasks { grid-template-columns: minmax(0, 1fr) auto; gap: var(--space-2); padding-block: var(--space-3); }
    .run-actions { grid-area: 1 / 2; }
    .related, .fifo { grid-column: 1 / -1; }
    .heading, .related.empty { display: none; }
    .related { padding-left: var(--space-3); }
    .relation { display: block; min-width: 4.75rem; }
    .related :global(button) { padding-inline: var(--space-2); font-size: var(--text-description); gap: var(--space-2); }
    .source { grid-template-columns: minmax(0, 1fr) auto; }
  }
</style>
