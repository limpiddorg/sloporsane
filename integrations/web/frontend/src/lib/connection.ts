import type { Action, ActivityDetail, ClientEnvelope, DirectoryView, PreviewState, ServerEnvelope, SyntaxLines } from './protocol';

type Pending = {
  kind: 'navigation' | 'feedback' | 'detail'; epoch: number;
  resolve: (value: ServerEnvelope) => void; reject: (error: Error) => void;
  timer: ReturnType<typeof setTimeout>;
};
export interface ConnectionEvents {
  state: (state: PreviewState, initial: boolean) => void;
  busy: (busy: boolean) => void;
  feedback: (message: string) => void;
  closed: () => void;
}

// One socket, correlated replies, and no automatic retry or reconnection.
export class PreviewConnection {
  private socket: WebSocket;
  private nextId = 0;
  private navigation = 0;
  private pending = new Map<number, Pending>();
  private ended = false;

  constructor(private events: ConnectionEvents) {
    const url = new URL('/native/ws', location.href);
    url.protocol = location.protocol === 'https:' ? 'wss:' : 'ws:';
    this.socket = new WebSocket(url);
    this.socket.onmessage = event => this.receive(event.data);
    this.socket.onerror = () => this.close();
    this.socket.onclose = () => this.finish();
  }

  private receive(text: string) {
    let envelope: ServerEnvelope;
    try { envelope = JSON.parse(text); } catch { this.close(); return; }
    if (envelope.v !== 1) { this.close(); return; }
    if (envelope.type === 'state' && envelope.id === null) {
      this.events.state(envelope.state, true);
      return;
    }
    if (envelope.id === null) { this.events.feedback('Invalid preview response.'); return; }
    const pending = this.pending.get(envelope.id);
    if (!pending) return;
    clearTimeout(pending.timer);
    this.pending.delete(envelope.id);
    if (pending.epoch !== this.navigation) {
      pending.reject(new Error('View changed.'));
      return;
    }
    if (pending.kind === 'navigation') this.events.busy(false);
    if (envelope.type === 'error') {
      if (pending.kind !== 'detail') this.events.feedback(envelope.error);
      pending.reject(new Error(envelope.error));
      return;
    }
    if (envelope.type === 'state') {
      if (pending.kind === 'navigation') this.events.state(envelope.state, false);
      if (envelope.feedback) this.events.feedback(envelope.feedback);
    }
    pending.resolve(envelope);
  }

  private request(envelope: ClientEnvelope, kind: Pending['kind']): Promise<ServerEnvelope> {
    if (this.ended || this.socket.readyState !== WebSocket.OPEN) return Promise.reject(new Error('Preview disconnected.'));
    if (kind === 'navigation') {
      this.navigation = envelope.id;
      this.events.busy(true);
    }
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => this.close(), 15000);
      this.pending.set(envelope.id, { kind, epoch: this.navigation, resolve, reject, timer });
      this.socket.send(JSON.stringify(envelope));
    });
  }

  async action(action: Action): Promise<void> {
    await this.request({ v: 1, id: ++this.nextId, type: 'action', ...action },
      action.action === 'unavailable' ? 'feedback' : 'navigation');
  }

  async detail(detail: string): Promise<ActivityDetail[]> {
    const response = await this.request({ v: 1, id: ++this.nextId, type: 'detail', detail }, 'detail');
    if (response.type !== 'detail') throw new Error('Unexpected detail response.');
    return response.records;
  }

  close() { this.socket.close(); this.finish(); }

  async syntax(syntax: string): Promise<SyntaxLines> {
    const response = await this.request({ v: 1, id: ++this.nextId, type: 'syntax', syntax }, 'detail');
    if (response.type !== 'syntax') throw new Error('Unexpected syntax response.');
    return response.lines;
  }

  async directory(snapshot: string, path: string, show_all: boolean): Promise<DirectoryView> {
    const response = await this.request({ v: 1, id: ++this.nextId, type: 'directory', snapshot, path, show_all }, 'detail');
    if (response.type !== 'directory') throw new Error('Unexpected directory response.');
    return response.directory;
  }

  private finish() {
    if (this.ended) return;
    this.ended = true;
    for (const pending of this.pending.values()) {
      clearTimeout(pending.timer);
      pending.reject(new Error('Preview disconnected.'));
    }
    this.pending.clear();
    this.events.busy(false);
    this.events.closed();
  }
}
