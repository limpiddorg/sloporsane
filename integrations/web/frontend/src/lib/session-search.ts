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

export function searchSessions<T extends SearchableSession>(sessions: T[], query: string, pins: ReadonlySet<string>) {
  const terms = normalize(query).trim().split(/\s+/).filter(Boolean);
  const pinned: T[] = [], conversations: T[] = [];
  for (const session of sessions) {
    if (terms.length) {
      const title = normalize(session.title ?? '');
      const workspace = normalize(session.workspace ?? '');
      if (!terms.every(term => includesSubsequence(title, term) || includesSubsequence(workspace, term))) continue;
    }
    const group = pins.has(session.id ?? '') ? pinned : conversations;
    group.push(session);
  }
  const newestFirst = (a: T, b: T) => lastSent(b) - lastSent(a);
  return { pinned: pinned.sort(newestFirst), conversations: conversations.sort(newestFirst) };
}
