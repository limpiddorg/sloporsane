// Purely local historical source, never a request for the current checkout.
export function colorize(code: string, path: string, receive: (lines: string[]) => void, snapshots?: { before: string; after: string }) {
  if (code.length + (snapshots?.before.length ?? 0) + (snapshots?.after.length ?? 0) > 4000000) return () => {};
  const worker = new Worker(new URL('./syntax.worker.ts', import.meta.url), { type: 'module' });
  const stop = () => { clearTimeout(timer); worker.terminate(); };
  const timer = setTimeout(stop, 2500);
  worker.onmessage = event => { if (Array.isArray(event.data)) receive(event.data); stop(); };
  worker.onerror = stop;
  worker.postMessage({ code, path, ...snapshots });
  return stop;
}
