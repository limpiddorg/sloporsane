import type { DaemonConnection, Payload } from './daemon';
import { imageFiles } from './turnFiles';

// A supplied filename is a caption, never a workspace path or a renderer choice.
export function attachmentName(image: Payload) {
  const ext = image.mime === 'image/png' ? 'png' : image.mime === 'image/jpeg' ? 'jpg' : image.mime === 'image/webp' ? 'webp' : '';
  if (!ext || typeof image.id !== 'string' || !image.id) return;
  const name = String(image.name || '').split(/[\\/]/).at(-1)?.trim() || 'Image';
  return name.toLowerCase().endsWith(`.${ext}`) || (ext === 'jpg' && /\.jpeg$/i.test(name)) ? name : `${name}.${ext}`;
}

async function readImage(connection: DaemonConnection, sessionId: string, fileKey: string | undefined, node: HTMLElement) {
  const { attachment: id, message: messageId, workspacePreview: path } = node.dataset;
  const type = id ? 'message.image' : 'workspace.image';
  if (!id && (!path || !fileKey)) throw new Error('Workspace file access unavailable.');
  const reply = await connection.request(type, id ? { sessionId, messageId, id } : { sessionId, fileKey, path });
  const image = id ? reply.image : reply;
  const limit = (id ? 5 : 10) * 1024 * 1024;
  if (reply.type !== type || (id && (reply.sessionId !== sessionId || reply.messageId !== messageId ||
      image?.id !== id || image.mime !== node.dataset.mime)) || !/^image\/(png|jpeg|gif|webp|avif|svg\+xml)$/.test(image.mime) ||
      typeof image.data !== 'string' || !image.data || image.data.length > 4 * Math.ceil(limit / 3) || /[^A-Za-z0-9+/=]/.test(image.data))
    throw new Error('Invalid image preview.');
  // SVG stays in an image context, never a DOM fragment or same-origin document.
  return `data:${image.mime};base64,${image.data}`;
}

const selector = '.conversation-image, [data-desktop-preview]';

// Group the actual controls, not paths parsed from text. Paragraph breaks alone
// don't split a stack, but prose, a document or a new turn does.
function stackImages(controls: HTMLElement[]) {
  const range = document.createRange();
  let first = 0;
  controls.forEach((node, i) => {
    if (!i) return;
    const previous = controls[i - 1];
    range.setStartAfter(previous);
    range.setEndBefore(node);
    if (previous.closest('[data-preview-turn]')?.getAttribute('data-preview-turn') !==
        node.closest('[data-preview-turn]')?.getAttribute('data-preview-turn') || range.toString().trim()) {
      first = i;
      return;
    }
    controls[first].dataset.stackCount = String(i - first + 1);
    node.dataset.stacked = String(i - first + 1);
  });
}

// Markdown is rendered as safe HTML, and can be replaced as a reply streams.
// Share each read with the viewer and keep only a small recent window across replacements.
export function observeImages(root: HTMLElement, connection: DaemonConnection, sessionId: string, fileKey?: string) {
  const recent = new Map<string, Promise<string>>();
  const waiting = new Set<HTMLElement>();
  const observed = new Set<HTMLElement>();
  let active = 0, closed = false;
  function register(node: HTMLElement) {
    const { workspacePreview, name, message, attachment } = node.dataset;
    const path = workspacePreview ?? name!;
    const label = node.textContent?.trim() || path.split('/').at(-1)!;
    const key = JSON.stringify([message ?? node.closest<HTMLElement>('[data-message-id]')?.dataset.messageId, attachment, workspacePreview]);
    let pending: Promise<string> | undefined;
    function load() {
      if (closed) return Promise.reject(new Error('Preview closed.'));
      if (pending) return pending;
      pending = recent.get(key) ?? readImage(connection, sessionId, fileKey, node);
      recent.set(key, pending);
      if (recent.size > 6) recent.delete(recent.keys().next().value!);
      pending.then(source => {
        if (closed || !root.contains(node)) return;
        const img = new Image();
        img.alt = label;
        img.decoding = 'async';
        img.onload = () => { if (!closed) node.dataset.status = ''; };
        img.onerror = () => { if (!closed) { img.remove(); failed(); } };
        img.src = source;
        node.prepend(img);
      }, failed);
      return pending;
    }
    function failed() {
      if (closed) return;
      node.dataset.status = 'Preview unavailable';
      if (recent.get(key) === pending) recent.delete(key);
      pending = undefined;
    }
    node.setAttribute('aria-label', label);
    node.dataset.status = 'Loading image…';
    imageFiles.set(node, { path, imageSource: load });
    visible.observe(node);
  }
  function drain() {
    // Leave room for explicit navigation on the bridge's four file-read slots.
    while (!closed && active < 2 && waiting.size) {
      const node = waiting.values().next().value!;
      waiting.delete(node);
      visible.unobserve(node);
      if (!root.contains(node)) continue;
      active++;
      void imageFiles.get(node)!.imageSource!().then(done, done);
    }
  }
  function done() { active--; drain(); }
  const visible = new IntersectionObserver(entries => {
    for (const { target, isIntersecting } of entries) {
      if (isIntersecting) waiting.add(target as HTMLElement);
      else waiting.delete(target as HTMLElement);
    }
    drain();
  }, { rootMargin: '240px' });
  function refresh() {
    // Include failed screenshots that have dropped out of the gallery.
    for (const node of root.querySelectorAll<HTMLElement>('[data-stacked], [data-stack-count]')) {
      delete node.dataset.stackCount;
      delete node.dataset.stacked;
    }
    for (const node of observed) if (!root.contains(node)) {
      observed.delete(node);
      waiting.delete(node);
      visible.unobserve(node);
    }
    const controls = [...root.querySelectorAll<HTMLElement>(selector)];
    stackImages(controls);
    for (const node of controls) if (!observed.has(node) && node.matches('.conversation-image')) {
      observed.add(node);
      register(node);
    }
  }
  const changes = new MutationObserver(records => {
    if (records.some(record => record.type === 'attributes' || [...record.addedNodes, ...record.removedNodes]
      .some(node => node instanceof Element && (node.matches(selector) || node.querySelector(selector))))) refresh();
  });
  changes.observe(root, { subtree: true, childList: true, attributeFilter: ['data-desktop-preview'] });
  refresh();
  return () => {
    closed = true;
    changes.disconnect();
    visible.disconnect();
    for (const node of observed) {
      imageFiles.delete(node);
      node.querySelector('img')?.remove();
    }
  };
}
