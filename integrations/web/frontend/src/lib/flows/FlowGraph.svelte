<script lang="ts">
  import { book, memoryChoice } from '../MemoryPicker.svelte';
  import type { MemoryMode } from '../protocol';
  import Icon from '../ui/Icon.svelte';
  import AgentIcon from './AgentIcon.svelte';
  import FlowSignals from './FlowSignals.svelte';
  import { canConnect, conditionName, connects, discussionAgents, layout, outputLabel, withInput, type Port } from './graph';
  import { needsDecision, nodeMemoryMode, pausedCheck, statusLabel, type Agent, type DiscussionFlow, type Flow, type FlowRun } from './types';

  let { flow, selected, onSelect, onInput, onConnect, defaultMemoryMode, onMemory, runs = [], pendingCounts, vertical = $bindable(false) }: {
    flow: Flow | DiscussionFlow; selected: string; onSelect: (id: string) => void;
    onInput?: (id: string) => void; onConnect?: (port: Port, target: string) => void; runs?: FlowRun[];
    defaultMemoryMode?: MemoryMode; onMemory?: (agent: Agent) => void;
    pendingCounts?: Map<string, number>; vertical?: boolean;
  } = $props();
  let diagram: HTMLDivElement;
  let width = $state(0);
  let pending = $state.raw<Port>();
  const jobs = $derived('nodes' in flow ? new Map(flow.nodes.map(node => [node.id, node])) : undefined);
  const agents = $derived('nodes' in flow ? discussionAgents(flow.nodes) : onInput ? withInput(flow.stages.flat()) : flow.stages.flat());
  const graph = $derived(layout(agents, width, { discussion: !!jobs, vertical }));
  const switchLayout = $derived(vertical ? 'Switch to horizontal layout' : 'Switch to vertical layout');
  const active = $derived(pending && agents.includes(pending.source) ? pending : undefined);
  const selection = $derived(agents.some(node => node.id === selected) ? selected : agents.find(node => node.input)?.id);

  const activity = $derived.by(() => {
    const counts = new Map<string, { running: number; awaiting: number; paused?: FlowRun }>();
    for (const run of runs) {
      if (run.flowId !== flow.id) continue;
      const count = counts.get(run.agentId) ?? { running: 0, awaiting: 0 };
      if (needsDecision(run)) count.awaiting++;
      else if (pausedCheck(run)) count.paused = run;
      else if (!run.humanValidation && run.status === 'running') count.running++;
      else continue;
      counts.set(run.agentId, count);
    }
    return counts;
  });

  function portLabel({ source, event, conditionId }: Port) {
    return event === 'condition' ? conditionName(source, conditionId) : outputLabel(event, source.humanValidation, source.crewmateCheck);
  }

  function select(id: string) {
    if (!active) return onSelect(id);
    onConnect?.(active, id);
    pending = undefined;
  }

  $effect(() => {
    if (onConnect && selected) diagram.querySelector('.node[aria-pressed=true]')?.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  });
</script>

<svelte:window onkeydown={e => { if (e.key === 'Escape' && !document.querySelector('dialog[open]')) pending = undefined; }} />

<!-- The parent conversation is hidden during Read. Keep its layout and horizontal position. -->
<div class="flow-graph" role="group" aria-label="Flow nodes" bind:clientWidth={null, (next) => { if (next) width = next; }}>
  <button type="button" class="icon-control orientation" title={switchLayout} aria-label={switchLayout}
    onclick={() => vertical = !vertical}>
    <span class="ds-icon" aria-hidden="true">
      <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="var(--icon-stroke-width)">
        <g transform={vertical ? 'matrix(0 1 1 0 0 0)' : undefined}>
          <rect x="2.25" y="12.75" width="12" height="7.5" rx="1.5" />
          <path d="M3 7.5C4.8 5 7.1 3.75 10.5 3.75C15.47 3.75 19.5 7.78 19.5 12.75 M16 9.25L19.5 12.75L22.75 9.25" />
        </g>
      </svg>
    </span>
  </button>
  <div class="diagram" class:vertical={graph.vertical} class:connecting={!!active} bind:this={diagram}
    style:width="{graph.width}px" style:height="{graph.height}px">
    <!-- Animate edits, but never interpolate paths across different coordinate systems. -->
    {#key vertical}
    <svg aria-hidden="true"><g transform={graph.vertical ? 'matrix(0 1 1 0 0 0)' : undefined}>
      {#each graph.lines as line}<path d={line.d} class={line.event} />{/each}
    </g></svg>
    {#each graph.nodes as { agent, left, top, used, ports, w, h } (agent.id)}
      {@const node = jobs?.get(agent.id)}
      {@const tally = agent.input ? undefined : activity.get(agent.id)}
      {@const running = tally?.running ?? 0}
      {@const awaiting = tally?.awaiting ?? 0}
      {@const decisionLabel = awaiting ? `${awaiting} awaiting decision` : undefined}
      {@const count = !agent.input && pendingCounts?.get(agent.id)}
      {@const name = agent.name.trim() || 'Unnamed'}
      {@const memory = onMemory && nodeMemoryMode(agent, defaultMemoryMode)}
      {@const available = active && canConnect(agent, active)}
      {@const linked = active && agent.rules.some(rule => rule.agentId === active.source.id && connects(rule, active))}
      {@const dependencies = node?.dependsOn.map(id => jobs?.get(id)?.name).join(', ')}
      {@const title = node ? [node.job ? `Read ${name}` : name, statusLabel(node.status),
        dependencies && `Depends on ${dependencies}`, node.preview].filter(Boolean).join(' · ') :
        onConnect || agent.input ? [name, decisionLabel].filter(Boolean).join(' · ') :
        [`Show ${name} jobs`, agent.crewmateCheck ? tally?.paused && 'Task paused' : agent.humanValidation ? decisionLabel : `${running} running`,
          count && `${count} pending`].filter(Boolean).join(' · ')}
      <div class="card" class:switch-node={agent.switchNode} class:check-node={agent.crewmateCheck} style:left="{left}px" style:top="{top}px" style:width="{w}px" style:height="{h}px">
        <button type="button" class="node" class:target={available && active?.source !== agent}
          title={agent.input && onInput ? 'Show tasks' : title} aria-label={title}
          disabled={node ? !node.job : !!active && !available} aria-pressed={selection === agent.id}
          onclick={() => agent.input && onInput ? onInput(agent.id) : select(agent.id)}>
          <span class="heading" class:with-memory={!!memory}>
            <span class="identity">
              {#if agent.crewmateCheck}<AgentIcon icon="compass" color="cyan" />
              {:else if !agent.switchNode}<AgentIcon icon={agent.icon} color={agent.color} />{/if}
              <span class="name">{name}</span>
            </span>
            {#if node || running || awaiting || tally?.paused || count}
              <span class="signals">
                <FlowSignals {node} run={tally?.paused} running={running > 0} pending={awaiting > 0} />
                {#if count}<span class="secondary">{count} pending</span>{/if}
              </span>
            {/if}
          </span>
          {#if node}
            <span class="job-status" data-verdict={node.status}>{statusLabel(node.status)}
              {#if node.preview && !graph.vertical}<span class="secondary">{node.preview}</span>{/if}
            </span>
          {/if}
        </button>
        {#if memory}
          {@const label = `Memory for ${name}: ${memoryChoice(memory).label}`}
          <button type="button" class="icon-control memory" aria-label={label} title={label} aria-haspopup="dialog"
            onclick={() => onMemory?.(agent)}>{@render book(memory)}</button>
        {/if}
        {#snippet input()}
          <span class="dot"><Icon name={linked ? 'close' : graph.vertical ? 'chevronDown' : 'chevronRight'} size="xs" /></span>
          {#if !graph.vertical && !agent.switchNode && !node}{linked ? 'Remove' : 'Input'}{/if}
        {/snippet}
        {#if available}
          <button type="button" class="inlet port" aria-label="Input of {name}" title={linked ? `Disconnect from ${name}` : `Connect to ${name}`}
            onclick={() => select(agent.id)}>{@render input()}</button>
        {:else if !agent.input && (!node || node.dependsOn.length)}<span class="inlet port" aria-hidden="true">{@render input()}</span>{/if}
        {#each ports as port, index}
          {@const { event, conditionId } = port}
          {@const pressed = active?.source === agent && active.event === event && active.conditionId === conditionId}
          {@const label = portLabel(port)}
          {@const filled = used.has(conditionId ?? event) || pressed}
          {@const glyph = event === 'input' || event === 'condition' ? (graph.vertical ? 'chevronDown' : 'chevronRight') : event === 'success' ? 'check' : 'close'}
          {@const position = `${100 * (index + .5) / ports.length}%`}
          {#snippet output()}
            {#if !node}<span class="label">{label}</span>{/if}<span class="dot" class:filled>
              <Icon name={onConnect && !filled ? 'plus' : glyph} size="xs" />
            </span>
          {/snippet}
          {#if onConnect}
            <button type="button" class="port output {event}" aria-label="{label} from {name}" title={label} aria-pressed={pressed}
              style:--position={position} style:--count={ports.length} onclick={() => pending = pressed ? undefined : port}>{@render output()}</button>
          {:else if !node || filled}<span class="port output {event}" style:--position={position} style:--count={ports.length} title={label} aria-hidden="true">{@render output()}</span>{/if}
        {/each}
      </div>
    {/each}
    {/key}
  </div>
</div>
{#if onConnect}
  <div class="connections" role="status" class:choosing={!!active}>
    <Icon name="workflow" size="lg" />
    <div>
      {#if active}
        {@const label = portLabel(active)}
        <strong>{active.source.name.trim() || 'Unnamed'} / <span data-verdict={active.event}>{label}</span></strong>
        Choose a highlighted input. Tap {label} again to cancel.
      {:else}
        <strong>Connections</strong>
        Select an output, then a destination to change a connection.
      {/if}
    </div>
  </div>
{/if}

<style>
  .flow-graph { min-width: 0; overflow-x: auto; border-block: 1px solid var(--border-default); }
  .connections { display: flex; gap: var(--space-4); padding: var(--space-7) var(--space-3); overflow-wrap: anywhere;
    font-size: var(--text-body); line-height: var(--leading-body); color: var(--color-text-secondary); }
  .connections strong { display: block; margin-bottom: var(--space-3); color: var(--color-text-primary);
    font-size: var(--text-subsection); line-height: var(--leading-subsection); font-weight: var(--font-weight-semibold); }
  .connections.choosing :global(.ds-icon) { color: var(--color-info); }
  .orientation { position: sticky; left: var(--space-1); z-index: 1; display: flex; width: var(--control-height-compact);
    height: var(--control-height-compact); min-height: var(--control-height-compact); margin-bottom: calc(-1 * var(--control-height-compact)); }
  .diagram { position: relative; margin-inline: auto; }
  .diagram > svg { position: absolute; inset: 0; width: 100%; height: 100%; pointer-events: none; stroke: var(--color-text-muted);
    stroke-width: 1.8; stroke-linecap: round; stroke-linejoin: round; fill: none; }
  path.success { stroke: var(--color-success); }
  path.failure { stroke: var(--color-failure); }
  path.condition { stroke: var(--color-info); }
  .connecting svg { opacity: .36; }
  .card, .port, .heading { position: absolute; }
  .node { width: 100%; height: 100%; background: var(--color-surface); border: 1px solid var(--border-strong);
    border-radius: var(--radius-md); color: inherit; font-weight: var(--font-weight-medium); padding: 0; }
  .node:hover:not(:disabled) { background: var(--color-hover); border-color: var(--border-focus); }
  .node:disabled:has(.job-status) { opacity: 1; color: var(--color-text-secondary); }
  .job-status { position: absolute; inset: 62px var(--space-5) auto; font-size: var(--text-control); }
  .job-status .secondary { display: block; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; margin-top: var(--space-2); }
  .vertical .job-status { top: 66px; }
  .diagram:not(.connecting) .node[aria-pressed=true] { background: var(--color-selected); border-color: var(--border-focus); }
  .connecting .node.target { background: var(--color-selected); border-color: var(--color-info); }
  .heading, .identity, .signals, .port, .dot { display: flex; align-items: center; }
  .heading { inset: 0 var(--space-4) auto; flex-wrap: wrap; justify-content: center; align-content: center; column-gap: var(--space-2);
    height: 48px; border-bottom: 1px solid var(--border-default); }
  .with-memory { padding-right: 40px; }
  .memory { position: absolute; top: 0; right: 3px; width: 44px; height: 44px; min-height: 0; }
  .vertical .memory { top: 14px; right: 0; }
  .identity { flex: auto; min-width: 0; gap: var(--space-2); }
  .name { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .signals { gap: var(--space-2); font-size: var(--text-description); font-weight: var(--font-weight-regular); }
  .signals :global(.session-signal) { width: 26px; }
  .signals :global(.buoy-slot) { margin: 0; width: 26px; }
  .signals :global(.session-sprite) { width: 26px; height: 26px; }
  .port { gap: var(--space-3); height: 44px; font-size: var(--text-control); padding: 0; border: 0; background: none; }
  span.port { pointer-events: none; }
  .inlet { left: -22px; padding-left: 11px; top: 66px; color: var(--color-text-secondary); }
  .output { right: -22px; padding-right: 11px; color: var(--accent); top: 44px; }
  .output.success { --accent: var(--color-success); }
  .check-node .output { top: 66px; }
  .output.failure { top: 88px; --accent: var(--color-failure); }
  .output.failure .label, .output.failure .dot:not(.filled) { background: var(--color-on-accent); }
  .output.input { top: 66px; --accent: var(--color-text-secondary); }
  .dot { border-radius: 50%; width: 22px; height: 22px; justify-content: center; border: 1px solid currentColor; background: var(--color-surface); }
  .filled, .connecting button.inlet .dot { background: var(--accent); color: var(--color-on-accent); border-color: var(--accent); }
  .connecting button.inlet { --accent: var(--color-info); }
  .connecting button.inlet .dot, .output[aria-pressed=true] .dot {
    box-shadow: 0 0 0 6px color-mix(in srgb, var(--accent) 23%, transparent); outline: 1px solid var(--accent); outline-offset: 6px; }
  button.port:hover .dot, .connecting .card:has(.node:hover) button.inlet .dot { transform: scale(1.18); }
  .vertical .heading { inset: 12px var(--space-3) auto; font-size: var(--text-control); }
  .vertical .inlet { top: -22px; left: calc(50% - 22px); width: 44px; }
  .vertical .output { top: auto; right: auto; bottom: -22px; height: 61px; width: 50%; padding: 0 0 11px; flex-direction: column; justify-content: flex-end; gap: var(--space-2); }
  .vertical .success { left: 0; }
  .vertical .failure { left: 50%; }
  .vertical .output.input, .vertical .check-node .output { left: 25%; }
  .switch-node .heading { inset: 50% 50% auto 30px; transform: translateY(-50%); border: none; font-size: var(--text-control); }
  .switch-node .signals { flex-wrap: wrap; }
  .switch-node .inlet { top: calc(50% - 22px); width: 44px; }
  .output.condition { top: calc(var(--position) - 22px); width: calc(50% + 16px); justify-content: flex-end;
    text-align: right; --accent: var(--color-info); }
  .condition .dot { flex: none; }
  .condition .label { display: -webkit-box; line-clamp: 2; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden;
    overflow-wrap: anywhere; font-size: var(--text-description); line-height: 1.25; }
  .vertical .switch-node .heading { inset: 40% var(--space-4) auto; }
  .vertical .switch-node .identity { justify-content: center; }
  .vertical .switch-node .inlet { top: -22px; }
  .vertical .output.condition { top: auto; width: calc(100% / var(--count)); left: var(--position); transform: translateX(-50%); height: 90px; padding-inline: 2px; text-align: center; }
  .vertical .condition .label { line-clamp: 3; -webkit-line-clamp: 3; }
  @media (prefers-reduced-motion: no-preference) {
    .card { transition: top .22s ease, left .22s ease; }
    svg path { transition: d .22s ease; }
    .dot { transition: transform .12s, box-shadow .12s; }
  }
</style>
