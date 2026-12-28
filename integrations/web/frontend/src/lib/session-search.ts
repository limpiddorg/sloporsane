import type { SessionActivity } from './daemon';

export interface SearchableSession {
  id?: string;
  title?: string;
  workspace?: string;
  updatedAt?: number;
  lastUserMessageAt?: number;
  unseenCompletion?: boolean;
  lastActiveEndedAt?: number;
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
  const seen = new Set<string>();
  for (const session of sessions) {
    if (session.id && seen.has(session.id)) continue;
    if (session.id) seen.add(session.id);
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

// Operate on the complete, ordered unpinned group. Opening the list or receiving
// another snapshot never starts a grace period: only the daemon dates transitions.
export function compactSessions<T extends SearchableSession>(
  sessions: T[], activity: Record<string, SessionActivity>, runningId: string | undefined, now: number,
) {
  let nextExpiry = Infinity;
  const rows = sessions.filter((session, index) => {
    if (index < 3 || session.unseenCompletion) return true;
    const status = session.id ? activity[session.id] : undefined;
    if (status?.working || status?.waitingFor || (runningId && session.id === runningId)) return true;
    if (!session.lastActiveEndedAt) return false;
    const expires = session.lastActiveEndedAt + 10 * 60_000;
    if (expires <= now) return false;
    nextExpiry = Math.min(nextExpiry, expires);
    return true;
  });
  return { rows, nextExpiry };
}
