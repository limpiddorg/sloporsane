// Page-memory reading positions only. Never persisted in session history.
export interface ReadingPosition { top: number; following: boolean }

export function readingPositions(node: HTMLElement, options: { key: string; positions: Map<string, number> }) {
  const keyFor = (element: HTMLElement) => `${options.key}/${element.getAttribute('aria-label') || 'content'}`;
  const save = (event: Event) => { if (event.target instanceof HTMLElement && (event.target.tagName === 'PRE' || event.target === node)) options.positions.set(keyFor(event.target), event.target.scrollTop); };
  const restore = () => { for (const element of [node, ...node.querySelectorAll<HTMLElement>('pre')]) element.scrollTop = options.positions.get(keyFor(element)) ?? 0; };
  let frame = requestAnimationFrame(restore);
  node.addEventListener('scroll', save, true);
  return { update(next: typeof options) { options = next; cancelAnimationFrame(frame); frame = requestAnimationFrame(restore); },
    destroy() { cancelAnimationFrame(frame); node.removeEventListener('scroll', save, true); } };
}
