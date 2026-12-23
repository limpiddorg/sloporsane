import type { Annotation } from './annotation';

export type AnnotationSource = { source: string; filename: string };

// Files stay in the page until the user sends. Text documents use protocol-7 text,
// images use its native multimodal field; neither uploads to a separate file store.
export type Attachment = { id: string; name: string; size: number } & (
  { kind: 'text'; text: string; pasted?: boolean } |
  { kind: 'image'; mime: string; data: string; origin?: string; annotation?: AnnotationSource & { strokes: Annotation } }
);
export type ImageAttachment = Extract<Attachment, { kind: 'image' }>;

export function imageUrl(image: ImageAttachment) {
  return `data:${image.mime};base64,${image.data}`;
}

// Validate the completed replacement, not a temporary draft containing both versions.
export function annotatedDraft(draft: string, attachments: Attachment[], image: Attachment,
    original: AnnotationSource, strokes: Annotation, target?: ImageAttachment) {
  if (image.kind !== 'image' || !image.size) throw new Error('Could not export the image.');
  const next = [...attachments];
  const index = target ? next.indexOf(target) : next.length;
  if (index < 0) throw new Error('The original attachment is no longer available.');
  next[index] = { ...image, id: target?.id ?? image.id, origin: target?.origin ?? image.origin,
    annotation: { source: original.source, filename: original.filename, strokes } };
  messageWithAttachments(draft, next);
  return next;
}

export const ACCEPT_DOCUMENTS = 'text/plain,text/markdown,text/csv,application/json,.md,.markdown,.txt,.csv,.json,.yaml,.yml,.log,.py,.js,.ts,.tsx,.jsx,.htm,.html,.css,.xml,.toml';
const IMAGE_TYPES = new Set(['image/png', 'image/jpeg', 'image/webp']);
const TEXT_NAME = /\.(txt|md|markdown|csv|json|ya?ml|log|py|[jt]sx?|html?|css|xml|toml)$/i;
const MAX_DOCUMENT_BYTES = 80000;

export function restoredDraft(record: { role: string; content: unknown[]; images?: unknown[] }) {
  if (record.role !== 'user') throw new Error('Undo/redo draft must be a user message.');
  const text = record.content.map(value => {
    const part = value as { type: string; text?: string };
    if (!part || typeof part.type !== 'string') throw new Error('Invalid restored draft content.');
    if (part.type !== 'text') return '';
    if (typeof part.text !== 'string') throw new Error('Invalid restored draft text.');
    return part.text;
  }).join('');
  if (record.images !== undefined && !Array.isArray(record.images)) throw new Error('Invalid restored images.');
  const attachments: Attachment[] = (record.images ?? []).map(value => {
    const image = value as { name: string; mime: string; data: string; origin: string };
    if (!image || typeof image.name !== 'string' || typeof image.origin !== 'string' || !IMAGE_TYPES.has(image.mime) ||
        typeof image.data !== 'string' || image.data.length > 7 * 1024 * 1024 || /[^A-Za-z0-9+/=]/.test(image.data))
      throw new Error('Invalid restored image.');
    const bytes = atob(image.data), size = bytes.length;
    if (btoa(bytes) !== image.data) throw new Error('Invalid restored image encoding.');
    if (!size || size > 5 * 1024 * 1024) throw new Error('Invalid restored image size.');
    return { id: crypto.randomUUID(), kind: 'image', name: image.name, mime: image.mime, data: image.data, origin: image.origin, size };
  });
  if (attachments.length > 8 || attachments.reduce((size, item) => size + item.size, 0) > 10 * 1024 * 1024)
    throw new Error('Restored images exceed the message limit.');
  return { text, attachments };
}

async function readBytes(file: File) {
  try { return await file.arrayBuffer(); }
  catch { throw new Error(`Could not read ${file.name}. Try selecting the file again.`); }
}

export async function readAttachments(files: Iterable<File>, current: Attachment[], from: 'image' | 'file' | 'clipboard' = 'file'): Promise<Attachment[]> {
  const selected = [...files];
  if (selected.length + current.length > 8) throw new Error('Attach at most 8 files.');
  const additions: Attachment[] = [];
  for (const file of selected) {
    const base = { id: crypto.randomUUID(), name: file.name, size: file.size };
    if (IMAGE_TYPES.has(file.type)) {
      if (file.size > 5 * 1024 * 1024) throw new Error('Images must be no larger than 5 MiB.');
      const bytes = new Uint8Array(await readBytes(file));
      let binary = '';
      for (let offset = 0; offset < bytes.length; offset += 8192)
        binary += String.fromCharCode(...bytes.subarray(offset, offset + 8192));
      additions.push({ ...base, kind: 'image', mime: file.type, data: btoa(binary), origin: from === 'clipboard' ? 'clipboard' : 'file' });
    } else {
      if (from === 'image') throw new Error(`${file.name}: choose a PNG, JPEG or WebP image.`);
      if (!file.type.startsWith('text/') && !TEXT_NAME.test(file.name))
        throw new Error('Use text documents or PNG, JPEG and WebP images. PDF and Office files are not supported.');
      if (file.size > MAX_DOCUMENT_BYTES) throw new Error('Text documents must be no larger than 80 kB.');
      let text: string;
      const bytes = await readBytes(file);
      try { text = new TextDecoder('utf-8', { fatal: true }).decode(bytes); }
      catch { throw new Error(`${file.name}: use a UTF-8 text document.`); }
      if (/[\x00-\x08\x0b\x0c\x0e-\x1f]/.test(text)) throw new Error(`${file.name}: binary documents are not supported.`);
      additions.push({ ...base, kind: 'text', text });
    }
  }
  const combined = [...current, ...additions];
  if (combined.filter(item => item.kind === 'image').reduce((size, item) => size + item.size, 0) > 10 * 1024 * 1024)
    throw new Error('Images must total no more than 10 MiB.');
  if (combined.filter(item => item.kind === 'text').reduce((size, item) => size + item.size, 0) > MAX_DOCUMENT_BYTES)
    throw new Error('Text documents must total no more than 80 kB.');
  return combined;
}

export function messageWithAttachments(draft: string, attachments: Attachment[]) {
  if (attachments.length > 8 || attachments.filter(item => item.kind === 'image').reduce((n, item) => n + item.size, 0) > 10 * 1024 * 1024)
    throw new Error('Attach at most eight files, with no more than 10 MiB of images.');
  if (attachments.some(item => item.kind === 'image' && item.size > 5 * 1024 * 1024)) throw new Error('Images must be no larger than 5 MiB.');
  if (attachments.filter(item => item.kind === 'text' && !item.pasted).reduce((n, item) => n + item.size, 0) > MAX_DOCUMENT_BYTES)
    throw new Error('Text documents must total no more than 80 kB.');
  const documents = attachments.filter(item => item.kind === 'text').map(item =>
    item.pasted ? item.text : `Attached document ${JSON.stringify(item.name)}:\n${item.text}`);
  const text = [draft, ...documents].filter(Boolean).join('\n\n');
  if (new TextEncoder().encode(text).length > 100000)
    throw new Error('The message and documents exceed 100 kB. Shorten the message or remove a document.');
  const images = attachments.filter(item => item.kind === 'image').map(item =>
    ({ name: item.name, mime: item.mime, data: item.data, origin: item.origin ?? 'file' }));
  return { text, ...(images.length ? { images } : {}) };
}
