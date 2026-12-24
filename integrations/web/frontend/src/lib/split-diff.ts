export interface SnapshotLine { number: number; text: string; changed: boolean }
export interface SplitRow { before?: SnapshotLine; after?: SnapshotLine; hunk?: number }

function lines(text: string) {
  if (!text) return [];
  const result = text.split(/\r?\n/);
  if (result.at(-1) === '') result.pop();
  return result;
}

// Align preserved full files using their recorded patch, never a checkout or a
// second diff algorithm. Invalid/absent hunks fall back to unmarked snapshots.
export function splitDiff(before: string, after: string, patch: string, contextOnly = false, unified = false): { rows: SplitRow[]; aligned: boolean } {
  const oldLines = lines(before), newLines = lines(after), patchLines = lines(patch);
  const rows: SplitRow[] = [];
  let oldIndex = 0, newIndex = 0, hunks = 0;
  const line = (source: string[], index: number, changed = false): SnapshotLine => ({ number: index + 1, text: source[index], changed });
  const fallback = () => ({ aligned: false, rows: Array.from({ length: contextOnly ? 0 : Math.max(oldLines.length, newLines.length) }, (_, index) => ({
    ...(index < oldLines.length ? { before: line(oldLines, index) } : {}),
    ...(index < newLines.length ? { after: line(newLines, index) } : {}),
  })) });
  function context(oldEnd: number, newEnd: number, inHunk = true, followedByHunk = false) {
    if (oldEnd < oldIndex || newEnd < newIndex || oldEnd > oldLines.length || newEnd > newLines.length) return false;
    const start = oldIndex;
    while (oldIndex < oldEnd && newIndex < newEnd) {
      if (oldLines[oldIndex] !== newLines[newIndex]) return false;
      if (!contextOnly || inHunk || (start > 0 && oldIndex < start + 3) || (followedByHunk && oldIndex >= oldEnd - 3))
        rows.push({ before: line(oldLines, oldIndex), after: line(newLines, newIndex) });
      oldIndex++; newIndex++;
    }
    return oldIndex === oldEnd && newIndex === newEnd;
  }
  for (let cursor = 0; cursor < patchLines.length; cursor++) {
    const header = /^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@/.exec(patchLines[cursor]);
    if (!header) continue;
    hunks++;
    const oldCount = Number(header[2] ?? 1), newCount = Number(header[4] ?? 1);
    const oldStart = Number(header[1]) - (oldCount ? 1 : 0), newStart = Number(header[3]) - (newCount ? 1 : 0);
    if (!context(oldStart, newStart, false, true)) return fallback();
    const removed: SnapshotLine[] = [], added: SnapshotLine[] = [];
    const flush = () => {
      const hunk = hunks - 1;
      if (unified) {
        for (const before of removed) rows.push({ before, hunk });
        for (const after of added) rows.push({ after, hunk });
      } else {
        for (let index = 0; index < Math.max(removed.length, added.length); index++) rows.push({ before: removed[index], after: added[index], hunk });
      }
      removed.length = added.length = 0;
    };
    while (oldIndex < oldStart + oldCount || newIndex < newStart + newCount) {
      const entry = patchLines[++cursor];
      if (entry === undefined) return fallback();
      if (entry === '\\ No newline at end of file') continue;
      const text = entry.slice(1);
      if (entry.startsWith('-')) {
        if (oldIndex >= oldStart + oldCount || oldLines[oldIndex] !== text) return fallback();
        removed.push(line(oldLines, oldIndex++, true));
      } else if (entry.startsWith('+')) {
        if (newIndex >= newStart + newCount || newLines[newIndex] !== text) return fallback();
        added.push(line(newLines, newIndex++, true));
      } else if (entry.startsWith(' ')) {
        flush();
        if (oldLines[oldIndex] !== text || newLines[newIndex] !== text || !context(oldIndex + 1, newIndex + 1)) return fallback();
      } else return fallback();
    }
    flush();
    if (oldIndex !== oldStart + oldCount || newIndex !== newStart + newCount) return fallback();
  }
  if ((!hunks && before !== after) || !context(oldLines.length, newLines.length, false)) return fallback();
  return { rows, aligned: true };
}

// Some older histories preserved only the unified patch. Keep its file and
// hunk headers visible, and mark only changed lines belonging to a hunk.
export function patchRows(patch: string): SplitRow[] {
  let hunk = -1;
  return lines(patch).map(text => {
    if (text.startsWith('@@')) hunk++;
    const changed = hunk >= 0 && /^[+-]/.test(text);
    const source = { number: 0, text: changed ? text.slice(1) : text, changed };
    if (!changed) return { after: source };
    return text.startsWith('-') ? { before: source, hunk } : { after: source, hunk };
  });
}
