// Protocol 7 is shared with the daemon. The local bridge only owns transport/lifetime.
// Dynamic payloads (tool arguments, runtime metadata) remain opaque JSON at this boundary.
import { restoredDraft } from './attachments';
export type Payload = Record<string, any>;
export interface RecordMessage extends Payload { id: string; role: string; content: Payload[] }
export interface Page { first: string; last: string; hasOlder: boolean; hasNewer: boolean }
export interface ReviewThread { records: RecordMessage[]; step: number | null; status: string; error: string }
export interface SideThread { branch: Payload; records: RecordMessage[]; retry?: Payload }
export interface LiveState {
  connected: boolean; restoring: boolean; navigating: boolean; running: boolean; error: string;
  info: Payload; session: Payload | null; sessions: Payload[]; messages: RecordMessage[];
  page: Page; permission: Payload | null; question: Payload | null;
  summary: Payload | null; retry: Payload | null; threads: Record<string, SideThread>;
  startedAt: number;
  providerAuth: Payload | null; mcpAuth: Payload | null;
  implementation: Payload | null; versions: Payload[]; review: ReviewThread | null; revisionReview: ReviewThread | null; reviewPending: boolean;
}
export function emptyState(): LiveState {
  return { connected: false, restoring: false, navigating: false, running: false, error: '', info: {}, session: null,
    sessions: [], messages: [], page: { first: '', last: '', hasOlder: false, hasNewer: false },
    permission: null, question: null, summary: null, retry: null, threads: {}, startedAt: 0, providerAuth: null, mcpAuth: null,
    implementation: null, versions: [], review: null, revisionReview: null, reviewPending: false };
}

// A transfer is committed only after all correlated parts and the declared count match.
export class HistoryTransfer {
  records: RecordMessage[] = [];
  private parts: string[] = [];
  private part = 0;
  private bytes = 0;
  constructor(readonly header: Payload) {
    if (!Number.isSafeInteger(header.messageCount) || header.messageCount < 0 || header.messageCount > 10000)
      throw new Error('Invalid history count.');
  }
  append(event: Payload) {
    if (event.requestId !== this.header.requestId || event.sessionId !== this.header.sessionId ||
        event.messageIndex !== this.records.length || event.partIndex !== this.part ||
        typeof event.data !== 'string' || typeof event.last !== 'boolean') throw new Error('Invalid history sequence.');
    this.bytes += new TextEncoder().encode(event.data).length;
    if (this.bytes > 64 * 1024 * 1024) throw new Error('History exceeds the browser display limit.');
    this.parts.push(event.data); this.part++;
    if (event.last) {
      const record = JSON.parse(this.parts.join(''));
      if (!record || typeof record.id !== 'string' || typeof record.role !== 'string' || !Array.isArray(record.content))
        throw new Error('Invalid history record.');
      this.records.push(record); this.parts = []; this.part = 0;
    }
  }
  finish(event: Payload) {
    if (event.requestId !== this.header.requestId || event.sessionId !== this.header.sessionId || this.part ||
        event.messageCount !== this.header.messageCount || this.records.length !== this.header.messageCount)
      throw new Error('Incomplete history transfer.');
    return this.records;
  }
}

export class DaemonConnection {
  state = emptyState();
  private socket: WebSocket | null = null;
  private transfers = new Map<string, HistoryTransfer>();
  private pending = new Map<string, { type: string; questionId?: string; resolve: (value: Payload) => void; reject: (error: Error) => void; timer: ReturnType<typeof setTimeout> }>();
  private sequence = 0;
  private epoch = '';
  private executionRequest = '';
  private reviewRequest = '';
  private navigationRequest = '';
  private listeners = new Set<(event: Payload) => void>();
  subscribe(listener: (event: Payload) => void) { this.listeners.add(listener); return () => { this.listeners.delete(listener); }; }
  constructor(private changed: (state: LiveState) => void) {}
  async hostUpdate(type: string, offerId?: string) {
    const response = await fetch('/host/update', { method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ type, ...(offerId ? { offerId } : {}) }), signal: AbortSignal.timeout(7000) });
    if (!response.ok) throw new Error('Host update control is unavailable.');
    return response.json();
  }
  private publish() { this.changed({ ...this.state }); }
  clearError() { this.state.error = ''; this.publish(); }
  connect(identity: string) {
    this.close(); this.epoch = crypto.randomUUID(); this.state = emptyState(); this.publish();
    const socket = new WebSocket(`${location.protocol === 'https:' ? 'wss:' : 'ws:'}//${location.host}/sos?client=${identity}`);
    this.socket = socket;
    socket.onmessage = event => {
      if (this.socket !== socket) return;
      try { this.receive(JSON.parse(event.data)); }
      catch { this.state.error = 'Invalid or incomplete daemon history. Reconnect before making changes.'; socket.close(); }
    };
    socket.onclose = () => {
      if (this.socket !== socket) return;
      this.state.connected = false; this.state.restoring = false;
      this.state.error ||= 'Connection closed. Accepted work may still be running. Reconnect to inspect it; no requests are replayed.';
      this.transfers.clear(); this.rejectPending(); this.publish();
      for (const listener of this.listeners) listener({ type: 'connection.closed' });
    };
  }
  close() {
    if (this.socket) { this.socket.onclose = null; this.socket.close(); this.socket = null; }
    this.rejectPending(); this.transfers.clear();
  }
  release() { this.socket?.send(JSON.stringify({ type: 'integration.close' })); }
  /** The server keeps the integration briefly, so a reload of the same tab resumes it. */
  releaseOnUnload() {
    if (this.socket?.readyState === WebSocket.OPEN) this.socket.send(JSON.stringify({ type: 'integration.close', reason: 'unload' }));
  }
  private rejectPending() {
    for (const item of this.pending.values()) { clearTimeout(item.timer); item.reject(new Error('Connection lost. Request outcome may be unknown; inspect before retrying.')); }
    this.pending.clear();
  }
  request(type: string, fields: Payload = {}): Promise<Payload> {
    if (!this.state.connected || !this.socket || this.socket.readyState !== WebSocket.OPEN)
      return Promise.reject(new Error('Not connected to sosd.'));
    if (this.pending.size >= 64) return Promise.reject(new Error('Too many pending requests.'));
    if (typeof fields.text === 'string' && new TextEncoder().encode(fields.text).length > 100000)
      return Promise.reject(new Error('Message exceeds the daemon text limit of 100,000 bytes.'));
    const review = ['implementation.review', 'implementation.revision.review'].includes(type), state = this.state;
    if (review && state.reviewPending) return Promise.reject(new Error('Wait for the pending review request.'));
    const navigation = type === 'session.undo' || type === 'session.redo';
    if (navigation && (state.navigating || state.running || state.restoring || !state.session))
      return Promise.reject(new Error('Undo/redo requires an idle, attached conversation.'));
    const requestId = `${this.epoch}:${++this.sequence}`;
    if (review) { this.reviewRequest = requestId; state.reviewPending = true; this.publish(); }
    if (type === 'message.send') { this.executionRequest = requestId; state.startedAt = Date.now(); }
    if (type === 'mcp.oauth_start') state.mcpAuth = { name: fields.name, identity: fields.identity };
    if (navigation) { this.navigationRequest = requestId; state.navigating = true; this.publish(); }
    return new Promise<Payload>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(requestId);
        // Navigation may already have changed files. Never leave a stale usable
        // history after an incomplete transfer, and never retry the mutation.
        if (navigation) { state.connected = false; this.socket?.close(); this.publish(); }
        reject(new Error('No acknowledgement. Inspect the session before retrying; the request may have been accepted.'));
      }, 120000);
      // Retain only the prompt identity for acknowledgement, never its entered values.
      const questionId = ['question.reply', 'question.reject', 'bash_prompt.reply', 'bash_prompt.reject'].includes(type) ? fields.questionId : undefined;
      this.pending.set(requestId, { type, questionId, resolve, reject, timer });
      this.socket!.send(JSON.stringify({ ...fields, type, requestId }));
    }).finally(() => {
      // A component may unmount while awaiting acknowledgement. Keep the guard
      // with the connection, and never clear a newer session's pending request.
      if (review && this.state === state && this.reviewRequest === requestId) { state.reviewPending = false; this.publish(); }
      if (navigation && this.state === state && this.navigationRequest === requestId) {
        state.navigating = false; this.navigationRequest = ''; this.publish();
      }
    });
  }
  private settle(event: Payload) {
    const pending = this.pending.get(event.requestId);
    if (!pending) return;
    if (pending.questionId && this.state.question?.questionId === pending.questionId &&
        event.type === `${pending.type.split('.')[0]}.answered`) this.state.question = null;
    if (['mcp.oauth_start', 'mcp.oauth_poll'].includes(pending.type) && ['mcp.listed', 'request.failed'].includes(event.type)) this.state.mcpAuth = null;
    if (['auth.start', 'auth.poll'].includes(pending.type) && event.type === 'request.failed') this.state.providerAuth = null;
    this.pending.delete(event.requestId); clearTimeout(pending.timer);
    if (event.type === 'request.failed') pending.reject(new Error(event.error || 'Daemon rejected the request.'));
    else pending.resolve(event);
  }
  private background(type: string, fields: Payload = {}) {
    void this.request(type, fields).catch(error => { this.state.error = error.message; this.publish(); });
  }
  history(direction = 'latest', anchor = '', sessionId = this.state.session?.id) {
    return this.request('session.history', { sessionId, direction, ...(anchor ? { anchor } : {}) });
  }
  private restoreLive(live: Payload) {
    this.state.running = !!live.executing;
    this.state.permission = live.permission ?? null; this.state.question = live.question ?? null;
    this.state.implementation = live.implementation ?? null;
    this.state.summary = live.summary ?? null; this.state.retry = live.retry ?? null;
    this.state.startedAt = live.startedAt ?? 0;
    this.state.providerAuth = live.providerAuth ?? null; this.state.mcpAuth = live.mcpAuth ?? null;
  }
  receive(event: Payload) {
    if (!event || typeof event.type !== 'string') throw new Error('Invalid daemon event.');
    const type = event.type;
    if (type === 'integration.ping') { this.socket?.send(JSON.stringify({ type: 'integration.pong', pingId: event.pingId })); return; }
    if (type === 'daemon.ready') {
      if (event.protocolVersion !== 7) throw new Error('Unsupported daemon protocol.');
      this.state.connected = true; this.state.session = event.session ?? null;
      this.state.restoring = !!event.session;
      this.restoreLive(event.live ?? {});
      this.background('session.list');
      if (event.session) this.background('btw.list', { sessionId: event.session.id });
    }
    if (event.info) this.state.info = event.info;
    if (type === 'auth.started') this.state.providerAuth = event;
    if (type === 'auth.saved' || type === 'auth.cancelled') this.state.providerAuth = null;
    if (type === 'mcp.cancelled') this.state.mcpAuth = null;
    if (type === 'mcp.oauth_started') this.state.mcpAuth = { ...this.state.mcpAuth, url: event.url, instructions: event.instructions };
    if (this.state.info.execution_model || this.state.info.auto_plan_running) this.state.running = true;
    if (type === 'session.attach_started' || type === 'btw.started') {
      if (this.transfers.size >= 16) throw new Error('Too many history transfers.');
      if (this.transfers.has(event.requestId)) throw new Error('Duplicate history transfer.');
      if (event.purpose === 'navigation' && (type !== 'session.attach_started' || event.requestId !== this.navigationRequest ||
          event.sessionId !== this.state.session?.id)) throw new Error('Unexpected undo/redo history transfer.');
      this.transfers.set(event.requestId, new HistoryTransfer(event));
      // Refreshing the displayed conversation keeps input available; only a missing or different history blocks it.
      const replacing = event.sessionId !== this.state.session?.id || !this.state.messages.length;
      if (type === 'session.attach_started' && (event.purpose ?? 'page') === 'page' && replacing &&
          !(this.state.info.implementation_view && event.sessionId === this.state.info.discussion_id)) this.state.restoring = true;
    } else if (type === 'session.history_chunk' || type === 'btw.chunk') {
      const transfer = this.transfers.get(event.requestId);
      if (!transfer) throw new Error('Unknown history transfer.');
      transfer.append(event);
    } else if (type === 'session.attached' || type === 'btw.finished') {
      const transfer = this.transfers.get(event.requestId);
      if (!transfer) throw new Error('Unknown history completion.');
      const records = transfer.finish(event);
      this.transfers.delete(event.requestId);
      event = { ...event, records, header: transfer.header };
      if (type === 'btw.finished') {
        const branch = transfer.header.branch;
        if (branch?.review && event.sessionId === this.state.session?.id) {
          const target = branch.revision_planning ? 'revisionReview' : 'review';
          this.state[target] = { records, step: Number.isSafeInteger(branch.review_step) ? branch.review_step : null,
            status: branch.status, error: branch.error || '' };
        } else if (branch && !branch.review && event.sessionId === this.state.session?.id) {
          this.state.threads = { ...this.state.threads, [branch.id]: { branch, records } };
        }
      } else if (transfer.header.purpose === 'navigation') {
        if (event.requestId !== this.navigationRequest || event.sessionId !== this.state.session?.id || !records.length)
          throw new Error('Incomplete undo/redo history.');
        // Validate the draft, including captured image bytes, before replacing history.
        event.draft = restoredDraft(records[0]);
        this.state.messages = records.slice(1); this.state.page = transfer.header.page;
        this.state.session = transfer.header.session;
        this.background('session.list');
      } else if ((transfer.header.purpose ?? 'page') === 'page' &&
                 !(this.state.info.implementation_view && event.sessionId === this.state.info.discussion_id)) {
        const changed = this.state.session?.id !== event.sessionId;
        this.state.session = transfer.header.session;
        this.state.messages = records; this.state.page = transfer.header.page;
        this.state.restoring = false;
        if (changed) {
          this.state.threads = {};
          this.background('btw.list', { sessionId: event.sessionId });
          this.state.versions = []; this.state.review = this.state.revisionReview = null; this.state.implementation = null;
          this.state.reviewPending = false; this.reviewRequest = '';
        }
        if (event.live) this.restoreLive(event.live);
        if (this.state.info.implementation_view) this.background('implementation.state', { sessionId: event.sessionId });
      }
      this.settle(event);
    } else if (type === 'session.listed') {
      this.state.sessions = event.sessions;
    } else if (type === 'session.created') {
      this.state.session = event.session; this.state.running = true;
      this.background('session.list');
    } else if (type === 'worktree.switched') {
      if (!this.state.session) {
        if (typeof event.sessionId !== 'string' || !event.sessionId) throw new Error('Missing worktree session identity.');
        this.state.session = { id: event.sessionId };
        this.state.restoring = true;
        this.background('session.history', { sessionId: event.sessionId, direction: 'latest' });
      }
      this.background('session.list');
    } else if (type === 'session.reset' || type === 'provider.selected') {
      const { connected, info, sessions, providerAuth, mcpAuth } = this.state;
      this.state = { ...emptyState(), connected, info, sessions, providerAuth, mcpAuth };
    } else if (type === 'message.accepted' || type === 'execution.preparing') {
      if (!this.state.running) this.state.startedAt = Date.now();
      this.state.running = true; this.state.retry = null;
    } else if (type === 'btw.retry' && this.state.threads[event.branchId]) {
      this.state.threads = { ...this.state.threads, [event.branchId]: { ...this.state.threads[event.branchId], retry: { ...event.retry, until: Date.now() + (event.retry?.seconds ?? 0) * 1000 } } };
    } else if (type === 'execution.retry') {
      this.state.retry = { ...event.retry, until: Date.now() + (event.retry?.seconds ?? 0) * 1000 };
    } else if (['recap.started', 'compaction.started', 'compaction.progress'].includes(type)) {
      this.state.summary = { kind: type.startsWith('recap.') ? 'recap' : 'compaction', requestId: event.requestId,
        automatic: !!event.automatic, attempt: event.attempt ?? 1, limit: event.limit ?? 3 };
    } else if (['recap.completed', 'recap.cancelled', 'compaction.completed', 'compaction.cancelled', 'compaction.failed'].includes(type)) {
      this.state.summary = null;
    } else if (['implementation.review.accepted', 'implementation.revision.review.accepted'].includes(type)) {
      if (event.sessionId === this.state.session?.id) {
        const revision = type === 'implementation.revision.review.accepted';
        const target = revision ? 'revisionReview' : 'review';
        const step = revision ? null : this.state.implementation?.review_step ?? null;
        const previous = this.state[target];
        this.state[target] = { records: previous && previous.step === step ? previous.records : [], step, status: 'running', error: '' };
      }
    } else if (type === 'permission.requested') this.state.permission = event;
    else if (type === 'permission.dismissed' || type === 'permission.resolved') {
      if (this.state.permission?.permissionId === event.permissionId) this.state.permission = null;
    } else if (type === 'question.requested' || type === 'bash_prompt.requested') this.state.question = event;
    else if (['question.dismissed', 'question.answered', 'bash_prompt.answered'].includes(type)) {
      if (event.questionId && this.state.question?.questionId === event.questionId) this.state.question = null;
    } else if (type === 'implementation.updated') {
      // Publishing another candidate does not end its plan discussion.
      if (!event.implementation?.revision_planning) this.state.revisionReview = null;
      this.state.implementation = event.implementation;
      if (event.implementation?.status === 'running') this.state.running = true;
    }
    else if (type === 'implementation.history') this.state.versions = event.implementations ?? [];
    else if (type === 'request.failed') {
      this.state.error = event.error || 'Request failed.';
      if (typeof event.requestId === 'string' && event.requestId.startsWith('bridge:restore:')) {
        this.state.restoring = false;
        this.state.error = `History could not be restored: ${this.state.error} Reload the page to retry.`;
      }
      if (event.requestId === this.executionRequest) this.state.running = false;
      if (event.requestId === this.state.summary?.requestId) this.state.summary = null;
    }
    if (['execution.completed', 'execution.cancelled', 'execution.failed'].includes(type)) {
      this.state.running = false; this.state.permission = this.state.question = this.state.retry = null;
      this.background('session.list');
      if (event.error) this.state.error = event.error;
      if (this.state.session && !this.state.page.hasNewer && !this.state.restoring)
        void this.history().catch(error => { this.state.error = error.message; this.publish(); });
    }
    if (Array.isArray(event.messages) && !this.state.page.hasNewer && !this.state.info.implementation_execution) {
      const messages = new Map(this.state.messages.map(item => [item.id, item]));
      for (const record of event.messages) if (record.role !== 'system') messages.set(record.id, record);
      this.state.messages = [...messages.values()].slice(-40);
    }
    if (!['session.attach_started', 'session.history_chunk', 'btw.started', 'btw.chunk', 'execution.preparing'].includes(type)) this.settle(event);
    this.publish();
    for (const listener of this.listeners) listener(event);
  }
}
