// Measure the available grid cell, keeping both ends of a long workspace visible.
export function workspaceLabel(node: HTMLElement, path: string) {
  const context = document.createElement('canvas').getContext('2d')!;
  function fit() {
    context.font = getComputedStyle(node).font;
    const width = node.clientWidth;
    const fits = (text: string) => context.measureText(text).width <= width;
    if (fits(path)) { node.textContent = path; return; }
    const chars = Array.from(path);
    const shorten = (n: number) => chars.slice(0, Math.floor(n / 2)).join('') + '...' +
      chars.slice(chars.length - Math.ceil(n / 2)).join('');
    let low = 0, high = chars.length;
    while (low + 1 < high) {
      const mid = Math.floor((low + high) / 2);
      if (fits(shorten(mid))) low = mid;
      else high = mid;
    }
    node.textContent = shorten(low);
  }
  const observer = new ResizeObserver(fit);
  observer.observe(node);
  void document.fonts.ready.then(fit);
  return {
    update(value: string) { path = value; fit(); },
    destroy() { observer.disconnect(); }
  };
}
