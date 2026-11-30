<script lang="ts">
  import { tick } from 'svelte';
  import Button from './Button.svelte';
  import Composer from './Composer.svelte';
  import Conversation from './Conversation.svelte';
  import ReadingPane from './ReadingPane.svelte';
  import SafeContent from './SafeContent.svelte';
  import { preserveComposerFocus } from './focus';
  import type { Action, ActivityDetail, ImplementationView, PreviewState } from './protocol';
  import type { WorkspaceMemory } from './workspace-memory.svelte';
  let { review, draft, memory, disabled = false, loadDetail, onaction, onclose }: {
    review: ImplementationView['review']; draft: NonNullable<PreviewState['draft']>; memory: WorkspaceMemory;
    disabled?: boolean; loadDetail: (id: string) => Promise<ActivityDetail[]>; onaction: (action: Action) => void; onclose: () => void;
  } = $props();
  let proposal = $state<HTMLDivElement>();
  $effect(() => {
    const text = review.proposal;
    if (text) void tick().then(() => proposal?.querySelector<HTMLButtonElement>('button')?.focus({ preventScroll: true }));
  });
</script>

<aside class="review-pane" aria-label="Step review">
  <header><h2>Review</h2><Button aria-label="Close review" onpointerdown={preserveComposerFocus} onclick={onclose}>Close review</Button></header>
  <ReadingPane viewKey={`${draft.key}/history`} positions={memory.reading} label="Review conversation">
    {#if review.messages.length}
      <Conversation records={review.messages} {memory} load={loadDetail} onimplementation={() => {}}
        onunavailable={action => onaction({ action: 'unavailable', data: { action } })} />
    {:else}<p class="secondary">Inspect this step before human validation. Review messages here are synthetic; sending is unavailable.</p>{/if}
    {#if review.proposal}
      <section class="correction-proposal" aria-label="Correction proposal">
        <h3>Accept step corrections?</h3><SafeContent html={review.proposal_html} />
        <div class="proposal-actions" bind:this={proposal}>
          <Button {disabled} onclick={() => onaction({ action: 'unavailable', data: { action: 'accept' } })}>Accept</Button>
          <Button {disabled} onclick={() => onaction({ action: 'unavailable', data: { action: 'decline' } })}>Decline</Button>
        </div>
        <p class="secondary">Preview only: neither action changes this snapshot.</p>
      </section>
    {/if}
  </ReadingPane>
  <div class="composer-host"><Composer id="review-draft" label="Review draft"
    onsubmit={() => onaction({ action: 'unavailable', data: { action: 'send' } })}
    bind:value={() => memory.drafts[draft.key] ?? '', value => memory.drafts[draft.key] = value} {disabled} hint="Preview only · draft and attachments stay in this page. Enter inserts a new line." /></div>
</aside>
