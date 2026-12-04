<script lang="ts">
  import { tick, untrack } from 'svelte';
  import ImplementationMenu from './ImplementationMenu.svelte';
  import ChangesTree from './ChangesTree.svelte';
  import ReadingPane from './ReadingPane.svelte';
  import SafeContent from './SafeContent.svelte';
  import StepOverview from './StepOverview.svelte';
  import Notice from './Notice.svelte';
  import Button from './Button.svelte';
  import HistoricalCode from './HistoricalCode.svelte';
  import ReviewPane from './ReviewPane.svelte';
  import CancelPreviewDialog from './CancelPreviewDialog.svelte';
  import { implementationKey } from './implementation-keys';
  import { preserveComposerFocus } from './focus';
  import type { Action, ActivityDetail, ChangesView, DirectoryView, ImplementationView, PreviewState, SyntaxLines, UnavailableAction } from './protocol';
  import type { WorkspaceMemory } from './workspace-memory.svelte';
  let { preview, implementation, memory, disabled = false, onaction, onfeedback, loadDetail, loadDirectory, loadSyntax }: {
    preview: PreviewState; implementation: ImplementationView; memory: WorkspaceMemory; disabled?: boolean;
    onaction: (action: Action) => void; loadDetail: (id: string) => Promise<ActivityDetail[]>;
    loadDirectory: (snapshot: string, path: string, showAll: boolean) => Promise<DirectoryView>;
    loadSyntax: (key: string) => Promise<SyntaxLines>;
    onfeedback: (message: string) => void;
  } = $props();
  let versionFocused = $state(false);
  let cancelPrompt = $state(false);
  let root: HTMLElement;
  let focusMenu = false;
  let focusReview: 'focus' | 'slash' | null = null;
  let lastSession = '';
  let step = $derived(implementation.steps[(preview.view.selection?.step ?? 1) - 1]);
  let scope = $derived(`${preview.session.id}/version/${implementation.version}`);
  let previousFile = $derived(implementation.zones.reduce((found, zone, index) => index < preview.view.diff - 1 && zone.path !== implementation.diff?.path ? index + 1 : found, 0));
  let nextFile = $derived(implementation.zones.findIndex((zone, index) => index >= preview.view.diff && zone.path !== implementation.diff?.path) + 1);
  function selectFile(target: NonNullable<ChangesView['files'][number]['target']>) {
    const fragment = new URLSearchParams(preview.view.fragment.slice(1));
    for (const [key, value] of Object.entries(target)) fragment.set(key, String(value));
    fragment.set('panel', 'step');
    versionFocused = false;
    onaction({ action: 'navigate', data: { fragment: `#${fragment}` } });
  }
  function unavailable(action: UnavailableAction) {
    if (action === 'cancel') cancelPrompt = true;
    else onaction({ action: 'unavailable', data: { action } });
  }
  function review(slash = false) {
    if (!preview.capabilities.review) { onfeedback('Review is unavailable for this selection. Historical inspection remains available.'); return; }
    versionFocused = false;
    if (preview.view.review_open && !slash) {
      focusMenu = true;
      onaction({ action: 'set_review', data: { open: false } });
    } else {
      focusReview = slash ? 'slash' : 'focus';
      if (preview.view.review_open) restoreFocus();
      else onaction({ action: 'set_review', data: { open: true } });
    }
  }
  async function restoreFocus() {
    await tick();
    if (focusReview && preview.view.review_open && preview.draft) {
      const input = root.querySelector<HTMLTextAreaElement>('#review-draft');
      if (input) {
        if (focusReview === 'slash') { memory.drafts[preview.draft.key] += '/'; await tick(); }
        input.focus({ preventScroll: true }); input.setSelectionRange(input.value.length, input.value.length);
        focusReview = null;
      }
    } else if (focusMenu) {
      root.querySelector<HTMLButtonElement>('.implementation-menu [aria-current="true"]')?.focus({ preventScroll: true });
      focusMenu = false;
    }
  }
  $effect(() => {
    const fragment = preview.view.fragment;
    untrack(() => {
      if (preview.session.id !== lastSession) { lastSession = preview.session.id; versionFocused = false; cancelPrompt = false; }
      if (fragment) void restoreFocus();
    });
  });
  function keydown(event: KeyboardEvent) {
    if (disabled) return;
    implementationKey(event, { root, preview, implementation, versionFocused,
      version: focused => versionFocused = focused, action: onaction, review, unavailable,
      focusMenu: () => focusMenu = true });
  }
</script>

<!-- svelte-ignore a11y_no_noninteractive_element_interactions (Shortcuts are scoped to this workspace; native controls and editing remain reachable.) -->
<section class="implementation-workspace" aria-label="Implement workspace" bind:this={root} onkeydown={keydown}>
  <aside class="implementation-sidebar">
    <ImplementationMenu {implementation} view={preview.view} capabilities={preview.capabilities} {disabled} bind:versionFocused {onaction} />
    {#key implementation.changes.snapshot}
      <ChangesTree changes={implementation.changes} selected={implementation.diff?.path ?? ''} load={loadDirectory} onselect={selectFile} {disabled} />
    {/key}
  </aside>
  <div class="implementation-main">
    <header class="inspection-header"><strong>Version {implementation.version}</strong>
      <span class="secondary">{implementation.archive ? 'Historical version · read-only' : 'Synthetic fixture · no work is executing'}</span></header>
    <div class="inspection-controls">
      <Button {disabled} aria-pressed={preview.view.review_open} title={preview.capabilities.review ? 'Toggle step review' : 'Review is unavailable for this selection'}
        onpointerdown={preserveComposerFocus} onclick={() => review()}>Toggle review</Button>
      {#if implementation.content_kind === 'diff' && !versionFocused}
        <Button aria-label="Previous diff" disabled={disabled || !preview.capabilities.previous_diff} onpointerdown={preserveComposerFocus}
          onclick={() => onaction({ action: 'select_diff', data: { diff: preview.view.diff - 1 } })}>← Diff</Button>
        <span>{preview.view.diff}/{implementation.zones.length}</span>
        <Button aria-label="Next diff" disabled={disabled || !preview.capabilities.next_diff} onpointerdown={preserveComposerFocus}
          onclick={() => onaction({ action: 'select_diff', data: { diff: preview.view.diff + 1 } })}>Diff →</Button>
        <Button disabled={disabled || !previousFile} onpointerdown={preserveComposerFocus} onclick={() => onaction({ action: 'select_diff', data: { diff: previousFile } })}>Previous file</Button>
        <Button disabled={disabled || !nextFile} onpointerdown={preserveComposerFocus} onclick={() => onaction({ action: 'select_diff', data: { diff: nextFile } })}>Next file</Button>
      {/if}
      {#each ['cancel', 'continue', 'validate'] as action}
        {#if !versionFocused && preview.view.panel === 'step' && preview.actions[action as 'cancel' | 'continue' | 'validate'].visible}
          <Button {disabled} onpointerdown={preserveComposerFocus} onclick={() => unavailable(action as 'cancel' | 'continue' | 'validate')}>{action === 'cancel' ? 'Cancel' : action === 'continue' ? 'Continue' : 'Validate'}</Button>
        {/if}
      {/each}
      {#if preview.view.panel === 'conclusion' && preview.actions.close.visible}<Button {disabled} onclick={() => onaction({ action: 'unavailable', data: { action: 'close' } })}>Close implementation</Button>{/if}
    </div>
    {#if implementation.error}<Notice tone="attention" title="Construction interrupted">{implementation.error}</Notice>{/if}
    <div class="inspection-content" class:with-review={preview.view.review_open && !!preview.draft}>
    <div class="historical-pane">
    {#if implementation.content_kind === 'diff' && implementation.diff && !versionFocused}
      <HistoricalCode diff={implementation.diff} scope={`${scope}/${preview.view.selection?.step}/${preview.view.selection?.substep}`} {memory}
        explanations={preview.view.explanations_visible} canToggle={!preview.view.review_open} {disabled} {loadSyntax}
        ontoggle={() => onaction({ action: 'set_explanations', data: { visible: !preview.view.explanations_visible } })} />
    {:else}
    <ReadingPane viewKey={`${scope}/${versionFocused ? 'version' : preview.view.panel}/${preview.view.selection?.step}/${preview.view.selection?.substep}`}
      positions={memory.reading} followLatest={false} label="Implementation content">
      {#if versionFocused}<h2 class="version-overview">Version {implementation.version}</h2>
      {:else if implementation.content_kind === 'plan'}<SafeContent html={implementation.plan_html} />
      {:else if implementation.content_kind === 'conclusion'}<SafeContent html={implementation.conclusion_html} />
      {:else}<StepOverview {step} number={preview.view.selection?.step ?? 1} human={implementation.content_kind === 'human'} {memory}
        load={loadDetail} onapprove={() => onaction({ action: 'unavailable', data: { action: 'approve' } })} />{/if}
    </ReadingPane>
    {/if}
    </div>
    {#if preview.view.review_open && preview.draft && !versionFocused}
      <ReviewPane review={implementation.review} draft={preview.draft} {memory} {disabled} {loadDetail} {onaction}
        onclose={() => review()} />
    {/if}
    </div>
    <p class="implementation-help secondary">{versionFocused ? '←/→ Version · ↓ Implementation plan' : '↑/↓ Steps · ←/→ Diff · Enter Expand/action · Alt+R Review · E Explanation · PgUp/PgDn Content'} · Tab moves focus · Text editing stays native</p>
  </div>
  {#if cancelPrompt}<CancelPreviewDialog oncancel={() => cancelPrompt = false}
    onconfirm={() => { cancelPrompt = false; onaction({ action: 'unavailable', data: { action: 'cancel' } }); }} />{/if}
</section>
