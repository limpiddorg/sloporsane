<script lang="ts">
  import { tick } from 'svelte';
  import Button from './Button.svelte';
  import { preserveComposerFocus } from './focus';
  import type { Action, ImplementationView, PreviewState } from './protocol';
  let { implementation, view, capabilities, disabled = false, versionFocused = $bindable(false), onaction }: {
    implementation: ImplementationView; view: PreviewState['view']; capabilities: PreviewState['capabilities'];
    disabled?: boolean; versionFocused?: boolean; onaction: (action: Action) => void;
  } = $props();
  let menu: HTMLElement;
  function select(action: Action) { versionFocused = false; onaction(action); }
  $effect(() => {
    const key = `${implementation.version}/${view.panel}/${view.selection?.step}/${view.selection?.substep}`;
    void tick().then(() => {
      if (!key || !menu) return;
      const row = menu.querySelector<HTMLElement>('[aria-current="true"]');
      if (!row) return;
      const area = menu.getBoundingClientRect(), box = row.getBoundingClientRect();
      if (box.top < area.top) menu.scrollTop -= area.top - box.top;
      else if (box.bottom > area.bottom) menu.scrollTop += box.bottom - area.bottom;
    });
  });
</script>

<div class="implementation-navigation">
  <div class="version-selector" aria-label="Implementation version">
    <Button aria-label="Previous version" disabled={disabled || !capabilities.previous_version}
      onpointerdown={preserveComposerFocus} onclick={() => onaction({ action: 'select_version', data: { version: implementation.version - 1 } })}>←</Button>
    {#if implementation.version_count > 1}
      <button class="version-label" type="button" aria-pressed={versionFocused} {disabled}
        onfocus={() => versionFocused = true} onclick={() => versionFocused = true}>Version {implementation.version}</button>
    {:else}<strong>Version {implementation.version}</strong>{/if}
    <Button aria-label="Next version" disabled={disabled || !capabilities.next_version}
      onpointerdown={preserveComposerFocus} onclick={() => onaction({ action: 'select_version', data: { version: implementation.version + 1 } })}>→</Button>
  </div>
  <nav class="implementation-menu" aria-label="Implementation steps" bind:this={menu}>
    <button class="implementation-row document-row" data-panel="plan" type="button" {disabled}
      aria-current={!versionFocused && view.panel === 'plan' ? 'true' : undefined}
      onpointerdown={preserveComposerFocus} onclick={() => select({ action: 'select_panel', data: { panel: 'plan' } })}>Implementation plan</button>
    {#each implementation.menu as row (`${row.step}/${row.substep}`)}
      <div class="menu-row-wrapper {row.kind} {row.status}">
        <button type="button" class="implementation-row" data-step={row.step} data-substep={row.substep ?? ''}
          disabled={disabled || row.disabled} aria-current={!versionFocused && view.panel === 'step' && view.selection?.step === row.step && view.selection.substep === row.substep ? 'true' : undefined}
          onpointerdown={preserveComposerFocus}
          onclick={() => select({ action: 'select_item', data: { step: row.step, ...(row.substep ? { substep: row.substep } : {}) } })}>
          <span class="menu-title">{row.title}</span>
          <span class="menu-status">{row.status === 'validated' ? 'Validated' : row.status === 'active' ? 'Running · synthetic' : row.status === 'ready' ? 'Constructed' : row.status === 'unnecessary' ? 'Unnecessary' : 'Not constructed'}</span>
          {#if row.summary}<span class="menu-statistics">{row.summary}</span>{/if}
        </button>
        {#if row.expandable}
          <button type="button" class="expand-step" aria-label={`${view.expanded.includes(row.step) ? 'Collapse' : 'Expand'} step ${row.step}`}
            aria-expanded={view.expanded.includes(row.step)} {disabled} onpointerdown={preserveComposerFocus}
            onclick={() => select({ action: 'toggle_step', data: { step: row.step } })}>{view.expanded.includes(row.step) ? '▾' : '▸'}</button>
        {/if}
      </div>
    {/each}
    <button class="implementation-row document-row" data-panel="conclusion" type="button" disabled={disabled || !capabilities.conclusion}
      aria-current={!versionFocused && view.panel === 'conclusion' ? 'true' : undefined} onpointerdown={preserveComposerFocus}
      onclick={() => select({ action: 'select_panel', data: { panel: 'conclusion' } })}>Conclusion</button>
  </nav>
</div>
