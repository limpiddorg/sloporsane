export type Commit = {hash: string; date: string; subject: string};
export type Revision = {id: number; version: number; base: string; head: string; scope: 'snapshot' | 'range' | 'legacy'; created: number; compatible: boolean};
export type Graph = {target: string; points: (Commit & {gap: number})[]};
export type Preview = {base: string; end: string; head: string; branch: string; graph: Graph; commits: number; files: number;
  unchanged: boolean; confirmation: string; conversations: {title: string; date: number; activities: number}[]};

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
