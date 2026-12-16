<script lang="ts">
  import { tick } from 'svelte';
  import Button from './Button.svelte';
  import FeatureDialog from './FeatureDialog.svelte';
  import LiveConversation from './LiveConversation.svelte';
  import type { DaemonConnection, Payload, RecordMessage } from './daemon';

  let { connection, sessionId, turn, item, onback }: {
    connection: DaemonConnection; sessionId: string; turn: string; item: Payload; onback: () => void;
  } = $props();
  let records = $state<RecordMessage[]>([]);
  let error = $state('');
  let viewport: HTMLDivElement;
  let revision = $state(-1);
  let loading = $state(false);
  $effect(() => {
    if (!loading && revision !== item.revision) void refresh(item.id, item.revision);
  });
  async function refresh(groupId: string, version: number) {
    loading = true;
    try {
      const page = await connection.request('session.subsession', { sessionId, anchor: turn, groupId, offset: records.length });
      if (!viewport) return;
      const follow = viewport.scrollHeight - viewport.scrollTop - viewport.clientHeight < 4;
      records = [...records, ...page.records]; error = '';
      await tick();
      if (follow && viewport) viewport.scrollTop = viewport.scrollHeight;
    } catch (failure) { error = String(failure); }
    finally { revision = version; loading = false; }
  }
</script>

<FeatureDialog title={item.name} wide showClose={false} onclose={onback}>
  <div class="reader" bind:this={viewport}>
    <LiveConversation {records} {connection} {sessionId} child readonly groupAssistant bundleActivities generating={item.running} />
    {#if error}<p role="alert">{error}</p>{:else if loading && !records.length}<p>Loading…</p>{/if}
  </div>
  {#snippet actions()}<Button onclick={onback}>Back</Button>{/snippet}
</FeatureDialog>
<style>
  .reader { height: 65dvh; overflow-y: auto; overscroll-behavior: contain; }
</style>
