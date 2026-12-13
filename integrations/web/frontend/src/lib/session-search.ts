export interface SearchableSession {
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

export function searchSessions<T extends SearchableSession>(sessions: T[], query: string): T[] {
  const terms = normalize(query).trim().split(/\s+/).filter(Boolean);
  return sessions.filter(session => {
    if (!terms.length) return true;
    const title = normalize(session.title ?? '');
    const workspace = normalize(session.workspace ?? '');
    return terms.every(term => includesSubsequence(title, term) || includesSubsequence(workspace, term));
  }).sort((a, b) => lastSent(b) - lastSent(a));
}
