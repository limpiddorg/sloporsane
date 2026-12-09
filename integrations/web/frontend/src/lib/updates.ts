export type UpdateState = { enabled: boolean; current?: string; available?: string; offerId?: string; phase: string; error?: string };
export const updating = (state: UpdateState) => !['idle', 'checking', 'completed', 'failed'].includes(state.phase);
export const RESUME_KEY = 'sos.web.update-resume';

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
