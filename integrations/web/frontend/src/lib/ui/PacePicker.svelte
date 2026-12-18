<script lang="ts">
  const paces = [{ value: 'step_by_step', label: 'Step by step' }, { value: 'everything', label: 'Everything' }];
  let { value = $bindable('everything'), label = 'Implementation pace', options = paces, disabled = false }: {
    value?: string; label?: string; options?: typeof paces; disabled?: boolean;
  } = $props();
  const name = $props.id();
</script>
<fieldset class="pace-picker" aria-label={label} {disabled}>
  {#each options as option}<label class="control pace-choice">
    <input class="sr-only" type="radio" {name} value={option.value} bind:group={value} {disabled} />
    {option.label}
  </label>{/each}
</fieldset>
