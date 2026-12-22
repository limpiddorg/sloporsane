import type { DaemonConnection } from './daemon';

const blockSize = 512 * 1024;
let activation: Promise<void> | undefined;
async function enableRanges() {
  const workers = navigator.serviceWorker;
  if (!workers) throw new Error('Video playback requires service worker support.');
  // Never replace another application's worker on a shared portal origin.
  const existing = await workers.getRegistration('/');
  if (existing?.active && !existing.active.scriptURL.endsWith('/sos-video.js')) throw new Error('Video playback unavailable.');
  await workers.register('/sos-video.js');
  if (!workers.controller) await new Promise<void>((resolve, reject) => {
    const timer = setTimeout(() => { workers.removeEventListener('controllerchange', ready); reject(); }, 5000);
    function ready() { clearTimeout(timer); resolve(); }
    workers.addEventListener('controllerchange', ready, { once: true });
  });
  if (!workers.controller?.scriptURL.endsWith('/sos-video.js')) throw new Error('Video playback unavailable.');
}

// The daemon already supports random reads and checks the attached Discussion on
// each request. Keep the first block (often revisited after reading a tail moov)
// and one recent block, not a second copy of the player's entire buffer.
export class WorkspaceVideo {
  private first?: Uint8Array;
  private recent?: { offset: number; bytes: Uint8Array };
  private identity = '';
  private size = 0;
  private mime = '';
  private url = '';
  private reads = 0;
  private pending = new Map<number, Promise<Uint8Array>>();
  constructor(private connection: DaemonConnection, private sessionId: string, private fileKey: string,
              private path: string, private signal: AbortSignal, private thumbnail = false) {}

  private async load(offset: number) {
    if (this.thumbnail && ++this.reads > 3) throw new Error('Preview unavailable.');
    const chunk = await this.connection.request('workspace.video', {
      sessionId: this.sessionId, fileKey: this.fileKey, path: this.path, offset,
    });
    this.signal.throwIfAborted();
    if (chunk.type !== 'workspace.video' || !/^video\/(mp4|webm)$/.test(chunk.mime) ||
        !Number.isSafeInteger(chunk.size) || chunk.size > 10 * 1024 * 1024 || typeof chunk.identity !== 'string' ||
        !chunk.identity || typeof chunk.data !== 'string' || chunk.data.length > 4 * Math.ceil(blockSize / 3))
      throw new Error('Invalid video response.');
    if (this.first && (chunk.size !== this.size || chunk.identity !== this.identity || chunk.mime !== this.mime))
      throw new Error('The video changed. Open it again.');
    const raw = atob(chunk.data);
    if (!raw.length || raw.length > blockSize || offset + raw.length > chunk.size) throw new Error('Incomplete video.');
    const bytes = new Uint8Array(raw.length);
    for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
    if (!offset) {
      this.first = bytes; this.size = chunk.size; this.mime = chunk.mime; this.identity = chunk.identity;
    } else this.recent = { offset, bytes };
    return bytes;
  }

  private async read(offset: number) {
    this.signal.throwIfAborted();
    if (this.first && offset < this.first.length) return this.first.subarray(offset);
    const recent = this.recent;
    if (recent && offset >= recent.offset && offset < recent.offset + recent.bytes.length)
      return recent.bytes.subarray(offset - recent.offset);
    const active = this.pending.get(offset);
    if (active) return active;
    const request = this.load(offset).finally(() => this.pending.delete(offset));
    this.pending.set(offset, request);
    return request;
  }

  private respond = async (event: MessageEvent) => {
    if (event.source !== navigator.serviceWorker.controller || event.data?.type !== 'video.read' || event.data.url !== this.url) return;
    const port = event.ports[0];
    try {
      const { offset } = event.data;
      if (offset === null) port.postMessage({ size: this.size, mime: this.mime });
      else if (Number.isSafeInteger(offset) && offset >= 0 && offset < this.size) {
        const bytes = (await this.read(offset)).slice();
        port.postMessage(bytes, [bytes.buffer]);
      } else port.postMessage(null);
    } catch { port.postMessage(null); }
    finally { port.close(); }
  };

  async open() { await this.read(0); }

  async attach(player: HTMLVideoElement, signal = this.signal) {
    activation ??= enableRanges().catch(error => { activation = undefined; throw error; });
    await activation;
    this.signal.throwIfAborted();
    signal.throwIfAborted();
    this.url = `${location.origin}/sos-video/${crypto.randomUUID()}`;
    navigator.serviceWorker.addEventListener('message', this.respond, { signal });
    signal.addEventListener('abort', () => {
      player.pause();
      player.removeAttribute('src');
      player.load();
    }, { once: true });
    player.src = this.url;
  }

  async download(name: string) {
    const parts: BlobPart[] = [];
    for (let offset = 0; offset < this.size;) {
      const bytes = await this.read(offset);
      parts.push(bytes.slice());
      offset += bytes.length;
    }
    const link = document.createElement('a');
    link.download = name;
    link.href = URL.createObjectURL(new Blob(parts, { type: 'application/octet-stream' }));
    link.click();
    setTimeout(() => URL.revokeObjectURL(link.href), 1000);
  }
}
