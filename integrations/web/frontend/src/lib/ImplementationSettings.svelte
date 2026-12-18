<script module lang="ts">
  const key = 'sos.web.implementationDefaults';
  export function implementationDefaults() {
    try {
      const saved = JSON.parse(localStorage.getItem(key) ?? '{}');
      return { plan: saved?.plan === 'review' ? 'review' : 'auto', pace: saved?.pace === 'step_by_step' ? 'step_by_step' : 'everything' };
    } catch { return { plan: 'auto', pace: 'everything' }; }
  }
</script>

<script lang="ts">
  import Button from './Button.svelte';
  import FeatureDialog from './FeatureDialog.svelte';
  import PacePicker from './ui/PacePicker.svelte';

  let { onclose }: { onclose: () => void } = $props();
  const plans = [{ value: 'review', label: 'Review plan first' }, { value: 'auto', label: 'Auto plan' }];
  const draft = $state(implementationDefaults());
  let error = $state(false);

  function save() {
    try { localStorage.setItem(key, JSON.stringify(draft)); }
    catch { error = true; return; }
    onclose();
  }
</script>

<FeatureDialog title="Implementation settings" {onclose}>
  <section>
    <h3>Implementation plan</h3>
    <PacePicker label="Implementation plan" options={plans} bind:value={draft.plan} />
    <p class="secondary" aria-live="polite">{draft.plan === 'review'
      ? 'Review and adjust the plan before you start construction.'
      : 'Start construction automatically when the plan is ready.'}</p>
  </section>
  <section>
    <h3>Implementation pace</h3>
    <PacePicker bind:value={draft.pace} />
    <p class="secondary" aria-live="polite">{draft.pace === 'step_by_step'
      ? 'Wait for your validation after each step before building the next.'
      : 'Build all steps in sequence. You still validate each step before import.'}</p>
  </section>
  {#if error}<p role="alert">Could not save settings. Allow browser storage and try again.</p>{/if}
  {#snippet actions()}<Button variant="primary" onclick={save}>Save</Button>{/snippet}
</FeatureDialog>

<style>
  section { display: grid; gap: var(--space-2); min-width: 0; }
</style>
