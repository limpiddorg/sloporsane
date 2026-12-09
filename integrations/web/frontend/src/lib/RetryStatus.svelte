<script lang="ts">
  import { onMount } from 'svelte';
  import type { Payload } from './daemon';
  let { retry }: { retry?: Payload | null } = $props();
  let now = $state(Date.now());
  onMount(() => { const timer = setInterval(() => now = Date.now(), 250); return () => clearInterval(timer); });
</script>
{#if retry?.attempt}<p class="secondary" role="status">{retry.error || retry.reason || ''} Retry {retry.attempt}/{retry.limit} · {#if retry.until > now}Retrying in <span class="statistics">{Math.ceil((retry.until - now) / 1000)}s</span>{:else}Reconnecting…{/if}</p>{/if}
