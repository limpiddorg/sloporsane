<script lang="ts">
  import Activity from './Activity.svelte';
  import SafeContent from './SafeContent.svelte';
  import Notice from './Notice.svelte';
  import type { ActivityDetail, StepView } from './protocol';
  import type { WorkspaceMemory } from './workspace-memory.svelte';
  let { step, number, human = false, memory, load, onapprove }: {
    step: StepView; number: number; human?: boolean; memory: WorkspaceMemory;
    load: (id: string) => Promise<ActivityDetail[]>; onapprove: () => void;
  } = $props();
</script>

<article class="step-overview" aria-label={human ? 'Human validation summary' : 'Step overview'}>
  <h2>{human ? 'Human validation' : `${number}. ${step.title}`}</h2>
  {#if human}<Notice title="Human validation is separate">Construction and technical checks are synthetic fixture states, not approval from this browser.</Notice>{/if}
  {#if step.correction_html}<h3>Accepted correction</h3>{/if}
  <SafeContent html={step.overview_html} />
  {#if !human}
    <div class="step-progress" aria-label="Construction progress">
      {#if step.progress.validating}<strong>Validating · synthetic</strong>{/if}
      <div><span>{step.progress.done}/{step.progress.total}</span>
        <progress aria-label="Finalized substeps" value={step.progress.done} max={step.progress.total || 1}></progress></div>
    </div>
  {/if}
  {#each step.substeps as part, index}
    <section class="substep-content">
      <h3 class:unnecessary={part.unnecessary}>{index + 1}. {part.title}</h3>
      {#if human}<span class="human-status">{part.reviewed ? 'Validated' : part.unnecessary ? 'Unnecessary' : 'Awaiting human validation'}</span>{/if}
      <SafeContent html={part.explanation_html} />
      {#if !human && part.activity.count}<Activity summary={part.activity} {memory} {load} {onapprove} />{/if}
    </section>
  {/each}
  {#if !human && (step.validation.started || step.validation.complete || step.validation.activity.count)}
    <section class="technical-validation">
      <h3>Validating the step</h3>
      <p class="secondary">{step.validation.complete ? 'Technical checks completed · synthetic' : 'Technical validation in progress · synthetic'}</p>
      {#if step.validation.activity.count}<Activity summary={step.validation.activity} {memory} {load} {onapprove} />{/if}
    </section>
  {/if}
  {#if step.validation_plan.length}
    <h3>Planned validation</h3><ul>{#each step.validation_plan as line}<li>{line}</li>{/each}</ul>
  {/if}
</article>
