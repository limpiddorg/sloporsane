<script lang="ts">
  import Icon from '../ui/Icon.svelte';
  import LoadingBuoy from '../ui/LoadingBuoy.svelte';
  import AgentIcon from './AgentIcon.svelte';
  import type { Flow, FlowRun } from './types';

  let { flow, selected, onSelect, onInput, onInsert, runs = [] }: {
    flow: Flow; selected: string; onSelect: (id: string) => void;
    onInput?: () => void; onInsert?: (stage: number) => void; runs?: FlowRun[];
  } = $props();
  let diagram: HTMLDivElement;
  let width = $state(0);
  const vertical = $derived(width <= 680);
  let lines = $state<string[]>([]);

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

  function arrow(from: HTMLButtonElement, to: HTMLButtonElement, stacked: boolean) {
    const x = stacked ? from.offsetTop + from.offsetHeight : from.offsetLeft + from.offsetWidth;
    const y = stacked ? from.offsetLeft + from.offsetWidth / 2 : from.offsetTop + from.offsetHeight / 2;
    const end = (stacked ? to.offsetTop : to.offsetLeft) - 4;
    const at = stacked ? to.offsetLeft + to.offsetWidth / 2 : to.offsetTop + to.offsetHeight / 2;
    const mid = (x + end) / 2;
    return `M${x} ${y} C${mid} ${y} ${mid} ${at} ${end} ${at} m-5 -4 5 4 -5 4`;
  }

  $effect(() => {
    // Measure in the diagram's coordinates so scrolling never moves the arrows off their nodes.
    const buttons = diagram.querySelectorAll<HTMLButtonElement>('.node');
    let index = 0;
    const stages = onInput ? [[buttons[index++]]] : [];
    for (const stage of flow.stages) stages.push(stage.map(() => buttons[index++]));
    const stacked = vertical;
    const observer = new ResizeObserver(() => {
      lines = stages.slice(1).flatMap((stage, i) => stages[i].flatMap(from => stage.map(to => arrow(from, to, stacked))));
    });
    observer.observe(diagram);
    return () => observer.disconnect();
  });

  $effect(() => {
    if (onInsert && selected) diagram.querySelector('.node[aria-pressed=true]')?.scrollIntoView({ block: 'nearest', inline: 'nearest' });
  });
</script>

{#snippet insert(index: number)}
  <button type="button" class="add" title="Add agent" aria-label="Add agent at position {index + 1}" onclick={() => onInsert?.(index)}>
    <Icon name="plus" size="sm" />
  </button>
{/snippet}

<div class="flow-graph" role="group" aria-label="Flow agents" bind:clientWidth={width}>
  <div class="diagram" class:vertical bind:this={diagram}>
    <svg aria-hidden="true"><g transform={vertical ? 'matrix(0 1 1 0 0 0)' : undefined}>
      {#each lines as d}<path {d} />{/each}
    </g></svg>
    {#if onInput}
      <div class="stage">
        <button type="button" class="node" title="Show tasks" aria-pressed={!selected} onclick={onInput}>
          <AgentIcon icon="list-checks" color="mist" size={vertical ? 'md' : 'lg'} />
          <span class="name">Input</span>
        </button>
      </div>
      <div class="bridge"></div>
    {/if}
    {#each flow.stages as stage, i}
      {#if i}<div class="bridge">{#if onInsert}{@render insert(i)}{/if}</div>{/if}
      <div class="stage">
        {#each stage as agent (agent.id)}
          {@const tally = onInsert ? undefined : activity.get(agent.id)}
          {@const running = tally?.running ?? 0}
          {@const success = tally?.success}
          {@const failure = tally?.failure}
          {@const name = agent.name.trim() || 'Unnamed'}
          {@const title = onInsert ? name : [`Show ${name} runs`, `${running} running`,
            success && `Unread success: ${success}`, failure && `Unread failure: ${failure}`].filter(Boolean).join(' · ')}
          <button type="button" class="node" {title} aria-label={title} aria-pressed={selected === agent.id} onclick={() => onSelect(agent.id)}>
            <AgentIcon icon={agent.icon} color={agent.color} size={vertical ? 'md' : 'lg'} />
            <span class="name">{name}</span>
            {#if running || success || failure}
              <span class="signals" aria-hidden="true">
                {#if success || failure}<span style:color={failure ? 'var(--color-tool)' : 'var(--color-skill)'}><Icon name="bell" /></span>{/if}
                {#if running && agent.notify}<LoadingBuoy />{/if}
                {#if running}<span class="statistics">{running}</span>{/if}
              </span>
            {/if}
          </button>
        {/each}
      </div>
    {/each}
    {#if onInsert}<div class="append">{@render insert(flow.stages.length)}</div>{/if}
  </div>
</div>

<style>
  .flow-graph { min-width: 0; overflow-x: auto; border-block: 1px solid var(--border-default);
    background: radial-gradient(var(--border-default) .8px, transparent 1px) center / 18px 18px; }
  .diagram { position: relative; isolation: isolate; display: flex; align-items: center; justify-content: safe center;
    min-width: min-content; padding: var(--space-7) var(--space-4); }
  svg { position: absolute; inset: 0; z-index: -1; width: 100%; height: 100%; pointer-events: none;
    stroke: var(--color-text-muted); stroke-width: var(--icon-stroke-width); stroke-linecap: round; stroke-linejoin: round; fill: none; }
  .stage { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-5); flex: 1; min-width: 140px; max-width: 210px; }
  .bridge { display: grid; place-items: center; flex: 0 1 min(10%, 90px); min-width: 54px; }
  .add, .node { display: flex; align-items: center; background: var(--color-surface); border: 1px solid var(--border-default); color: inherit; }
  .node { min-width: 0; height: 56px; padding: 0 var(--space-4); gap: var(--control-padding-x); border-radius: var(--radius-sm); font-weight: var(--font-weight-medium); }
  .node:hover, .add:hover { background: var(--color-hover); border-color: var(--border-focus); }
  .node[aria-pressed=true] { background: var(--color-selected); border-color: var(--border-focus); }
  .name { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .signals { display: flex; align-items: center; flex: none; gap: var(--space-2); margin-left: auto; color: var(--color-info); }
  .signals :global(.buoy-slot) { margin: 0; width: 28px; }
  .statistics { font-weight: var(--font-weight-regular); color: var(--color-text-secondary); font-size: var(--text-control); }
  .add { width: var(--space-7); height: var(--space-7); justify-content: center; padding: 0; border-radius: var(--radius-full);
    border-color: var(--border-strong); color: var(--color-text-secondary); }
  .append { margin-left: var(--space-4); }
  .append .add { border-style: dashed; }
  .vertical { flex-direction: column; padding: var(--space-5) var(--space-2); }
  .vertical .stage { display: flex; justify-content: safe center; gap: var(--space-3); flex: none; min-width: 0; width: 100%; max-width: none; }
  .vertical .node { flex: 1; min-width: 102px; max-width: 184px; height: var(--touch-target); gap: var(--space-2); padding: 0 var(--space-3); font-size: var(--text-control); }
  .vertical .bridge { flex-basis: 36px; }
  .vertical .append { margin: var(--space-3) 0 0; }
  @media (pointer: coarse) {
    .add { width: var(--touch-target); height: var(--touch-target); }
    .vertical .bridge { flex-basis: 56px; }
  }
</style>
