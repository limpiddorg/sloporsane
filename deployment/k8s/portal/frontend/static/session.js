// A WebSocket cannot refresh an HttpOnly cookie. Report actual input, not
// dashboard polls, daemon heartbeats or automatic network reconnects.
(() => {
  let next = 0;
  async function activity(event) {
    if (!event.isTrusted || Date.now() < next) return;
    const session = document.querySelector('meta[name="sos-session"]');
    if (!session) return;
    const interval = Math.min(60000, Number(session.dataset.duration) * 250);
    next = Date.now() + interval;
    try {
      const response = await fetch('/api/auth/renew', {
        method: 'POST', headers: { 'X-SOS-CSRF': session.content }, keepalive: true
      });
      if (!response.ok) next = 0;
    } catch {
      // Retry on the next interaction after a network interruption.
      next = 0;
    }
  }
  for (const type of ['pointerdown', 'keydown', 'input', 'wheel']) {
    window.addEventListener(type, activity, { capture: true, passive: true });
  }
})();
