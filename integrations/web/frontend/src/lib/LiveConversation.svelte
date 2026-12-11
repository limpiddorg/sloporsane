<script lang="ts">
  import Button from './Button.svelte';
  import SafeContent from './SafeContent.svelte';
  import LiveActivity from './LiveActivity.svelte';
  import Disclosure from './ui/Disclosure.svelte';
  import ActivityIndicators from './ui/ActivityIndicators.svelte';
  import AgentStatus from './ui/AgentStatus.svelte';
  import Icon from './ui/Icon.svelte';
  import ToolDetails from './LiveToolDetails.svelte';
  import RetryStatus from './RetryStatus.svelte';
  import ModeGlyph from './ModeGlyph.svelte';
  import { statistics } from './statistics';
  import { activityKinds, activityRows, visibleActivity } from './activity';
  import { appear } from './ui/motion';
  import { renderMarkdown, textContent } from './markdown';
  import type { DaemonConnection, Payload, RecordMessage, SideThread } from './daemon';
  import type { Mode } from './protocol';
  let { records, info = {}, connection, sessionId, readonly = false, animate = false, generating = false, bundleActivities = false, onobjective = () => {}, threads = {}, expandedThreads = $bindable<string[]>([]), onbtw = () => {},
    turnActions = false, turnActionsEnabled = false, onundo = () => {}, onfork = () => {} }: {
    records: RecordMessage[]; info?: Payload; connection: DaemonConnection; sessionId: string; readonly?: boolean;
    onobjective?: (id: string, branch: string, auto: boolean) => void;
    animate?: boolean; generating?: boolean; bundleActivities?: boolean;
    threads?: Record<string, SideThread>; expandedThreads?: string[]; onbtw?: (id: string) => void;
    turnActions?: boolean; turnActionsEnabled?: boolean; onundo?: (id: string) => void; onfork?: (id: string) => void;
  } = $props();
  let rows = $derived(activityRows(records, bundleActivities));
  // Assistant replies inherit the mode recorded on the user message that started their turn.
  let modes = $derived.by(() => {
    const result = new Map<string, Mode>();
    let mode: Mode | undefined;
    for (const record of records) {
      if (record.role === 'user') mode = record.metadata?.mode;
      else if (mode) result.set(record.id, mode);
    }
    return result;
  });
  let results = $derived(new Map(records.flatMap(record => record.content.filter(part => part.type === 'tool_result').map(part => [part.callId, part] as const))));
</script>

<div class="conversation">
  {#each rows as row (`${sessionId}/${row.record.id}`)}
    {@const record = row.record}
    {@const turn = (info.objective_plan_turns ?? []).find((item: Payload) => item.message_id === record.id)}
    {@const plan = turn && (info.objective_plans ?? []).find((item: Payload) => item.id === turn.objective_id)}
    {@const branch = plan && (info.implementation_branches ?? []).find((item: Payload) => item.objective_id === plan.id)}
    <div class="conversation-record" class:turn-start={record.role === 'user'} data-message-id={record.id}>
      {#if record.role === 'activity'}
        {#if record.count !== 0 || record.activities?.length}<LiveActivity {record} {connection} {sessionId} {readonly} />{/if}
      {:else if record.role !== 'system' || record.id.startsWith('review-integrated-')}
        {#if textContent(record) || record.images?.length}
          {@const showActions = turnActions && record.role === 'user' && !record.id.startsWith('outgoing:')}
           <article class="conversation-message" class:user-message={record.role === 'user'} class:has-turn-actions={showActions} in:appear|global={{ enabled: animate || !!record.liveReply, sweep: record.liveReply }}>
            <strong>
              {#if record.role === 'user'}{#if record.metadata?.mode}<ModeGlyph mode={record.metadata.mode} />{/if}You
              {:else if record.recap}Conversation Recap
              {:else if record.compaction}Compaction
              {:else}{#if modes.has(record.id)}<ModeGlyph mode={modes.get(record.id)!} />{/if}Assistant{/if}
            </strong>
            {#if showActions}
              <div class="message-turn-actions" role="group" aria-label="Turn actions">
                <button type="button" class="icon-control" aria-label="Undo this turn" title="Undo this turn and all later turns" disabled={!turnActionsEnabled} onclick={() => onundo(record.id)}><Icon name="undo" size="sm" /></button>
                <button type="button" class="icon-control" aria-label="Fork from this turn" title="Fork this conversation through the reply" disabled={!turnActionsEnabled} onclick={() => onfork(record.id)}><Icon name="branch" size="sm" /></button>
              </div>
            {/if}
            {#if textContent(record)}
              {#if record.role === 'user'}<p class="plain-message">{textContent(record)}</p>
              {:else}<SafeContent html={renderMarkdown(textContent(record))} />{/if}
            {/if}
            {#if record.images?.length}
              <ul class="message-images" aria-label="Image attachments">
                {#each record.images as image}<li><span>Image · {image.name || image.id || 'Attached image'}</span>
                  {#if image.mime}<span class="secondary">{image.mime}</span>{/if}
                </li>{/each}
              </ul>
            {/if}
          </article>
        {/if}
        {@const activity = visibleActivity(record.content)}
        {@const rate = row.bundled ? statistics(undefined, record.model_call) : ''}
        {#if activity.length}<Disclosure class="live-activity">
          {#snippet title()}Activity · {activity.length}{#if rate}{' · '}<span class="statistics">{rate}</span>{/if}{/snippet}
          {#snippet indicators()}<ActivityIndicators kinds={activityKinds(activity.map(part => ({ ...part, kind: part.type, result: results.get(part.callId) })))} />{/snippet}
          {#each activity as part}
            {#if part.type === 'reasoning'}<Disclosure class="activity-reasoning" title="Reasoning"><SafeContent html={renderMarkdown(part.text ?? '')} /></Disclosure>
            {:else}
              {@const result = results.get(part.callId)}
              <Disclosure class={result?.isError ? 'activity-error' : part.toolName === 'read' ? 'activity-read-tool' : part.toolName === 'skill' ? 'activity-skill' : 'activity-tool'} title={`${part.toolName} · ${part.arguments?.mainCommand ?? part.arguments?.pattern ?? part.arguments?.filePath ?? ''} · ${result ? result.isError ? 'Error' : 'Complete' : 'Requested'}`}>
                <ToolDetails tool={part.toolName} args={part.arguments} {result} />
              </Disclosure>
            {/if}
          {/each}
        </Disclosure>{/if}
        {#if record.model_call && !row.bundled}<p class="secondary statistics">{statistics(undefined, record.model_call)}</p>{/if}
        {#if plan}
          <Disclosure class="live-objective" title={turn.updated ? 'Objective plan · updated' : 'Objective plan'}>
            {#if plan.objective_stack}<p class="secondary">{plan.objective_stack}</p>{/if}
            <SafeContent html={renderMarkdown(textContent(plan))} />
            {#if !readonly}
              <div class="plan-actions">
                <Button onclick={() => onobjective(plan.id, branch?.id ?? '', false)}>{branch ? 'Implementation' : 'Implementation plan'}</Button>
                {#if !branch}<Button onclick={() => onobjective(plan.id, '', true)}>Implement (Auto plan)</Button>{/if}
              </div>
            {/if}
          </Disclosure>
        {/if}
        {#if record.metadata?.model}<p class="message-footer secondary">{record.metadata.model} · {record.metadata.reasoning} · <span class="statistics">{statistics(record.metadata.duration_ms, null)}</span></p>{/if}
      {/if}
      {#each Object.values(threads).filter(item => item.branch.anchor === record.id) as thread (thread.branch.id)}
        <div class:btw-nested={!thread.branch.standalone} data-btw-id={thread.branch.id}>
          <Disclosure title={`${thread.branch.id} · ${thread.branch.status}`} open={expandedThreads.includes(thread.branch.id)}
            onchange={open => expandedThreads = open ? [...expandedThreads, thread.branch.id] : expandedThreads.filter(id => id !== thread.branch.id)}>
            {#each thread.records as message (message.id)}<article><strong>{message.role === 'user' ? 'You' : thread.branch.id}</strong>
              {#if message.role === 'user'}<p class="plain-message">{textContent(message)}</p>{:else}<SafeContent html={renderMarkdown(textContent(message))} />{/if}
            </article>{/each}
            {#if thread.branch.error}<p role="alert">{thread.branch.error}</p>{/if}
            <RetryStatus retry={thread.retry} />
            <Button variant="ghost" onclick={() => onbtw(thread.branch.id)}>Continue {thread.branch.id}</Button>
          </Disclosure>
        </div>
      {/each}
    </div>
  {:else}{#if !readonly && !generating}<p class="secondary">Send a message to begin, or resume a saved session.</p>{/if}{/each}
  {#if generating}
    <article class="conversation-message" aria-label="Assistant generating">
      <strong>Assistant</strong>
      <AgentStatus active label="Generating…" />
    </article>
  {/if}
</div>
<style>
  .btw-nested { margin-inline-start: var(--space-6); }
  .has-turn-actions { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; }
  .has-turn-actions > p, .has-turn-actions > ul { grid-column: 1 / -1; }
</style>
