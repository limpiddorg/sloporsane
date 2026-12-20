<script lang="ts">
  import Button from '../Button.svelte';
  import FeatureDialog from '../FeatureDialog.svelte';
  import Select from '../ui/Select.svelte';
  import { durationLabel, presets } from './timers';

  let { seconds = $bindable() }: { seconds: number } = $props();
  let value = $derived(String(seconds));
  const durations = $derived(presets.includes(seconds) ? presets : [...presets, seconds]);
  const options = $derived([
    ...durations.map(duration => ({ value: String(duration), label: durationLabel(duration) })),
    { value: 'custom', label: 'Custom…' },
  ]);
  let editing = $state(false), custom = $state<number | undefined>();
  const valid = $derived(custom !== undefined && Number.isInteger(custom) && custom > 0 && custom <= 2_147_483_647);

  function select(choice: string) {
    if (choice !== 'custom') { seconds = Number(choice); return; }
    value = String(seconds);
    custom = seconds;
    editing = true;
  }
  function apply() {
    if (!valid || custom === undefined) return;
    seconds = custom;
    editing = false;
  }
</script>

<Select label="Timer duration: {durationLabel(seconds)}" {options} bind:value onchange={select} />
{#if editing}
  <FeatureDialog title="Custom duration" onclose={() => editing = false} showClose={false}>
    <label>Duration in seconds
      <input type="number" min="1" max="2147483647" step="1" required inputmode="numeric" bind:value={custom}
        onkeydown={event => { if (event.key === 'Enter') { event.preventDefault(); apply(); } }} />
    </label>
    {#if !valid}<p role="alert">Enter a whole number from 1 to 2147483647.</p>{/if}
    {#snippet actions()}
      <Button onclick={() => editing = false}>Cancel</Button>
      <Button variant="primary" disabled={!valid} onclick={apply}>Apply</Button>
    {/snippet}
  </FeatureDialog>
{/if}
