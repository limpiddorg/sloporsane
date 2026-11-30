import type { Action, ImplementationView, PreviewState, UnavailableAction } from './protocol';

interface Context {
  root: HTMLElement; preview: PreviewState; implementation: ImplementationView; versionFocused: boolean;
  version: (focused: boolean) => void; action: (action: Action) => void;
  review: (slash?: boolean) => void; focusMenu: () => void;
  unavailable: (action: UnavailableAction) => void;
}

// Native Tab, browser history/address/tab shortcuts and nonempty text editing stay native.
export function implementationKey(event: KeyboardEvent, context: Context) {
  const { root, preview, implementation: built } = context;
  const target = event.target as HTMLElement;
  if (event.defaultPrevented || event.isComposing || target.closest('dialog')) return;
  const textarea = target instanceof HTMLTextAreaElement ? target : null;
  const editing = !!textarea || target.matches('input, select, [contenteditable="true"]');
  if (event.altKey && !event.ctrlKey && !event.metaKey && event.key.toLowerCase() === 'r') {
    event.preventDefault(); context.review(); return;
  }
  if (event.metaKey || event.ctrlKey || event.altKey || event.shiftKey) return;
  if (event.key === 'Escape' && preview.view.review_open) {
    event.preventDefault(); context.action({ action: 'set_review', data: { open: false } }); context.focusMenu(); return;
  }
  if (editing && (!textarea || textarea.value !== '')) return;
  const horizontal = event.key === 'ArrowLeft' || event.key === 'ArrowRight';
  const direction = event.key === 'ArrowLeft' || event.key === 'ArrowUp' || event.key === 'PageUp' ? -1 : 1;
  if (horizontal && (target.closest('.proposal-actions') || textarea) && preview.actions.accept.visible) {
    const buttons = [...root.querySelectorAll<HTMLButtonElement>('.proposal-actions button')];
    if (buttons.length) { event.preventDefault(); buttons[direction < 0 ? 0 : 1].focus(); }
    return;
  }
  if (horizontal) {
    event.preventDefault();
    if (context.versionFocused || target.matches('.version-label')) {
      if (direction < 0 ? preview.capabilities.previous_version : preview.capabilities.next_version)
        context.action({ action: 'select_version', data: { version: built.version + direction } });
    } else if (built.content_kind === 'diff' && (direction < 0 ? preview.capabilities.previous_diff : preview.capabilities.next_diff)) {
      context.action({ action: 'select_diff', data: { diff: preview.view.diff + direction } });
    }
    return;
  }
  if (event.key === 'ArrowUp' || event.key === 'ArrowDown') {
    event.preventDefault();
    if (context.versionFocused) {
      if (direction > 0) { context.version(false); context.action({ action: 'select_panel', data: { panel: 'plan' } }); context.focusMenu(); }
      return;
    }
    const rows: Action[] = [{ action: 'select_panel', data: { panel: 'plan' } }, ...built.menu.filter(row => !row.disabled).map(row => ({
      action: 'select_item' as const, data: { step: row.step, ...(row.substep ? { substep: row.substep } : {}) },
    })), ...(preview.capabilities.conclusion ? [{ action: 'select_panel' as const, data: { panel: 'conclusion' as const } }] : [])];
    const current = rows.findIndex(row => row.action === 'select_panel' ? preview.view.panel === row.data.panel :
      row.action === 'select_item' && preview.view.panel === 'step' && row.data.step === preview.view.selection?.step && (row.data.substep ?? null) === preview.view.selection?.substep);
    if (current === 0 && direction < 0 && built.version_count > 1) {
      context.version(true); root.querySelector<HTMLButtonElement>('.version-label')?.focus(); return;
    }
    const next = Math.max(0, Math.min(rows.length - 1, current + direction));
    if (next !== current) { context.action(rows[next]); if (!textarea) context.focusMenu(); }
    return;
  }
  if (event.key === 'PageUp' || event.key === 'PageDown') {
    const pane = root.querySelector<HTMLElement>(preview.view.review_open ? '.review-pane .reading-pane' : '.historical-pane .code-viewport, .historical-pane .reading-pane');
    if (pane) { event.preventDefault(); pane.scrollBy({ top: direction * pane.clientHeight * .85 }); }
    return;
  }
  if (!editing && event.key === '/') { event.preventDefault(); context.review(true); return; }
  if (!editing && event.key.toLowerCase() === 'e' && built.content_kind === 'diff' && !preview.view.review_open) {
    event.preventDefault(); context.action({ action: 'set_explanations', data: { visible: !preview.view.explanations_visible } }); return;
  }
  if (event.key === 'Enter' && target.matches('.implementation-row')) {
    if (preview.view.panel !== 'step' || !target.dataset.step || target.getAttribute('aria-current') !== 'true') return;
    event.preventDefault();
    const row = built.menu.find(row => row.step === preview.view.selection?.step && row.substep === preview.view.selection?.substep);
    if (row?.expandable) context.action({ action: 'toggle_step', data: { step: row.step } });
    else if (row?.kind === 'human') context.unavailable('validate');
    else for (const action of ['cancel', 'continue'] as const) if (preview.actions[action].visible) { context.unavailable(action); break; }
  }
}
