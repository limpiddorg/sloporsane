<script lang="ts">
  import Button from '../Button.svelte';
  import Icon from '../ui/Icon.svelte';

  let { disabled, withText = false, onDecide }: { disabled: boolean; withText?: boolean; onDecide: (approved: boolean) => void } = $props();
</script>

<div class="actions">
  <Button class="reject" {disabled} onclick={() => onDecide(false)}><Icon name="close" />{withText ? 'Send and refuse' : 'Reject'}</Button>
  <Button class="approve" {disabled} onclick={() => onDecide(true)}><Icon name="check" />{withText ? 'Send and Accept' : 'Approve'}</Button>
</div>

<style>
  .actions { display: contents; }
  .actions :global(.reject) { background: color-mix(in srgb, var(--color-slop) 14%, transparent); color: var(--color-failure); }
  .actions :global(.approve) { background: var(--color-success); color: var(--color-on-accent); }
</style>
