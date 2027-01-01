<script lang="ts">
  import Button from '../Button.svelte';
  import Icon from '../ui/Icon.svelte';

  let { disabled, dive = false, withText = false, onDecide }: {
    disabled: boolean; dive?: boolean; withText?: boolean; onDecide: (approved: boolean) => void;
  } = $props();
  const refuse = $derived(dive ? (withText ? 'Send and Refuse' : 'Refuse') : (withText ? 'Send and refuse' : 'Reject'));
  const accept = $derived(withText ? 'Send and Accept' : dive ? 'Accept' : 'Approve');
</script>

<div class="actions">
  <Button class="reject" {disabled} onclick={() => onDecide(false)}><Icon name="close" />{refuse}</Button>
  <Button class="approve" {disabled} onclick={() => onDecide(true)}><Icon name="check" />{accept}</Button>
</div>

<style>
  .actions { display: contents; }
</style>
