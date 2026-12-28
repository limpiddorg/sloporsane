export type UpdateState = { enabled: boolean; current?: string; available?: string; offerId?: string; phase: string; error?: string };
export const updating = (state: UpdateState) => !['idle', 'checking', 'completed', 'failed'].includes(state.phase);
export const RESUME_KEY = 'sos.web.update-resume';

const stable = /^v?(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)$/;

export function sidebarVersion(update: UpdateState, bundled: string) {
  const source = update.enabled && typeof update.current === 'string' ? update.current || bundled : bundled;
  const installed = stable.exec(source);
  const current = installed ? source.replace(/^v/, '') : source;
  const latest = typeof update.available === 'string' && stable.exec(update.available);
  if (installed && latest && !update.error && update.phase !== 'failed' && update.phase !== 'reconnecting') {
    for (let i = 1; i <= 3; i++) {
      if (installed[i] === latest[i]) continue;
      if (BigInt(latest[i]) > BigInt(installed[i])) return { current, available: latest.slice(1).join('.') };
      break;
    }
  }
  return { current, available: '' };
}

// Managed pages have no host installer. Only read release metadata through the portal.
export async function portalRelease(current: string): Promise<UpdateState> {
  const state: UpdateState = { enabled: false, phase: 'idle' };
  if (!stable.test(current)) return state;
  const response = await fetch('/webapp/releases/latest', { signal: AbortSignal.timeout(5000) });
  if (response.ok) state.available = (await response.json())?.version;
  return state;
}

// A status read may be repeated; installation is never retried after a lost reply.
export class HostUpdates {
  state: UpdateState = { enabled: false, phase: 'idle' };
  private timer?: ReturnType<typeof setTimeout>;
  private disposed = false;
  private deadline = 0;
  constructor(private request: (type: string, offerId?: string) => Promise<UpdateState>, private changed: (state: UpdateState) => void) {}
  resume() {
    try {
      const saved = JSON.parse(sessionStorage.getItem(RESUME_KEY) || 'null');
      if (saved && typeof saved.offerId === 'string' && Number.isFinite(saved.created) && Date.now() - saved.created < 1800000) {
        this.deadline = saved.created + 1800000;
        this.publish({ enabled: true, phase: 'reconnecting', available: saved.version, offerId: saved.offerId });
      }
    } catch { /* Corrupt page metadata cannot start an update. */ }
  }
  private publish(state: UpdateState) { this.state = state; this.changed(state); }
  async poll() {
    clearTimeout(this.timer);
    try {
      const state = await this.request('update.status');
      if (this.disposed) return;
      if (state.error && !state.phase) throw new Error(state.error);
      if (state.enabled && updating(state) && !this.deadline) this.deadline = Date.now() + 30 * 60 * 1000;
      this.publish(state);
    } catch {
      if (this.disposed || !this.deadline) return;
      this.publish({ ...this.state, phase: 'reconnecting' });
    }
    if (this.state.enabled && (this.state.phase === 'checking' || updating(this.state))) {
      if (this.deadline && Date.now() > this.deadline) this.publish({ ...this.state, phase: 'failed', error: 'The updated server has not returned. Check the host update log before restarting SOS.' });
      else this.timer = setTimeout(() => void this.poll(), 2000);
    }
  }
  async start(sessionId?: string) {
    if (!this.state.offerId || updating(this.state)) return;
    const offer = this.state;
    this.deadline = Date.now() + 30 * 60 * 1000;
    sessionStorage.setItem(RESUME_KEY, JSON.stringify({ offerId: offer.offerId, version: offer.available, sessionId, created: Date.now() }));
    this.publish({ ...offer, phase: 'preparing', error: '' });
    try {
      const state = await this.request('update.start', offer.offerId);
      if (!this.disposed) {
        if (state.error && !state.phase) { sessionStorage.removeItem(RESUME_KEY); this.publish({ ...offer, phase: 'failed', error: state.error }); return; }
        this.publish(state);
      }
    } catch { /* The host may have accepted the update. Only poll; never replay start. */ }
    if (!this.disposed) void this.poll();
  }
  close() { this.disposed = true; clearTimeout(this.timer); }
}
