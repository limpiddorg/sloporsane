<script lang="ts">
  import { tick } from 'svelte';
  import Icon from '../ui/Icon.svelte';
  import IconMenu from '../ui/IconMenu.svelte';
  import Select from '../ui/Select.svelte';
  import AgentIcon from './AgentIcon.svelte';
  import { canGroup, groupBoth, ungroup } from './graph';
  import type { Agent, Rule, TriggerGroup, TriggerProgressGroup } from './types';

  // Editors bind a draft and supply the connected agents. Jobs use the daemon's
  // frozen names, icons and progress, even after the flow has been edited.
  let { group = $bindable(), agents, rules }: {
    group: TriggerGroup | TriggerProgressGroup; agents?: Map<string, Agent>; rules?: Rule[];
  } = $props();
  const verdicts = [
    { value: 'success', label: 'Success' }, { value: 'failure', label: 'Failure' }, { value: 'finished', label: 'Either' },
  ];
  let tree: HTMLDivElement;

  function edgeName(node: TriggerGroup['children'][number], first: boolean): string {
    if ('agentId' in node) return agents?.get(node.agentId)?.name || 'Unnamed';
    return edgeName(node.children[first ? 0 : node.children.length - 1], first);
  }

  // Grouping replaces the focused menu, but not the order of the gaps between rows.
  async function regroup(change: () => void) {
    const index = [...tree.querySelectorAll('.operator')].indexOf(document.activeElement!);
    change();
    await tick();
    tree.querySelectorAll<HTMLButtonElement>('.operator')[index]?.focus();
  }

  function menu(level: TriggerGroup, index: number, depth: number, parent?: TriggerGroup) {
    const options = (['or', 'and'] as const).map(op => ({
      label: op.toUpperCase(), checked: level.op === op, onselect: () => { level.op = op; },
    }));
    return [
      ...options,
      ...(canGroup(level, index, depth) ? [{ label: 'Group both', onselect: () => regroup(() => groupBoth(level, index)) }] : []),
      ...(parent ? [{ label: 'Ungroup', onselect: () => regroup(() => ungroup(parent, level)) }] : []),
    ];
  }
</script>

{#snippet branch(level: TriggerGroup | TriggerProgressGroup, depth: number, parent?: TriggerGroup)}
  {@const op = level.op.toUpperCase()}
  <div class:bracket={parent} role="group" aria-label={`${op} group${'satisfied' in level ? level.satisfied ? ', satisfied' : ', waiting' : ''}`}>
    {#each level.children as child, i (child)}
      {#if i}
        <div class="gap">
          {#if agents}
            <IconMenu label="{op} between {edgeName(level.children[i - 1], false)} and {edgeName(child, true)}"
              class="operator" disabled={false} items={menu(level, i - 1, depth, parent)}>
              {op}<Icon name="chevronDown" size="xs" />
            </IconMenu>
          {:else}
            <span class:satisfied={'satisfied' in level && level.satisfied}>{op}</span>
          {/if}
        </div>
      {/if}
      {#if 'children' in child}
        {@render branch(child, depth + 1, level)}
      {:else}
        {@const source = 'received' in child ? child : agents?.get(child.agentId)}
        {@const name = source?.name.trim() || 'Unnamed'}
        <div class="condition">
          <span class="source" title={name}>
            {#if source}<AgentIcon icon={source.icon} color={source.color} />{/if}
            <span>{name}</span>
          </span>
          {#if 'received' in child}
            <span class="secondary">{verdicts.find(option => option.value === child.event)?.label}</span>
            <span class="progress" class:satisfied={child.satisfied}>
              {child.received}/{child.count} · {child.satisfied ? 'Satisfied' : 'Waiting'}
            </span>
          {:else}
            {@const port = rules?.find(rule => rule.agentId === child.agentId)?.event}
            <Select label="Verdict from {name}: {verdicts.find(option => option.value === child.event)?.label}"
              options={verdicts} disabled={port !== 'finished'} bind:value={child.event} />
            <div class="count">
              <button type="button" class="icon-control" aria-label="Decrease results from {name}" disabled={child.count <= 1} onclick={() => child.count--}>−</button>
              <output aria-label="Results from {name}">{child.count}</output>
              <button type="button" class="icon-control" aria-label="Increase results from {name}" disabled={child.count >= 2_147_483_647} onclick={() => child.count++}>+</button>
            </div>
          {/if}
        </div>
      {/if}
    {/each}
  </div>
{/snippet}

<div class="tree" bind:this={tree}>{@render branch(group, 0)}</div>

<style>
  .tree { min-width: 0; font-size: var(--text-control); container-type: inline-size; }
  .bracket { position: relative; padding-left: min(4%, var(--space-5)); }
  .bracket::before { content: ''; position: absolute; inset: var(--space-3) auto var(--space-3) 0; width: min(2%, var(--space-3));
    border: 1px solid var(--color-text-muted); border-right: 0; border-radius: var(--radius-sm) 0 0 var(--radius-sm); pointer-events: none; }
  .gap, .condition, .source, .count { display: flex; align-items: center; }
  .gap, .gap :global(.operator) { color: var(--color-text-secondary); font-size: var(--text-description); font-weight: var(--font-weight-medium); min-height: 1.65rem; }
  .gap :global(.operator) { width: auto; height: auto; padding: 0 var(--space-2); gap: var(--space-1); }
  .condition { gap: var(--space-2); min-height: var(--control-height); flex-wrap: wrap; justify-content: flex-end; }
  .source { gap: var(--space-2); min-width: 0; flex: 1 1 5rem; }
  .source span { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .condition :global(.ds-select > button) { padding-inline: var(--space-3); gap: var(--space-2); }
  .condition :global(.ds-select > button:disabled) { color: var(--color-text-secondary); opacity: 1; background: transparent; }
  .count { border: var(--border-width) solid var(--border-default); border-radius: var(--radius-sm); }
  .count button { font-size: var(--text-body); }
  output, .progress { font-variant-numeric: tabular-nums; min-width: 2ch; text-align: center; }
  .progress { color: var(--color-text-secondary); }
  .satisfied { color: var(--color-added); }
  @container (max-width: 270px) {
    .source { flex-basis: 4rem; }
    .condition :global(.ds-select > button) { padding-inline: var(--space-1); }
  }
</style>
