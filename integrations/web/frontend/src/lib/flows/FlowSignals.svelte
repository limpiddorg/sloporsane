<script lang="ts">
  import { CirclePause } from '@lucide/svelte';
  import Icon from '../ui/Icon.svelte';
  import LoadingBuoy from '../ui/LoadingBuoy.svelte';
  import { loop } from '../ui/motion';
  import AgentIcon from './AgentIcon.svelte';
  import { runStatusLabel, statusLabel, type DiscussionNode, type FlowRun } from './types';

  let { run, node, running = false, pending = false, unread = false, reserve = false }: {
    run?: FlowRun; node?: DiscussionNode; running?: boolean; pending?: boolean; unread?: boolean; reserve?: boolean;
  } = $props();
  const showHand = $derived(node ? node.status === 'blocked' : pending);
  const status = $derived(node || run ? (showHand ? undefined : node?.status ?? run?.status) : running ? 'running' : undefined);
</script>

{#if status || showHand || unread}
  <span class="flow-signals" class:reserve>
    {#if status && !(status === 'queued' && run?.humanValidation)}
      <span class="session-signal" role="img" aria-label={run ? runStatusLabel(run) : statusLabel(status)}>
        {#if status === 'running'}<LoadingBuoy />
        {:else if status === 'waiting' && run?.crewmateCheck}<CirclePause color="var(--color-attention)" size={15} strokeWidth={1.8} />
        {:else if status === 'queued' || status === 'waiting'}<Icon name="clock" />
        {:else if run?.switchNode && status === 'success'}<AgentIcon icon="diamond" color="mist" />
        {:else if status === 'cancelled'}<Icon name="close" />
        {:else}
          <span class="job-flag" class:success={status === 'success'} class:error={status === 'error'} use:loop={{ kind: 'buoy', active: true }}></span>
        {/if}
      </span>
    {/if}
    {#if showHand}
      <span class="session-signal" role="img" aria-label={node ? 'Blocked' : 'Awaiting decision'}>
        <span class="session-sprite" use:loop={{ kind: 'buoy', active: true }}></span>
      </span>
    {/if}
    {#if unread}
      <span class="session-signal" role="img" aria-label="Unread results">
        <span class="session-sprite anchor" use:loop={{ kind: 'buoy', active: true }}></span>
      </span>
    {/if}
  </span>
{/if}

<style>
  .flow-signals { display: inline-flex; flex: none; align-items: center; vertical-align: middle; color: var(--color-text-secondary); }
  .reserve { width: 32px; }
  .job-flag { width: 24px; height: 24px; background: var(--color-failure); mask: url('../../assets/job_torn.png') 0% 0% / 1000% 2000% no-repeat; }
  .job-flag.error { background: var(--color-error); }
  .job-flag.success { background: var(--color-success); mask-image: url('../../assets/job_success.png'); }
</style>
