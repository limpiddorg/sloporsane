<script lang="ts">
  import Icon from '../ui/Icon.svelte';
  import LoadingBuoy from '../ui/LoadingBuoy.svelte';
  import { loop } from '../ui/motion';
  import UnreadAnchor from './UnreadAnchor.svelte';
  import { isUnreadResult, type FlowRun } from './types';

  let { run, running = false, unread = false, reserve = false }: {
    run?: FlowRun; running?: boolean; unread?: boolean; reserve?: boolean;
  } = $props();
  const status = $derived(run ? run.status : running ? 'running' : undefined);
  const showAnchor = $derived(run ? isUnreadResult(run) : unread);
</script>

{#if status || showAnchor}
  <span class="flow-signals" class:reserve>
    {#if status}
      <span class="session-signal" role="img" aria-label={status.charAt(0).toUpperCase() + status.slice(1)}>
        {#if status === 'running'}<LoadingBuoy />
        {:else if status === 'queued'}<Icon name="clock" />
        {:else}
          <span class="job-flag" class:success={status === 'success'} use:loop={{ kind: 'buoy', active: true }}></span>
        {/if}
      </span>
    {/if}
    {#if showAnchor}<UnreadAnchor />{/if}
  </span>
{/if}

<style>
  .flow-signals { display: inline-flex; flex: none; align-items: center; vertical-align: middle; color: var(--color-text-secondary); }
  .reserve { width: 64px; }
  .job-flag { width: 24px; height: 24px; background: #ff7482; mask: url('../../assets/job_torn.png') 0% 0% / 1000% 2000% no-repeat; }
  .job-flag.success { background: #64df9f; mask-image: url('../../assets/job_success.png'); }
</style>
