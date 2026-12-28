import { fly, type TransitionConfig } from 'svelte/transition';
import { enabled, numeric, watchMotion } from './motion';

const clamp = (x: number) => Math.min(1, Math.max(0, x));
const smooth = (x: number) => x * x * (3 - 2 * x);

export function swapSignal(node: HTMLElement, y: number) {
  return fly(node, { y, duration: enabled(node) && !document.hidden ? 200 : 0 });
}

// Only entering/leaving the signal slot moves the title. Changing icons keeps its position.
export function signalMotion(node: HTMLElement, _: unknown, { direction }: { direction: 'in' | 'out' }): TransitionConfig {
  if (!enabled(node) || document.hidden) return { duration: 0 };
  const enter = direction === 'in';
  const gap = numeric(node, 'space-2', 4);
  return { duration: enter ? 480 : 330, css: t => {
    const offset = enter ? smooth(t) : (clamp(t * 330 / 180) ** 3);
    const y = enter ? 13 * (1 - t) ** 3 : 31 * clamp((1 - t) * 330 / 245) ** 2;
    const alpha = enter ? smooth(clamp((t - .38) / .54)) : smooth(clamp((t - .26) / .38));
    return `margin-right:${(32 + gap) * (offset - 1)}px;opacity:${alpha};transform:translate(${enter ? -22 * (1 - offset) : 0}px,${y}px) scale(${enter ? .58 + .42 * offset : 1})`;
  } };
}

// The atlas has one row per second. Keep the numbers ticking even with motion disabled.
export function sail(node: HTMLElement, options: { expiry: number; active: boolean }) {
  let visible = true, timer: ReturnType<typeof setTimeout>;
  function update() {
    clearTimeout(timer);
    if (!options.active || !visible || document.hidden) return;
    const step = enabled(node, 'buoy') && numeric(node, 'motion-loop-enabled', 1) ? 50 : 1000;
    function paint() {
      const remaining = Math.max(0, options.expiry - performance.now());
      const frame = Math.min(599, Math.max(0, 600 - Math.ceil(remaining / step) * step / 50));
      node.style.maskPosition = `${frame % 20 * 100 / 19}% ${Math.floor(frame / 20) * 100 / 29}%`;
      if (remaining > 0) timer = setTimeout(paint, Math.ceil(remaining % step || step));
    }
    paint();
  }
  const observer = new IntersectionObserver(([entry]) => { visible = entry.isIntersecting; update(); });
  observer.observe(node);
  const stop = watchMotion(update);
  update();
  return { update(next: typeof options) { options = next; update(); },
    destroy() { clearTimeout(timer); observer.disconnect(); stop(); } };
}

// The keyed row stays mounted until the entire gap has closed. Re-entry cancels both phases.
export function exitCompactRow(node: HTMLElement, finish: () => void) {
  const height = node.getBoundingClientRect().height;
  if (!height || document.hidden || !enabled(node)) return queueMicrotask(finish);
  const animation = node.animate([
    { opacity: 1, height: `${height}px`, easing: 'ease-in-out' },
    { opacity: 0, height: `${height}px`, easing: 'ease-in-out' },
    { opacity: 0, height: '0px' },
  ], { duration: 2500, fill: 'forwards' });
  animation.onfinish = finish;
  return () => animation.cancel();
}

// Filtering, moving a pin or reopening must never look like the daemon deleted a chat.
export function expireRow(node: HTMLElement, removed: () => boolean): TransitionConfig {
  if (node.dataset.activity !== 'sail' || !removed() || document.hidden || !enabled(node)) return { duration: 0 };
  const height = node.offsetHeight;
  const canvas = document.createElement('canvas');
  canvas.width = node.offsetWidth;
  canvas.height = height;
  canvas.style.cssText = 'position:absolute;inset:0;pointer-events:none';
  const ctx = canvas.getContext('2d')!;
  const button = node.querySelector<HTMLElement>('.recent-session')!;
  const title = node.querySelector('.recent-session-title')!;
  const text = document.createRange();
  text.selectNodeContents(title);
  const width = Math.min(button.offsetWidth, 66 + text.getBoundingClientRect().width);
  ctx.fillStyle = getComputedStyle(button).color;
  node.style.position = 'relative';
  node.style.overflow = 'hidden';
  node.append(canvas);
  return { duration: 880, tick: (_, progress) => {
    const ms = progress * 880;
    const edge = (ms - 160) / 380 * width;
    button.style.maskImage = `linear-gradient(to right,transparent ${edge - 40}px,black ${edge + 40}px)`;
    node.style.height = `${height * (1 - smooth(clamp((ms - 520) / 360)))}px`;
    node.style.opacity = String(1 - clamp((ms - 420) / 260));
    ctx.clearRect(0, 0, canvas.width, height);
    for (let i = 0; i < width * 2; i++) {
      const age = (ms - 380 * i / (width * 2) - i * 31 % 90) / 250;
      if (age <= 0 || age >= 1) continue;
      ctx.globalAlpha = .8 * (1 - age);
      ctx.fillRect(i / 2 + (i * 13 % 19 - 6) * age, height / 2 + i * 7 % 15 - 7 - (5 + i % 11) * age, 1, 1);
    }
  } };
}
