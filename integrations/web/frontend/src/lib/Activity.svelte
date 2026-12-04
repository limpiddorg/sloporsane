<script lang="ts">
  import { onMount } from 'svelte';
  import Button from './Button.svelte';
  import Drawer from './Drawer.svelte';
  import Notice from './Notice.svelte';
  import SafeContent from './SafeContent.svelte';
  import ToolDetails from './ToolDetails.svelte';
  import type { ActivityDetail, ActivitySummary } from './protocol';
  import type { WorkspaceMemory } from './workspace-memory.svelte';
  let { summary, memory, load, onapprove }: {
    summary: ActivitySummary; memory: WorkspaceMemory;
    load: (id: string) => Promise<ActivityDetail[]>; onapprove: () => void;
  } = $props();
  let loading = $state(false);
  let error = $state('');
  let alive = true;
  let records = $derived(memory.details[summary.id]);
  let refusals = $derived(records?.filter((item): item is Extract<ActivityDetail, { kind: 'tool' }> => item.kind === 'tool' && item.refused) ?? []);
  async function details() {
    if (records || loading) return;
    loading = true;
    error = '';
    try {
      const result = await load(summary.id);
      if (alive) memory.details[summary.id] = result;
    } catch (failure) { if (alive) error = failure instanceof Error ? failure.message : 'Details unavailable.'; }
    finally { if (alive) loading = false; }
  }
  onMount(() => {
    if (memory.drawers[summary.id]) void details();
    return () => { alive = false; };
  });
</script>

<Drawer id={summary.id} title="Activity" {loading} open={!!memory.drawers[summary.id]}
  ontoggle={open => { memory.drawers[summary.id] = open; if (open) void details(); }}>
  {#if error}<Notice tone="error" title={error} /><Button onclick={details}>Retry details</Button>{/if}
  {#if records}
    {#if refusals.length}
      <h3 class="refused-heading">Refused tools</h3>
      {#each refusals as tool (tool.id)}<ToolDetails {tool} scope={summary.id} {memory} refusal {onapprove} />{/each}
      <hr /><h3>History</h3>
    {/if}
    {#each records as record (record.id)}
      {#if record.kind === 'tool'}
        <ToolDetails tool={record} scope={summary.id} {memory} {onapprove} />
      {:else}
        <Drawer id={`${summary.id}/${record.id}`} title={record.kind === 'compaction' ? 'Compaction' : 'Reasoning'}
          tone={record.kind === 'compaction' ? 'error' : 'neutral'} open={!!memory.drawers[`${summary.id}/${record.id}`]}
          ontoggle={open => memory.drawers[`${summary.id}/${record.id}`] = open}>
          <SafeContent html={record.html} />
        </Drawer>
      {/if}
    {/each}
  {/if}
</Drawer>
