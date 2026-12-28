<script lang="ts">
  import type { FlowRun } from './types';
  let { run }: { run: Pick<FlowRun, 'switchNode' | 'results' | 'output'> } = $props();
</script>

{#if run.switchNode}
  {#each run.results ?? [] as result (result.id)}
    <p class="plain-message"><strong>{result.name}</strong> · {result.satisfied ? 'Satisfied' : 'Not satisfied'}<br />{result.reason}</p>
  {/each}
{:else}
  <p class="plain-message">{run.output}</p>
{/if}
