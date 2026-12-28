import { placeCondition, type TriggerSlot } from './graph';
import type { TriggerCondition, TriggerGroup } from './types';

export type DragPreview = { group: TriggerGroup; row: TriggerCondition; offset: number };

// A boundary can be both outside a bracket and just inside it. Keep the
// original layout for hit testing even as the preview opens a different gap.
function measure(tree: HTMLElement, root: TriggerGroup) {
  const bounds = tree.getBoundingClientRect();
  // On narrow screens the controls wrap below the handle, shifting the row center.
  const centers = [...tree.querySelectorAll('.handle')].map(element => {
    const rect = element.getBoundingClientRect();
    return rect.top + rect.height / 2 - bounds.top;
  });
  const gaps: (TriggerSlot & { left: number })[][] = centers.map(() => []);
  gaps.push([]);
  const levels = tree.querySelectorAll<HTMLElement>('.level');
  let levelIndex = 0, index = 0;
  function visit(level: TriggerGroup) {
    const element = levels[levelIndex++];
    const left = element.getBoundingClientRect().left + parseFloat(getComputedStyle(element).paddingLeft) - bounds.left;
    gaps[index].push({ level, index: 0, left });
    for (const [i, child] of level.children.entries()) {
      if ('children' in child) visit(child);
      else index++;
      gaps[index].push({ level, index: i + 1, left });
    }
  }
  visit(root);
  return { centers, gaps };
}

export function dragCondition(start: PointerEvent, tree: HTMLElement, root: TriggerGroup, row: TriggerCondition,
  preview: (next?: DragPreview) => void, drop: (next: TriggerGroup) => void) {
  if (!start.isPrimary || start.button !== 0) return;
  const handle = start.currentTarget as HTMLElement;
  const handleRect = handle.getBoundingClientRect();
  const grip = start.clientX - handleRect.left;
  const { centers, gaps } = measure(tree, root);
  const origin = [...tree.querySelectorAll('.condition')].indexOf(handle.closest('.condition')!);
  const dialog = tree.closest('dialog')!;
  const controller = new AbortController();
  const { signal } = controller;
  let active = false, frame = 0, point = start;
  let target: TriggerSlot | undefined, next: TriggerGroup | undefined;
  tree.setPointerCapture(start.pointerId);

  function update() {
    const bounds = tree.getBoundingClientRect();
    const x = point.clientX - bounds.left, y = point.clientY - bounds.top;
    if (x < -12 || x > bounds.width + 12 || y < -12 || y > bounds.height + 12) {
      target = next = undefined;
      preview();
      return;
    }
    let index = 0;
    while (index < centers.length && centers[index] < y + (index > origin ? 1 : -1)) index++;
    // At either end of a bracket, dragging sideways alone changes the depth.
    const choices = Math.abs(y - centers[origin]) < handleRect.height / 2
      ? [...gaps[origin], ...gaps[origin + 1]] : gaps[index];
    const distance = (slot: { left: number }) => Math.abs(slot.left + grip - x);
    // At adjacent brackets the same indent can end one group or start the
    // next. Use the nearer row to choose between these two positions.
    const nearerNext = index > 0 && index < centers.length && y > (centers[index - 1] + centers[index]) / 2;
    const slot = choices.reduce((best, item) =>
      distance(item) < distance(best) || (nearerNext && distance(item) === distance(best)) ? item : best);
    if (target !== slot) {
      target = slot;
      next = placeCondition(root, row, slot);
    }
    preview({ group: next!, row, offset: y - centers[index > origin ? index - 1 : index] });
  }
  function scroll() {
    frame = 0;
    const { top, bottom } = dialog.getBoundingClientRect();
    const before = dialog.scrollTop;
    if (point.clientY < top + 36) dialog.scrollTop -= 8;
    else if (point.clientY > bottom - 36) dialog.scrollTop += 8;
    if (dialog.scrollTop !== before) { update(); frame = requestAnimationFrame(scroll); }
  }
  function cancel() {
    controller.abort();
    cancelAnimationFrame(frame);
    if (tree.hasPointerCapture(start.pointerId)) tree.releasePointerCapture(start.pointerId);
    preview();
  }
  tree.addEventListener('pointermove', event => {
    if (event.pointerId !== start.pointerId) return;
    if (!active && Math.hypot(event.clientX - start.clientX, event.clientY - start.clientY) < 4) return;
    active = true;
    point = event;
    update();
    if (!frame) frame = requestAnimationFrame(scroll);
  }, { signal });
  tree.addEventListener('pointerup', event => {
    if (event.pointerId !== start.pointerId) return;
    if (active) { point = event; update(); }
    cancel();
    if (next) drop(next);
  }, { signal });
  tree.addEventListener('lostpointercapture', cancel, { signal });
  tree.addEventListener('pointercancel', cancel, { signal });
  window.addEventListener('blur', cancel, { signal });
  window.addEventListener('keydown', event => {
    if (event.key === 'Escape') { event.preventDefault(); cancel(); }
  }, { signal });
}
