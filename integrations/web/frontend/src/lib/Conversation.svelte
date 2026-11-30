<script lang="ts">
  import Activity from './Activity.svelte';
  import Drawer from './Drawer.svelte';
  import ObjectivePlan from './ObjectivePlan.svelte';
  import SafeContent from './SafeContent.svelte';
  import type { ActivityDetail, ConversationRecord } from './protocol';
  import type { WorkspaceMemory } from './workspace-memory.svelte';
  let { records, memory, load, onimplementation, onunavailable }: {
    records: ConversationRecord[]; memory: WorkspaceMemory; load: (id: string) => Promise<ActivityDetail[]>;
    onimplementation: () => void; onunavailable: (action: 'implement' | 'approve') => void;
  } = $props();
</script>

<div class="conversation">
  {#each records as record (record.id)}
    <div class="conversation-record" data-message-id={record.id}>
      {#if record.kind === 'activity' && record.detail}
        <Activity summary={record.detail} {memory} {load} onapprove={() => onunavailable('approve')} />
      {:else if record.kind === 'compaction'}
        <Drawer id={record.id} title="Compaction" tone="error" open={!!memory.drawers[record.id]}
          ontoggle={open => memory.drawers[record.id] = open}><SafeContent html={record.html} /></Drawer>
      {:else}
        <article class="conversation-message" class:user-message={record.role === 'user'} aria-label={record.role === 'user' ? 'User message' : 'Assistant message'}>
          <strong>{record.role === 'user' ? 'You' : 'Assistant'}</strong>
          <SafeContent html={record.html} />
        </article>
        {#if record.objective}
          <ObjectivePlan plan={record.objective} turn={record.id} {memory} {onimplementation} onunavailable={() => onunavailable('implement')} />
        {/if}
        {#if record.footer}<p class="message-footer secondary">{record.footer}</p>{/if}
      {/if}
    </div>
  {:else}<p class="secondary">An empty local preview. Write a draft; sending remains unavailable.</p>{/each}
</div>
