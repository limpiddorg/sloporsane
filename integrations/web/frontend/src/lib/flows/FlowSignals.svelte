<script lang="ts">
  import Icon from '../ui/Icon.svelte';
  import LoadingBuoy from '../ui/LoadingBuoy.svelte';
  import { loop } from '../ui/motion';
  import AgentIcon from './AgentIcon.svelte';
  import UnreadAnchor from './UnreadAnchor.svelte';
  import { isUnreadResult, runStatusLabel, type FlowRun } from './types';

  let { run, running = false, unread = false, pending = false, reserve = false }: {
    run?: FlowRun; running?: boolean; unread?: boolean; pending?: boolean; reserve?: boolean;
  } = $props();
  const showHand = $derived(run ? run.awaitingDecision || run.status === 'waiting' : pending);
  const status = $derived(run ? (showHand ? undefined : run.status) : running ? 'running' : undefined);
  const showAnchor = $derived(run ? isUnreadResult(run) : unread);
</script>

{#if status || showHand || showAnchor}
  <span class="flow-signals" class:reserve>
    {#if status && !(status === 'queued' && run?.humanValidation)}
      <span class="session-signal" role="img" aria-label={run ? runStatusLabel(run) : 'Running'}>
        {#if status === 'running'}<LoadingBuoy />
        {:else if status === 'queued'}<Icon name="clock" />
        {:else if run?.switchNode && status === 'success'}<AgentIcon icon="diamond" color="mist" />
        {:else if status === 'cancelled'}<Icon name="close" />
        {:else}
          <span class="job-flag" class:success={status === 'success'} use:loop={{ kind: 'buoy', active: true }}></span>
        {/if}
      </span>
    {/if}
    {#if showHand}
      <span class="session-signal" role="img" aria-label="Awaiting decision">
        <span class="session-sprite" use:loop={{ kind: 'buoy', active: true }}></span>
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
