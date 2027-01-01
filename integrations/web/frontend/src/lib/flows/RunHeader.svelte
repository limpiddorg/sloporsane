<script lang="ts">
  import Icon from '../ui/Icon.svelte';
  import IconMenu from '../ui/IconMenu.svelte';
  import Button from '../Button.svelte';
  import FlowSignals from './FlowSignals.svelte';
  import { conditionSuffix, runDestination, runNumberLabel, runStatusLabel, type FlowRun } from './types';

  let { run, task, inputs, outputs, disabled, canChooseSession, fromInbox, onOpen, onBack, onFork }: {
    run: FlowRun; task?: string; inputs: FlowRun[]; outputs: FlowRun[]; disabled: boolean;
    fromInbox: boolean; canChooseSession: boolean;
    onOpen: (run: FlowRun) => void; onBack: () => void; onFork?: () => void;
  } = $props();
  function items(runs: FlowRun[], group: string, icon: 'chevronLeft' | 'chevronRight') {
    return runs.map(item => {
      const suffix = icon === 'chevronLeft' ? conditionSuffix(run.conditionSources, item.id) : conditionSuffix(item.conditionSources, run.id);
      const name = `${item.agentName} ${runNumberLabel(item)}${item.manual ? ' · Manual' : ''}${suffix}`;
      const label = `${name} · ${item.humanValidation || item.crewmateCheck || item.switchNode ? runStatusLabel(item) : item.status}`;
      return { item, group, icon, disabled: !runDestination(item), onselect: () => onOpen(item), name, label };
    });
  }
  const links = $derived([...items(inputs, 'Triggered by', 'chevronLeft'), ...items(outputs, 'Triggered', 'chevronRight')]);
  const back = $derived(fromInbox ? 'Back to Inbox' : 'Back to flow');
</script>

<header class="run-heading">
  <button class="icon-control" aria-label={back} title={back} onclick={onBack}><Icon name="chevronLeft" /></button>
  <FlowSignals {run} />
  <h1 class="session-title"><span class="agent-name">{run.agentName}</span> <span class="secondary">{runNumberLabel(run)}{run.manual ? ' · Manual' : ''}</span></h1>
  <div class="actions">
    <IconMenu label="Triggers" class="triggers" items={links} disabled={!canChooseSession || !links.length} align="end">
      {#snippet itemContent(index)}
        {@const link = links[index]}
        <span class="trigger-job" title={link.label}><FlowSignals run={link.item} /><span class="agent-name">{link.name}</span></span>
      {/snippet}
      Triggers <Icon name="chevronDown" size="sm" />
    </IconMenu>
    <Button disabled={disabled || !onFork} aria-label="Fork to chat" title="Fork to chat" onclick={onFork}>
      <Icon name="branch" /><span class="fork-label">Fork to chat</span>
    </Button>
  </div>
</header>
{#if run.humanValidation && !run.validationContext}
  <div class="validation-task">
    <strong title={task}>{task || `Task #${run.taskId}`}</strong>
    <span class="secondary">Chat from {run.sourceName}</span>
  </div>
{/if}

<style>
  .run-heading, .actions, .trigger-job { display: flex; align-items: center; gap: var(--space-2); }
  .run-heading {
    --inset: max(var(--panel-padding), calc((100% - var(--conversation-max-width)) / 2));
    flex: none; margin-inline: var(--inset);
    padding-block: var(--space-6); border-bottom: var(--border-width) solid var(--border-subtle);
  }
  .validation-task {
    display: flex; flex-wrap: wrap; align-items: baseline; gap: var(--space-2);
    padding: var(--space-2) max(var(--panel-padding), calc((100% - var(--conversation-max-width)) / 2));
    border-bottom: var(--border-width) solid var(--border-subtle);
  }
  .validation-task strong { flex: 1 1 12rem; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .validation-task .secondary { font-size: var(--text-control); overflow-wrap: anywhere; }
  .session-title { display: flex; align-items: baseline; gap: var(--space-3); min-width: 0; }
  .agent-name { flex: auto; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; }
  .session-title .secondary { flex: none; }
  .actions { margin-left: auto; flex: none; }
  .actions :global(.triggers) { width: auto; font-size: var(--text-control); padding-inline: var(--control-padding-x); gap: var(--space-2); }
  @media (min-width: 701px) {
    /* Leave room for the version in the top right until the margin is wide enough. */
    .run-heading { padding-right: max(0px, calc(6rem - var(--inset))); }
  }
  @container workspace (max-width: 650px) {
    .run-heading { --inset: var(--space-3); padding-block: var(--space-3); gap: var(--space-1); }
    .fork-label { display: none; }
    .session-title { font-size: var(--text-body); }
  }
  @container workspace (max-width: 460px) {
    .run-heading { flex-wrap: wrap; }
    .session-title { flex: 1 1 55%; }
  }
</style>
