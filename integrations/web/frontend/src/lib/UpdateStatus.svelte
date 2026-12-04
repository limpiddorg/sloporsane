<script lang="ts">
  import Button from './Button.svelte';
  import FeatureDialog from './FeatureDialog.svelte';
  import StatusBox from './StatusBox.svelte';
  import { updating, type UpdateState } from './updates';
  let { state: update, onstart, onreload }: { state: UpdateState; onstart: () => void; onreload: () => void } = $props();
  let open = $state(false), dismissed = $state('');
  const labels: Record<string, string> = { preparing: 'Preparing update', downloading: 'Downloading and verifying the release',
    'pulling-image': 'Preparing the web image', stopping: 'Closing SOS instances', installing: 'Installing the release',
    restarting: 'Restarting SOS web', reconnecting: 'Waiting for SOS web to return' };
</script>
{#if update.enabled}
  {#if updating(update)}<StatusBox title={`Updating SOS to ${update.available}`}>{labels[update.phase] || 'Updating…'} Your unsent drafts stay on this page.</StatusBox>
  {:else if update.phase === 'completed' && update.current?.replace(/^v/, '') !== __SOS_VERSION__.replace(/^v/, '')}<StatusBox title={`SOS ${update.current} is ready`}>Reload to use the new interface. Unsent drafts are not saved by reloading.
    {#snippet actions()}<Button onclick={onreload}>Reload interface</Button>{/snippet}</StatusBox>
  {:else if update.phase === 'failed'}<StatusBox title="Update failed" error>{update.error || 'Check the host update log. No update was retried.'}</StatusBox>
  {:else if update.available && update.available !== update.current && dismissed !== update.offerId}<StatusBox title={`SOS ${update.available} is available`}>
    {#snippet actions()}<Button onclick={() => open = true}>Review update</Button><Button variant="ghost" onclick={() => dismissed = update.offerId || ''}>Not now</Button>{/snippet}</StatusBox>{/if}
{/if}
{#if open}<FeatureDialog title="Update SOS" showClose={false} onclose={() => open = false}>
  <p>Install <strong>{update.available}</strong>?</p>
  <p>All your SOS terminal and web instances and the shared daemon will close. Running work will be interrupted. Only this web instance will reopen.</p>
  <p class="secondary">The archive and web image are prepared before shutdown. Unsent drafts in other windows are not saved automatically.</p>
  {#snippet actions()}<Button onclick={() => open = false}>Not now</Button><Button onclick={() => { open = false; onstart(); }}>Update and restart</Button>{/snippet}
</FeatureDialog>{/if}
