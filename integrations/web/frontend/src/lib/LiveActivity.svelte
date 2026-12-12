<script lang="ts">
  import Button from './Button.svelte';
  import SafeContent from './SafeContent.svelte';
  import Disclosure from './ui/Disclosure.svelte';
  import ActivityIndicators from './ui/ActivityIndicators.svelte';
  import ToolDetails from './LiveToolDetails.svelte';
  import ToolTitle from './LiveToolTitle.svelte';
  import { statistics } from './statistics';
  import { activityKinds, score, toolName } from './activity';
  import { renderMarkdown } from './markdown';
  import type { DaemonConnection, Payload, RecordMessage } from './daemon';
  let { record, inline, connection, sessionId, readonly = false, measured = true }: {
    record: RecordMessage; inline?: Payload[]; connection: DaemonConnection; sessionId: string; readonly?: boolean; measured?: boolean;
  } = $props();
  let fetched = $state<Payload[] | null>(null);
  let loaded = $state<Record<number, Payload>>({});
  let loadingDetails = $state<number[]>([]);
  let detailErrors = $state<Record<number, string>>({});
  let approvals = $state<Record<string, boolean>>({});
  let approving = $state('');
  let approvalError = $state('');
  let error = $state('');
  let loading = $state(false);
  let entries: Payload[] | null = $derived(inline ?? record.activities ?? fetched);
  let summary = $derived(measured ? statistics(record.duration_ms ?? record.metadata?.duration_ms, record.model_call) : '');
  let items = $derived((entries ?? []).map((entry, index) => {
    const id = entry.activityIndex ?? index;
    return { id, item: loaded[id] ?? entry };
  }));
  let refusals = $derived(items.filter(({ item }) => item.result?.metadata?.permissions?.some((permission: Payload) => permission.decision === 'ai_refused')));
  async function load() {
    if (entries || loading) return;
    error = ''; loading = true;
    try {
      const result = await connection.request('session.activities', { sessionId, groupId: record.id });
      fetched = result.records[0].activities;
    } catch (failure) { error = String(failure); }
    finally { loading = false; }
  }
  async function detail(index: number) {
    if (inline || loaded[index] || loadingDetails.includes(index)) return;
    detailErrors[index] = ''; loadingDetails = [...loadingDetails, index];
    try {
      const result = await connection.request('session.activity_detail', { sessionId, groupId: record.id, activityIndex: index });
      loaded[index] = result.records[0].activities[0];
    } catch (failure) { detailErrors[index] = String(failure); }
    finally { loadingDetails = loadingDetails.filter(value => value !== index); }
  }
  async function approve(id: string, approved: boolean) {
    if (readonly || !id || approving) return;
    approvalError = ''; approving = id;
    try {
      await connection.request('permission.manual', { sessionId, refusedMessageId: id, approved });
      approvals[id] = approved;
    } catch (failure) { approvalError = String(failure); }
    finally { approving = ''; }
  }
</script>

{#snippet detailState(id: number)}
  {#if detailErrors[id]}<p role="alert">{detailErrors[id]}</p><Button onclick={() => detail(id)}>Retry details</Button>
  {:else}<p class="secondary">Loading details…</p>{/if}
{/snippet}

<Disclosure class="live-activity" onchange={open => { if (open) void load(); }}>
  {#snippet title()}Activity · {record.count ?? entries?.length ?? 0}{#if summary}{inline ? ' · ' : ' '}<span class="statistics">{summary}</span>{/if}{#if loading}{' · Loading…'}{/if}{/snippet}
  {#snippet indicators()}<ActivityIndicators kinds={activityKinds(items.map(({ item }) => item), record.kinds)} />{/snippet}
  {#if error}<p role="alert">{error}</p><Button onclick={load}>Retry</Button>{/if}
  {#if refusals.length}<h3 class="refusals-heading">Refused tools</h3>
    {#each refusals as { id, item } (id)}
      {@const metadata = item.result.metadata}
      {@const refusedId = metadata.refused_message_id}
      {@const approved = approvals[refusedId] ?? metadata.manually_approved}
      {@const percentage = score(metadata.permissions.findLast((permission: Payload) => permission.decision === 'ai_refused')?.confidence)}
      <Disclosure class={approved ? 'activity-approved' : 'activity-error'}
        title={`${toolName(item.toolName, metadata)} • ${percentage ? `Confidence ${percentage}` : 'Confidence unavailable'}${approved ? ' -> Manually approved' : ''}`}
        onchange={open => { if (open) void detail(id); }}>
        {#if inline || loaded[id]}
          <ToolDetails tool={item.toolName} args={item.arguments} argumentsOnly />
          {#if metadata.refused_action}
            <p class="secondary">Working directory: {metadata.refused_action.working_directory}<br />Permission workspace: {metadata.refused_action.workspace}</p>
          {/if}
          {#if !readonly}
            <Button disabled={!refusedId || !!approving} onclick={() => approve(refusedId, !approved)}>{approved ? 'Revoke approval' : 'Approve'}</Button>
            {#if !refusedId}<p>This older refusal has no saved authorization target.</p>{/if}
          {/if}
        {:else}{@render detailState(id)}{/if}
      </Disclosure>
    {/each}
    {#if approvalError}<p role="alert">{approvalError}</p>{/if}
    <hr /><h3 class="history-heading">History</h3>
  {/if}
  {#each items as { id, item } (id)}
    {#if item.toolName === 'read'}
      <div class="activity-read"><ToolTitle {item} /></div>
    {:else}
      <Disclosure class={item.kind === 'reasoning' ? 'activity-reasoning' : item.toolName === 'skill' || item.skill_script ? 'activity-skill' : 'activity-tool'}
        onchange={open => { if (open) void detail(id); }}>
        {#snippet title()}{#if item.kind === 'reasoning'}Reasoning{:else}<ToolTitle {item} />{/if}{/snippet}
        {#if inline || loaded[id]}
          {#if item.kind === 'reasoning'}<SafeContent html={renderMarkdown(item.text ?? '')} />
          {:else}<ToolDetails tool={item.toolName ?? 'tool'} args={item.arguments} result={item.result} />{/if}
        {:else}{@render detailState(id)}{/if}
      </Disclosure>
    {/if}
  {/each}
</Disclosure>
<style>
  .refusals-heading { color: var(--color-refused); }
  .history-heading { color: var(--color-attention); }
</style>
