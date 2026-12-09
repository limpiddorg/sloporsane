<script lang="ts">
  let { label, value = $bindable(0), min = 0, max = 100, step = 1, disabled = false, oninput = () => {} }: {
    label: string; value?: number; min?: number; max?: number; step?: number; disabled?: boolean; oninput?: (value: number) => void;
  } = $props();
</script>
<label class="ds-field"><span>{label} <output class="statistics">{value}</output></span><input type="range" bind:value {min} {max} {step} {disabled} oninput={event => oninput(Number(event.currentTarget.value))} /></label>
