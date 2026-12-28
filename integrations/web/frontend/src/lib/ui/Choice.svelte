<script lang="ts">
  let { label, checked = $bindable(false), disabled = false, kind = 'checkbox', name, value, verdict, onchange = () => {} }: {
    label: string; checked?: boolean; disabled?: boolean; kind?: 'checkbox' | 'radio' | 'switch'; name?: string; value?: string; onchange?: (checked: boolean) => void;
    verdict?: 'success' | 'failure';
  } = $props();
</script>
<label class="ds-choice" class:ds-switch={kind === 'switch'}>
  <input type={kind === 'radio' ? 'radio' : 'checkbox'} role={kind === 'switch' ? 'switch' : undefined} {checked} {disabled} {name} {value}
    onchange={event => { checked = event.currentTarget.checked; onchange(checked); }} /><span data-verdict={verdict}>{label}</span>
</label>
