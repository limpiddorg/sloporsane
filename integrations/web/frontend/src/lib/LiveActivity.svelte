<script lang="ts">
  import Button from './Button.svelte';
  import SafeContent from './SafeContent.svelte';
  import Disclosure from './ui/Disclosure.svelte';
  import ActivityIndicators from './ui/ActivityIndicators.svelte';
  import { duration, loop } from './ui/motion';
  import ExecutionTiming from './ExecutionTiming.svelte';
  import ToolDetails from './LiveToolDetails.svelte';
  import ToolTitle from './LiveToolTitle.svelte';
  import { aggregateModelCalls, statistics } from './statistics';
  import { activityKinds, score, toolName, type ActivitySource } from './activity';
  import { renderMarkdown } from './markdown';
  import type { DaemonConnection, Payload } from './daemon';
  let { sources, connection, sessionId, readonly = false, active = false, startedAt = 0, open, onchange }: {
    open: boolean; onchange: (expanded: boolean) => void;
    active?: boolean; startedAt?: number;
    sources: ActivitySource[]; connection: DaemonConnection; sessionId: string; readonly?: boolean;
  } = $props();
  let fetched = $state<Record<string, Payload[]>>({});
  let loaded = $state<Record<string, Payload>>({});
  let loadingDetails = $state<string[]>([]);
  let detailErrors = $state<Record<string, string>>({});
  let approvals = $state<Record<string, boolean>>({});
  let approving = $state('');
  let approvalError = $state('');
  let error = $state('');
  let loading = $state(false);
  const groups = $derived(sources.map(({ record, inline }) => ({ record, inline,
    entries: (inline ?? record.activities ?? fetched[record.id]) as Payload[] | undefined })));
  const count = $derived(groups.reduce((sum, { record, entries }) => sum + (record.count ?? entries?.length ?? 0), 0));
  const clockStart = $derived(active ? startedAt || Date.now() : 0);
  const records = $derived(sources.filter(source => source.measured || sources.length > 1).map(source => source.record));
  const model = $derived(aggregateModelCalls(records.map(record => record.model_call)));
  const summary = $derived.by(() => {
    const durations = records.map(record => record.duration_ms ?? record.metadata?.duration_ms).filter(Number.isFinite);
    return statistics(durations.length ? durations.reduce((sum, value) => sum + value, 0) : undefined, model);
  });
  function centerHelm(node: HTMLElement) {
    const matrix = new DOMMatrixReadOnly(getComputedStyle(node).transform);
    const angle = Math.atan2(matrix.b, matrix.a) * 180 / Math.PI;
    return { duration: duration(node, 'helm-settle-duration', 'helm'),
      css: (t: number) => `transform:rotate(${t * angle}deg);opacity:${t}` };
  }
  const items = $derived(groups.flatMap(({ record, entries, inline }) => (entries ?? []).map((entry, index) => {
    const activityIndex = entry.activityIndex ?? index;
    const id = `${record.id}/${activityIndex}`;
    return { id, groupId: record.id, activityIndex, inline, item: loaded[id] ?? entry };
  })));
  let refusals = $derived(items.filter(({ item }) => item.result?.metadata?.permissions?.some((permission: Payload) => permission.decision === 'ai_refused')));
  const missing = $derived(groups.find(group => !group.entries)?.record.id);
  $effect(() => { if (open && missing && !loading && !error) void load(); });
  async function load() {
    const groupId = missing;
    if (!groupId || loading) return;
    error = ''; loading = true;
    try {
      const result = await connection.request('session.activities', { sessionId, groupId });
      fetched[groupId] = result.records[0].activities ?? [];
    } catch (failure) { error = String(failure); }
    finally { loading = false; }
  }
  async function detail(id: string) {
    const entry = items.find(item => item.id === id);
    if (!entry || entry.inline || loaded[id] || loadingDetails.includes(id)) return;
    detailErrors[id] = ''; loadingDetails = [...loadingDetails, id];
    try {
      const result = await connection.request('session.activity_detail', { sessionId, groupId: entry.groupId, activityIndex: entry.activityIndex });
      loaded[id] = result.records[0].activities[0];
    } catch (failure) { detailErrors[id] = String(failure); }
    finally { loadingDetails = loadingDetails.filter(value => value !== id); }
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

{#snippet detailState(id: string)}
  {#if detailErrors[id]}<p role="alert">{detailErrors[id]}</p><Button onclick={() => detail(id)}>Retry details</Button>
  {:else}<p class="secondary">Loading details…</p>{/if}
{/snippet}

<Disclosure class="live-activity" {open} {onchange}>
  {#snippet title()}
    <span class="activity-label">Activity</span>{#if active}<span class="helm-slot">
      <span class="helm" aria-hidden="true" use:loop={{ kind: 'helm', active: true }} out:centerHelm>
        <svg viewBox="-50 -50 100 100" fill="currentColor">
          {#each [0,45,90,135,180,225,270,315] as angle}
            <path transform="rotate({angle})" d="M-2.8-9 L-3.5-31 Q-5-32-3-34 C-2-38-5-40-4.5-44 C-4-50 4-50 4.5-44 C5-40 2-38 3-34 Q5-32 3.5-31 L2.8-9Z" />
          {/each}
          <g fill="none" stroke="currentColor" stroke-width="8"><circle r="30"/><circle r="8"/></g>
        </svg>
      </span>
    </span>{:else}{' '}{/if}<span class="activity-markers">
      <ActivityIndicators kinds={activityKinds(items.map(({ item }) => item), sources.flatMap(({ record }) => record.kinds ?? []))} />
      <span class="step-separator">·</span>
    </span>
    <span class="step-count">{count} {count === 1 ? 'step' : 'steps'}</span>{#if active}{' • '}<ExecutionTiming startedAt={clockStart} {model} />{:else if summary}{' • '}<span class="statistics">{summary}</span>{/if}
    {#if loading}{' · Loading…'}{/if}
  {/snippet}
  {#if error}<p role="alert">{error}</p><Button onclick={load}>Retry</Button>{/if}
  {#if refusals.length}<h3 class="refusals-heading">Refused tools</h3>
    {#each refusals as { id, item, inline } (id)}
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
  {#each items as { id, item, inline } (id)}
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
  .helm-slot { display: inline-grid; position: relative; width: 24px; height: 24px; margin-inline: var(--space-2); place-items: center; vertical-align: middle; }
  .activity-markers { display: inline-flex; align-items: center; gap: var(--space-2); }
  .activity-markers :global(.activity-indicators:empty) { display: none; }
  .helm { position: absolute; inset: 0; }
  .helm svg { display: block; width: 100%; }
  .step-count { display: inline-block; min-width: 6ch; font-variant-numeric: tabular-nums; }
  .refusals-heading { color: var(--color-refused); }
  .history-heading { color: var(--color-attention); }
</style>
