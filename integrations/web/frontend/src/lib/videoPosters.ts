import type { DaemonConnection } from './daemon';
import { WorkspaceVideo } from './workspaceVideo';

// Serialize speculative reads across all visible messages. Leave the other bridge
// slots available for explicit file navigation and playback.
let queue = Promise.resolve();

function capture(node: HTMLElement, source: WorkspaceVideo, controller: AbortController) {
  const { signal } = controller;
  const player = document.createElement('video');
  player.muted = player.playsInline = true;
  player.preload = 'auto';
  return new Promise<void>(resolve => {
    const stop = () => controller.abort();
    const timer = setTimeout(stop, 8000);
    signal.addEventListener('abort', () => { clearTimeout(timer); resolve(); }, { once: true });
    player.addEventListener('error', stop, { signal });
    player.addEventListener('loadedmetadata', () => {
      if (!Number.isFinite(player.duration) || player.duration <= 0) return;
      const seconds = Math.max(1, Math.round(player.duration));
      const label = `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
      node.querySelector('.video-duration')!.textContent = label;
      node.setAttribute('aria-description', `Duration ${label}`);
    }, { signal });
    player.addEventListener('loadeddata', () => {
      try {
        const { videoWidth: width, videoHeight: height } = player;
        if (!width || !height) return;
        const scale = Math.min(1, 640 / width, 360 / height);
        const canvas = document.createElement('canvas');
        canvas.width = Math.max(1, Math.round(width * scale));
        canvas.height = Math.max(1, Math.round(height * scale));
        canvas.getContext('2d')!.drawImage(player, 0, 0, canvas.width, canvas.height);
        node.querySelector('.video-poster')!.prepend(canvas);
      } catch { /* The Play control works even if frame capture is unsupported. */ }
      finally { stop(); }
    }, { signal });
    void source.open().then(() => source.attach(player)).catch(stop);
  });
}

export function videoPosters(connection: DaemonConnection, sessionId: string, fileKey: string, workspace: string) {
  return (root: HTMLElement) => {
    const pending = new Map<HTMLElement, AbortController>();
    const controls = root.querySelectorAll<HTMLElement>('.conversation-video');
    let closed = false;
    const visible = new IntersectionObserver(entries => {
      if (closed) return;
      for (const { target, isIntersecting } of entries) {
        const node = target as HTMLElement;
        if (!isIntersecting) {
          pending.get(node)?.abort();
          pending.delete(node);
          continue;
        }
        if (pending.has(node)) continue;
        const controller = new AbortController();
        pending.set(node, controller);
        queue = queue.then(async () => {
          const { state } = connection;
          if (controller.signal.aborted || !node.isConnected || state.session?.id !== sessionId ||
              !fileKey || state.fileKey !== fileKey || state.info.workspace !== workspace) return;
          const source = new WorkspaceVideo(connection, sessionId, fileKey, node.dataset.workspacePreview!, controller.signal, true);
          await capture(node, source, controller);
          if (pending.get(node) === controller) {
            visible.unobserve(node);
            pending.delete(node);
          }
        });
      }
    });
    controls.forEach(node => visible.observe(node));
    return () => {
      closed = true;
      visible.disconnect();
      pending.forEach(controller => controller.abort());
      // A workspace switch can keep the same session and rendered HTML.
      controls.forEach(node => {
        node.querySelector('canvas')?.remove();
        node.querySelector('.video-duration')!.textContent = '';
        node.removeAttribute('aria-description');
      });
    };
  };
}
