<script lang="ts">
  import Icon from '../ui/Icon.svelte';
  import IconMenu from '../ui/IconMenu.svelte';
  import Button from '../Button.svelte';
  import LoadingBuoy from '../ui/LoadingBuoy.svelte';
  import { runNumberLabel, type FlowRun } from './types';

  let { run, inputs, outputs, disabled, onOpen, onBack, onFork }: {
    run: FlowRun; inputs: FlowRun[]; outputs: FlowRun[]; disabled: boolean;
    onOpen: (run: FlowRun) => void; onBack: () => void; onFork?: () => void;
  } = $props();
  function items(runs: FlowRun[], group: string, icon: 'chevronLeft' | 'chevronRight') {
    return runs.map(item => ({ group, icon, disabled: !item.sessionId, onselect: () => onOpen(item),
      label: `${item.agentName} ${runNumberLabel(item)}${item.manual ? ' · Manual' : ''} · ${item.status}` }));
  }
  const links = $derived([...items(inputs, 'Triggered by', 'chevronLeft'), ...items(outputs, 'Triggered', 'chevronRight')]);
</script>

<header class="run-heading">
  <button class="icon-control" aria-label="Back to flow" title="Back to flow" onclick={onBack}><Icon name="chevronLeft" /></button>
  <h1 class="session-title"><span class="agent-name">{run.agentName}</span> <span class="secondary">{runNumberLabel(run)}{run.manual ? ' · Manual' : ''}</span></h1>
  {#if run.status === 'running'}<LoadingBuoy />{/if}
  <div class="actions">
    <IconMenu label="Triggers" class="triggers" items={links} disabled={disabled || !links.length} align="end">
      Triggers <Icon name="chevronDown" size="sm" />
    </IconMenu>
    <Button variant="ghost" disabled={disabled || !onFork} aria-label="Fork to chat" title="Fork to chat" onclick={onFork}>
      <Icon name="branch" /><span>Fork to chat</span>
    </Button>
  </div>
</header>

<style>
  .run-heading, .actions { display: flex; align-items: center; gap: var(--space-2); }
  .run-heading { flex: none; padding: var(--space-4) 6rem var(--space-3) var(--panel-padding); }
  .run-heading :global(.buoy-slot) { color: var(--color-text-secondary); }
  .session-title { display: flex; gap: var(--space-1); min-width: 0; }
  .agent-name { overflow: hidden; text-overflow: ellipsis; }
  .session-title .secondary { flex: none; }
  .actions { margin-left: auto; flex: none; }
  .actions :global(.triggers) { width: auto; font-size: var(--text-control); padding-inline: var(--control-padding-x); gap: var(--space-2); }
  @container workspace (max-width: 650px) {
    .run-heading { padding: var(--space-2); gap: var(--space-1); }
    .actions span { display: none; }
    .session-title { font-size: var(--text-body); }
  }
</style>
