import { milliseconds, numeric } from './motion';

// Native popovers stay in the top layer, including inside native modal dialogs.
export function floating(node: HTMLElement, options: { anchor: HTMLElement; side?: 'top' | 'bottom'; align?: 'start' | 'end'; point?: { x: number; y: number }; matchWidth?: boolean; maxHeight?: number }) {
  node.setAttribute('popover', 'manual');
  node.showPopover();
  const place = () => {
    const anchor = options.anchor.getBoundingClientRect();
    const gap = numeric(node, 'popover-gap'), gutter = numeric(node, 'viewport-gutter');
    const viewport = window.visualViewport;
    const left = viewport?.offsetLeft ?? 0, top = viewport?.offsetTop ?? 0;
    const width = viewport?.width ?? innerWidth, height = viewport?.height ?? innerHeight;
    node.style.maxWidth = `${width - gutter * 2}px`;
    if (options.matchWidth) node.style.width = `${anchor.width}px`;
    const above = anchor.top - top - gap - gutter, below = top + height - anchor.bottom - gap - gutter;
    const up = !options.point && (options.side === 'top' ? above >= node.scrollHeight || above >= below : below < node.scrollHeight && above > below);
    node.style.maxHeight = `${Math.min(options.maxHeight ?? Infinity, Math.max(0, options.point ? height - gutter * 2 : up ? above : below))}px`;
    // Measure layout dimensions, not the transform of an in-flight reveal.
    const rect = { width: node.offsetWidth, height: node.offsetHeight };
    const x = options.point?.x ?? (options.align === 'end' ? anchor.right - rect.width : anchor.left);
    const y = options.point?.y ?? (up ? anchor.top - gap - rect.height : anchor.bottom + gap);
    node.style.left = `${Math.max(left + gutter, Math.min(x, left + width - gutter - rect.width))}px`;
    node.style.top = `${Math.max(top + gutter, Math.min(y, top + height - gutter - rect.height))}px`;
    node.style.setProperty('--reveal-direction', up ? 'up' : 'down');
    node.style.setProperty('--reveal-transform-origin', up ? 'bottom' : 'top');
  };
  place();
  const observer = new ResizeObserver(place);
  observer.observe(node); observer.observe(options.anchor);
  window.addEventListener('resize', place); window.addEventListener('scroll', place, true);
  window.visualViewport?.addEventListener('resize', place);
  return { update(next: typeof options) { options = next; place(); }, destroy() {
    observer.disconnect(); window.removeEventListener('resize', place); window.removeEventListener('scroll', place, true);
    window.visualViewport?.removeEventListener('resize', place); if (node.isConnected) node.hidePopover();
  } };
}

export function menuKeys(node: HTMLElement, close: (restore: boolean) => void) {
  let search = '', timer: ReturnType<typeof setTimeout>;
  const keydown = (event: KeyboardEvent) => {
    if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); close(true); return; }
    if (event.key === 'Tab') { close(true); return; }
    const items = [...node.querySelectorAll<HTMLElement>('[role^="menuitem"]:not(:disabled), [role="option"]:not(:disabled)')];
    const index = items.indexOf(document.activeElement as HTMLElement);
    let next: HTMLElement | undefined;
    if (['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) {
      next = items[event.key === 'Home' ? 0 : event.key === 'End' ? items.length - 1 :
        (index + (event.key === 'ArrowDown' ? 1 : -1) + items.length) % items.length];
    } else if (event.key.length === 1 && !event.ctrlKey && !event.metaKey && event.key !== ' ') {
      search += event.key.toLocaleLowerCase(); clearTimeout(timer);
      timer = setTimeout(() => search = '', milliseconds(node, 'menu-typeahead-delay'));
      next = [...items.slice(index + 1), ...items.slice(0, index + 1)].find(item => item.textContent?.trim().toLocaleLowerCase().startsWith(search));
    } else return;
    event.preventDefault(); next?.focus(); next?.scrollIntoView({ block: 'nearest' });
  };
  node.addEventListener('keydown', keydown);
  return { destroy() { clearTimeout(timer); node.removeEventListener('keydown', keydown); } };
}

let locks = 0, originalOverflow = '';
export function modal(node: HTMLDialogElement) {
  let active = false, previous: HTMLElement | null = null;
  const sync = () => {
    // Exit paint must not leave a closed dialog in keyboard or accessibility order.
    node.inert = !node.open;
    node.setAttribute('aria-hidden', String(!node.open));
    if (active === node.open) return;
    active = node.open;
    if (active) {
      // showModal already handles inertness and focus. Animation never delays safety.
      if (locks++ === 0) { originalOverflow = document.body.style.overflow; document.body.style.overflow = 'hidden'; }
    } else {
      if (--locks === 0) document.body.style.overflow = originalOverflow;
      previous?.focus({ preventScroll: true }); previous = null;
    }
  };
  const before = (event: Event) => {
    if ((event as ToggleEvent).newState === 'open') {
      previous = document.activeElement as HTMLElement;
      node.inert = false; node.removeAttribute('aria-hidden');
    }
  };
  const observer = new MutationObserver(sync); observer.observe(node, { attributes: true, attributeFilter: ['open'] });
  node.addEventListener('beforetoggle', before); sync();
  return { destroy() { observer.disconnect(); node.removeEventListener('beforetoggle', before);
    if (active && --locks === 0) document.body.style.overflow = originalOverflow;
  } };
}
