// Monotonic, page-local idle periods. A failed manual or automatic request also
// consumes the period; neither history timestamps nor reload trigger a recap.
export class RecapIdle {
  private since: number | null = null;
  private requested = false;
  activity() { this.since = null; this.requested = false; }
  pause() { this.since = null; }
  markRequested() { this.pause(); this.requested = true; }
  due(now: number) {
    if (this.requested) return false;
    this.since ??= now;
    return now - this.since >= 300000;
  }
}
