<script lang="ts">
  import Icon from '../ui/Icon.svelte';
  import LoadingBuoy from '../ui/LoadingBuoy.svelte';
  import { loop } from '../ui/motion';
  import AgentIcon from './AgentIcon.svelte';
  import UnreadAnchor from './UnreadAnchor.svelte';
  import { isUnreadResult, runStatusLabel, statusLabel, type DiscussionNode, type FlowRun } from './types';

  let { run, node, running = false, unread = false, pending = false, reserve = false }: {
    run?: FlowRun; node?: DiscussionNode; running?: boolean; unread?: boolean; pending?: boolean; reserve?: boolean;
  } = $props();
  const showHand = $derived(node ? node.status === 'blocked' : run ? run.awaitingDecision || run.status === 'waiting' : pending);
  const status = $derived(node || run ? (showHand ? undefined : node?.status ?? run?.status) : running ? 'running' : undefined);
  const showAnchor = $derived(run ? isUnreadResult(run) : unread);
</script>

{#if status || showHand || showAnchor}
  <span class="flow-signals" class:reserve>
    {#if status && !(status === 'queued' && run?.humanValidation)}
      <span class="session-signal" role="img" aria-label={run ? runStatusLabel(run) : statusLabel(status)}>
        {#if status === 'running'}<LoadingBuoy />
        {:else if status === 'queued' || status === 'waiting'}<Icon name="clock" />
        {:else if run?.switchNode && status === 'success'}<AgentIcon icon="diamond" color="mist" />
        {:else if status === 'cancelled'}<Icon name="close" />
        {:else}
          <span class="job-flag" class:success={status === 'success'} use:loop={{ kind: 'buoy', active: true }}></span>
        {/if}
      </span>
    {/if}
    {#if showHand}
      <span class="session-signal" role="img" aria-label={node ? 'Blocked' : 'Awaiting decision'}>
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
