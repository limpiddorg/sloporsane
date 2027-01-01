<script lang="ts">
  import { tick } from 'svelte';
  import Icon from '../ui/Icon.svelte';
  import IconMenu from '../ui/IconMenu.svelte';
  import Select from '../ui/Select.svelte';
  import AgentIcon from './AgentIcon.svelte';
  import TimerSelect from './TimerSelect.svelte';
  import { canGroup, conditionName, groupBoth, hasTimer, levels, missingConditions, newTimer, outputLabel,
    placeCondition, triggerLeaves, ungroup } from './graph';
  import { clock, durationLabel, remainingSeconds } from './timers';
  import { dragCondition, type DragPreview } from './triggerDrag';
  import type { Agent, Rule, TriggerCondition, TriggerGroup, TriggerProgressGroup } from './types';

  // Editors bind a draft and supply the connected agents. Jobs use the daemon's
  // names, icons and progress for the actual pending batch.
  let { group = $bindable(), agents, rules, timers, receivedAt }: {
    group: TriggerGroup | TriggerProgressGroup; agents?: Map<string, Agent>; rules?: Rule[];
    timers?: boolean; receivedAt?: number;
  } = $props();
  const events = ['success', 'failure', 'finished'] as const;
  const verdicts = events.map(value => ({ value, label: outputLabel(value) }));
  const decisions = events.map(value => ({ value, label: outputLabel(value, true) }));
  let tree: HTMLDivElement;
  let drag = $state.raw<DragPreview>();
  let elapsed = $state(0);

  $effect(() => {
    const receipt = receivedAt;
    if (receipt === undefined || !hasTimer(group)) return;
    const refresh = () => elapsed = performance.now() - receipt;
    refresh();
    const interval = setInterval(refresh, 1000);
    return () => clearInterval(interval);
  });

  const leaves = $derived(agents ? triggerLeaves(group) : []);
  const additions = $derived.by(() => {
    const items: { label: string; source?: Agent; event?: Rule['event']; outcome?: string; onselect: () => void }[] = [];
    if (!agents || !rules) return items;
    if (timers) items.push({ label: 'Timer', onselect: () => append(newTimer()) });
    for (const leaf of missingConditions(rules, leaves)) {
      const source = agents.get(leaf.agentId);
      if (!source) continue;
      const outcome = leaf.event === 'condition' ? conditionName(source, leaf.conditionId) : outputLabel(leaf.event, source.humanValidation, source.crewmateCheck);
      items.push({ label: `${source.name.trim() || 'Unnamed'} / ${outcome}`, source, event: leaf.event, outcome, onselect: () => append(leaf) });
    }
    return items;
  });

  async function append(leaf: TriggerCondition) {
    if ('satisfied' in group) return;
    group.children.push(leaf);
    await tick();
    const focus = 'timerId' in leaf ? '.ds-select > button' : '.handle';
    tree.querySelector<HTMLButtonElement>(`:scope > .level > .condition:last-child ${focus}`)?.focus();
  }

  function edgeName(node: TriggerGroup['children'][number], first: boolean): string {
    if ('agentId' in node) {
      const source = agents?.get(node.agentId);
      const name = source?.name.trim() || 'Unnamed';
      return node.event === 'condition' ? `${name} / ${conditionName(source, node.conditionId)}` : name;
    }
    if ('timerId' in node) return `Timer ${durationLabel(node.durationSeconds)}`;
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
  <div class="level" class:bracket={parent} role="group" aria-label={`${op} group${'satisfied' in level ? level.skipped ? ', skipped' : level.satisfied ? ', satisfied' : ', waiting' : ''}`}>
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
        {@const source = 'timerId' in child ? undefined : 'received' in child ? child : agents?.get(child.agentId)}
        {@const human = source?.humanValidation === true}
        {@const name = 'timerId' in child ? 'Timer' : source?.name.trim() || 'Unnamed'}
        {@const label = 'agentId' in child && child.event === 'condition' ? edgeName(child, true) : name}
        <div class="condition" class:human class:jobs={!agents} class:lifted={child === drag?.row}
          style:--offset={child === drag?.row ? `${drag.offset}px` : undefined}>
          <span class="source" title={name}>
            {#if agents}
              <button type="button" class="handle icon-control" aria-label="Move {edgeName(child, true)}" title="Drag to reorder"
                onpointerdown={event => dragCondition(event, tree, group, child, next => drag = next, next => group = next)}>
                <Icon name="grip" />
              </button>
            {/if}
            {#if 'timerId' in child}<Icon name="clock" />
            {:else if source}<AgentIcon icon={source.icon} color={source.color} />{/if}
            <span>{name}</span>
          </span>
          {#if 'deadlineMs' in child}
            {@const remaining = remainingSeconds(child, elapsed)}
            <div class="timer-progress" class:satisfied={child.satisfied}>
              <strong role="timer" aria-label="Time remaining">{clock(remaining)}</strong>
              <span>{durationLabel(child.durationSeconds)} · {child.satisfied ? 'Satisfied' : 'Waiting'}</span>
              <progress aria-label="Timer progress" max={child.durationSeconds} value={child.durationSeconds - remaining}></progress>
            </div>
          {:else if 'timerId' in child}
            <TimerSelect bind:seconds={child.durationSeconds} />
          {:else if 'received' in child}
            <span class="secondary outcome" data-verdict={child.event}>{child.event === 'condition' ? child.conditionName : outputLabel(child.event, human, source?.crewmateCheck)}</span>
            <span class="progress" class:satisfied={child.satisfied}>
              {child.received}/{child.count} · {child.skipped ? 'Skipped' : child.satisfied ? 'Satisfied' : 'Waiting'}
            </span>
          {:else}
            {#if child.event === 'condition'}
              <span class="secondary outcome">{conditionName(agents?.get(child.agentId), child.conditionId)}</span>
            {:else if source?.crewmateCheck}
              <span class="secondary outcome" data-verdict={child.event}>Continue</span>
            {:else}
              {@const port = rules?.find(rule => rule.agentId === child.agentId)?.event}
              <Select verdicts label="Verdict from {name}: {outputLabel(child.event, human)}"
                options={human ? decisions : verdicts} disabled={port !== 'finished'} bind:value={child.event} />
            {/if}
            <div class="count">
              <button type="button" class="icon-control" aria-label="Decrease results from {label}" disabled={child.count <= 1} onclick={() => child.count--}>−</button>
              <output aria-label="Results from {label}">{child.count}</output>
              <button type="button" class="icon-control" aria-label="Increase results from {label}" disabled={child.count >= 2_147_483_647} onclick={() => child.count++}>+</button>
            </div>
          {/if}
          {#if leaves.length > 1}
            {@const remove = 'timerId' in child ? `Remove timer: ${durationLabel(child.durationSeconds)}` : `Remove condition: ${label}`}
            <button type="button" class="trash icon-control" aria-label={remove} title={remove}
              onclick={() => group = placeCondition(group, child)}><Icon name="trash" /></button>
          {/if}
        </div>
      {/if}
    {/each}
  </div>
{/snippet}

<div class="tree" class:dragging={drag} style:--levels={levels(group)} bind:this={tree}>
  {@render branch(drag?.group ?? group, 0)}
</div>
{#if additions.length}
  <IconMenu label="Add condition" title="Add condition" class="add-condition" disabled={false} items={additions}>
    <Icon name="plus" />
    {#snippet itemContent(index: number)}
      {@const { label, source, event, outcome } = additions[index]}
      <span title={label}>{#if source}{source.name.trim() || 'Unnamed'} / <span data-verdict={event}>{outcome}</span>{:else}{label}{/if}</span>
      {#if source}<AgentIcon icon={source.icon} color={source.color} />{:else}<Icon name="clock" />{/if}
    {/snippet}
  </IconMenu>
{/if}

<style>
  .tree { min-width: 0; font-size: var(--text-control); container-type: inline-size; }
  .bracket { position: relative; container-type: inline-size; padding-left: min(4%, var(--space-5), 25cqi / var(--levels)); }
  .bracket::before { content: ''; position: absolute; inset: var(--space-3) auto var(--space-3) 0; width: min(2%, var(--space-3));
    border: 1px solid var(--color-text-muted); border-right: 0; border-radius: var(--radius-sm) 0 0 var(--radius-sm); pointer-events: none; }
  .gap, .source, .count { display: flex; align-items: center; }
  .gap, .gap :global(.operator) { color: var(--color-text-secondary); font-size: var(--text-description); font-weight: var(--font-weight-medium); min-height: 1.65rem; }
  .gap :global(.operator) { width: auto; height: auto; padding: 0 var(--space-2); gap: var(--space-1); }
  .condition { display: grid; align-items: center; gap: var(--space-3); min-height: var(--control-height); padding-block: var(--space-2);
    grid-template-columns: minmax(0, 1fr) clamp(var(--verdict-width, 5.5rem), 26cqi, 8rem) max(6.5rem, calc(2 * var(--control-height) + 2.5ch)); }
  .condition.human { --verdict-width: 6.5rem; }
  .condition.jobs { grid-template-columns: minmax(0, 1fr) 5rem clamp(7rem, 27cqi, 10rem); }
  .source { gap: var(--space-2); min-width: 0; }
  .source span { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .condition :global(.ds-select > button) { padding-inline: var(--space-3); gap: var(--space-2); }
  .condition :global(.ds-select > button:disabled) { color: var(--color-text-secondary); opacity: 1; background: transparent; }
  .outcome { overflow-wrap: anywhere; }
  .count { justify-content: space-between; border: var(--border-width) solid var(--border-default); border-radius: var(--radius-sm); }
  .count button { font-size: var(--text-body); }
  output, .progress, .timer-progress { font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
  output { text-align: center; }
  .progress, .timer-progress { color: var(--color-text-secondary); text-align: right; }
  .timer-progress { grid-column: 2 / -1; display: grid; grid-template-columns: auto 1fr; gap: var(--space-2); align-items: center; }
  .timer-progress strong { font-size: var(--text-body); color: var(--color-text-primary); }
  progress { grid-column: 1 / -1; width: 100%; height: 3px; appearance: none; border: 0; border-radius: var(--radius-full);
    background: var(--border-strong); color: inherit; overflow: hidden; }
  progress::-webkit-progress-bar { background: transparent; }
  progress::-webkit-progress-value { background: currentColor; }
  progress::-moz-progress-bar { background: currentColor; }
  .satisfied { color: var(--color-added); }
  :global(.add-condition) { background: var(--color-button); }
  .trash { grid-column: 4; grid-row: 1; justify-self: end; color: var(--color-slop); background: color-mix(in srgb, currentColor 14%, transparent); }
  .trash:hover:not(:disabled) { color: var(--color-slop); background: color-mix(in srgb, currentColor 22%, transparent); }
  .handle { touch-action: none; cursor: grab; color: var(--color-text-muted); width: var(--space-7); }
  .dragging { cursor: grabbing; user-select: none; }
  .dragging :global(*) { pointer-events: none; }
  .lifted { position: relative; z-index: 1; transform: translateY(var(--offset)); background: var(--color-selected);
    outline: 1px solid var(--color-text-muted); box-shadow: var(--shadow-md); border-radius: var(--radius-sm); }
  .lifted::before { content: ''; position: absolute; inset: calc(-4px - var(--offset)) 0 auto; height: 2px; background: var(--color-text-secondary); }
  @container (max-width: 360px) {
    .condition { grid-template-columns: minmax(0, 1fr) var(--verdict-width, 5rem) 5.5rem; gap: var(--space-2); }
    .condition.jobs { grid-template-columns: minmax(0, 1fr) 4rem 6rem; }
    .count button { width: var(--space-8); }
    .source { gap: var(--space-1); }
    .condition :global(.ds-select > button) { padding-inline: var(--space-1); }
  }
  @container (max-width: 310px) {
    .condition:has(.trash) { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); }
    .condition:has(.trash) .source { grid-column: 1 / -1; }
    .trash { grid-column: 3; grid-row: 2; }
  }
  @container (max-width: 260px) {
    .condition, .condition.jobs { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); }
    .source, .timer-progress { grid-column: 1 / -1; }
  }
</style>
