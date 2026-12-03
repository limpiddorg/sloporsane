// Browser editing and top-layer controls take precedence over workspace shortcuts.
export type KeyHint = [key: string, label: string];
export function overlayOwnsKeys() {
  return !!document.querySelector('dialog[open], [popover]:popover-open');
}
export function editable(target: EventTarget | null) {
  return target instanceof HTMLElement && !!target.closest('input, textarea, select, [contenteditable="true"]');
}
export function pageScroll(node: Element | null, direction: number) {
  if (node instanceof HTMLElement) node.scrollBy({ top: direction * node.clientHeight * .85, behavior: 'instant' });
}
export function moveChoice(container: Element | null, direction: number) {
  const buttons = [...container?.querySelectorAll<HTMLButtonElement>('button:not(:disabled)') ?? []];
  if (!buttons.length) return;
  const index = buttons.indexOf(document.activeElement as HTMLButtonElement);
  buttons[(index + direction + buttons.length) % buttons.length].focus();
}
