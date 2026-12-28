<script lang="ts">
  import AgentIcon from '../flows/AgentIcon.svelte';
  import { layout } from '../flows/graph';
  import type { Flow } from '../flows/types';

  // Use the flow editor's routing without its interactive ports, job counts or live selection.
  let { flow }: { flow: Flow } = $props();
  let width = $state(0);
  const graph = $derived(layout(flow.stages.flat(), width, { discussion: true }));
</script>

<div class="snapshot" bind:clientWidth={width}>
  <div class="diagram" style:width="{graph.width}px" style:height="{graph.height}px">
    <svg aria-hidden="true" width={graph.width} height={graph.height}>
      {#each graph.lines as line}<path d={line.d} />{/each}
    </svg>
    {#each graph.nodes as { agent, left, top, w, h }}
      <div class="node" style:left="{left}px" style:top="{top}px" style:width="{w}px" style:height="{h}px">
        <strong><AgentIcon icon={agent.icon} color={agent.color} />{agent.name}</strong>
        <span>{agent.instructions || agent.criterion || agent.id}</span>
      </div>
    {/each}
  </div>
</div>

<style>
  .snapshot { overflow: auto; background: var(--color-code); border-radius: var(--radius-lg); border: 1px solid var(--border-default); padding-block: var(--space-7); }
  .diagram { position: relative; margin-inline: auto; }
  path { fill: none; stroke: var(--color-text-muted); stroke-width: var(--icon-stroke-width); }
  .node { position: absolute; display: flex; flex-direction: column; justify-content: center; gap: var(--space-4); overflow: hidden; padding: var(--space-4); background: var(--color-surface); border: 1px solid var(--border-default); border-radius: var(--radius-md); }
  strong { display: flex; align-items: center; gap: var(--space-3); }
  span { color: var(--color-text-secondary); display: -webkit-box; line-clamp: 2; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; }
</style>
