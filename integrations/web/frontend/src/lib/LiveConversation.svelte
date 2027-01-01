<script lang="ts">
  import type { Snippet } from 'svelte';
  import { SvelteSet } from 'svelte/reactivity';
  import Button from './Button.svelte';
  import SafeContent from './SafeContent.svelte';
  import CompletionWaves from './CompletionWaves.svelte';
  import UserText from './UserText.svelte';
  import { userMarkup } from './userText';
  import ChangeExplanation from './ChangeExplanation.svelte';
  import DesktopImage from './DesktopImage.svelte';
  import { turnPreview, type TurnPreview } from './turnFiles';
  import { videoPosters } from './videoPosters';
  import { attachmentName, observeImages } from './conversationImages';
  import LiveActivity from './LiveActivity.svelte';
  import Subsessions from './Subsessions.svelte';
  import FlowDrawer from './flows/FlowDrawer.svelte';
  import { ownedFlows, subsessionDrawers, subsessionFlows } from './subsessionDrawers';
  import ExecutionTiming from './ExecutionTiming.svelte';
  import Disclosure from './ui/Disclosure.svelte';
  import LoadingBuoy from './ui/LoadingBuoy.svelte';
  import Icon from './ui/Icon.svelte';
  import RetryStatus from './RetryStatus.svelte';
  import WaitStatus from './WaitStatus.svelte';
  import ModeGlyph from './ModeGlyph.svelte';
  import { statistics } from './statistics';
  import { activityEntries, activityRows, type ActivitySource, type WaitLine } from './activity';
  import { appear } from './ui/motion';
  import { renderMarkdown, textContent, workspacePath } from './markdown';
  import { recordKey, type DaemonConnection, type Payload, type RecordMessage, type SideThread, type UnseenReply } from './daemon';
  import type { Mode } from './protocol';
  import { conditionSuffix, runNumberLabel, runStatusLabel, runStatusTone, type FlowRun } from './flows/types';
  import JobOutput from './flows/JobOutput.svelte';
  import FlowContext from './flows/FlowContext.svelte';
  let { records, info = {}, connection, sessionId, fileKey, onpreview, readonly = false, animate = false, generating = false, startedAt = 0, bundleActivities = false, onobjective = () => {}, threads = {}, expandedThreads = $bindable<string[]>([]), onbtw = () => {},
    unseenReply, compaction = null, waiting = [], groupAssistant = false, permissions = {}, turnActions = false, turnActionsEnabled = false, retract, onundo = () => {}, onfork = () => {}, child, onread, onsettings, planDrawer, crewmateName, dive = false, checkContext, flowWork, validationContext, decisionText, onresume }: {
    checkContext?: Snippet<[string]>;
    dive?: boolean;
    crewmateName?: string;
    unseenReply?: UnseenReply;
    waiting?: WaitLine[];
    validationContext?: FlowRun['validationContext'];
    decisionText?: string;
    flowWork?: { run: FlowRun; inputs: FlowRun[]; sources?: FlowRun['conditionSources']; request: string };
    onresume?: () => void;
    child?: { id: string; summary?: Payload };
    onread?: (turn: string, id: string) => void;
    records: RecordMessage[]; info?: Payload; connection: DaemonConnection; sessionId: string; fileKey?: string; readonly?: boolean;
    onpreview?: (preview: TurnPreview) => void;
    onobjective?: (id: string, branch: string) => void;
    onsettings?: () => void;
    planDrawer?: Snippet;
    animate?: boolean; generating?: boolean; startedAt?: number; bundleActivities?: boolean; groupAssistant?: boolean;
    compaction?: Payload | null; permissions?: Record<string, Payload[]>;
    threads?: Record<string, SideThread>; expandedThreads?: string[]; onbtw?: (id: string) => void;
    turnActions?: boolean; turnActionsEnabled?: boolean; onundo?: (id: string) => void; onfork?: (id: string) => void;
    retract?: { messageId: string; seconds: number; disabled: boolean; run: () => void };
  } = $props();
  function matchesLegacyResult(record: RecordMessage, run: FlowRun) {
    if (record.metadata?.flow_success !== undefined || !['success', 'failure'].includes(run.status)) return false;
    try {
      const result = JSON.parse(textContent(record));
      return result?.success === (run.status === 'success') && result.output === run.output;
    } catch { return false; }
  }
  let results = $derived(new Map(records.flatMap(record => record.content.filter(part => part.type === 'tool_result').map(part => [part.callId, part] as const))));
  const expandedActivities = new SvelteSet<string>();
  const expandedSubsessions = new SvelteSet<string>();
  const expandedFlows = new SvelteSet<string>();
  const verticalFlows = new SvelteSet<string>();
  const expandedBranches = new SvelteSet<string>();
  const liveModel = $derived(info.execution_model || info.model);
  const liveReasoning = $derived(info.execution_reasoning || info.reasoning || 'Default');
  const runSession = $derived(sessionId === flowWork?.run.sessionId);
  const assistantName = $derived(flowWork?.run.validationContext ? 'Validator' : flowWork?.run.sourceName || (runSession && flowWork?.run.agentName) || crewmateName || 'Assistant');
  const clockStart = $derived(generating ? startedAt || Date.now() : 0);
  const workspace = $derived(onpreview && sessionId ? { files: fileKey ? `/workspace-file/${fileKey}/${encodeURIComponent(sessionId)}/` : undefined } : undefined);
  const unavailable = new SvelteSet<string>();
  function markUnavailable(id: string) {
    unavailable.add(id);
    return () => { unavailable.delete(id); };
  }
  function sharedImages(sources: ActivitySource[], shared: Set<string>) {
    const images = new Set<string>();
    function include(id: unknown, raw: unknown) {
      if (typeof id !== 'string' || !id.trim()) return;
      images.add(id);
      if (typeof raw !== 'string' || !raw.endsWith('.png') || unavailable.has(id)) return;
      const path = workspacePath(raw);
      if (path) shared.add(path);
    }
    for (const { record } of sources) {
      if (record.role === 'activity') {
        if (!Array.isArray(record.desktopImages)) continue;
        // Paths use the original positions, including unexported and repeated images.
        const paths = Array.isArray(record.desktopSavePaths) ? record.desktopSavePaths : [];
        record.desktopImages.forEach((id: unknown, index: number) => include(id, paths[index]));
        continue;
      }
      for (const part of record.content) {
        if (part.type === 'tool_result' && !part.isError) include(part.metadata?.desktop_image, part.metadata?.desktop_save_path);
      }
    }
    return images;
  }
  function invokedPrefix(text: string, names: string[] = []) {
    let end = 0;
    for (const name of names) {
      const token = /^\s*\/(\S+)/.exec(text.slice(end));
      if (token?.[1] !== name) break;
      end += token[0].length;
    }
    return end;
  }
  let conversation: HTMLDivElement;
  const root = $derived(info.workspace);
  const previewKey = $derived(onpreview && (fileKey ?? connection.state.fileKey));
  const posters = $derived(previewKey && sessionId ? videoPosters(connection, sessionId, previewKey, root) : undefined);
  $effect(() => {
    // Drop old pixels and in-flight reads even when a workspace switch keeps the session ID.
    root;
    if (onpreview && sessionId) return observeImages(conversation, connection, sessionId, previewKey);
  });
  function viewFile(event: MouseEvent) {
    const trigger = (event.target as Element).closest<HTMLElement>('[data-workspace-preview], [data-open-screenshot], [data-attachment]');
    if (!trigger || !onpreview || event.defaultPrevented) return;
    if (trigger instanceof HTMLAnchorElement && (event.ctrlKey || event.metaKey || event.shiftKey || event.altKey)) return;
    event.preventDefault();
    onpreview(turnPreview(event.currentTarget as HTMLElement, trigger));
  }
  // Activity and reply text share one assistant heading in the discussion.
  let discussion = $derived.by(() => {
    let mode: Mode | undefined;
    let headed = false;
    let activeId = '';
    let turnId = '', group = 0, previewTurn = 0;
    // Collect export paths after merging adjacent drawers, sharing the set across the whole turn.
    let shared = new Set<string>();
    let lastActivity: RecordMessage | undefined;
    let adjacent: ActivitySource[] | undefined;
    const frozenFlows = new Set<string>();
    let afterStop = false;
    let reply: RecordMessage | undefined;
    const verdicts = new Map<RecordMessage, { success: boolean; output: string }>();
    const nested = child && subsessionFlows(records, child.id, child.summary);
    const rows = activityRows(records, bundleActivities, nested).flatMap(row => {
      const { record } = row;
      // Do not merge a parent's subsequent verification into the Activity above a finished flow.
      if (record.flowBoundary) { adjacent = undefined; return []; }
      if (!child && record.subsessions) {
        for (const flow of ownedFlows(record.subsessions)) if (!flow.running && flow.after) frozenFlows.add(flow.after);
      }
      const history = record.role === 'activity';
      const entries = history ? [] : activityEntries(record.content, results, permissions);
      const activity = history ? record.count !== 0 || !!record.activities?.length : entries.length > 0;
      const message = !history && !!(textContent(record) || (record.role !== 'tool' && record.images?.length));
      // Join adjacent drawers, not their data: each saved group owns its lazy detail indices.
      const source = { record, inline: history ? undefined : entries, measured: history || row.bundled, flowOffset: row.flowOffset };
      const boundary = message || record.role === 'user' || record.backgroundDone || record.compaction || record.recap ||
        record.id.startsWith('compaction-status-') || record.metadata?.model ||
        Object.values(threads).some(thread => thread.branch.anchor === record.id) ||
        info.objective_plan_turns?.some((turn: Payload) => turn.message_id === record.id);
      if (boundary || afterStop || (adjacent && frozenFlows.has(adjacent.at(-1)!.record.id))) adjacent = undefined;
      afterStop = !!row.endsFlow || !!row.flowOffset;
      if (activity && adjacent) { adjacent.push(source); return []; }
      if (activity && !record.compaction && record.role !== 'system') lastActivity = record;
      const sources = [source];
      if (activity && !boundary) adjacent = sources;
      if (!activity && record.model_call) adjacent = undefined;
      if (record.role === 'user') {
        mode = record.metadata?.mode ?? (record.id.startsWith('steer_') ? mode : undefined);
        headed = false; activeId = '';
      }
      if (record.recap) headed = false;
      if (record.compaction || record.recap || record.backgroundDone) activeId = '';
      const assistant = groupAssistant && !record.compaction && !record.recap && (history || record.role === 'assistant' || row.bundled);
      const heading = assistant && !headed && (activity || message);
      if (heading) headed = true;
      if (assistant && (message || activity)) activeId = activity ? record.id : '';
      // The persisted summary replaces raw calls with a different record ID.
      // Match the same Activity by its position within the user's turn.
      if (record.role === 'user') { turnId = record.id; group = 0; }
      // Steering splits the Activity, but does not start another execution turn.
      if (record.role === 'user' && !record.id.startsWith('steer_')) { previewTurn++; shared = new Set<string>(); }
      // Only an attached run can continue past its anchor. Later fork turns are ordinary chat.
      if (flowWork && !flowWork.run.validationContext && (runSession || turnId === flowWork.run.anchor)) {
        // Only the daemon's validated results belong in the Switch history.
        if (flowWork.run.switchNode && record.role !== 'user') return [];
        if (record.role === 'user') reply = undefined;
        if (record.role === 'assistant' && message && !record.compaction && !record.recap) {
          reply = record;
          // Each resumed turn keeps its own verdict independently of the latest run state.
          const success = record.metadata?.flow_success;
          if (typeof success === 'boolean') verdicts.set(record, { success, output: textContent(record) });
        }
      }
      const activityKey = activity && turnId ? `${sessionId}/turn/${turnId}/${group++}` : `${sessionId}/record/${record.id}`;
      const footer = !record.compaction && record.metadata?.model && (message || !activity) ? { record, message } : undefined;
      return [{ ...row, turnId, previewTurn, shared, mode, heading, activity, message, assistant, sources, activityKey, footer }];
    }).map(row => ({ ...row, images: sharedImages(row.sources, row.shared) }));
    const { drawers, flows } = subsessionDrawers(rows, generating, nested);
    const liveFooter = generating && !rows.at(-1)?.footer;
    // Reserve the next inline drawer before its first entry, without a history source.
    const tail = rows[rows.length - 1];
    if (generating && !waiting.length && !activeId && !drawers.get(tail)?.running && !flows.get(tail)?.some(({ flow }) => flow.running)) {
      activeId = 'pending:activity';
      rows.push({ record: { id: activeId, role: 'activity', content: [] }, bundled: false,
        turnId, previewTurn, shared, images: new Set<string>(), mode, heading: !headed, activity: true, message: false, assistant: true, sources: [], footer: undefined,
        activityKey: `${sessionId}/turn/${turnId}/${group}` });
    }
    if (dive) {
      // Tools can precede the Crewmate's first words. Keep the drawer below that reply,
      // without changing history IDs, lazy sources or the turn's delegation anchors.
      for (let i = 1; i < rows.length; i++) {
        const drawer = rows[i - 1], answer = rows[i];
        if (!drawer.heading || !drawer.activity || drawer.message || !answer.assistant || !answer.message) continue;
        drawer.heading = false;
        answer.heading = true;
        drawer.footer = answer.footer;
        answer.footer = undefined;
        rows[i - 1] = answer;
        rows[i] = drawer;
      }
    }
    if (flowWork && !flowWork.run.humanValidation && reply && matchesLegacyResult(reply, flowWork.run)) {
      verdicts.set(reply, { success: flowWork.run.status === 'success', output: flowWork.run.output });
    }
    return { rows, lastActivity, activeId, mode, liveFooter, drawers, flows, verdicts };
  });
  type Row = typeof discussion.rows[number];
</script>

{#snippet activity(row: Row, active: boolean)}
  {#if onresume && row.record === discussion.lastActivity}
    <div class="resume-run"><Button disabled={readonly} onclick={onresume}>Resume</Button></div>
  {/if}
  <LiveActivity sources={row.sources} {connection} {sessionId} {readonly} {active} {startedAt}
    open={expandedActivities.has(row.activityKey)} onchange={open => {
      if (open) expandedActivities.add(row.activityKey); else expandedActivities.delete(row.activityKey);
    }} />
{/snippet}

{#snippet delegation(row: Row)}
  {@const subsessions = discussion.drawers.get(row)}
  {#if onread && subsessions?.items.length}
    <Subsessions summary={subsessions} {sessionId} {expandedSubsessions} {expandedBranches}
      onread={id => onread?.(subsessions.turn, id)} />
  {/if}
  {#if onread}
    {#each discussion.flows.get(row) ?? [] as { turn, flow } (`${turn}/${flow.id}`)}
      {@const key = `${sessionId}/${turn}/${flow.id}`}
      <FlowDrawer {flow} open={expandedFlows.has(key)} onchange={open => open ? expandedFlows.add(key) : expandedFlows.delete(key)}
        bind:vertical={() => verticalFlows.has(key), vertical => vertical ? verticalFlows.add(key) : verticalFlows.delete(key)}
        onread={id => onread?.(turn, id)} />
    {/each}
  {/if}
{/snippet}

{#snippet messageFooter(metadata: Payload, live = false)}
  <p class="message-footer secondary">{metadata.model} · {metadata.reasoning} · {#if live}<ExecutionTiming startedAt={clockStart} />{:else}<span class="statistics">{statistics(metadata.duration_ms, null)}</span>{/if}</p>
{/snippet}

{#snippet highlight()}
  {#if unseenReply}
    {#key unseenReply}
      {@const target = unseenReply}
      <CompletionWaves ondone={() => connection.dismissReply(target)} />
    {/key}
  {/if}
{/snippet}

{#snippet compactionDrawer(record?: RecordMessage)}
  <Disclosure class="live-compaction">
    {#snippet title()}
      Compaction{#if !record && compaction}
        <LoadingBuoy />
        {#if compaction.attempt > 1}<span class="statistics">{compaction.attempt} / {compaction.limit}</span>{/if}
      {/if}
    {/snippet}
    {#if record}
      <SafeContent {posters} html={renderMarkdown(textContent(record), record.role === 'assistant' ? workspace : undefined)} />
      {#if record.metadata?.model}{@render messageFooter(record.metadata)}{/if}
    {:else}<p class="secondary">Summarizing earlier messages…</p>{/if}
  </Disclosure>
{/snippet}

{#snippet evaluation(name: string, result: Pick<FlowRun, 'status' | 'results' | 'output'>, message?: string)}
  {@const job = { ...result, switchNode: true }}
  {#if message}
    <article class="conversation-message user-message">{@render userMessage(message)}</article>
  {/if}
  <article class="conversation-message">
    <strong>{name} · <span data-verdict={runStatusTone(job)}>{runStatusLabel(job)}</span></strong>
    {#if job.status === 'success'}<JobOutput run={job} />
    {:else if job.output}<p class="plain-message">{job.output}</p>{/if}
  </article>
{/snippet}

{#snippet userMessage(text: string, skills?: string[])}
  {@const end = invokedPrefix(text, skills)}
  <p class="plain-message"><UserText blocks={userMarkup(text, false, end ? [{ start: 0, end, skill: true }] : [])} /></p>
{/snippet}

<!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_static_element_interactions (Delegate clicks from native links and buttons in rendered Markdown.) -->
<div class="conversation" bind:this={conversation} onclick={viewFile}>
  {#if validationContext}
    {#key sessionId}
      <FlowContext validation={validationContext}>
        {#snippet children(item)}
          <!-- Outputs without an override belong to the flow's launch workspace. -->
          {@const source = item.sourceWorkspace ?? info.configuration_workspace ?? root}
          <SafeContent {posters} html={renderMarkdown(item.output, root && source === root ? workspace : undefined)} />
        {/snippet}
      </FlowContext>
    {/key}
  {/if}
  {#each discussion.rows as row (row.activity && row.sources.every(source => source.inline) ? row.activityKey : `${sessionId}/${recordKey(row.record)}`)}
    {@const record = row.record}
    {@const work = flowWork && !flowWork.run.validationContext && record.id === flowWork.run.anchor}
    {@const verdict = discussion.verdicts.get(record)}
    {@const active = (generating && discussion.activeId === record.id) || (waiting.length > 0 && row === discussion.rows.at(-1))}
    {@const turn = (info.objective_plan_turns ?? []).find((item: Payload) => item.message_id === record.id)}
    {@const plan = turn && (info.objective_plans ?? []).find((item: Payload) => item.id === turn.objective_id)}
    {@const branch = plan && (info.implementation_branches ?? []).find((item: Payload) => item.objective_id === plan.id)}
    <div class="conversation-record" data-preview-turn={row.previewTurn} class:turn-start={record.role === 'user'} class:turn-has-mode={!!row.mode}
      class:flow-turn={runSession || row.turnId === flowWork?.run.anchor} data-message-id={row.sources.length ? record.id : undefined}
      data-text-part={record.textPart ?? record.legacyPart} aria-label={active && !row.sources.length ? 'Assistant generating' : undefined}>
      {#if row.heading && !row.message}<div class="conversation-message"><strong>{#if row.mode}<ModeGlyph mode={row.mode} />{/if}{assistantName}</strong></div>{/if}
      {#if planDrawer && record.id === info.implementation_plan?.id}
        {@render planDrawer()}
      {:else if record.compaction}
        {@render compactionDrawer(record)}
      {:else if record.role === 'system' && record.backgroundDone}
        <p class="secondary" role="status">Background command finished · {record.backgroundDone}</p>
      {:else if record.role === 'user' && (record.crewmateFlowEvent === 'check' || record.crewmateFlowEvent === 'update')}
        {@const check = record.crewmateFlowEvent === 'check'}
        <div class="dive-check">
          <strong><Icon name={check ? 'compass' : 'workflow'} />{check ? 'Crewmate Check' : 'Flow update'}</strong>
          <span class="secondary">{textContent(record)}</span>
          {#if check}{@render checkContext?.(record.id)}{/if}
        </div>
      {:else if record.role !== 'system' || record.id.startsWith('review-integrated-')}
        {#if record.role === 'user' && (record.diveDecision === 'accepted' || record.diveDecision === 'refused')}
          {@const accepted = record.diveDecision === 'accepted'}
          <article class="dive-decision" class:refusal={!accepted}>
            <div class="event">
              <strong><Icon name={accepted ? 'check' : 'close'} size="lg" />{accepted ? 'Accepted' : 'Refused'}</strong>
              by you <small>Human validation</small>
            </div>
            {#if textContent(record)}<p class="plain-message">{textContent(record)}</p>{/if}
          </article>
        {:else if row.message}
          {@const showActions = turnActions && record.role === 'user' && !record.id.startsWith('steer_') && !record.id.startsWith('outgoing:')}
          {@const undo = record.role === 'user' && retract?.messageId === record.id ? retract : undefined}
           <article class="conversation-message" class:user-message={record.role === 'user'} class:recap-message={record.recap} class:has-turn-actions={showActions || !!undo} in:appear|global={{ enabled: animate || !!record.liveReply, sweep: record.liveReply }}>
            {#if verdict}
              <span class="run-verdict" data-verdict={verdict.success ? 'success' : 'failure'}>
                {#if row.heading && row.mode}<ModeGlyph mode={row.mode} />{/if}
                {flowWork?.run.sourceName || flowWork?.run.agentName} · <strong>{verdict.success ? 'Success' : 'Failure'}</strong>
              </span>
            {:else if !row.assistant || row.heading}<strong>
              {#if record.role === 'user'}{#if record.metadata?.mode}<ModeGlyph mode={record.metadata.mode} />{/if}{child ? 'Parent' : work ? 'SOS · New work' : 'You'}
              {:else if record.recap}Conversation Recap
              {:else}{#if row.mode}<ModeGlyph mode={row.mode} />{/if}{assistantName}{/if}
            </strong>{/if}
            {#if showActions || undo}
              <div class="message-turn-actions" role="group" aria-label="Turn actions">
                {#if undo}
                  <button type="button" class="retract type-metadata" title="Withdraw this message" disabled={undo.disabled} onclick={undo.run}>Undo · {undo.seconds}s</button>
                {/if}
                {#if showActions}
                  <button type="button" class="icon-control" aria-label="Undo this turn" title="Undo this turn and all later turns" disabled={!turnActionsEnabled} onclick={() => onundo(record.id)}><Icon name="undo" size="sm" /></button>
                  <button type="button" class="icon-control" aria-label="Fork from this turn" title="Fork this conversation through the reply" disabled={!turnActionsEnabled} onclick={() => onfork(record.id)}><Icon name="branch" size="sm" /></button>
                {/if}
              </div>
            {/if}
            {#if textContent(record)}
              {@const backdrop = record.role === 'assistant' && unseenReply?.sessionId === sessionId && unseenReply.key === recordKey(record) ? highlight : undefined}
              {#if flowWork && work}
                {@render userMessage(flowWork.run.humanValidation ? textContent(record) : flowWork.request)}
                {#each flowWork.inputs as input (input.id)}
                  <div class="flow-input">
                    <strong>{input.agentName} {runNumberLabel(input)}{conditionSuffix(flowWork.sources, input.id)}</strong> · <span data-verdict={runStatusTone(input)}>{runStatusLabel(input)}</span>
                    <JobOutput run={input} />
                  </div>
                {/each}
              {:else if verdict}
                <SafeContent {posters} {backdrop} html={renderMarkdown(verdict.output, workspace, row.shared)} />
              {:else if record.role === 'user'}
                {@render userMessage(textContent(record), record.metadata?.invoked_skills)}
              {:else}<SafeContent {posters} {backdrop} html={renderMarkdown(textContent(record), record.role === 'assistant' ? workspace : undefined, row.shared)} />{/if}
            {/if}
            {#if record.role !== 'tool' && record.images?.length}
              <ul class="message-images" aria-label="Image attachments">
                {#each record.images as image}
                  {@const name = onpreview && !child && record.role === 'user' && attachmentName(image)}
                  <li>
                    {#if name}
                      <button type="button" class="conversation-image" data-attachment={image.id} data-mime={image.mime}
                        data-name={name} data-message={record.id}>{image.name || name}</button>
                    {:else}
                      <span>Image · {image.name || image.id || 'Attached image'}</span>
                      {#if image.mime}<span class="secondary">{image.mime}</span>{/if}
                    {/if}
                  </li>
                {/each}
              </ul>
            {/if}
          </article>
          {#if work && flowWork?.run.switchNode}
            {@const job = flowWork.run}
            {#if runSession}
              {#each job.switchHistory ?? [] as past (past.id)}
                {@render evaluation(job.agentName, past, past.message)}
              {/each}
              {@render evaluation(job.agentName, job, job.switchMessage)}
            {:else}
              <!-- Forks start at the original work anchor, not later evaluations. -->
              {@render evaluation(job.agentName, job.switchHistory?.[0] ?? job)}
            {/if}
          {/if}
        {/if}
        {#if row.activity}{@render activity(row, active)}{/if}
        {#each row.images as id (id)}
          <DesktopImage {id} {sessionId} {connection} grouped={!!onpreview} onunavailable={markUnavailable} />
        {/each}
        {#if !runSession && record.model_call && !row.bundled && record.role !== 'activity'}<p class="secondary statistics">{statistics(undefined, record.model_call)}</p>{/if}
        {#if plan}
          <Disclosure class={turn.updated ? 'live-objective updated' : 'live-objective'} title={turn.updated ? 'Objective plan · updated' : 'Objective plan'}>
            {#snippet actions()}
              {#if !readonly && branch}<Button onclick={() => onobjective(plan.id, branch.id)}>Implementation</Button>{/if}
            {/snippet}
            {#if plan.objective_stack}<p class="secondary">{plan.objective_stack}</p>{/if}
            <SafeContent html={renderMarkdown(textContent(plan))} />
            {#if !readonly && !branch}
              <div class="plan-actions">
                <Button implementGlow onclick={() => onobjective(plan.id, '')}>Implement</Button>
                <button type="button" class="icon-control" aria-label="Implementation settings" title="Implementation settings" aria-haspopup="dialog" onclick={onsettings}><Icon name="settings" /></button>
              </div>
            {/if}
          </Disclosure>
        {/if}
      {/if}
      {@render delegation(row)}
      {#if row.footer && !runSession && !work && !verdict && (record.role !== 'system' || record.id.startsWith('review-integrated-'))}
        {@const source = row.footer.record}
        {@const turnId = source.metadata.explain_changes}
        {#if turnActions && source.role === 'assistant' && row.footer.message && !source.recap && row.mode !== 'sane' && typeof turnId === 'string' && turnId}
          {#key turnId}
            <ChangeExplanation {connection} {sessionId} {turnId} disabled={!turnActionsEnabled || !!info.active_implementation_id}>
              {@render messageFooter(source.metadata)}
            </ChangeExplanation>
          {/key}
        {:else}{@render messageFooter(source.metadata)}{/if}
      {/if}
      {#each Object.values(threads).filter(item => item.branch.anchor === record.id) as thread (thread.branch.id)}
        <div class:btw-nested={!thread.branch.standalone} data-btw-id={thread.branch.id} data-preview-turn="">
          <Disclosure title={`${thread.branch.id} · ${thread.branch.status}`} open={expandedThreads.includes(thread.branch.id)}
            onchange={open => expandedThreads = open ? [...expandedThreads, thread.branch.id] : expandedThreads.filter(id => id !== thread.branch.id)}>
            {#each thread.records as message (recordKey(message))}<article><strong>{message.role === 'user' ? 'You' : thread.branch.id}</strong>
              {#if message.role === 'user'}{@render userMessage(textContent(message))}{:else}<SafeContent {posters} html={renderMarkdown(textContent(message), message.role === 'assistant' ? workspace : undefined)} />{/if}
            </article>{/each}
            {#if thread.branch.error}<p role="alert">{thread.branch.error}</p>{/if}
            <RetryStatus retry={thread.retry} />
            <Button variant="ghost" onclick={() => onbtw(thread.branch.id)}>Continue {thread.branch.id}</Button>
          </Disclosure>
        </div>
      {/each}
    </div>
  {:else}{#if !runSession && !readonly && !generating && !compaction}<p class="secondary">Send a message to begin, or resume a saved session.</p>{/if}{/each}
  {#if decisionText}
    <div class="conversation-record turn-start flow-turn">
      <article class="conversation-message user-message"><p class="plain-message">{decisionText}</p></article>
    </div>
  {/if}
  {#if compaction}
    <div class="conversation-record" class:turn-has-mode={!!discussion.mode} role="status">
      {@render compactionDrawer()}
    </div>
  {/if}
  {#if waiting.length}
    <div class="conversation-record" class:turn-has-mode={!!discussion.mode} class:flow-turn={runSession}>
      {#each waiting as line (line.callId)}<WaitStatus status={line.status} />{/each}
    </div>
  {/if}
  {#if !compaction && discussion.liveFooter && liveModel && !runSession}
    {@render messageFooter({ model: liveModel, reasoning: liveReasoning }, true)}
  {/if}
</div>
<style>
  .turn-start:has(> .dive-decision, > .dive-check) { --conversation-turn-gap: 18px; }
  .dive-decision {
    --tone: var(--color-added);
    padding: 11px 14px; margin-bottom: var(--space-2); overflow-wrap: anywhere;
    border-left: 3px solid var(--tone); border-radius: 0 var(--radius-sm) var(--radius-sm) 0;
    background: color-mix(in srgb, var(--tone) 7%, transparent);
  }
  .dive-decision.refusal { --tone: #ff8093; }
  .event { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2) var(--space-3);
    color: var(--color-text-secondary); font-size: var(--text-body); line-height: var(--leading-subsection); }
  .event strong { display: inline-flex; gap: 9px; align-items: center; color: var(--tone); font-size: var(--text-conversation); }
  .event :global(.ds-icon) {
    --icon-stroke-width: 2.6; width: 21px; height: 21px; border: 1.6px solid currentColor; border-radius: 50%; padding: var(--space-1);
  }
  .event small { margin-left: auto; font-size: var(--text-description); }
  .dive-decision p { margin: 5px 0 0 30px; }
  .flow-turn.turn-has-mode { --activity-indent: calc(.95 * var(--text-conversation)); }
  .resume-run { display: flex; padding-block: var(--space-1); }
  .run-verdict { font-weight: var(--font-weight-semibold); }
  .flow-turn :global(.mode-glyph) { width: .6em; height: .6em; vertical-align: .025em; }
  .conversation :global([data-workspace-preview]:not(.conversation-image, .conversation-video)) { display: inline; padding: 0; border: 0; background: none; color: var(--color-link); cursor: pointer; font: inherit; text-decoration: underline; text-underline-offset: var(--space-2); overflow-wrap: anywhere; }
  .conversation :global(.video-poster) {
    display: grid; position: relative; place-items: center; width: 100%; aspect-ratio: 16 / 9;
    background: var(--color-code); color: var(--color-text-primary); margin-bottom: var(--space-2);
  }
  .conversation :global(.video-poster > canvas) { position: absolute; width: 100%; height: 100%; object-fit: contain; }
  .conversation :global(.video-poster > svg) {
    position: absolute; width: var(--space-10); height: var(--space-10); padding: var(--space-4);
    background: var(--color-code); border-radius: var(--radius-full);
  }
  .conversation :global(.video-duration:not(:empty)) {
    position: absolute; bottom: var(--space-3); right: var(--space-3); background: var(--color-code);
    padding: var(--space-1) var(--space-3); border-radius: var(--radius-xs); font-variant-numeric: tabular-nums;
  }
  .btw-nested { margin-inline-start: var(--space-6); }
  .has-turn-actions { display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; }
  .has-turn-actions > p, .has-turn-actions > ul, .has-turn-actions > .flow-input { grid-column: 1 / -1; }
  .retract { height: var(--control-height-compact); padding: 0 var(--space-2); background: none; border: 0; color: var(--color-text-secondary); font-variant-numeric: tabular-nums; }
  .retract:is(:hover, :focus-visible):not(:disabled) { text-decoration: underline; }
</style>
