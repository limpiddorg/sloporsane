export type PatchRow = { text: string; kind: 'meta' | 'hunk' | 'added' | 'removed' | 'context'; old: number; next: number };
type LineEdit = { range: [number, number]; previous: string };
export type LineSource = { cite: string; anchor: string; edited?: LineEdit };

export function patchRows(patch: string): PatchRow[] {
  let old = 0, next = 0, inHunk = false;
  return [...patch.matchAll(/[^\n]*\n|[^\n]+$/g)].map(([text]) => {
    if (text.startsWith('diff --git ')) inHunk = false;
    const range = /^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@/.exec(text);
    if (range) { old = Number(range[1]); next = Number(range[2]); inHunk = true; return { text, kind: 'hunk', old: 0, next: 0 }; }
    if (inHunk && text.startsWith('-')) return { text, kind: 'removed', old: old++, next: 0 };
    if (inHunk && text.startsWith('+')) return { text, kind: 'added', old: 0, next: next++ };
    if (inHunk && text.startsWith(' ')) return { text, kind: 'context', old: old++, next: next++ };
    return { text, kind: 'meta', old: 0, next: 0 };
  });
}

export function splitGitPatch(patch: string) {
  return patch ? patch.split(/(?=^diff --git )/m) : [];
}

function gitPath(path: string) {
  const bytes = new TextEncoder().encode(path);
  if (bytes.every(byte => byte >= 32 && byte < 127 && byte !== 34 && byte !== 92)) return path;
  const escapes: Record<number, string> = { 7: '\\a', 8: '\\b', 9: '\\t', 10: '\\n', 11: '\\v', 12: '\\f', 13: '\\r', 34: '\\"', 92: '\\\\' };
  return '"' + [...bytes].map(byte => escapes[byte] ?? (byte >= 32 && byte < 127 ? String.fromCharCode(byte) : '\\' + byte.toString(8).padStart(3, '0'))).join('') + '"';
}

export function matchesGitFile(patch: string, path: string, previous: string) {
  return patch.split('\n', 1)[0] === `diff --git ${gitPath(`a/${previous || path}`)} ${gitPath(`b/${path}`)}`;
}

export function gitPatchPath(patch: string) {
  const headers = patch.split(/^@@ /m, 1)[0];
  const decode = (path: string) => {
    if (!path.startsWith('"') || !path.endsWith('"')) return path;
    const bytes = new TextEncoder().encode(path.slice(1, -1));
    const escapes: Record<number, number> = { 97: 7, 98: 8, 116: 9, 110: 10, 118: 11, 102: 12, 114: 13 };
    const decoded: number[] = [];
    for (let i = 0; i < bytes.length; i++) {
      if (bytes[i] !== 92) decoded.push(bytes[i]);
      else if (bytes[++i] >= 48 && bytes[i] <= 51 && i + 2 < bytes.length) {
        decoded.push((bytes[i] - 48) * 64 + (bytes[i + 1] - 48) * 8 + bytes[i + 2] - 48);
        i += 2;
      } else decoded.push(escapes[bytes[i]] ?? bytes[i]);
    }
    return new TextDecoder().decode(new Uint8Array(decoded));
  };
  for (const [marker, prefix] of [['+++ ', 'b/'], ['--- ', 'a/']]) {
    const header = headers.split('\n').find(line => line.startsWith(marker));
    if (header) {
      const path = decode(header.slice(4).split('\t', 1)[0]);
      if (path.startsWith(prefix)) return path.slice(2);
    }
  }
  // Metadata-only patches have no ---/+++ pair.
  const header = /^diff --git (?:"(?:[^"\\]|\\.)*"|a\/.*) ("b\/(?:[^"\\]|\\.)*"|b\/.*)$/m.exec(headers);
  return header ? decode(header[1]).slice(2) : '';
}

const lineText = (row: PatchRow) => row.text.replace(/\r?\n$/, '');
const substantive = (text: string) => /[\p{L}\p{N}]/u.test(text);

function changedRows(rows: PatchRow[]) {
  return rows.flatMap((row, index) => {
    if (row.kind !== 'added' && row.kind !== 'removed') return [];
    const text = lineText(row);
    const side = row.kind === 'added' ? 'next' : 'old';
    const context: string[] = [];
    for (const direction of [-1, 1]) for (let i = index + direction; rows[i]?.kind !== 'hunk' && rows[i]; i += direction) {
      const neighbour = rows[i];
      if (!neighbour[side]) continue;
      if (neighbour[side] === row[side] + direction)
        if (substantive(lineText(neighbour))) context.push(`${side}:${direction}:${lineText(neighbour).slice(1)}`);
      break;
    }
    return [{ index, text, context }];
  });
}

function indexRows(rows: ReturnType<typeof changedRows>, keys: (row: typeof rows[number]) => string[]) {
  const found = new Map<string, typeof rows>();
  for (const row of rows) for (const key of keys(row)) {
    const entries = found.get(key) ?? [];
    entries.push(row); found.set(key, entries);
  }
  return found;
}

// A link is a matching explanation, not validation or proof of line authorship.
export function patchLineSources(finalRows: PatchRow[], evidence: { patch: string; source: LineSource }[], exactFile: boolean) {
  const delivered = changedRows(finalRows);
  const final = indexRows(delivered, row => [row.text]);
  const finalContext = exactFile ? undefined : indexRows(delivered, row => row.context);
  const candidates = new Map<number, Map<string, LineSource>>();
  const record = (index: number, source: LineSource) => {
    const matches = candidates.get(index) ?? new Map<string, LineSource>();
    if (!source.edited || !matches.has(source.anchor)) matches.set(source.anchor, source);
    candidates.set(index, matches);
  };
  for (const { patch, source } of evidence) {
    const history = changedRows(patchRows(patch));
    if (exactFile && history.length === delivered.length && history.every((row, i) => row.text === delivered[i].text)) {
      for (const row of delivered) record(row.index, source);
      continue;
    }
    const historical = indexRows(history, row => [row.text]);
    for (const [key, rows] of historical) {
      const matches = final.get(key);
      if (!matches) continue;
      if (exactFile && rows.length === 1 && matches.length === 1) { record(matches[0].index, source); continue; }
      if (!substantive(key) && key.slice(1).trim()) continue;
      const byContext = indexRows(matches, item => item.context);
      const historicalContext = indexRows(rows, item => item.context);
      for (const row of rows) {
        const nearby = matchingContext(row, byContext);
        if (nearby.length === 1 && matchingContext(nearby[0], historicalContext).length === 1) record(nearby[0].index, source);
      }
    }
    if (!finalContext) continue;
    // Similarity never proves validation. Match only a bounded, unique edit with a shared neighbour.
    const edits = new Map<number, LineEdit | null>();
    for (const row of history) {
      if (final.has(row.text)) continue;
      const similar = matchingContext(row, finalContext).flatMap(match => {
        if (historical.has(match.text)) return [];
        const span = changedSpan(row.text, match.text);
        if (span.prefix < 8 || span.suffix < 3 || !/^\S+$/.test(row.text.slice(span.prefix, span.before)) ||
            !/^\S+$/.test(match.text.slice(span.prefix, span.after))) return [];
        return [{ index: match.index, edit: editValue(row.text, match.text, span) }];
      });
      for (const { index, edit } of similar) edits.set(index, similar.length === 1 && !edits.has(index) ? edit : null);
    }
    for (const [index, mark] of edits) if (mark) record(index, { ...source, edited: mark });
  }
  const sources = new Map<number, LineSource>();
  for (const [index, matches] of candidates) {
    const all = [...matches.values()], exact = all.filter(item => !item.edited);
    const preferred = exact.length ? exact : all;
    if (preferred.length === 1) sources.set(index, preferred[0]);
  }
  return sources;
}

function matchingContext(row: ReturnType<typeof changedRows>[number], idx: ReturnType<typeof indexRows>) {
  const buckets = row.context.map(item => idx.get(item) ?? []);
  // shortcut: skip common neighbours rather than guessing or scanning an unbounded candidate list.
  return buckets.some(bucket => bucket.length > 16) ? [] : [...new Set(buckets.flat())];
}

function changedSpan(a: string, b: string) {
  let prefix = 1, suffix = 0;
  while (prefix < Math.min(a.length, b.length) && a[prefix] === b[prefix]) prefix++;
  while (suffix < Math.min(a.length, b.length) - prefix && a[a.length - suffix - 1] === b[b.length - suffix - 1]) suffix++;
  return { prefix, suffix, before: a.length - suffix, after: b.length - suffix };
}

function editValue(before: string, after: string, span: ReturnType<typeof changedSpan>): LineEdit {
  const valueChar = /[\p{L}\p{N}_#%.+-]/u;
  let start = span.prefix, tail = 0;
  while (start > 1 && valueChar.test(after[start - 1])) start--;
  while (span.after + tail < after.length && valueChar.test(after[span.after + tail])) tail++;
  return { range: [start, span.after + tail], previous: before.slice(start, span.before + tail) };
}

export function inlineChanges(rows: PatchRow[]) {
  const marks = new Map<number, [number, number]>();
  for (let i = 0; i < rows.length;) {
    if (rows[i].kind !== 'removed') { i++; continue; }
    const start = i;
    while (rows[i]?.kind === 'removed') i++;
    const split = i;
    while (rows[i]?.kind === 'added') i++;
    // Keep multi-line pairing bounded and leave ambiguous replacements unmarked.
    if (split === i || split - start > 20 || i - split > 20) continue;
    const pairs = [];
    for (let a = start; a < split; a++) for (let b = split; b < i; b++) {
      const old = lineText(rows[a]), next = lineText(rows[b]);
      if (old === '-' + next.slice(1)) continue;
      const span = changedSpan(old, next);
      const same = span.prefix + span.suffix;
      if (same < 4 || (i - start > 2 && same / Math.max(old.length, next.length) < .7)) continue;
      pairs.push({ a, b, span, score: same / Math.max(old.length, next.length) });
    }
    for (const pair of pairs) {
      const { a, b, score, span: { prefix, before, after } } = pair;
      if (pairs.some(other => other !== pair && (other.a === a || other.b === b) && other.score >= score)) continue;
      if (prefix < before) marks.set(a, [prefix, before]);
      if (prefix < after) marks.set(b, [prefix, after]);
    }
  }
  return marks;
}
