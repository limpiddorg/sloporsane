<script lang="ts">
  import type { Snippet } from 'svelte';
  import LiveConversation from './LiveConversation.svelte';
  import type { TurnPreview } from './turnFiles';
  import ReadingPane from './ReadingPane.svelte';
  import LoadingBuoy from './ui/LoadingBuoy.svelte';
  import type { DaemonConnection, Payload, RecordMessage } from './daemon';
  import { subsessionItem } from './subsessionDrawers';

  let { connection, sessionId, turn, item, info, fileKey, onpreview, attention, desktopRow, summary, onjob, hidden = false }: {
    summary?: Payload; onjob?: (turn: string, job: Payload) => void; hidden?: boolean;
    desktopRow: Snippet;
    connection: DaemonConnection; sessionId: string; turn: string; item: Payload; info: Payload;
    fileKey?: string; onpreview?: (preview: TurnPreview) => void; attention: boolean;
  } = $props();
  const positions = new Map();
  let records = $state<RecordMessage[]>([]);
  let error = $state('');
  let revision = $state(-1);
  let loading = $state(false);
  const startedAt = $derived(Date.now() - item.duration_ms);
  $effect(() => {
    if (!hidden && !loading && revision !== item.revision) void refresh(item.id, item.revision);
  });
  async function refresh(groupId: string, version: number) {
    loading = true;
    try {
      const page = await connection.request('session.subsession', { sessionId, anchor: turn, groupId, offset: records.length });
      records = [...records, ...page.records]; error = '';
    } catch (failure) { error = String(failure); }
    finally { revision = version; loading = false; }
  }
  function readJob(anchor: string, id: string) {
    const source = anchor === turn ? summary : records.find(record => record.subsessions?.turn === anchor)?.subsessions;
    const job = subsessionItem(source, id);
    if (job) onjob?.(anchor, job);
  }
</script>

<div class="discussion-column subsession-reader" inert={hidden} style:display={hidden ? 'none' : undefined}>
  <ReadingPane viewKey={item.id} {positions} label="Subsession history">
    <LiveConversation {records} {connection} {sessionId} {fileKey} {onpreview} {startedAt}
      info={{ workspace: info.workspace, model: info.execution_model || info.model, reasoning: info.execution_reasoning || info.reasoning }}
      child={{ id: item.id, summary }} onread={onjob && readJob} readonly groupAssistant bundleActivities generating={item.running} />
    {#if error}<p role="alert">{error}</p>{:else if loading && !records.length}<p>Loading…</p>{/if}
    {#if !hidden}{@render desktopRow()}{/if}
  </ReadingPane>
  {#if attention}<p role="status">Return to the parent conversation to respond to a pending request.</p>{/if}
  {#if item.running}<div class="running" role="status" aria-label="Subsession running"><LoadingBuoy dialog /></div>{/if}
</div>
<style>
  .subsession-reader { position: relative; }
  .subsession-reader :global(.reading-body) { padding-bottom: 4rem; }
  .running { position: absolute; bottom: var(--space-4); right: var(--space-5); pointer-events: none; }
  p { padding: var(--panel-padding); }
</style>
