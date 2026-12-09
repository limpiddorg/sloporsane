<script lang="ts">
  import Button from './Button.svelte';
  import Icon from './ui/Icon.svelte';
  import SafeContent from './SafeContent.svelte';
  import Disclosure from './ui/Disclosure.svelte';
  import ActivityIndicators from './ui/ActivityIndicators.svelte';
  import ToolDetails from './LiveToolDetails.svelte';
  import { statistics } from './statistics';
  import { activityKinds } from './activity';
  import { renderMarkdown } from './markdown';
  import type { DaemonConnection, Payload, RecordMessage } from './daemon';
  let { record, connection, sessionId, readonly = false }: { record: RecordMessage; connection: DaemonConnection; sessionId: string; readonly?: boolean } = $props();
  let entries = $state<Payload[] | null>(null);
  let loaded = $state<Record<number, Payload>>({});
  let openReads = $state<number[]>([]);
  let error = $state('');
  let loading = $state(false);
  let summary = $derived(statistics(record.duration_ms ?? record.metadata?.duration_ms, record.model_call));
  let refusals = $derived((entries ?? []).map((entry, index) => ({ index: entry.activityIndex ?? index, item: loaded[entry.activityIndex ?? index] ?? entry }))
    .filter(({ item }) => item.result?.metadata?.permissions?.some((permission: Payload) => permission.decision === 'ai_refused')));
  async function load() {
    if (entries || loading) return;
    loading = true;
    try {
      if (record.activities) entries = record.activities;
      else {
        const result = await connection.request('session.activities', { sessionId, groupId: record.id });
        entries = result.records[0].activities;
      }
    } catch (failure) { error = String(failure); }
    finally { loading = false; }
  }
  async function detail(index: number) {
    if (loaded[index]) return;
    try {
      const result = await connection.request('session.activity_detail', { sessionId, groupId: record.id, activityIndex: index });
      loaded = { ...loaded, [index]: result.records[0].activities[0] };
    } catch (failure) { error = String(failure); }
  }
  async function approve(item: Payload, approved: boolean) {
    try {
      await connection.request('permission.manual', { sessionId, refusedMessageId: item.result.metadata.refused_message_id, approved });
      loaded = Object.fromEntries(Object.entries(loaded).map(([key, value]) => [key, value.result?.metadata?.refused_message_id === item.result.metadata.refused_message_id ?
        { ...value, result: { ...value.result, metadata: { ...value.result.metadata, manually_approved: approved } } } : value]));
    } catch (failure) { error = String(failure); }
  }
</script>

<Disclosure class="live-activity" onchange={open => { if (open) void load(); }}>
  {#snippet title()}Activity · {record.count ?? record.activities?.length ?? 0}{#if summary}{' '}<span class="statistics">{summary}</span>{/if}{#if loading}{' · Loading…'}{/if}{/snippet}
  {#snippet indicators()}<ActivityIndicators kinds={activityKinds(record.activities ?? entries ?? [], record.kinds)} />{/snippet}
  {#if error}<p role="alert">{error}</p><Button onclick={load}>Retry</Button>{/if}
  {#if refusals.length}<h3>Refused tools</h3>
    {#each refusals as refused}
      {@const metadata = refused.item.result.metadata}
      {@const score = metadata.permissions.filter((permission: Payload) => permission.decision === 'ai_refused').at(-1)?.confidence}
      <Disclosure title={`${refused.item.toolName} · ${typeof score === 'number' ? `Recorded AI score ${(score * 100).toLocaleString()}%` : 'Confidence unavailable'}${metadata.manually_approved ? ' · Manually approved' : ''}`}
        onchange={open => { if (open) void detail(refused.index); }}>
        <p>Approval does not execute this action or override Sane restrictions.</p>
        <Button disabled={readonly || !metadata.refused_message_id || !loaded[refused.index]} onclick={() => approve(refused.item, !metadata.manually_approved)}>{metadata.manually_approved ? 'Revoke approval' : 'Approve exact action'}</Button>
      </Disclosure>
    {/each}
    <hr /><h3>History</h3>
  {/if}
  {#each entries ?? [] as entry, index}
    {@const item = loaded[entry.activityIndex ?? index] ?? entry}
    {#if item.toolName === 'read'}
      <button type="button" class="activity-read" title={item.arguments?.filePath ?? ''} aria-expanded={openReads.includes(index)}
        onclick={() => { openReads = openReads.includes(index) ? openReads.filter(value => value !== index) : [...openReads, index]; if (openReads.includes(index)) void detail(entry.activityIndex ?? index); }}>
        <span class="disclosure-chevron" class:expanded={openReads.includes(index)}><Icon name="chevronRight" size="sm" /></span><span class="activity-read-label">read</span><span class="activity-path">{item.arguments?.filePath ?? ''}</span><span class:error={item.result?.isError}>{item.result?.isError ? 'Error' : 'Complete'}</span>
      </button>
      {#if openReads.includes(index)}{#if loaded[entry.activityIndex ?? index]}<ToolDetails tool={item.toolName} args={item.arguments} result={item.result} />{:else}<p>Loading details…</p>{/if}{/if}
    {:else}
      <Disclosure class={item.kind === 'reasoning' ? 'activity-reasoning' : item.result?.isError ? 'activity-error' : item.toolName === 'skill' ? 'activity-skill' : 'activity-tool'} title={item.kind === 'reasoning' ? 'Reasoning' : `${item.toolName ?? 'Tool'} · ${item.arguments?.mainCommand ?? item.arguments?.pattern ?? item.arguments?.filePath ?? item.arguments?.name ?? ''}`} onchange={open => { if (open) void detail(entry.activityIndex ?? index); }}>
        {#if loaded[entry.activityIndex ?? index]}
          {#if item.kind === 'reasoning'}<SafeContent html={renderMarkdown(item.text ?? '')} />
          {:else}<ToolDetails tool={item.toolName} args={item.arguments} result={item.result} />
            {#if !readonly && item.result?.metadata?.refused_message_id}
              <Button onclick={() => approve(item, !item.result.metadata.manually_approved)}>{item.result.metadata.manually_approved ? 'Revoke approval' : 'Approve exact action'}</Button>
              <p class="secondary">Approval does not execute this action or override Sane restrictions.</p>
            {/if}
          {/if}
        {:else}<p class="secondary">Loading details…</p>{/if}
      </Disclosure>
    {/if}
  {/each}
</Disclosure>
<style>button.activity-read { width: 100%; border: 0; background: transparent; padding-block: 0; text-align: left; cursor: pointer; }</style>
