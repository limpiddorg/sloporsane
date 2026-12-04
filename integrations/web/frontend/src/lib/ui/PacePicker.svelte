<script lang="ts">
  let { value = $bindable('step_by_step'), label = 'Implementation pace', disabled = false }: {
    value?: string; label?: string; disabled?: boolean;
  } = $props();
  const name = $props.id();
  const options = [{ value: 'step_by_step', label: 'Step by step' }, { value: 'everything', label: 'Everything' }];
</script>
<fieldset class="pace-picker" aria-label={label} {disabled}>
  {#each options as option}<label class="control pace-choice">
    <input class="sr-only" type="radio" {name} value={option.value} bind:group={value} {disabled} />
    {option.label}
  </label>{/each}
</fieldset>
