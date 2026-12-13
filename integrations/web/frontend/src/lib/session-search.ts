export interface SearchableSession {
  id?: string;
  title?: string;
  workspace?: string;
  updatedAt?: number;
  lastUserMessageAt?: number;
}

const normalize = (text: string) => text.normalize('NFD').replace(/\p{M}/gu, '').toLowerCase();
const lastSent = (session: SearchableSession) => session.lastUserMessageAt ?? session.updatedAt ?? 0;

function includesSubsequence(text: string, query: string): boolean {
  let position = 0;
  for (const char of query) {
    position = text.indexOf(char, position) + 1;
    if (!position) return false;
  }
  return true;
}

export function searchSessions<T extends SearchableSession>(sessions: T[], query: string, pins: ReadonlySet<string>): T[] {
  const terms = normalize(query).trim().split(/\s+/).filter(Boolean);
  const pinned = (session: T) => Number(pins.has(session.id ?? ''));
  return sessions.filter(session => {
    if (!terms.length) return true;
    const title = normalize(session.title ?? '');
    const workspace = normalize(session.workspace ?? '');
    return terms.every(term => includesSubsequence(title, term) || includesSubsequence(workspace, term));
  }).sort((a, b) => pinned(b) - pinned(a) || lastSent(b) - lastSent(a));
}
