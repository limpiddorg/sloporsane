import { highlightLines, highlightPatch } from './syntax';
self.onmessage = event => {
  const { code, path, before, after } = event.data;
  try { self.postMessage(typeof before === 'string' && typeof after === 'string' ? highlightPatch(code, path, before, after) : highlightLines(code, path)); }
  catch { self.postMessage(null); }
};
