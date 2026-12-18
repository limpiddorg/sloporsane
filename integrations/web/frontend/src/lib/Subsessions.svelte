<script lang="ts">
  import Button from './Button.svelte';
  import Disclosure from './ui/Disclosure.svelte';
  import LoadingBuoy from './ui/LoadingBuoy.svelte';
  import { statistics } from './statistics';
  import type { Payload } from './daemon';

  let { summary, open, onchange, onread }: {
    summary: Payload; open: boolean; onchange: (open: boolean) => void; onread: (id: string) => void;
  } = $props();
  let delta = $state(0);
  const names = $derived(new Map<string, string>(summary.items.map((row: Payload) => [row.id, row.name])));
  $effect(() => {
    delta = 0;
    if (!summary.running) return;
    const received = performance.now();
    const timer = setInterval(() => delta = performance.now() - received, 250);
    return () => clearInterval(timer);
  });
  function metrics(row: Payload) {
    const elapsed = statistics(row.duration_ms + (row.running ? delta : 0), null);
    return `${elapsed} • ${row.messages} ${row.messages === 1 ? 'message' : 'messages'}`;
  }
</script>

<Disclosure class="live-activity" {open} {onchange}>
  {#snippet title()}
    {#if summary.running}<LoadingBuoy />{/if}
    {summary.items.length} {summary.items.length === 1 ? 'subsession' : 'subsessions'} • <span class="statistics">{metrics(summary)}</span>
  {/snippet}
  {#each summary.items as row (row.id)}
    {@const label = row.parentId ? `${names.get(row.parentId)} › ${row.name}` : row.name}
    <div class="subsession"><span title={label}>{label}</span><span class="statistics">{metrics(row)}</span>
      <Button variant="ghost" onclick={() => onread(row.id)}>Read</Button>
    </div>
  {/each}
</Disclosure>
<style>
  .subsession { display: flex; align-items: center; gap: var(--space-3); }
  .subsession > span:first-child { flex: 1; text-overflow: ellipsis; white-space: nowrap; overflow: hidden; }
</style>
