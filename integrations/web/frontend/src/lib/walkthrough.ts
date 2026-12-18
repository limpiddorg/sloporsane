import viewer from '../walkthrough/viewer.js?raw';

export type Commit = {hash: string; date: string; subject: string};
export type Revision = {id: number; version: number; base: string; head: string; scope: 'snapshot' | 'range' | 'legacy'; created: number; compatible: boolean};
export type Graph = {target: string; points: (Commit & {gap: number})[]};
export type Preview = {base: string; end: string; head: string; branch: string; graph: Graph; commits: number; files: number;
  unchanged: boolean; confirmation: string; conversations: {title: string; date: number; activities: number}[]};

export function downloadWalkthrough(doc: Revision) {
  // Only the bundled reader is executable. Keep saved data inside its JSON script, even for HTML diffs.
  const data = JSON.stringify(doc).replaceAll('<', '\\u003c');
  const html = `<!doctype html><html lang="en"><meta charset="utf-8">
    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'">
    <meta name="viewport" content="width=device-width, initial-scale=1"><title>Walkthrough</title>
    <body style="margin:0"><div id="viewer"></div>
    <script type="application/json" id="doc">${data}</script>
    <script type="module">${viewer}
    renderWalkthrough(document.getElementById('viewer'), JSON.parse(document.getElementById('doc').textContent));
    </script></body></html>`;
  const link = document.createElement('a');
  link.download = `walkthrough-${doc.id}-v${doc.version}.html`;
  link.href = URL.createObjectURL(new Blob([html], {type: 'application/octet-stream'}));
  link.click();
  setTimeout(() => URL.revokeObjectURL(link.href), 1000);
}

export function short(hash: string) { return hash.slice(0, 7); }
export function created(seconds: number) {
  if (!seconds) return 'Date unavailable';
  const date = new Date(seconds * 1000);
  return `${date.toLocaleDateString('en-US', {month: 'short', day: 'numeric', year: 'numeric'})} · ${date.toLocaleTimeString('en-GB', {hour: '2-digit', minute: '2-digit'})}`;
}
export function description(commit: Commit, tip: string) {
  const date = new Date(commit.date + 'T00:00:00').toLocaleDateString('en-US', {month: 'short', day: 'numeric', year: 'numeric'});
  return {label: `${short(commit.hash)} · ${commit.subject}`, detail: date + (commit.hash === tip ? ' · HEAD' : '')};
}
