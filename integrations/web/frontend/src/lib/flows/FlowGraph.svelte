<script lang="ts">
  import Icon from '../ui/Icon.svelte';
  import LoadingBuoy from '../ui/LoadingBuoy.svelte';
  import AgentIcon from './AgentIcon.svelte';
  import { connects, layout, outputs, type Port } from './graph';
  import type { Flow, FlowRun } from './types';

  let { flow, selected, onSelect, onInput, onConnect, runs = [] }: {
    flow: Flow; selected: string; onSelect: (id: string) => void;
    onInput?: () => void; onConnect?: (port: Port, target: string) => void; runs?: FlowRun[];
  } = $props();
  let diagram: HTMLDivElement;
  let width = $state(0);
  let pending = $state<Port>();
  const agents = $derived(flow.stages.flat());
  const graph = $derived(layout(agents, width, !!onInput));
  const active = $derived(agents.some(agent => agent.id === pending?.source) ? pending : undefined);

  const activity = $derived.by(() => {
    const counts = new Map<string, { running: number; success: number; failure: number }>();
    for (const run of runs) {
      if (run.flowId !== flow.id || (run.status !== 'running' && !run.unread)) continue;
      const count = counts.get(run.agentId) ?? { running: 0, success: 0, failure: 0 };
      if (run.status === 'running') count.running++;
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

<div class="flow-graph" role="group" aria-label="Flow agents" bind:clientWidth={width}>
  <div class="diagram" class:vertical={graph.vertical} class:connecting={!!active} bind:this={diagram}
    style:width="{graph.width}px" style:height="{graph.height}px" class:failure={active?.event === 'failure'}>
    <svg aria-hidden="true"><g transform={graph.vertical ? 'matrix(0 1 1 0 0 0)' : undefined}>
      {#each graph.lines as line}<path d={line.d} class={line.event} />{/each}
    </g></svg>
    {#if onInput}
      <button type="button" class="entry" title="Show tasks" aria-pressed={!selected} onclick={onInput}
        style:left="{graph.vertical ? graph.inputCenter - 46 : 16}px" style:top="{graph.vertical ? 16 : graph.inputCenter - 22}px">
        <AgentIcon icon="list-checks" color="mist" />Input
      </button>
    {:else}
      <span class="start" style:left="{graph.vertical ? graph.inputCenter - 46 : 16}px" style:top="{graph.vertical ? 0 : graph.inputCenter - 12}px">New task</span>
    {/if}
    {#each graph.nodes as { agent, left, top, used } (agent.id)}
      {@const tally = activity.get(agent.id)}
      {@const running = tally?.running ?? 0}
      {@const success = tally?.success}
      {@const failure = tally?.failure}
      {@const name = agent.name.trim() || 'Unnamed'}
      {@const linked = active && agent.rules.some(rule => rule.agentId === active.source && connects(rule, active.event))}
      {@const title = onConnect ? name : [`Show ${name} jobs`, `${running} running`,
        success && `Unread success: ${success}`, failure && `Unread failure: ${failure}`].filter(Boolean).join(' · ')}
      <div class="card" style:left="{left}px" style:top="{top}px" style:width="{graph.cardWidth}px" style:height="{graph.cardHeight}px">
        <button type="button" class="node" {title} aria-label={title} aria-pressed={selected === agent.id} onclick={() => select(agent.id)}>
          <span class="heading">
            <AgentIcon icon={agent.icon} color={agent.color} />
            <span class="name">{name}</span>
            {#if success || failure}<span style:color={failure ? 'var(--color-tool)' : 'var(--color-skill)'}><Icon name="bell" /></span>{/if}
            {#if running}<span class="signals" aria-hidden="true"><LoadingBuoy />{running}</span>{/if}
          </span>
        </button>
        {#snippet input()}
          <span class="dot"><Icon name={linked ? 'close' : graph.vertical ? 'chevronDown' : 'chevronRight'} size="xs" /></span>
          {#if !graph.vertical}{linked ? 'Remove' : 'Input'}{/if}
        {/snippet}
        {#if active}
          <button type="button" class="input port" aria-label="Input of {name}" title={linked ? `Disconnect from ${name}` : `Connect to ${name}`}
            onclick={() => select(agent.id)}>{@render input()}</button>
        {:else}<span class="input port" aria-hidden="true">{@render input()}</span>{/if}
        {#each outputs as event}
          {@const pressed = active?.source === agent.id && active.event === event}
          {@const label = event === 'success' ? 'Success' : 'Failure'}
          {#snippet output()}
            {label}<span class="dot" class:filled={used.has(event) || pressed}>
              <Icon name={onConnect && !used.has(event) && !pressed ? 'plus' : event === 'success' ? 'check' : 'close'} size="xs" />
            </span>
          {/snippet}
          {#if onConnect}
            <button type="button" class="port output {event}" aria-label="{label} from {name}" aria-pressed={pressed}
              onclick={() => pending = pressed ? undefined : { source: agent.id, event }}>{@render output()}</button>
          {:else}<span class="port output {event}" aria-hidden="true">{@render output()}</span>{/if}
        {/each}
      </div>
    {/each}
  </div>
</div>

<style>
  .flow-graph { min-width: 0; overflow-x: auto; border-block: 1px solid var(--border-default); }
  .diagram { position: relative; margin-inline: auto; --accent: var(--color-skill); }
  .failure { --accent: var(--color-tool); }
  svg { position: absolute; inset: 0; width: 100%; height: 100%; pointer-events: none; stroke: var(--color-text-muted);
    stroke-width: 1.8; stroke-linecap: round; stroke-linejoin: round; fill: none; }
  path.success { stroke: var(--color-skill); }
  path.failure { stroke: var(--color-tool); }
  .connecting svg { opacity: .36; }
  .entry, .card, .port, .heading { position: absolute; }
  .node, .entry { display: flex; align-items: center; justify-content: center; background: var(--color-surface); border: 1px solid var(--border-strong);
    border-radius: var(--radius-md); color: inherit; font-weight: var(--font-weight-medium); padding: 0; }
  .entry { width: 92px; height: 44px; gap: var(--space-3); }
  .start { position: absolute; text-align: center; width: 92px; line-height: 24px; font-size: var(--text-control); color: var(--color-text-secondary); }
  .node { width: 100%; height: 100%; }
  .node:hover, .entry:hover { background: var(--color-hover); border-color: var(--border-focus); }
  .node[aria-pressed=true], .entry[aria-pressed=true] { background: var(--color-selected); border-color: var(--border-focus); }
  .heading, .signals, .port, .dot { display: flex; align-items: center; }
  .heading { inset: 0 var(--space-4) auto; gap: var(--space-2); height: 44px; border-bottom: 1px solid var(--border-default); }
  .name { flex: 1; text-align: left; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .signals { flex: none; gap: var(--space-1); color: var(--color-text-secondary); font-size: var(--text-control); font-weight: var(--font-weight-regular); }
  .signals :global(.buoy-slot) { margin: 0; width: 28px; }
  .port { gap: var(--space-3); height: 44px; font-size: var(--text-control); padding: 0; border: 0; background: none; }
  span.port { pointer-events: none; }
  .input { left: -22px; padding-left: 11px; top: 66px; color: var(--color-text-secondary); }
  .output { right: -22px; padding-right: 11px; color: var(--accent); top: 44px; }
  .output.success { --accent: var(--color-skill); }
  .output.failure { top: 88px; }
  .dot { border-radius: 50%; width: 22px; height: 22px; justify-content: center; border: 1px solid currentColor; background: var(--color-surface); }
  .filled, .connecting .input .dot { background: var(--accent); color: var(--color-on-accent); border-color: var(--accent); }
  .connecting .input { color: var(--accent); }
  .connecting .input .dot, .output[aria-pressed=true] .dot { box-shadow: 0 0 0 5px color-mix(in srgb, var(--accent) 23%, transparent); }
  button.port:hover .dot, .connecting .card:has(.node:hover) .input .dot { transform: scale(1.18); }
  .vertical .heading { inset-inline: var(--space-3); font-size: var(--text-control); height: 50px; }
  .vertical .input { top: -22px; left: calc(50% - 22px); width: 44px; }
  .vertical .output { top: auto; right: auto; bottom: -22px; height: 61px; width: 50%; padding: 0 0 11px; flex-direction: column; justify-content: flex-end; gap: var(--space-2); }
  .vertical .success { left: 0; }
  .vertical .failure { left: 50%; }
  @media (prefers-reduced-motion: no-preference) {
    .card, .entry { transition: top .22s ease, left .22s ease; }
    svg path { transition: d .22s ease; }
    .dot { transition: transform .12s, box-shadow .12s; }
  }
</style>
