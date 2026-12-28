import type { SessionActivity } from './daemon';

export interface SearchableSession {
  id?: string;
  title?: string;
  workspace?: string;
  updatedAt?: number;
  lastUserMessageAt?: number;
  unseenCompletion?: boolean;
  lastActiveEndedAt?: number;
  lastOpenedAt?: number;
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

export function orderSessions<T extends SearchableSession>(sessions: T[], pins: ReadonlySet<string>) {
  const all: T[] = [], pinned: T[] = [], conversations: T[] = [];
  const seen = new Set<string>();
  for (const session of sessions) {
    if (session.id && seen.has(session.id)) continue;
    if (session.id) seen.add(session.id);
    all.push(session);
  }
  all.sort((a, b) => lastSent(b) - lastSent(a));
  for (const session of all) {
    const group = pins.has(session.id ?? '') ? pinned : conversations;
    group.push(session);
  }
  return { all, pinned, conversations };
}

export function searchSessions<T extends SearchableSession>(sessions: T[], query: string) {
  const terms = normalize(query).trim().split(/\s+/).filter(Boolean);
  if (!terms.length) return sessions;
  return sessions.filter(session => {
    const title = normalize(session.title ?? '');
    const workspace = normalize(session.workspace ?? '');
    return terms.every(term => includesSubsequence(title, term) || includesSubsequence(workspace, term));
  });
}

// Only successful openings and activity transitions dated by the daemon extend visibility.
export function compactSessions<T extends SearchableSession>(
  sessions: T[], activity: Record<string, SessionActivity>, runningId: string | undefined, now: number,
  currentId?: string | null,
) {
  let nextExpiry = Infinity;
  const rows = sessions.filter((session, index) => {
    if (index < 3 || session.unseenCompletion || (currentId && session.id === currentId)) return true;
    const status = session.id ? activity[session.id] : undefined;
    if (status?.working || status?.waitingFor || (runningId && session.id === runningId)) return true;
    const recent = Math.max(session.lastActiveEndedAt ?? 0, session.lastOpenedAt ?? 0);
    if (!recent) return false;
    const expires = recent + 10 * 60_000;
    if (expires <= now) return false;
    nextExpiry = Math.min(nextExpiry, expires);
    return true;
  });
  return { rows, nextExpiry };
}
