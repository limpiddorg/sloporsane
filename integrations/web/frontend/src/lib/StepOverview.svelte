<script lang="ts">
  import { FlaskConical } from '@lucide/svelte';
  import Button from './Button.svelte';
  import LiveConversation from './LiveConversation.svelte';
  import SafeContent from './SafeContent.svelte';
  import Icon from './ui/Icon.svelte';
  import { loop } from './ui/motion';
  import { renderMarkdown } from './markdown';
  import { waitStatuses } from './activity';
  import type { DaemonConnection, LiveState, Payload } from './daemon';

  let { built, definition, current, selected, archived, live, connection, constructionAction,
    canMutate, construction, eligible, openValidation, expanded, accepting }: {
    built: Payload; definition: Payload; current: Payload; selected: number; archived: boolean;
    live: LiveState; connection: DaemonConnection; constructionAction: string; canMutate: boolean;
    construction: () => void; eligible: boolean; openValidation: () => void; expanded: boolean; accepting: boolean;
  } = $props();

  const revising = $derived(!archived && (accepting || current.status === 'revising') && selected === current.review_step);
  const running = $derived(!archived && !built.whole.complete && current.status === 'running' && selected === current.work_step);
  const preparing = $derived(revising || (running && (built.preparing || current.preparing)));
  const validating = $derived(running && !preparing && !!built.validation?.started && !built.validation.complete);
  const status = $derived.by(() => {
    if (preparing) return 'Preparing';
    if (validating) return 'Validating';
    if (running) return 'Building';
    if (built.whole.reviewed) return 'Validated';
    if (archived) return 'Read-only';
    if (eligible) return 'Ready for review';
    if (built.whole.complete) return 'Built';
    if (constructionAction === 'Continue') return current.status === 'failed' ? 'Failed' : 'Interrupted';
    return 'Planned';
  });
  // While the correction is being prepared the daemon still holds the previous version's evidence.
  const summary = $derived((revising && current.proposed_rework) || built.correction_request || built.whole.explanation || definition.objective);
  const total = $derived(definition.substeps.length);
  const complete = $derived.by(() => {
    if (revising) return 0;
    if (built.validation?.started || built.whole.complete) return total;
    return built.substeps.filter((part: Payload) => part.finalized || part.unnecessary || part.complete).length;
  });
</script>

{#snippet activity(part: Payload | undefined, index: number)}
  {@const active = running && !preparing && current.work_substep === index}
  {@const records = part?.activity ?? []}
  {@const waiting = active && live.connected && live.running ? waitStatuses(records, live.commands) : []}
  {#if records.length || waiting.length}
    <LiveConversation {records} {waiting} {connection} sessionId={live.session?.id} readonly bundleActivities
      permissions={archived ? {} : live.activityPermissions} animate={active} />
  {/if}
{/snippet}

<article class="step-overview">
  <div class="step-meta">
    <span class="step-index">Step {selected + 1} of {current.plan.steps.length}</span>
    <span class="step-status" role="status">
      {#if running || preparing}<span class="spinner" aria-hidden="true" use:loop={{ kind: 'spinner', active: true }}></span>{/if}
      <span class="ds-agent-label">{status}{#if validating}<span class="ds-agent-sweep" aria-hidden="true" use:loop={{ kind: 'sweep', active: true }}>{status}</span>{/if}</span>
    </span>
  </div>
  <h2 class="live-step-title">{definition.title}</h2>
  <div class="live-step-summary"><SafeContent html={renderMarkdown(summary)} /></div>
  {#if preparing}<p class="preparation">{current.preparing_workspace ? 'Preparing workspace…' : 'Preparing implementation…'}</p>{/if}
  <div class="ds-task-progress">
    <span class="statistics">{complete} / {total}</span>
    <span class="text-progress" role="progressbar" aria-label={validating ? 'Validating' : !revising && built.validation?.complete ? 'Technical validation complete' : 'Construction'}
      aria-valuemin="0" aria-valuemax={total} aria-valuenow={complete}>
      <span class="progress-fill" style:width={`${total ? complete / total * 100 : 0}%`}></span>
      {#if validating}<span class="ds-agent-sweep" aria-hidden="true" use:loop={{ kind: 'sweep', active: true }}></span>{/if}
    </span>
  </div>

  <div class="timeline">
    {#each definition.substeps as substep, index}
      {@const part = revising ? undefined : built.substeps[index]}
      {@const active = running && !preparing && !validating && current.work_substep === index}
      <section class="live-substep" aria-current={active ? 'step' : undefined}>
        <h3 class:unnecessary={part?.unnecessary}><span class="substep-number">{index + 1}</span> {substep.title}</h3>
        {@render activity(part, index)}
        {#if part?.unnecessary}<p class="secondary">Previous changes make this substep unnecessary.</p>
        {:else if part?.explanation}<SafeContent html={renderMarkdown(part.explanation)} />{/if}
      </section>
    {/each}
    {#if !revising && built.validation?.started}
      <section class="live-substep technical-validation" aria-current={validating ? 'step' : undefined}>
        <h3><span class="substep-number" aria-hidden="true"><FlaskConical size="var(--icon-md)" strokeWidth="var(--icon-stroke-width)" /></span>Validating the step</h3>
        {@render activity(built.validation, built.substeps.length)}
      </section>
    {/if}
  </div>

  {#if constructionAction || (eligible && !expanded)}
    <footer class="step-actions">
      {#if constructionAction}
        <span>
          {#if constructionAction === 'Continue'}Construction paused.
          {:else if preparing && current.version_count}Version {current.version_count}
          {:else if current.pace === 'step_by_step'}Step by step
          {:else if current.pace === 'everything'}Everything{/if}
        </span>
        <Button class="construction-action" disabled={!canMutate} onclick={construction}>
          {#if constructionAction === 'Cancel'}<Icon name="stop" size="sm" />{/if}{constructionAction}
        </Button>
      {:else}
        <Button onclick={openValidation}>Review step for validation</Button>
      {/if}
    </footer>
  {/if}
</article>

<style>
  .step-overview { max-width: var(--conversation-max-width); margin-inline: auto; overflow-wrap: anywhere; --agent-sweep-pause: 0ms; --agent-sweep-intensity: .7; }
  .step-meta, .step-status, .step-actions { display: flex; align-items: center; gap: var(--space-3); font-size: var(--text-control); color: var(--color-text-secondary); }
  .step-meta { flex-wrap: wrap; gap: var(--space-4); margin-bottom: var(--space-4); }
  .step-index { color: var(--color-info); font-size: var(--text-description); font-weight: var(--font-weight-semibold); text-transform: uppercase; letter-spacing: .1em; }
  .step-status::before { content: ''; width: 3px; height: 3px; background: var(--palette-muted); border-radius: var(--radius-full); }
  .spinner { color: var(--color-info); border-width: var(--space-1); border-right-color: var(--border-strong); border-bottom-color: var(--border-strong); }
  .live-step-title { font-size: clamp(var(--text-page), 3vw, 30px); line-height: 1.23; color: var(--color-attention); }
  .live-step-summary { margin-top: var(--space-4); color: var(--color-info); }
  .live-step-summary :global(.rich-content) { font-size: var(--text-prose-section); line-height: 1.6; }
  .preparation { margin-top: var(--space-6); color: var(--color-info); font-size: var(--text-subsection); }
  .ds-task-progress { flex-wrap: nowrap; gap: var(--space-5); margin: var(--space-7) 0 var(--space-8); padding: 0; font-size: var(--text-body); }
  .text-progress { position: relative; flex: 1; height: 7px; border-radius: var(--radius-full); overflow: hidden; background: var(--color-control); }
  .progress-fill { display: block; height: 100%; background: var(--color-info); border-radius: inherit; }
  .text-progress .ds-agent-sweep { background-clip: border-box; }
  .live-substep { position: relative; padding: 0 0 var(--space-8) calc(var(--space-8) + var(--space-4)); border: 0; }
  .live-substep:not(:last-child)::before { content: ''; position: absolute; left: 14px; top: 31px; bottom: var(--space-2); width: var(--border-width); background: var(--border-strong); }
  .live-substep:last-child { padding-bottom: 0; }
  .live-substep > h3 { margin: 0; color: var(--color-attention); font-size: var(--text-section); line-height: var(--leading-section); }
  .live-substep > h3.unnecessary { color: var(--color-text-secondary); text-decoration: line-through; }
  .substep-number { position: absolute; top: 0; left: 0; display: grid; place-items: center; width: 29px; height: 29px; border: var(--border-width) solid var(--border-strong); border-radius: var(--radius-full); color: var(--color-text-primary); font-size: var(--text-body); font-variant-numeric: tabular-nums; }
  .live-substep[aria-current]:not(.technical-validation) .substep-number { color: var(--color-info); border-color: currentColor; box-shadow: 0 0 0 var(--space-2) color-mix(in srgb, currentColor 8%, transparent); }
  .technical-validation > h3, .technical-validation .substep-number { border: 0; color: var(--color-info); }
  .live-substep > :global(.conversation) { margin-top: var(--space-2); }
  .live-substep :global(.live-activity > .ds-disclosure-toggle) { font-size: var(--text-control); }
  .live-substep > :global(.rich-content), .live-substep > p { margin-top: var(--space-3); font-size: var(--text-subsection); line-height: 1.6; }
  .step-actions { flex-wrap: wrap; justify-content: flex-end; margin-top: var(--space-8); border-top: var(--border-width) solid var(--border-default); padding-top: var(--space-5); }
  .step-actions > span { margin-right: auto; }
  .step-actions :global(.control) { min-height: max(38px, var(--control-height)); padding-inline: var(--space-5); font-size: var(--text-body); }
  .step-actions :global(.construction-action) { background: var(--color-step-selected); border-color: color-mix(in srgb, var(--palette-depth) 40%, transparent); }
  .step-actions :global(.construction-action:hover:not(:disabled)) { background: color-mix(in srgb, var(--palette-depth) 40%, var(--color-background)); }
</style>
