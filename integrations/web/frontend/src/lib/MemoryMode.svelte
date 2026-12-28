<script lang="ts">
  import type { DaemonConnection } from './daemon';
  import MemoryPicker, { book, memoryChoice } from './MemoryPicker.svelte';

  let { connection, mode, ready, onmanage }: {
    connection: DaemonConnection; mode?: string; ready: boolean; onmanage: () => void;
  } = $props();
  const current = $derived(memoryChoice(mode));
  let open = $state(false);

  async function select(memoryMode: string) {
    if (memoryMode === current.value) return;
    const reply = await connection.request('memory.set', { memoryMode });
    if (reply.type !== 'memory.updated' || reply.info?.memoryMode !== memoryMode)
      throw new Error('The daemon did not confirm the memory mode.');
  }
</script>

<button class="icon-control memory-mode" type="button" aria-label="Memory: {current.label}" aria-haspopup="dialog"
  disabled={!ready} onclick={() => open = true}>{@render book(current.value)}</button>
{#if open}
  <MemoryPicker {mode} {ready} {onmanage} onselect={select} onclose={() => open = false}
    subtitle={mode === undefined ? 'Update the daemon to use memory.' : 'Applies to this chat and new chats.'} />
{/if}
