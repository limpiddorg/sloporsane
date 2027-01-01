// Protocol 7 is shared with the daemon. The local bridge only owns transport/lifetime.
// Dynamic payloads (tool arguments, runtime metadata) remain opaque JSON at this boundary.
import { restoredDraft } from './attachments';
import { finalReply } from './activity';
import { portalRelease } from './updates';
import type { FlowState } from './flows/types';
import type { CrewmateState } from './crewmates/types';
import { crewmateReply, legacyCrewmateRequest, projectDiveOrigins, withCrewmateId } from './crewmateProtocol';
export type Payload = Record<string, any>;
export interface RecordMessage extends Payload {
  id: string; role: string; content: Payload[]; textPart?: number; legacyPart?: number; liveReply?: boolean;
  diveDecision?: 'accepted' | 'refused';
  crewmateFlowEvent?: 'check' | 'update';
}
export function isTurnRequest(type: string) {
  return type === 'message.send' || type === 'dive.decide' || type === 'flow.resume' || type === 'flow.chat';
}
// Text on either side of an Activity shares a message ID. Keep the ID unchanged for daemon requests.
export function recordKey(record: RecordMessage) {
  return `${record.id}:${record.textPart ?? record.legacyPart ?? ''}`;
}
export interface UnseenReply { sessionId: string; key: string }
export interface Page { first: string; last: string; hasOlder: boolean; hasNewer: boolean }
export interface ReviewThread { records: RecordMessage[]; step: number | null; status: string; error: string }
export interface SideThread { branch: Payload; records: RecordMessage[]; retry?: Payload }
export interface SessionActivity { openedBy: string | null; working: boolean; waitingFor?: 'permission' | 'question' | 'bash_prompt'; expiry?: number }
export interface WorktreeCleanup { paths: string[]; cleanup: string }
interface LiveCommand { callId: string; command: string; status: string; visible: boolean; job?: string }
export interface LiveState {
  flows: FlowState;
  flowRevision?: number;
  crewmates: CrewmateState;
  fileKey?: string;
  connected: boolean; restoring: boolean; navigating: boolean; running: boolean; error: string;
  connecting: boolean; reconnecting: boolean; sessionLost: boolean;
  // Unlike restoring, this never includes ordinary session navigation or history reads.
  recovery: 'connecting' | 'restoring' | 'lost' | 'expired' | 'failed' | 'released' | null;
  info: Payload; session: Payload | null; sessions: Payload[]; messages: RecordMessage[];
  unseenReply?: UnseenReply;
  sessionActivity: Record<string, SessionActivity>;
  outgoing: RecordMessage | null;
  commands: LiveCommand[];
  page: Page; permission: Payload | null; question: Payload | null;
  activityPermissions: Record<string, Payload[]>;
  summary: Payload | null; retry: Payload | null; threads: Record<string, SideThread>;
  startedAt: number; sendDeadline: number;
  providerAuth: Payload | null; mcpAuth: Payload | null;
  implementation: Payload | null; versions: Payload[]; review: ReviewThread | null; revisionReview: ReviewThread | null; reviewPending: boolean;
}
export function emptyState(): LiveState {
  return { connected: false, restoring: false, navigating: false, running: false, error: '', info: {}, session: null,
    connecting: false, reconnecting: false, sessionLost: false, recovery: null,
    crewmates: { crewmates: [], flows: [] },
    sessions: [], sessionActivity: {}, flows: { flows: [], runs: [], tasks: [], queues: [] }, messages: [], outgoing: null, commands: [], page: { first: '', last: '', hasOlder: false, hasNewer: false },
    permission: null, activityPermissions: {}, question: null, summary: null, retry: null, threads: {}, startedAt: 0, sendDeadline: 0, providerAuth: null, mcpAuth: null,
    implementation: null, versions: [], review: null, revisionReview: null, reviewPending: false };
}

const logbookPageSize = 50;
function crewmateState(previous: CrewmateState, state: CrewmateState, crewmateId?: string, before?: string): CrewmateState {
  const cached = new Map(previous.crewmates.map(crew => [crew.id, crew]));
  // Older daemons include logically deleted profiles in the same catalog.
  const crewmates = state.crewmates.filter(crew => !('deleted' in crew && crew.deleted === true)).map(crew => {
    const old = cached.get(crew.id);
    const page = crew.logbook;
    if (!page) return crew;
    const logbookEnd = page.length < logbookPageSize;
    if (before && crew.id === crewmateId) {
      // Only append to the cursor we requested. A repeat or obsolete reply must not duplicate entries.
      if (!old || old.logbook?.at(-1)?.id !== before)
        return { ...crew, logbook: old?.logbook ?? [], logbookEnd: old?.logbookEnd };
      return { ...crew, logbook: [...old.logbook, ...page], logbookEnd };
    }
    // Until the first Older request, the component can infer the end from the snapshot itself.
    // Keep paged history across live refreshes only if there is no gap in insertion order.
    if (logbookEnd || old?.logbookEnd === undefined) return crew;
    const overlap = old.logbook.findIndex(entry => entry.id === page.at(-1)?.id);
    if (overlap < 0) return crew;
    return { ...crew, logbook: [...page, ...old.logbook.slice(overlap + 1)], logbookEnd: old.logbookEnd };
  }).map(projectDiveOrigins);
  return { ...state, crewmates };
}

// A transfer is committed only after all correlated parts and the declared count match.
export class HistoryTransfer {
  records: RecordMessage[] = [];
  private legacyParts = new Map<string, number>();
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
      // Older daemons omit textPart. Number repeated fragments within each message, not the page.
      if (record.role === 'assistant' && record.textPart == null) {
        const index = this.legacyParts.get(record.id) ?? 0;
        if (index) record.legacyPart = index;
        this.legacyParts.set(record.id, index + 1);
      }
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
  private transferTimers = new Map<string, ReturnType<typeof setTimeout>>();
  private discardedTransfers = new Set<string>();
  private blockingHistory = '';
  private pending = new Map<string, { type: string; detached?: boolean; questionId?: string; flowParts?: string[]; resolve: (value: Payload) => void; reject: (error: Error) => void; timer: ReturnType<typeof setTimeout> }>();
  private sequence = 0;
  private epoch = '';
  private executionRequest = '';
  // Private to this page and daemon, including turns left running in other conversations.
  private readonly steering = new Map<string, { turn: string; token: string }>();
  private reviewRequest = '';
  private navigationRequest = '';
  private identity = '';
  // A duplicated tab can inherit sessionStorage, but not this page's reconnect identity.
  private readonly pageId = crypto.randomUUID();
  private attempt = 0;
  private remote = false;
  private autoReconnect = false;
  private released = false;
  private failures = 0;
  private retryTimer?: ReturnType<typeof setTimeout>;
  private attemptTimer?: ReturnType<typeof setTimeout>;
  private stableTimer?: ReturnType<typeof setTimeout>;
  private probeTimer?: ReturnType<typeof setTimeout>;
  private catalogVersion = '';
  private legacyCrewmates = false;
  private sessionRefresh?: Promise<Payload>;
  private restoringConnection = false;
  private restoreRequest = '';
  private resumeId = '';
  private listeners = new Set<(event: Payload) => void>();
  subscribe(listener: (event: Payload) => void) { this.listeners.add(listener); return () => { this.listeners.delete(listener); }; }
  constructor(private changed: (state: LiveState) => void) {}
  async hostUpdate(type: string, offerId?: string) {
    if (document.querySelector('meta[name="sos-managed"]')) {
      return type === 'update.status' ? portalRelease(__SOS_VERSION__) : { enabled: false, phase: 'idle' };
    }
    const response = await fetch('/host/update', { method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ type, ...(offerId ? { offerId } : {}) }), signal: AbortSignal.timeout(7000) });
    if (!response.ok) throw new Error('Host update control is unavailable.');
    return response.json();
  }
  private publish() { this.changed({ ...this.state }); }
  clearError() { this.state.error = ''; this.publish(); }
  dismissReply(reply: UnseenReply) {
    if (this.state.unseenReply !== reply) return;
    this.state.unseenReply = undefined;
    this.publish();
  }
  connect(identity: string, remote = false, savedSession = '') {
    if (this.state.connecting && this.identity === identity && this.remote === remote) return;
    if (this.released || this.identity !== identity || this.remote !== remote) {
      this.steering.clear();
      this.state = emptyState(); this.failures = 0; this.catalogVersion = '';
      this.resumeId = /^[0-9a-f]{32}$/.test(savedSession) ? savedSession : '';
    }
    this.identity = identity; this.remote = remote; this.released = false; this.autoReconnect = true;
    this.open(true);
  }
  foreground() {
    if (!this.autoReconnect || this.state.connecting || this.probeTimer) return;
    if (!this.state.connected) { this.open(); return; }
    if (this.state.restoring) {
      if (!this.state.sessionLost) this.resumeSession();
      return;
    }
    // Mobile browsers can report OPEN long after a suspended socket stopped working.
    this.probeTimer = setTimeout(() => this.disconnected('SOS did not respond after returning to this tab.'), 5000);
    void this.refreshSessions().catch(() => {});
  }
  refreshSessions() {
    if (this.sessionRefresh) return this.sessionRefresh;
    const fields = this.catalogVersion ? { catalogVersion: this.catalogVersion } : {};
    const refresh = this.request('session.list', fields).finally(() => {
      if (this.sessionRefresh === refresh) this.sessionRefresh = undefined;
    });
    this.sessionRefresh = refresh;
    return refresh;
  }
  private clearTimers() {
    clearTimeout(this.retryTimer); clearTimeout(this.attemptTimer); clearTimeout(this.stableTimer); clearTimeout(this.probeTimer);
    this.retryTimer = this.attemptTimer = this.stableTimer = this.probeTimer = undefined;
  }
  private detach() {
    if (this.socket) {
      const socket = this.socket; this.socket = null;
      socket.onclose = socket.onmessage = null; socket.close();
    }
    this.rejectPending(); this.transfers.clear(); this.sessionRefresh = undefined;
    this.state.outgoing = null; this.state.commands = [];
    for (const timer of this.transferTimers.values()) clearTimeout(timer);
    this.transferTimers.clear(); this.discardedTransfers.clear(); this.blockingHistory = '';
    this.restoreRequest = ''; this.restoringConnection = false;
  }
  private deadline(milliseconds: number) {
    clearTimeout(this.attemptTimer);
    if (!this.socket) return;
    this.attemptTimer = setTimeout(() => this.disconnected('Connection or history restoration timed out. No requests are replayed.'), milliseconds);
  }
  private get pendingRecovery() {
    return this.state.session || this.resumeId ? 'restoring' : 'connecting';
  }
  private open(explicit = false) {
    this.clearTimers(); this.detach(); this.epoch = crypto.randomUUID();
    // Keep the last snapshot mounted, but never let it authorize actions. A new
    // state object also isolates rejected reads from the preceding connection.
    this.state = { ...this.state, connected: false, connecting: true, restoring: false, navigating: false,
      recovery: explicit && this.state.recovery ? 'connecting' : this.pendingRecovery,
      sessionLost: false, reviewPending: false, error: '' };
    this.publish();
    let socket: WebSocket;
    try {
      const portal = typeof document === 'undefined' ? null : document.querySelector<HTMLMetaElement>('meta[name="sos-managed"]');
      const managed = portal?.content;
      const path = managed ? `/webapp/ws?client=${this.identity}&view=${encodeURIComponent(managed)}` : `/sos?client=${this.identity}${this.remote ? '&remote=1' : ''}`;
      // Negotiate only with supporting portals. Keep the page identity out of request URLs.
      const protocol = managed && portal.dataset.reconnect === '1' ? `sos.web.${this.pageId}.${++this.attempt}` : undefined;
      socket = new WebSocket(`${location.protocol === 'https:' ? 'wss:' : 'ws:'}//${location.host}${path}`, protocol);
    }
    catch { this.disconnected('The browser could not open a connection to SOS.', false); return; }
    this.socket = socket; this.deadline(15000);
    socket.onmessage = event => {
      if (this.socket !== socket) return;
      clearTimeout(this.probeTimer); this.probeTimer = undefined;
      try { this.receive(JSON.parse(event.data)); }
      catch { this.disconnected('Invalid or incomplete daemon history, or incompatible protocol. Reconnect before making changes.', false); }
    };
    socket.onclose = event => {
      if (this.socket !== socket) return;
      const retry = ![1000, 1002, 1003, 1007, 1008, 1009, 1010, 4401, 4403].includes(event.code);
      this.disconnected(`Browser connection closed (WebSocket ${event.code}). SOS may still be running; no requests are replayed.`,
        retry, [4401, 4403].includes(event.code) ? 'expired' : 'lost');
    };
  }
  private disconnected(message: string, retry = true, failure: 'lost' | 'expired' | 'failed' | 'released' = 'failed') {
    // Let a healthy tab make its first automatic attempt without flashing an error.
    const interrupted = this.state.connected && !this.restoringConnection;
    this.clearTimers(); this.detach();
    this.autoReconnect &&= retry;
    this.state = { ...this.state, connected: false, connecting: false, restoring: false, navigating: false,
      recovery: interrupted && this.autoReconnect ? this.pendingRecovery : failure,
      reviewPending: false, reconnecting: this.autoReconnect, error: message };
    if (this.autoReconnect) {
      const ceiling = Math.min(30000, 1000 * 2 ** Math.min(this.failures++, 5));
      this.retryTimer = setTimeout(() => this.open(), ceiling * (0.5 + Math.random() * 0.5));
    }
    this.publish();
    for (const listener of this.listeners) listener({ type: 'connection.closed' });
  }
  private restored() {
    clearTimeout(this.attemptTimer);
    this.restoringConnection = false; this.restoreRequest = this.resumeId = '';
    this.state.restoring = this.state.reconnecting = this.state.sessionLost = false;
    this.state.recovery = null;
    // A flapping connection must not reset its backoff on every handshake.
    clearTimeout(this.stableTimer);
    if (this.socket) this.stableTimer = setTimeout(() => { this.failures = 0; }, 10000);
  }
  private leaveAttachment() {
    // Keep acknowledgements for the originating composer, never apply them to the new view.
    for (const [id, request] of this.pending) {
      if (isTurnRequest(request.type) || ['session.history', 'implementation.state', 'implementation.history'].includes(request.type)) {
        request.detached = true;
        this.finishHistory(id);
      }
    }
    this.executionRequest = '';
  }
  private resetSession() {
    this.leaveAttachment();
    if (this.restoringConnection) this.restored();
    const { connected, info, sessions, sessionActivity, providerAuth, mcpAuth, fileKey, flows, flowRevision, crewmates } = this.state;
    this.state = { ...emptyState(), connected, info, sessions, sessionActivity, providerAuth, mcpAuth, fileKey, flows, flowRevision, crewmates };
  }
  close() {
    this.autoReconnect = false; this.clearTimers(); this.detach();
    this.state.connected = this.state.connecting = this.state.reconnecting = this.state.restoring = false;
    this.state.recovery = null;
  }
  release() {
    this.autoReconnect = false; this.released = true; this.clearTimers();
    this.steering.clear();
    if (this.socket?.readyState === WebSocket.OPEN) this.socket.send(JSON.stringify({ type: 'integration.close' }));
    this.disconnected('Disconnected from SOS.', false, 'released');
  }
  /** The server keeps the integration briefly, so a reload of the same tab resumes it. */
  releaseOnUnload() {
    const reconnect = this.autoReconnect;
    if (this.socket?.readyState === WebSocket.OPEN) this.socket.send(JSON.stringify({ type: 'integration.close', reason: 'unload' }));
    this.close();
    return reconnect;
  }
  resumeSession(savedSession?: string): boolean {
    const state = this.state;
    if (savedSession !== undefined) {
      if (!state.connected || state.session || state.restoring || !/^[0-9a-f]{32}$/.test(savedSession)) return false;
      this.resumeId = savedSession;
      state.restoring = this.restoringConnection = true;
      state.recovery = 'restoring'; this.publish();
    }
    if (!state.connected || !this.resumeId || this.restoreRequest) return false;
    if (state.sessionLost) { state.sessionLost = false; state.recovery = 'connecting'; state.error = ''; this.publish(); }
    const sessionId = this.resumeId;
    void this.request('session.attach', { sessionId }).catch(error => {
      if (this.state !== state || !state.connected || this.resumeId !== sessionId) return;
      this.restoreRequest = '';
      state.sessionLost = true; state.recovery = 'failed'; state.error = error.message; this.publish();
    });
    return true;
  }
  private rejectPending() {
    for (const item of this.pending.values()) { clearTimeout(item.timer); item.reject(new Error('Connection lost. Request outcome may be unknown; inspect before retrying.')); }
    this.pending.clear();
  }
  request(type: string, fields: Payload = {}, blockingHistory = false): Promise<Payload> {
    if (!this.state.connected || !this.socket || this.socket.readyState !== WebSocket.OPEN)
      return Promise.reject(new Error('Not connected to sosd.'));
    const resuming = type === 'session.attach' && this.resumeId && fields.sessionId === this.resumeId && !this.restoreRequest;
    const resettingBridge = blockingHistory && type === 'session.new';
    if (this.restoringConnection && !resuming && !resettingBridge && !['session.list', 'session.history', 'btw.list', 'implementation.state', 'flow.list', 'crewmate.list'].includes(type))
      return Promise.reject(new Error('Wait for the session to be restored before making changes.'));
    if (!this.state.info.crewmates && (type.startsWith('crewmate.') || (type === 'message.send' && fields.crewmateId)))
      return Promise.reject(new Error('Crewmates are unavailable on this daemon.'));
    if (type === 'crewmate.delete' && this.state.info.crewmate_permanent_delete !== true)
      return Promise.reject(new Error('Update the daemon to permanently delete Crewmates.'));
    if (this.pending.size >= 64) return Promise.reject(new Error('Too many pending requests.'));
    if (typeof fields.text === 'string' && new TextEncoder().encode(fields.text).length > 100000)
      return Promise.reject(new Error('Message exceeds the daemon text limit of 100,000 bytes.'));
    const review = ['implementation.review', 'implementation.revision.review'].includes(type), state = this.state;
    if (review && state.reviewPending) return Promise.reject(new Error('Wait for the pending review request.'));
    const navigation = type === 'session.undo' || type === 'session.redo';
    if (navigation && (state.navigating || state.running || state.restoring || !state.session))
      return Promise.reject(new Error('Undo/redo requires an idle, attached conversation.'));
    const sending = isTurnRequest(type);
    if ((sending || review || ['message.queue', 'btw.send', 'implementation.auto_plan'].includes(type)) && performance.now() < state.sendDeadline)
      return Promise.reject(new Error('Another integration just sent a message. Wait for the countdown.'));
    if (sending && state.outgoing) return Promise.reject(new Error('Wait for the current message to be accepted.'));
    if (type === 'session.attach') fields = { ...fields, steeringToken: this.steering.get(fields.sessionId)?.token };
    if (type === 'message.queue' || type === 'message.unqueue')
      fields = { ...fields, sessionId: state.session?.id ?? '', afterRequestId: this.executionRequest };
    const requestId = `${this.epoch}:${++this.sequence}`;
    if (resuming) this.restoreRequest = requestId;
    if (blockingHistory) this.blockingHistory = requestId;
    if (review) { this.reviewRequest = requestId; state.reviewPending = true; this.publish(); }
    if (type === 'mcp.oauth_start') state.mcpAuth = { name: fields.name, identity: fields.identity };
    if (navigation) { this.navigationRequest = requestId; state.navigating = true; this.publish(); }
    return new Promise<Payload>((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(requestId);
        this.failHistory(requestId, 'History transfer timed out.');
        // Navigation may already have changed files. Never leave a stale usable
        // history after an incomplete transfer, and never retry the mutation.
        if (navigation || type === 'session.fork') { state.connected = false; this.socket?.close(); this.publish(); }
        reject(new Error('No acknowledgement. Inspect the session before retrying; the request may have been accepted.'));
      }, 120000);
      // Retain only the prompt identity for acknowledgement, never its entered values.
      const questionId = ['question.reply', 'question.reject', 'bash_prompt.reply', 'bash_prompt.reject'].includes(type) ? fields.questionId : undefined;
      this.pending.set(requestId, { type, questionId, resolve, reject, timer });
      try {
        const request = { ...fields, type, requestId };
        this.socket!.send(JSON.stringify(this.legacyCrewmates ? legacyCrewmateRequest(request) : request));
      } catch (error) { this.pending.delete(requestId); clearTimeout(timer); reject(error); return; }
      if (sending) {
        this.executionRequest = requestId; state.startedAt = Date.now();
        state.outgoing = { id: `outgoing:${requestId}`, role: 'user', metadata: { mode: fields.mode },
          ...(type === 'dive.decide' && { diveDecision: fields.verdict }),
          content: [{ type: 'text', text: fields.text ?? '' }], images: fields.images?.map(({ name, mime }: Payload) => ({ name, mime })) };
        this.publish();
      }
    }).catch(error => {
      if (sending && this.state === state && state.outgoing?.id === `outgoing:${requestId}`) {
        state.outgoing = null; this.publish();
      }
      throw error;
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
  private finishHistory(requestId: string) {
    this.transfers.delete(requestId);
    clearTimeout(this.transferTimers.get(requestId)); this.transferTimers.delete(requestId);
    if (this.blockingHistory === requestId) this.blockingHistory = '';
  }
  private failHistory(requestId: string, message: string) {
    const blocking = requestId === this.blockingHistory || requestId === this.restoreRequest ||
      (this.transfers.has(requestId) && requestId === this.navigationRequest);
    const known = this.transfers.has(requestId);
    this.finishHistory(requestId);
    if (known) {
      this.discardedTransfers.add(requestId);
      if (this.discardedTransfers.size > 64) this.discardedTransfers.delete(this.discardedTransfers.values().next().value!);
    }
    if (blocking) this.disconnected(`${message} Reconnect to restore history before making changes.`, false);
    else if (known) { this.state.error = message; this.publish(); }
  }
  private background(type: string, fields: Payload = {}, blockingHistory = false) {
    const state = this.state;
    const sessionId = state.session?.id;
    const request = type === 'session.list' ? this.refreshSessions() : this.request(type, fields, blockingHistory);
    void request.catch(error => {
      // Rejected background reads must not replace the connection diagnosis, or
      // write a stale error into a newly reconnected page.
      if (this.state !== state || !state.connected) return;
      if (sessionId !== state.session?.id && fields.sessionId) return;
      if (blockingHistory) this.disconnected(`${error.message} Reconnect to restore history before making changes.`, false);
      else { state.error = error.message; this.publish(); }
    });
  }
  async implementationDiff(fields: Payload, active: () => boolean) {
    const request = async (part: Payload = {}) => {
      if (!active()) throw new Error('Historical diff selection changed.');
      const result = await this.request('implementation.diff', { ...fields, ...part, chunked: true });
      if (!active()) throw new Error('Historical diff selection changed.');
      return result;
    };
    const { diff, sizes } = await request();
    if (!diff || diff.path !== fields.path) throw new Error('Invalid historical diff.');
    if (!sizes) return diff;
    const parts = ['patch', 'before', 'after'];
    if (parts.some(field => !Number.isSafeInteger(sizes[field]) || sizes[field] < 0) ||
        parts.reduce((total, field) => total + sizes[field], 0) > 64 * 1024 * 1024)
      throw new Error('Historical diff exceeds the display limit.');
    const encoder = new TextEncoder();
    for (const field of parts) {
      const chunks: string[] = [];
      let offset = 0;
      while (offset < sizes[field]) {
        const { fragment } = await request({ field, offset });
        const bytes = typeof fragment?.data === 'string' ? encoder.encode(fragment.data).byteLength : 0;
        if (fragment?.field !== field || fragment?.offset !== offset || bytes < Math.min(1024 * 1024 - 3, sizes[field] - offset) ||
            bytes > 1024 * 1024 || offset + bytes > sizes[field])
          throw new Error('Invalid historical diff fragment.');
        chunks.push(fragment.data); offset += bytes;
      }
      diff[field] = chunks.join('');
    }
    return diff;
  }
  history(direction = 'latest', anchor = '', sessionId = this.state.session?.id) {
    return this.request('session.history', { sessionId, direction, ...(anchor ? { anchor } : {}) });
  }
  private restoreLive(live: Payload, sessionId?: string) {
    if (sessionId && (!live.executing || this.steering.get(sessionId)?.turn !== live.turnRequestId))
      this.steering.delete(sessionId);
    this.executionRequest = live.turnRequestId ?? '';
    this.state.running = !!live.executing;
    this.state.permission = live.permission ?? null; this.state.question = live.question ?? null;
    this.state.implementation = live.implementation ?? null;
    this.state.summary = live.summary ?? null; this.state.retry = live.retry ?? null;
    this.state.startedAt = live.startedAt ?? 0;
    this.state.providerAuth = live.providerAuth ?? null; this.state.mcpAuth = live.mcpAuth ?? null;
  }
  private updateInfo(info: Payload | undefined) {
    if (!info) return;
    this.legacyCrewmates = !!info.navigators && !info.crewmates;
    this.state.info = this.legacyCrewmates ? { ...info, crewmates: true, crewmate_permanent_delete: false } : info;
    const wait = info.send_wait_ms;
    if (typeof wait === 'number') this.state.sendDeadline = wait > 0 ? performance.now() + wait : 0;
    if (info.execution_model || info.auto_plan_running) this.state.running = true;
  }
  // Only live calls start clocks. History pages may replace the raw call while its job is running.
  private trackCommand(part: Payload) {
    const { callId, toolName } = part;
    const commands = this.state.commands;
    const current = commands.find(item => item.callId === callId);
    if (part.type === 'tool_call' && !current && (toolName === 'bash' || toolName === 'wait')) {
      const command = part.arguments?.mainCommand || toolName;
      const wait = toolName === 'wait';
      this.state.commands = [...commands, { callId, command, visible: wait,
        status: wait ? part.arguments?.status || 'Waiting for external operation' : `Running ${command}` }];
    } else if (part.type === 'tool_result' && current) {
      const job = part.metadata?.background_job;
      this.state.commands = typeof job === 'string' && job ? commands.map(item => item === current ? { ...item, job, visible: true } : item) :
        commands.filter(item => item !== current);
    }
  }
  private liveRecord(type: string, record: RecordMessage) {
    if (record.role !== 'system') {
      if (this.state.running) for (const part of record.content) this.trackCommand(part);
      return record;
    }
    // Match the history index's Activity boundary without exposing the model-only report.
    if (type === 'harness.message_arrived' && record.id.startsWith('subsession_reply_flow_end_'))
      return { id: record.id, role: record.role, content: [], flowBoundary: true } as RecordMessage;
    if (type !== 'harness.message_arrived' || !record.id.startsWith('background_')) return null;
    const job = this.state.commands.find(item => item.job && record.id === `background_${item.job}`);
    this.state.commands = this.state.commands.filter(item => item !== job);
    // The system payload is for the model, not chat or Markdown rendering.
    return { id: record.id, role: record.role, content: [], backgroundDone: job?.command || 'bash' } as RecordMessage;
  }
  receive(event: Payload) {
    if (!event || typeof event.type !== 'string') throw new Error('Invalid daemon event.');
    if (event.type === 'navigator.state' || event.type === 'crewmate.state') event = crewmateReply(event);
    const type = event.type;
    // Neither request results nor subscribed UI events may expose a turn secret.
    const token = event.steeringToken;
    delete event.steeringToken;
    if (this.pending.get(event.requestId)?.detached) {
      if (type === 'execution.preparing' || type === 'session.attach_started' || type === 'session.history_chunk') return;
      if (type === 'session.created') this.background('session.list');
      this.settle(event);
      return;
    }
    if (type === 'flow.chunk' || (type === 'flow.state' && event.parts)) {
      const request = this.pending.get(event.requestId);
      if (!request?.type.startsWith('flow.')) return;
      const parts = request.flowParts ??= [];
      if (type === 'flow.chunk') {
        if (event.partIndex !== parts.length || typeof event.data !== 'string') throw new Error('Invalid flow fragment.');
        parts.push(event.data);
        return;
      }
      if (event.parts !== parts.length) throw new Error('Incomplete flow state.');
      event.state = JSON.parse(parts.join(''));
    }
    if (type === 'flow.state' && event.state?.flows) event.state = { ...event.state, flows: event.state.flows.map(withCrewmateId) };
    // Never publish private previews or explanations to chat subscribers, even after a timeout.
    if (type === 'workspace.image' || type === 'workspace.preview' || type === 'workspace.video' || type === 'changes.explained' ||
        type === 'message.image' || type === 'desktop.image' || type === 'desktop.view') {
      const request = type === 'changes.explained' ? 'changes.explain' : type;
      if (this.pending.get(event.requestId)?.type === request) this.settle(event);
      return;
    }
    if (type === 'integration.ping') { this.socket?.send(JSON.stringify({ type: 'integration.pong', pingId: event.pingId })); return; }
    const terminal = ['execution.completed', 'execution.cancelled', 'execution.failed', 'message.retracted'].includes(type);
    const accepted = type === 'message.accepted' || type === 'session.created';
    const sessionId = event.sessionId ?? event.session?.id ?? this.state.session?.id;
    if (sessionId && (accepted || terminal || type === 'session.deleted' || event.continued)) {
      // An observer's turnRequestId is not an acknowledgement, even if IDs collide.
      const request = this.pending.get(event.requestId)?.type;
      const turn = accepted && (request === 'message.send' || request === 'dive.decide')
        ? event.requestId : event.continued;
      if (turn && typeof token === 'string' && /^[a-f0-9]{64}$/.test(token)) this.steering.set(sessionId, { turn, token });
      else this.steering.delete(sessionId);
    }
    // A first send can be cancelled during preparation, before session.created names it.
    const firstCancel = type === 'execution.cancelled' && !this.state.session && event.requestId === this.executionRequest;
    if ((terminal || type === 'message.queue_changed' || type === 'message.queued' || Array.isArray(event.messages)) &&
        event.sessionId && event.sessionId !== this.state.session?.id && !firstCancel) {
      this.settle(event); return;
    }
    if (type === 'daemon.ready') {
      if (event.protocolVersion !== 7) throw new Error('Unsupported daemon protocol.');
      this.state.fileKey = event.fileKey;
      this.state.flowRevision = undefined; // Revisions restart with the daemon.
      clearTimeout(this.attemptTimer);
      this.state.connected = true; this.state.connecting = false;
      this.resumeId = event.session ? '' : this.state.session?.id || this.resumeId;
      this.state.restoring = this.restoringConnection = !!(event.session || this.resumeId);
      if (this.restoringConnection) this.state.recovery = 'restoring';
      this.state.sessionLost = false;
      if (this.resumeId) {
        this.state.reconnecting = false;
        this.restoreLive({});
      } else {
        if (this.state.session?.id !== event.session?.id) {
          this.state.messages = []; this.state.page = emptyState().page;
          this.state.activityPermissions = {};
          this.state.threads = {}; this.state.versions = [];
          this.state.review = this.state.revisionReview = null;
        }
        this.state.session = event.session ?? null;
        this.restoreLive(event.live ?? {}, event.session?.id);
        if (event.session && !(this.state.summary && !this.state.summary.automatic)) this.deadline(30000);
        else if (!event.session) this.restored();
      }
      // Select the wire dialect before the first catalog request, including on reconnect.
      this.updateInfo(event.info ?? {});
      this.background('session.list');
      if (event.info?.agent_flows) this.background('flow.list');
      if (this.state.info.crewmates) this.background('crewmate.list');
      else this.state.crewmates = emptyState().crewmates;
      if (event.session) this.background('btw.list', { sessionId: event.session.id });
      // Only a visible tab may reclaim a lost attachment. A retained bridge restores itself.
      else if (this.resumeId && (typeof document === 'undefined' || !document.hidden)) this.resumeSession();
    } else if (type !== 'session.attach_started' && type !== 'session.history_chunk' && type !== 'session.attached') {
      // The header describes the destination, but the previous conversation is still on screen.
      this.updateInfo(event.info);
    }
    if (type === 'auth.started') this.state.providerAuth = event;
    if (type === 'auth.saved' || type === 'auth.cancelled') this.state.providerAuth = null;
    if (type === 'mcp.cancelled') this.state.mcpAuth = null;
    if (type === 'mcp.oauth_started') this.state.mcpAuth = { ...this.state.mcpAuth, url: event.url, instructions: event.instructions };
    if (type === 'session.attach_started' || type === 'btw.started') {
      if (this.transfers.size >= 16) throw new Error('Too many history transfers.');
      if (this.transfers.has(event.requestId)) throw new Error('Duplicate history transfer.');
      if (event.purpose === 'navigation' && (type !== 'session.attach_started' || event.requestId !== this.navigationRequest ||
          event.sessionId !== this.state.session?.id)) throw new Error('Unexpected undo/redo history transfer.');
      this.transfers.set(event.requestId, new HistoryTransfer(event));
      this.transferTimers.set(event.requestId, setTimeout(() => {
        this.settle({ type: 'request.failed', requestId: event.requestId, error: 'History transfer timed out.' });
        this.failHistory(event.requestId, 'History transfer timed out.');
      }, 120000));
      if (this.restoringConnection && type === 'session.attach_started' && event.sessionId === this.state.session?.id &&
          event.requestId.startsWith('bridge:restore:')) {
        this.restoreRequest = event.requestId; this.deadline(30000);
      }
      // Refreshing the displayed conversation keeps input available; only a missing or different history blocks it.
      const replacing = event.sessionId !== this.state.session?.id || !this.state.messages.length;
      const target = event.info ?? this.state.info;
      if (type === 'session.attach_started' && (event.purpose ?? 'page') === 'page' && replacing &&
          !(target.implementation_view && event.sessionId === target.discussion_id)) {
        this.state.restoring = true; this.blockingHistory ||= event.requestId;
      }
    } else if (type === 'session.history_chunk' || type === 'btw.chunk') {
      if (this.discardedTransfers.has(event.requestId)) return;
      const transfer = this.transfers.get(event.requestId);
      if (!transfer) throw new Error('Unknown history transfer.');
      try { transfer.append(event); }
      catch (error) {
        this.settle({ type: 'request.failed', requestId: event.requestId, error: String(error) });
        this.failHistory(event.requestId, String(error));
      }
      // Fragments are private staging data, not a new visible history.
      return;
    } else if (type === 'session.attached' || type === 'btw.finished') {
      if (this.discardedTransfers.delete(event.requestId)) return;
      const transfer = this.transfers.get(event.requestId);
      if (!transfer) throw new Error('Unknown history completion.');
      let records: RecordMessage[];
      try { records = transfer.finish(event); }
      catch (error) {
        this.settle({ type: 'request.failed', requestId: event.requestId, error: String(error) });
        this.failHistory(event.requestId, String(error)); return;
      }
      this.finishHistory(event.requestId);
      event = { ...event, records, header: transfer.header };
      if (type === 'session.attached') this.updateInfo(event.info ?? transfer.header.info);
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
        this.state.unseenReply = undefined;
        this.state.session = transfer.header.session;
        this.background('session.list');
      } else if ((transfer.header.purpose ?? 'page') === 'page' &&
                 !(this.state.info.implementation_view && event.sessionId === this.state.info.discussion_id)) {
        const changed = this.state.session?.id !== event.sessionId;
        if (changed) this.leaveAttachment();
        this.state.session = transfer.header.session;
        this.state.messages = records; this.state.page = transfer.header.page;
        this.state.restoring = !!this.blockingHistory || this.restoringConnection;
        if (changed) {
          this.state.running = false; this.state.startedAt = 0;
          this.state.permission = this.state.question = this.state.summary = this.state.retry = null;
          this.state.outgoing = null; this.state.commands = [];
          this.state.activityPermissions = {};
          if (this.pending.get(event.requestId)?.type === 'session.fork') this.background('session.list');
          this.state.threads = {};
          this.state.versions = []; this.state.review = this.state.revisionReview = null; this.state.implementation = null;
          this.state.reviewPending = false; this.reviewRequest = '';
        }
        if (changed || this.resumeId) this.background('btw.list', { sessionId: event.sessionId });
        const opening = this.pending.get(event.requestId)?.type === 'session.attach';
        // An idle attachment can omit live entirely. A history refresh is not an attachment.
        if (opening) event.live ??= {};
        if (event.live) this.restoreLive(event.live, event.sessionId);
        // The attachment header predates recordOpen. A catalog update can already
        // have cleared its flag by the time the complete page is on screen.
        if (changed || opening) {
          if (this.state.info.crewmates) this.background('crewmate.list');
          const reply = opening && this.state.session?.id === event.sessionId &&
            this.state.session?.unseenCompletion === true && !this.state.page.hasNewer &&
            !this.state.running && !this.state.info.implementation_view && finalReply(records);
          this.state.unseenReply = reply ? { sessionId: event.sessionId, key: recordKey(reply) } : undefined;
        }
        if (event.requestId === this.restoreRequest) {
          if (this.state.info.implementation_view) {
            const state = this.state;
            void this.request('implementation.state', { sessionId: event.sessionId }).then(() => {
              if (this.state === state && state.connected) { this.restored(); this.publish(); }
            }).catch(() => {
              if (this.state === state && state.connected) this.disconnected('Implementation could not be restored. Reconnect to inspect accepted work.', false);
            });
          } else this.restored();
        } else if (this.state.info.implementation_view) this.background('implementation.state', { sessionId: event.sessionId });
      }
      this.settle(event);
    } else if (type === 'crewmate.state') {
      const previous = this.state.crewmates;
      this.state.crewmates = crewmateState(previous, event.state, event.crewmateId, event.before);
      // The catalog can arrive before the daemon's session.reset. Never turn a
      // removed dive into an ordinary editable conversation in the meantime.
      const attached = this.state.info.discussion_id || this.state.session?.id;
      const owner = attached && previous.crewmates.find(crew => crew.sessions?.some(s => s.sessionId === attached) ||
        crew.dives.some(v => v.sessionId === attached || v.navigationSessionId === attached));
      if (owner && !this.state.crewmates.crewmates.some(item => item.id === owner.id)) this.resetSession();
    } else if (type === 'flow.state') {
      // An older refresh must not resurrect acknowledged results or decision actions.
      if (event.flowRevision < (this.state.flowRevision ?? 0)) { this.settle(event); return; }
      this.state.flows = { ...event.state, receivedAt: performance.now() };
      this.state.flowRevision = event.flowRevision;
    } else if (type === 'session.listed' || type === 'sessions.changed') {
      if (type === 'sessions.changed' && this.state.info.crewmates) this.background('crewmate.list');
      if (event.flowRevision !== undefined && event.flowRevision !== this.state.flowRevision && this.state.info.agent_flows)
        this.background('flow.list');
      this.state.sessionActivity = event.activity ?? {};
      // A detached turn may end without a terminal event reaching this tab.
      if (event.activity) for (const id of this.steering.keys()) {
        if (!event.activity[id]?.working) this.steering.delete(id);
      }
      const received = performance.now();
      for (const [id, activity] of Object.entries(this.state.sessionActivity)) {
        const remaining = event.activity[id].expiresInMs;
        if (typeof remaining === 'number') activity.expiry = received + remaining;
      }
      if (Array.isArray(event.sessions)) {
        event.sessions = event.sessions.map(session => session.voyage && !session.dive ? { ...session, dive: true } : session);
        this.state.sessions = event.sessions;
        this.catalogVersion = event.catalogVersion ?? '';
      } else if (event.catalogChanged) this.background('session.list');
    } else if (type === 'session.pinned') {
      this.state.sessions = this.state.sessions.map(item => item.id === event.sessionId ? { ...item, pinned: event.pinned } : item);
    } else if (type === 'session.tagged') {
      this.state.sessions = this.state.sessions.map(item => item.id === event.sessionId ? { ...item, tags: event.tags } : item);
    } else if (type === 'session.renamed') {
      this.state.sessions = this.state.sessions.map(item => item.id === event.sessionId ? { ...item, title: event.title } : item);
      const current = this.state.session;
      if (current && (this.state.info.discussion_id || current.id) === event.sessionId)
        this.state.session = { ...current, title: event.title };
    } else if (type === 'session.deleted') {
      this.state.sessions = this.state.sessions.filter(session => session.id !== event.sessionId);
    } else if (type === 'session.created') {
      this.state.session = event.session; this.state.running = true;
      this.background('session.list');
      if (this.state.info.crewmates) this.background('crewmate.list');
    } else if (type === 'worktree.switched') {
      if (!this.state.session) {
        if (typeof event.sessionId !== 'string' || !event.sessionId) throw new Error('Missing worktree session identity.');
        this.state.session = { id: event.sessionId };
        this.state.restoring = true;
        this.background('session.history', { sessionId: event.sessionId, direction: 'latest' }, true);
      }
      this.background('session.list');
    } else if (type === 'session.reset' || type === 'provider.selected') {
      if (event.requestId === this.blockingHistory) this.blockingHistory = '';
      this.resetSession();
    } else if (type === 'message.accepted' || type === 'execution.preparing') {
      if (type === 'message.accepted' && 'turnRequestId' in event) {
        this.executionRequest = event.turnRequestId;
        this.state.outgoing = null;
      }
      if (!this.state.running && !this.state.outgoing) this.state.startedAt = Date.now();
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
    } else if (type === 'execution.command_slow') {
      this.state.commands = this.state.commands.map(item => item.callId === event.callId ? { ...item, visible: true } : item);
    } else if (type === 'permission.requested') this.state.permission = event;
    else if (type === 'permission.dismissed' || type === 'permission.resolved') {
      if (this.state.permission?.permissionId === event.permissionId) this.state.permission = null;
      if (type === 'permission.resolved' && event.callId && event.decision) {
        const trace = this.state.activityPermissions[event.callId] ?? [];
        this.state.activityPermissions = { ...this.state.activityPermissions, [event.callId]: [...trace, event] };
      }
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
      const { requestId } = event;
      const pending = this.pending.get(requestId);
      if (pending?.type.startsWith('memory.') || ['implementation.diff', 'implementation.version', 'workspace.image', 'workspace.preview', 'workspace.video', 'changes.explain',
           'message.image', 'desktop.image', 'desktop.view', 'flow.export', 'flow.import'].includes(pending?.type ?? '')) {
        this.settle(event); return;
      }
      const bridgeRestore = typeof requestId === 'string' && requestId.startsWith('bridge:restore:');
      if (bridgeRestore && (!this.restoringConnection || this.resumeId || (this.restoreRequest && this.restoreRequest !== requestId))) return;
      // Protocol 7 reports a missing session before any history header, without an error code.
      if (event.error === 'Session not found' && !this.transfers.has(requestId)) {
        if (!bridgeRestore && !pending) return; // Late reply to an earlier attempt.
        if (pending?.type === 'session.attach' && this.resumeId && this.restoreRequest === requestId &&
            (!this.state.session || this.state.session.id === this.resumeId)) {
          // A fresh integration is already unattached. Drop only the previous local snapshot.
          this.steering.delete(this.resumeId);
          this.settle(event); this.resetSession(); this.publish(); return;
        }
        if (bridgeRestore && !this.restoreRequest && this.state.session) {
          // A retained integration must forget its attachment too, before accepting input.
          this.steering.delete(this.state.session.id);
          this.restoreRequest = requestId;
          this.background('session.new', {}, true); return;
        }
      }
      this.state.error = event.error || 'Request failed.';
      if ((this.blockingHistory && requestId === this.blockingHistory) || this.transfers.has(requestId)) {
        this.settle(event); this.failHistory(requestId, this.state.error); return;
      }
      if (bridgeRestore) {
        this.disconnected(`History could not be restored: ${this.state.error} Reconnect to retry.`, false);
        return;
      }
      if (event.requestId === this.executionRequest && event.code !== 'send_cooldown') {
        this.state.running = false; this.state.outgoing = null;
      }
      if (event.requestId === this.state.summary?.requestId) this.state.summary = null;
    }
    if (terminal) {
      this.state.running = false; this.state.permission = this.state.question = this.state.retry = null;
      this.state.activityPermissions = {};
      this.state.outgoing = null; this.state.commands = [];
      if (type === 'message.retracted') {
        this.executionRequest = ''; this.state.startedAt = 0; this.state.summary = null;
        const index = this.state.messages.findIndex(item => item.role === 'user' && item.id === event.messageId);
        if (index >= 0) this.state.messages = this.state.messages.slice(0, index);
      }
      this.background('session.list');
      if (event.error) this.state.error = event.error;
      if (!event.continued && this.state.session && !this.state.page.hasNewer && !this.state.restoring)
        this.background('session.history', { sessionId: this.state.session.id, direction: 'latest' });
    }
    if (event.continued) {
      this.executionRequest = event.continued;
      this.state.running = true;
      this.state.startedAt = Date.now();
    }
    if (event.queueError) this.state.error = event.queueError;
    if (type === 'subsessions.updated' && event.sessionId === this.state.session?.id && event.subsessions) {
      this.state.messages = this.state.messages.map(record => record.subsessions?.turn === event.subsessions.turn ||
        (record.id === event.subsessions.turn && record.role === 'user')
        ? { ...record, subsessions: event.subsessions } : record);
    }
    // The main conversation emits the saved user record separately from the send acknowledgement.
    if (Array.isArray(event.messages) && !this.state.info.implementation_execution) {
      if (this.state.outgoing && type === 'harness.message_arrived' && event.messages.some(record => record.role === 'user')) {
        this.state.outgoing = null; this.state.running = true;
      }
      const messages = this.state.page.hasNewer ? null : new Map(this.state.messages.map(item => [recordKey(item), item]));
      for (const item of event.messages) {
        const record = this.liveRecord(type, item);
        if (!record || !messages) continue;
        const liveReply = record.role === 'assistant' && !record.compaction && !record.recap && !record.turn_outcome &&
          record.content.some((part: Payload) => part.type === 'text' && part.text?.trim());
        messages.set(recordKey(record), liveReply ? { ...record, liveReply } : record);
      }
      // The daemon pages visible history, not raw events. A single Activity can
      // contain more than a page of calls and results. Keep the current window
      // intact until the indexed history replaces it at the end of the turn.
      if (messages) this.state.messages = [...messages.values()];
    }
    if (!['session.attach_started', 'session.history_chunk', 'btw.started', 'btw.chunk', 'execution.preparing'].includes(type)) this.settle(event);
    this.publish();
    for (const listener of this.listeners) listener(event);
  }
}
