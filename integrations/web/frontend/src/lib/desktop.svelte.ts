import type { DaemonConnection, Payload } from './daemon';

type Target = { sessionId: string; anchor?: string; groupId?: string };
export const FRAME_INTERVAL_MS = 250;
export type DesktopPoint = { x: number; y: number };
export type DesktopFrame = { width: number; height: number; data: string; pointer?: DesktopPoint; clicks: DesktopPoint[] };

function desktopFrame({ width, height, data, pointer, clicks }: Payload): DesktopFrame {
  // Map pixel centres to percentages of the fitted image, not its surrounding panel.
  function point(value: Payload): DesktopPoint | undefined {
    if (!Number.isInteger(value?.x) || value.x < 0 || value.x >= width ||
        !Number.isInteger(value?.y) || value.y < 0 || value.y >= height) return;
    return { x: 100 * (value.x + .5) / width, y: 100 * (value.y + .5) / height };
  }
  return { width, height, data, pointer: point(pointer),
    clicks: Array.isArray(clicks) ? clicks.map(point).filter(click => click !== undefined) : [] };
}

// Keep private pixels out of the conversation, including its history and event subscribers.
export function watchDesktop(connection: DaemonConnection, target: () => Target | undefined) {
  let available = $state('');
  let expanded = $state('');
  let frame = $state.raw<DesktopFrame>();
  let pendingFrame: Promise<unknown> | undefined;

  $effect(() => {
    const scope = target();
    available = expanded = '';
    if (!scope) return;

    // Expand only the desktop the user saw advertised, never its replacement.
    $effect(() => {
      const desktopId = expanded;
      const query = desktopId ? { ...scope, action: 'frame', desktopId } : { ...scope, action: 'status' };
      let afterFrame: string | undefined;
      let cancelled = false;
      let timer: ReturnType<typeof setTimeout>;
      async function poll() {
        // A quick reopen or reader switch must wait for the previous capture on this peer.
        if (desktopId && pendingFrame) await pendingFrame;
        if (cancelled) return;
        const request = connection.request('desktop.view', afterFrame ? { ...query, afterFrame } : query).catch(() => null);
        if (desktopId) pendingFrame = request;
        let stale = false;
        if (desktopId) timer = setTimeout(() => { stale = true; frame = undefined; afterFrame = undefined; }, 5000);
        const reply = await request;
        if (desktopId) pendingFrame = undefined;
        if (cancelled) return;
        clearTimeout(timer);
        if (reply?.type !== 'desktop.view' || reply.sessionId !== query.sessionId || reply.anchor !== query.anchor ||
            reply.groupId !== query.groupId || reply.active !== true || typeof reply.desktopId !== 'string' || !reply.desktopId ||
            (desktopId && (reply.desktopId !== desktopId || !Number.isSafeInteger(reply.width) || reply.width < 1 ||
              !Number.isSafeInteger(reply.height) || reply.height < 1 || typeof reply.data !== 'string' || !reply.data))) {
          available = expanded = '';
        } else if (desktopId && !stale) {
          frame = desktopFrame(reply);
          afterFrame = reply.requestId;
        } else available = reply.desktopId;
        timer = setTimeout(poll, desktopId ? FRAME_INTERVAL_MS : 1500);
      }
      void poll();
      return () => { cancelled = true; clearTimeout(timer); frame = undefined; };
    });
  });

  return {
    get available() { return !!available; },
    get expanded() { return !!expanded; },
    get frame() { return frame; },
    open() { expanded = available; },
    close() { expanded = ''; },
  };
}
