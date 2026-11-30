<script lang="ts">
  import Button from './Button.svelte';
  import SessionRow from './SessionRow.svelte';
  import type { SessionSummary } from './protocol';
  let { sessions, selected, disabled = false, onselect, onnew }: {
    sessions: SessionSummary[]; selected: string; disabled?: boolean;
    onselect: (id: string) => void; onnew: () => void;
  } = $props();
  function navigate(event: KeyboardEvent) {
    const target = event.target as HTMLElement;
    if (!target.matches('.session-row') || !['ArrowUp', 'ArrowDown', 'Home', 'End'].includes(event.key)) return;
    const rows = [...(event.currentTarget as HTMLElement).querySelectorAll<HTMLButtonElement>('.session-row')];
    const current = rows.indexOf(target as HTMLButtonElement);
    const next = event.key === 'Home' ? 0 : event.key === 'End' ? rows.length - 1 :
      Math.max(0, Math.min(rows.length - 1, current + (event.key === 'ArrowDown' ? 1 : -1)));
    event.preventDefault();
    rows[next]?.focus();
    rows[next]?.scrollIntoView({ block: 'nearest' });
  }
</script>

<aside class="session-sidebar" aria-label="Sessions">
  <h2 class="sidebar-heading">Sessions</h2>
  <div class="new-session"><Button {disabled} onclick={onnew}>New session</Button></div>
  <!-- svelte-ignore a11y_no_noninteractive_element_interactions (Arrow keys are scoped to the native session buttons, not the page.) -->
  <nav aria-label="Session list" onkeydown={navigate}>
    {#each sessions as session (session.id)}
      <SessionRow title={session.title} mode={session.mode} status={session.status}
        selected={selected === session.id} {disabled} onclick={() => onselect(session.id)} />
    {/each}
  </nav>
  <p class="sidebar-hint secondary">↑/↓ Focus · Enter Open<br />Synthetic fixtures only</p>
</aside>
