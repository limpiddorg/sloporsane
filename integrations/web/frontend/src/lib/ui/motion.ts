import type { TransitionConfig } from 'svelte/transition';

export type Direction = 'up' | 'down' | 'left' | 'right';
export const token = (node: Element, name: string) => getComputedStyle(node).getPropertyValue(`--${name}`).trim();
export function numeric(node: Element, name: string, fallback = 0) {
  const value = Number.parseFloat(token(node, name));
  return Number.isFinite(value) ? value : fallback;
}
export function reduced() {
  return matchMedia('(prefers-reduced-motion: reduce)').matches || document.documentElement.dataset.reducedMotion === 'true';
}
export function enabled(node: Element, effect?: string) {
  return !reduced() && numeric(node, 'motion-enabled', 1) > 0 && (!effect || numeric(node, `${effect}-enabled`, 1) > 0);
}
export const milliseconds = (node: Element, name: string) => numeric(node, name) * (/^[\d.]+s$/.test(token(node, name)) ? 1000 : 1);
export const duration = (node: Element, name: string, effect?: string) => enabled(node, effect) ?
  Math.max(0, milliseconds(node, name) * numeric(node, 'motion-duration-multiplier', 1)) : 0;
export const distance = (node: Element, name: string) => enabled(node) ? numeric(node, name) * numeric(node, 'motion-distance-multiplier', 1) : 0;
export const scale = (node: Element, name: string) => enabled(node) ? 1 + (numeric(node, name, 1) - 1) * numeric(node, 'motion-intensity-multiplier', 1) : 1;
export const opacity = (node: Element, name: string) => 1 - (1 - numeric(node, name, 1)) * Math.min(1, Math.max(0, numeric(node, 'motion-intensity-multiplier', 1)));

// CSS cubic-bezier tokens also drive Svelte's interruptible JS transitions.
function ease(value: string) {
  if (value === 'linear') return (t: number) => t;
  const points = value.match(/cubic-bezier\(([^)]+)\)/)?.[1].split(',').map(Number) ?? [0.2, 0, 0, 1];
  const [x1, y1, x2, y2] = points;
  const curve = (t: number, a: number, b: number) => 3 * (1 - t) ** 2 * t * a + 3 * (1 - t) * t ** 2 * b + t ** 3;
  return (x: number) => {
    let low = 0, high = 1;
    for (let i = 0; i < 16; i++) { const middle = (low + high) / 2; if (curve(middle, x1, x2) < x) low = middle; else high = middle; }
    return curve((low + high) / 2, y1, y2);
  };
}
export function reveal(node: HTMLElement, options: { direction?: Direction } = {}, transition: { direction: 'in' | 'out' } = { direction: 'in' }): TransitionConfig {
  const entering = transition.direction === 'in';
  const direction = options.direction ?? token(node, 'reveal-direction') as Direction;
  const start = numeric(node, 'reveal-start-clip'), end = numeric(node, 'reveal-end-clip');
  const from = opacity(node, 'reveal-start-opacity'), to = opacity(node, 'reveal-end-opacity');
  const a = scale(node, 'reveal-start-scale'), b = scale(node, 'reveal-end-scale');
  const dx = distance(node, 'reveal-offset-x'), dy = distance(node, 'reveal-offset-y');
  const origins = { up: 'bottom', down: 'top', left: 'right', right: 'left' };
  return { duration: duration(node, `reveal-${entering ? 'enter' : 'exit'}-duration`, 'reveal'), delay: duration(node, 'reveal-delay', 'reveal'),
    easing: ease(token(node, `reveal-${entering ? 'enter' : 'exit'}-ease`)), css: t => {
      const clip = start + (end - start) * t;
      const inset = direction === 'up' ? `${clip}% 0 0 0` : direction === 'left' ? `0 0 0 ${clip}%` : direction === 'right' ? `0 ${clip}% 0 0` : `0 0 ${clip}% 0`;
      const x = (direction === 'left' ? -dy : direction === 'right' ? dy : dx) * (1 - t);
      const y = (direction === 'up' ? -dy : direction === 'down' ? dy : 0) * (1 - t);
      return `opacity:${from + (to - from) * t};transform-origin:${options.direction ? origins[direction] : token(node, 'reveal-transform-origin')};transform:translate(${x}px,${y}px) scale(${a + (b - a) * t});clip-path:inset(${inset});`;
    } };
}
export function appear(node: HTMLElement, options: { kind?: string; enabled?: boolean; index?: number; sweep?: boolean } = {}, transition: { direction: 'in' | 'out' } = { direction: 'in' }): TransitionConfig {
  const kind = options.kind ?? 'message', entering = transition.direction === 'in';
  const prefix = kind === 'status' ? 'status-transition' : `${kind}-${entering ? 'enter' : 'exit'}`;
  const from = opacity(node, kind === 'message' || kind === 'tooltip' || kind === 'status' ? `${kind}-enter-opacity` : `${kind}-start-opacity`);
  const offset = distance(node, `${kind}-enter-offset`);
  const startScale = scale(node, kind === 'modal' ? `modal-${entering ? 'enter' : 'exit'}-scale` : kind === 'status' ? 'status-enter-scale' : `${kind}-start-scale`);
  const delay = kind === 'message' ? Math.min((options.index ?? 0) * milliseconds(node, 'message-stagger-delay'), milliseconds(node, 'message-stagger-max-delay')) : milliseconds(node, `${prefix}-delay`);
  return { duration: options.enabled === false ? 0 : duration(node, `${prefix}-duration`, kind),
    delay: enabled(node, kind) ? delay * numeric(node, 'motion-duration-multiplier', 1) : 0,
    easing: ease(token(node, `${prefix}-ease`)),
    css: t => {
      if (options.sweep) {
        const edge = 120 * t;
        return `mask-image:linear-gradient(to right,#000 ${edge - 20}%,transparent ${edge}%);`;
      }
      return `opacity:${from + (1 - from) * t};transform:translateY(${offset * (1 - t)}px) scale(${startScale + (1 - startScale) * t});`;
    } };
}
export function collapse(node: HTMLElement, _: unknown = {}, transition: { direction: 'in' | 'out' } = { direction: 'in' }): TransitionConfig {
  const height = node.scrollHeight;
  const selected = !!window.getSelection()?.toString();
  return { duration: selected ? 0 : duration(node, `resize-${transition.direction === 'in' ? 'expand' : 'collapse'}-duration`, 'resize'),
    easing: ease(token(node, 'resize-ease')), css: t => `height:${height * t}px;overflow:hidden;` };
}

const subscribers = new Set<() => void>();
export function watchMotion(callback: () => void) { subscribers.add(callback); return () => { subscribers.delete(callback); }; }
export function installMotion() {
  const query = matchMedia('(prefers-reduced-motion: reduce)');
  const update = () => {
    if (!enabled(document.documentElement)) for (const animation of document.getAnimations()) {
      if (animation.effect?.getTiming().iterations === Infinity) animation.cancel();
      else { try { animation.finish(); } catch { animation.cancel(); } }
    }
    for (const callback of subscribers) callback();
  };
  const observer = new MutationObserver(update);
  observer.observe(document.documentElement, { attributes: true, attributeFilter: ['style', 'data-reduced-motion'] });
  query.addEventListener('change', update);
  document.addEventListener('visibilitychange', update);
  return () => { observer.disconnect(); query.removeEventListener('change', update); document.removeEventListener('visibilitychange', update); };
}

// Observe the intrinsic child, never the animated wrapper. This avoids feedback loops.
export function resize(node: HTMLElement, options: { width?: boolean; throttle?: boolean } = {}) {
  const content = node.firstElementChild as HTMLElement;
  // Layout sizes exclude the dialog's entrance transform. Hidden dialogs establish
  // their first size on opening instead of expanding from zero under the fade.
  const size = (element: HTMLElement) => ({ width: element.offsetWidth, height: element.offsetHeight });
  let previous = node.getClientRects().length ? size(content) : undefined, animation: Animation | undefined;
  let timer: ReturnType<typeof setTimeout> | undefined;
  const cancel = () => { animation?.cancel(); animation = undefined; };
  const measure = () => {
    timer = undefined;
    if (!node.getClientRects().length) { cancel(); previous = undefined; return; }
    const next = size(content), current = size(node);
    if (!previous) { previous = next; return; }
    const viewport = node.closest('.reading-pane');
    const away = viewport && viewport.scrollHeight - viewport.scrollTop - viewport.clientHeight > numeric(node, 'scroll-follow-threshold');
    const selection = window.getSelection();
    const selecting = selection && !selection.isCollapsed && selection.anchorNode && node.contains(selection.anchorNode);
    const skip = !enabled(node, 'resize') || document.hidden || away || selecting || node.closest('[data-resizing="true"]');
    const height = numeric(node, 'resize-animate-height', 1) > 0 && Math.abs(next.height - previous.height) >= numeric(node, 'resize-min-delta');
    const width = options.width && numeric(node, 'resize-animate-width', 1) > 0 && Math.abs(next.width - previous.width) >= numeric(node, 'resize-min-delta');
    if (!skip && (height || width)) {
      const from = animation ? current : previous;
      cancel();
      animation = node.animate([
        { ...(height ? { height: `${from.height}px` } : {}), ...(width ? { width: `${from.width}px` } : {}) },
        { ...(height ? { height: `${next.height}px` } : {}), ...(width ? { width: `${next.width}px` } : {}) },
      ], { duration: duration(node, `resize-${next.height >= from.height ? 'expand' : 'collapse'}-duration`, 'resize'),
        delay: duration(node, 'resize-delay', 'resize'), easing: token(node, 'resize-ease'), fill: 'both' });
      animation.onfinish = cancel;
    } else if (skip) cancel();
    previous = next;
  };
  const observer = new ResizeObserver(() => {
    // Discrete dialog changes must be captured before paint, not after the new
    // intrinsic size has flashed on screen. Streaming content remains throttled.
    if (options.throttle === false) measure();
    else if (!timer) timer = setTimeout(measure, milliseconds(node, 'resize-stream-throttle'));
  });
  observer.observe(content);
  const stop = watchMotion(() => { if (!enabled(node, 'resize')) { cancel(); previous = node.getClientRects().length ? size(content) : undefined; } });
  return { destroy() { observer.disconnect(); stop(); clearTimeout(timer); cancel(); } };
}

const buoyPositions = Array.from({ length: 200 }, (_, i) =>
  `${i % 10 * 100 / 9}% ${Math.floor(i / 10) * 100 / 19}%`);

export function buoyPosition(elapsed: number, period: number) {
  return buoyPositions[Math.floor((elapsed % period) * buoyPositions.length / period)];
}

export function loop(node: HTMLElement, options: { kind: 'dot' | 'sweep' | 'spinner' | 'glow' | 'buoy'; active: boolean }) {
  let visible = true, animation: Animation | undefined;
  let frame: number | undefined;
  const stop = () => {
    animation?.cancel(); animation = undefined;
    if (frame !== undefined) {
      cancelAnimationFrame(frame);
      frame = undefined;
      node.style.maskPosition = '';
    }
  };
  const update = () => {
    stop();
    const kind = options.kind;
    const prefix = kind === 'dot' ? 'agent-dot' : kind === 'sweep' ? 'agent-sweep' : kind === 'glow' ? 'implement-glow' : kind;
    if (!options.active || !visible || document.hidden || !enabled(node, prefix) || !numeric(node, 'motion-loop-enabled', 1)) return;
    const active = duration(node, `${prefix}-duration`), pause = kind === 'sweep' ? duration(node, 'agent-sweep-pause') : 0;
    if (active <= 0) return;
    if (kind === 'buoy') {
      let start: number | undefined, previous = '';
      const paint = (now: number) => {
        start ??= now;
        const position = buoyPosition(now - start, active);
        if (position !== previous) node.style.maskPosition = previous = position;
        frame = requestAnimationFrame(paint);
      };
      frame = requestAnimationFrame(paint);
      return;
    }
    let frames: Keyframe[];
    if (kind === 'sweep') {
      const start = `${token(node, 'agent-sweep-start-position')} 0`, end = `${token(node, 'agent-sweep-end-position')} 0`;
      frames = [{ backgroundPosition: start, offset: 0 }, { backgroundPosition: end, offset: active / (active + pause) }, { backgroundPosition: end, offset: 1 }];
    } else if (kind === 'spinner') frames = [{ transform: 'rotate(0deg)' }, { transform: 'rotate(360deg)' }];
    else if (kind === 'glow') frames = [{ '--implement-glow-angle': '0deg' }, { '--implement-glow-angle': '360deg' }];
    else frames = [0, 1, 0].map(max => ({ opacity: opacity(node, `${prefix}-${max ? 'max' : 'min'}-opacity`),
      transform: `scale(${scale(node, `${prefix}-${max ? 'max' : 'min'}-scale`)})` }));
    animation = node.animate(frames, { duration: active + pause, delay: duration(node, `${prefix}-delay`), iterations: Infinity,
      easing: token(node, `${prefix}-ease`) || token(node, 'ease-linear') });
  };
  const observer = new IntersectionObserver(entries => {
    const next = entries[entries.length - 1].isIntersecting;
    if (visible === next) return;
    visible = next;
    update();
  });
  observer.observe(node);
  const unsubscribe = watchMotion(update);
  update();
  return {
    update(next: typeof options) {
      // A fresh options object on a live update must not rewind the animation.
      if (next.kind === options.kind && next.active === options.active) return;
      options = next;
      update();
    },
    destroy() { stop(); observer.disconnect(); unsubscribe(); },
  };
}
