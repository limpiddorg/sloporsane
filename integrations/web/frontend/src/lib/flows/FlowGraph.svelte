<script lang="ts">
  import Icon from '../ui/Icon.svelte';
  import AgentIcon from './AgentIcon.svelte';
  import FlowSignals from './FlowSignals.svelte';
  import { canConnect, conditionName, connects, discussionAgents, layout, outputLabel, withInput, type Port } from './graph';
  import { isUnreadResult, statusLabel, type DiscussionFlow, type Flow, type FlowRun } from './types';

  let { flow, selected, onSelect, onInput, onConnect, runs = [], pendingCounts, vertical = $bindable(false) }: {
    flow: Flow | DiscussionFlow; selected: string; onSelect: (id: string) => void;
    onInput?: (id: string) => void; onConnect?: (port: Port, target: string) => void; runs?: FlowRun[];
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
    const counts = new Map<string, { running: number; success: number; failure: number; awaiting: number; unread: boolean }>();
    for (const run of runs) {
      const unread = isUnreadResult(run);
      if (run.flowId !== flow.id || (!run.awaitingDecision && run.status !== 'running' && !unread)) continue;
      const count = counts.get(run.agentId) ?? { running: 0, success: 0, failure: 0, awaiting: 0, unread: false };
      count.unread ||= unread;
      if (run.awaitingDecision) count.awaiting++;
      else if (run.status === 'running') count.running++;
      else if (run.status === 'success') count.success++;
      else if (run.status === 'failure' || run.status === 'error') count.failure++;
      counts.set(run.agentId, count);
    }
    return counts;
  });

  function select(id: string) {
    if (!active) return onSelect(id);
    onConnect?.(active, id);
    pending = undefined;
  }

  $effect(() => {
    if (onConnect && selected) diagram.querySelector('.node[aria-pressed=true]')?.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  });
</script>

<svelte:window onkeydown={e => { if (e.key === 'Escape') pending = undefined; }} />

<!-- The parent conversation is hidden during Read. Keep its layout and horizontal position. -->
<div class="flow-graph" role="group" aria-label="Flow nodes" bind:clientWidth={null, (next) => { if (next) width = next; }}>
  <button type="button" class="icon-control orientation" title={switchLayout} aria-label={switchLayout}
    onclick={() => vertical = !vertical}><Icon name={vertical ? 'arrowRight' : 'arrowDown'} /></button>
  <div class="diagram" class:vertical={graph.vertical} class:connecting={!!active} bind:this={diagram}
    style:width="{graph.width}px" style:height="{graph.height}px" class:failure={active?.event === 'failure'}>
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
      {@const decisionLabel = awaiting ? `${awaiting} awaiting decision${tally?.unread ? ' · Unread arrival' : ''}` : undefined}
      {@const count = !agent.input && pendingCounts?.get(agent.id)}
      {@const success = tally?.success}
      {@const failure = tally?.failure}
      {@const name = agent.name.trim() || 'Unnamed'}
      {@const available = active && canConnect(agent, active)}
      {@const linked = active && agent.rules.some(rule => rule.agentId === active.source.id && connects(rule, active))}
      {@const dependencies = node?.dependsOn.map(id => jobs?.get(id)?.name).join(', ')}
      {@const title = node ? [node.job ? `Read ${name}` : name, statusLabel(node.status),
        dependencies && `Depends on ${dependencies}`, node.preview].filter(Boolean).join(' · ') :
        onConnect || agent.input ? [name, decisionLabel].filter(Boolean).join(' · ') :
        [`Show ${name} jobs`, agent.humanValidation ? decisionLabel : `${running} running`, count && `${count} pending`,
          success && `Unread success: ${success}`, failure && `Unread failure: ${failure}`].filter(Boolean).join(' · ')}
      <div class="card" class:diamond={agent.switchNode} style:left="{left}px" style:top="{top}px" style:width="{w}px" style:height="{h}px">
        <button type="button" class="node" title={agent.input && onInput ? 'Show tasks' : title} aria-label={title}
          disabled={node ? !node.job : !!active && !available} aria-pressed={selection === agent.id}
          onclick={() => agent.input && onInput ? onInput(agent.id) : select(agent.id)}>
          <span class="heading">
            <span class="identity">{#if !agent.switchNode}<AgentIcon icon={agent.icon} color={agent.color} />{/if}<span class="name">{name}</span></span>
            {#if node || running || awaiting || tally?.unread || count}
              <span class="signals">
                <FlowSignals {node} running={running > 0} pending={awaiting > 0} unread={tally?.unread} />
                {#if count}<span class="secondary">{count} pending</span>{/if}
              </span>
            {/if}
          </span>
          {#if node}
            <span class="job-status">{statusLabel(node.status)}
              {#if node.preview && !graph.vertical}<span class="secondary">{node.preview}</span>{/if}
            </span>
          {/if}
        </button>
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
          {@const label = event === 'condition' ? conditionName(agent, conditionId) : outputLabel(event, agent.humanValidation)}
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

<style>
  .flow-graph { min-width: 0; overflow-x: auto; border-block: 1px solid var(--border-default); }
  .orientation { position: sticky; left: var(--space-1); z-index: 1; display: flex; width: var(--control-height-compact);
    height: var(--control-height-compact); min-height: var(--control-height-compact); margin-bottom: calc(-1 * var(--control-height-compact)); }
  .diagram { position: relative; margin-inline: auto; --accent: var(--color-skill); }
  .failure { --accent: var(--color-tool); }
  svg { position: absolute; inset: 0; width: 100%; height: 100%; pointer-events: none; stroke: var(--color-text-muted);
    stroke-width: 1.8; stroke-linecap: round; stroke-linejoin: round; fill: none; }
  path.success { stroke: var(--color-skill); }
  path.failure { stroke: var(--color-tool); }
  .connecting svg { opacity: .36; }
  .card, .port, .heading { position: absolute; }
  .node { width: 100%; height: 100%; background: var(--color-surface); border: 1px solid var(--border-strong);
    border-radius: var(--radius-md); color: inherit; font-weight: var(--font-weight-medium); padding: 0; }
  .node:hover:not(:disabled) { background: var(--color-hover); border-color: var(--border-focus); }
  .node:disabled:has(.job-status) { opacity: 1; color: var(--color-text-secondary); }
  .job-status { position: absolute; inset: 62px var(--space-5) auto; font-size: var(--text-control); }
  .job-status .secondary { display: block; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; margin-top: var(--space-2); }
  .vertical .job-status { top: 66px; }
  .node[aria-pressed=true] { background: var(--color-selected); border-color: var(--border-focus); }
  .heading, .identity, .signals, .port, .dot { display: flex; align-items: center; }
  .heading { inset: 0 var(--space-4) auto; flex-wrap: wrap; justify-content: center; align-content: center; column-gap: var(--space-2);
    height: 48px; border-bottom: 1px solid var(--border-default); }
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
  .output.success { --accent: var(--color-skill); }
  .output.failure { top: 88px; }
  .output.input { top: 66px; --accent: var(--color-text-secondary); }
  .dot { border-radius: 50%; width: 22px; height: 22px; justify-content: center; border: 1px solid currentColor; background: var(--color-surface); }
  .filled, .connecting button.inlet .dot { background: var(--accent); color: var(--color-on-accent); border-color: var(--accent); }
  .connecting button.inlet { color: var(--accent); }
  .connecting button.inlet .dot, .output[aria-pressed=true] .dot { box-shadow: 0 0 0 5px color-mix(in srgb, var(--accent) 23%, transparent); }
  button.port:hover .dot, .connecting .card:has(.node:hover) button.inlet .dot { transform: scale(1.18); }
  .vertical .heading { inset: 12px var(--space-3) auto; font-size: var(--text-control); }
  .vertical .inlet { top: -22px; left: calc(50% - 22px); width: 44px; }
  .vertical .output { top: auto; right: auto; bottom: -22px; height: 61px; width: 50%; padding: 0 0 11px; flex-direction: column; justify-content: flex-end; gap: var(--space-2); }
  .vertical .success { left: 0; }
  .vertical .failure { left: 50%; }
  .vertical .output.input { left: 25%; }
  .diamond .node { position: relative; width: 166px; height: 128px; display: block; top: 50%; transform: translateY(-50%);
    border: 0; background: var(--border-strong); clip-path: polygon(50% 0, 100% 50%, 50% 100%, 0 50%); }
  .diamond .node::before { content: ''; position: absolute; inset: 2px; clip-path: inherit; background: var(--color-surface); }
  .diamond .node:hover, .diamond .node[aria-pressed=true], .diamond .node:focus-visible { background: var(--border-focus); }
  .diamond .node:hover::before { background: var(--color-hover); }
  .diamond .node[aria-pressed=true]::before { background: var(--color-selected); }
  .diamond .heading { inset: 50% 18% auto; transform: translateY(-50%); border: none; font-size: var(--text-control); }
  .diamond .identity { justify-content: center; }
  .diamond .inlet { top: calc(50% - 22px); }
  .output.condition { top: calc(var(--position) - 22px); width: 134px; justify-content: flex-end; gap: var(--space-2); --accent: var(--color-text-secondary); }
  .condition .dot { flex: none; }
  .condition .label { display: -webkit-box; line-clamp: 2; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden;
    overflow-wrap: anywhere; font-size: var(--text-description); line-height: 1.25; }
  .vertical .diamond .node { margin-inline: auto; top: 0; transform: none; height: 108px; }
  .vertical .diamond .inlet { top: -22px; }
  .vertical .output.condition { top: auto; width: calc(100% / var(--count)); left: var(--position); transform: translateX(-50%); height: 90px; padding-inline: 2px; text-align: center; }
  .vertical .condition .label { line-clamp: 3; -webkit-line-clamp: 3; }
  @media (prefers-reduced-motion: no-preference) {
    .card { transition: top .22s ease, left .22s ease; }
    svg path { transition: d .22s ease; }
    .dot { transition: transform .12s, box-shadow .12s; }
  }
</style>
