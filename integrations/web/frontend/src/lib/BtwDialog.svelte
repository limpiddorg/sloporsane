<script lang="ts">
  import { onMount, type Snippet } from 'svelte';
  import type { DaemonConnection, LiveState } from './daemon';
  import FeatureDialog from './FeatureDialog.svelte';
  import Button from './Button.svelte';
  import CommandDraft from './CommandDraft.svelte';
  import LiveConversation from './LiveConversation.svelte';
  import RetryStatus from './RetryStatus.svelte';
  import StatusBox from './StatusBox.svelte';
  let { connection, live, sendTimer, blockSend, branchId = $bindable(''), drafts = $bindable({}), onclose }: {
    sendTimer?: Snippet; blockSend?: () => boolean;
    connection: DaemonConnection; live: LiveState; branchId?: string; drafts?: Record<string, string>; onclose: () => void;
  } = $props();
  let pending = $state(false), error = $state('');
  let thread = $derived(live.threads[branchId]);
  let draftKey = $derived(`${live.session?.id}/${branchId || 'new'}`);
  let text = $derived(drafts[draftKey] ?? '');
  onMount(() => { void connection.request('btw.list', { sessionId: live.session?.id }).catch(failure => error = String(failure)); });
  async function send() {
    if (!text.trim() || pending || thread?.branch.status === 'running' || blockSend?.()) return;
    const submitted = text, key = draftKey; pending = true; error = '';
    try {
      const result = await connection.request('btw.send', { sessionId: live.session?.id, text: submitted, ...(branchId ? { branchId } : {}) });
      if (drafts[key] === submitted) drafts = { ...drafts, [key]: '' };
      branchId = result.branchId;
    } catch (failure) { error = String(failure); }
    finally { pending = false; }
  }
</script>
<FeatureDialog title="BTW conversations" onclose={onclose}>
  <label>Conversation<select bind:value={branchId} disabled={pending}><option value="">New side conversation</option>
    {#each Object.values(live.threads) as item (item.branch.id)}<option value={item.branch.id}>{item.branch.id} · {item.branch.status}</option>{/each}
  </select></label>
  <p class="secondary">Read-only side discussion. Your main conversation is unchanged.</p>
  {#if thread}<div class="thread"><LiveConversation records={thread.records} {connection} sessionId={live.session?.id ?? ''} readonly /></div>{/if}
  {#if error || thread?.branch.error}<StatusBox error title="Side conversation failed">{error || thread?.branch.error}</StatusBox>
  {:else if thread?.branch.status === 'running'}<StatusBox>{#if thread.retry}<RetryStatus retry={thread.retry} />{:else}Working on your side conversation…{/if}</StatusBox>{/if}
  <label for="btw-draft">BTW draft<CommandDraft id="btw-draft" rows={3} bind:value={() => text, value => drafts = { ...drafts, [draftKey]: value }} /></label>
  {#snippet actions()}{@render sendTimer?.()}<Button onclick={send} disabled={pending || !live.connected || thread?.branch.status === 'running' || !text.trim()}>Send side message</Button>{/snippet}
</FeatureDialog>
<style>.thread { max-height: 32vh; overflow: auto; } .thread :global(.conversation-record.turn-start) { margin-top: var(--space-3); } .thread :global(.conversation-message) { padding-block: var(--space-3); }</style>
