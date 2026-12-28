<script lang="ts">
  import Disclosure from '../ui/Disclosure.svelte';
  import LoadingBuoy from '../ui/LoadingBuoy.svelte';
  import ExecutionTiming from '../ExecutionTiming.svelte';
  import { statistics } from '../statistics';
  import FlowGraph from './FlowGraph.svelte';
  import { statusLabel, type DiscussionFlow } from './types';

  let { flow, open, vertical = $bindable(false), onchange, onread }: {
    flow: DiscussionFlow; open: boolean; vertical?: boolean; onchange: (open: boolean) => void; onread: (id: string) => void;
  } = $props();
  const startedAt = $derived(Date.now() - flow.duration_ms);
  const blocked = $derived(flow.nodes.filter(node => node.status === 'blocked').map(node => node.name).join(', '));
  let selected = $state('');
  function read(id: string) {
    const job = flow.nodes.find(node => node.id === id)?.job;
    if (!job) return;
    selected = id;
    onread(job.id);
  }
</script>

<Disclosure class="live-activity discussion-flow" {open} {onchange}>
  {#snippet title()}
    Flow{#if flow.running}<LoadingBuoy />{/if}
    <span class="secondary">• {flow.name} • {flow.completed}/{flow.nodes.length} {flow.nodes.length === 1 ? 'job' : 'jobs'}</span>
    <span class="secondary statistics">• {#if flow.running}{#key startedAt}<ExecutionTiming {startedAt} />{/key}{:else}{statistics(flow.duration_ms, null)}{/if}</span>
    {#if flow.status !== 'running' && flow.status !== 'success'}
      <span class="secondary status" data-verdict={flow.status}>• {flow.status === 'paused' && blocked ? `Paused at ${blocked}` : statusLabel(flow.status)}</span>
    {/if}
  {/snippet}
  <FlowGraph {flow} {selected} bind:vertical onSelect={read} />
</Disclosure>

<style>
  :global(.live-activity.discussion-flow > button .disclosure-title) { white-space: normal; }
  :global(.live-activity.discussion-flow .ds-disclosure-body) { margin-left: var(--activity-indent, 0px); padding-left: 0; border-left: none; }
  .statistics, .status { display: inline-block; }
</style>
