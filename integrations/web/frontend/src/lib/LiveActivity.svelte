<script lang="ts">
  import Button from './Button.svelte';
  import SafeContent from './SafeContent.svelte';
  import Disclosure from './ui/Disclosure.svelte';
  import ActivityIndicators from './ui/ActivityIndicators.svelte';
  import ToolDetails from './LiveToolDetails.svelte';
  import LiveToolTitle from './LiveToolTitle.svelte';
  import { statistics } from './statistics';
  import { activityKinds, scorePercent, toolActivity } from './activity';
  import { renderMarkdown } from './markdown';
  import type { DaemonConnection, Payload, RecordMessage } from './daemon';
  let { record, connection, sessionId, readonly = false, raw, traces }: {
    record: RecordMessage; connection: DaemonConnection; sessionId: string; readonly?: boolean;
    raw?: Payload[]; traces?: Map<string, Payload[]>;
  } = $props();
  let fetched = $state<Payload[] | null>(null);
  let entries: Payload[] | null = $derived(raw ?? record.activities ?? fetched);
  let loaded = $state<Record<number, Payload>>({});
  let approvals = $state<Record<string, boolean>>({});
  let error = $state('');
  let loading = $state(false);
  let summary = $derived(statistics(record.duration_ms ?? record.metadata?.duration_ms, record.model_call));
  let refusals = $derived((entries ?? []).map((entry, index) => ({ index: entry.activityIndex ?? index, item: loaded[entry.activityIndex ?? index] ?? entry }))
    .filter(({ item }) => item.result?.metadata?.permissions?.some((permission: Payload) => permission.decision === 'ai_refused')));
  async function load() {
    if (entries || loading) return;
    loading = true; error = '';
    try {
      const result = await connection.request('session.activities', { sessionId, groupId: record.id });
      fetched = result.records[0].activities;
    } catch (failure) { error = String(failure); }
    finally { loading = false; }
  }
  async function detail(index: number) {
    if (raw || loaded[index]) return;
    error = '';
    try {
      const result = await connection.request('session.activity_detail', { sessionId, groupId: record.id, activityIndex: index });
      loaded = { ...loaded, [index]: result.records[0].activities[0] };
    } catch (failure) { error = String(failure); }
  }
  async function approve(item: Payload, approved: boolean) {
    try {
      const refusedMessageId = item.result.metadata.refused_message_id;
      await connection.request('permission.manual', { sessionId, refusedMessageId, approved });
      approvals = { ...approvals, [refusedMessageId]: approved };
    } catch (failure) { error = String(failure); }
  }
</script>

<Disclosure class="live-activity" onchange={open => { if (open) void load(); }}>
  {#snippet title()}Activity · {record.count ?? entries?.length ?? 0}{#if summary}{raw ? ' · ' : ' '}<span class="statistics">{summary}</span>{/if}{#if loading}{' · Loading…'}{/if}{/snippet}
  {#snippet indicators()}<ActivityIndicators kinds={activityKinds(entries ?? [], record.kinds)} />{/snippet}
  {#if error}<p role="alert">{error}</p>{#if !entries}<Button onclick={load}>Retry</Button>{/if}{/if}
  {#if refusals.length}<h3 class="activity-heading">Refused tools</h3>
    {#each refusals as refused (refused.index)}
      {@const metadata = refused.item.result.metadata}
      {@const score = scorePercent(metadata.permissions.filter((permission: Payload) => permission.decision === 'ai_refused').at(-1)?.confidence)}
      {@const approved = Object.hasOwn(approvals, metadata.refused_message_id) ? approvals[metadata.refused_message_id] : !!metadata.manually_approved}
      <Disclosure
        onchange={open => { if (open) void detail(refused.index); }}>
        {#snippet title()}<span class:approved class="refusal-title">{toolActivity(refused.item).name} • {score ? `Confidence ${score}` : 'Confidence unavailable'}{approved ? ' → Manually approved' : ''}</span>{/snippet}
        {#if raw || loaded[refused.index]}
          {@const view = toolActivity(refused.item)}
          <ToolDetails tool={view.tool} args={view.args} result={refused.item.result} />
        {/if}
        <p>Approval does not execute this action or override Sane restrictions.</p>
        <Button disabled={readonly || !metadata.refused_message_id || (!raw && !loaded[refused.index])} onclick={() => approve(refused.item, !approved)}>{approved ? 'Revoke approval' : 'Approve'}</Button>
      </Disclosure>
    {/each}
    <hr /><h3 class="activity-heading">History</h3>
  {/if}
  {#each entries ?? [] as entry, index}
    {@const item = loaded[entry.activityIndex ?? index] ?? entry}
    {@const trace = traces?.get(item.callId) ?? []}
    {@const view = toolActivity(item, trace)}
      <Disclosure class={item.kind === 'reasoning' ? 'activity-reasoning' : view.tool === 'read' ? 'activity-read-tool' : view.tool === 'skill' ? 'activity-skill' : 'activity-tool'} onchange={open => { if (open) void detail(entry.activityIndex ?? index); }}>
        {#snippet title()}{#if item.kind === 'reasoning'}Reasoning{:else}<LiveToolTitle {item} {trace} />{/if}{/snippet}
        {#if raw || loaded[entry.activityIndex ?? index]}
          {#if item.kind === 'reasoning'}<SafeContent html={renderMarkdown(item.text ?? '')} />
          {:else}<ToolDetails tool={view.tool} args={view.args} result={item.result} />{/if}
        {:else}<p class="secondary">{error ? 'Details unavailable. Reopen to retry.' : 'Loading details…'}</p>{/if}
      </Disclosure>
  {/each}
</Disclosure>
<style>
  .activity-heading, .refusal-title { color: var(--color-error); }
  .refusal-title.approved { color: var(--color-success); }
</style>
