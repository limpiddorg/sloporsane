export interface LocalAttachment { id: number; file: File; url: string | null }
export const attachmentHint = 'Local attachments only · cleared on reload · no upload';
const MiB = 1024 * 1024;

// File bytes and object URLs never enter the native protocol, history, or storage.
export class LocalFiles {
  private next = 0;
  drafts = $state<Record<string, LocalAttachment[]>>({});

  add(key: string, incoming: File[]): string {
    const items = [...(this.drafts[key] ?? [])];
    let total = Object.values(this.drafts).flat().reduce((sum, item) => sum + item.file.size, 0);
    const rejected: string[] = [];
    for (const file of incoming) {
      if (items.some(item => item.file.name === file.name && item.file.size === file.size && item.file.lastModified === file.lastModified)) continue;
      if (items.length >= 10 || file.size > 10 * MiB || total + file.size > 25 * MiB) {
        rejected.push(file.name);
        continue;
      }
      const raster = ['image/png', 'image/jpeg', 'image/gif', 'image/webp'].includes(file.type);
      items.push({ id: ++this.next, file, url: raster ? URL.createObjectURL(file) : null });
      total += file.size;
    }
    this.drafts[key] = items;
    return rejected.length ? `Not added: ${rejected.join(', ')}. Limits: 10 files per draft, 10 MiB each, 25 MiB per page.` : attachmentHint;
  }

  remove(key: string, item: LocalAttachment) {
    if (item.url) URL.revokeObjectURL(item.url);
    this.drafts[key] = (this.drafts[key] ?? []).filter(value => value.id !== item.id);
  }

  clear() {
    for (const items of Object.values(this.drafts)) for (const item of items) if (item.url) URL.revokeObjectURL(item.url);
    this.drafts = {};
  }
}
