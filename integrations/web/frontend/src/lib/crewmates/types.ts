import type { DaemonConnection } from '../daemon';

export interface Note { id: string; text: string }
export interface Listener {
  id: string;
  kind: 'interval' | 'dive' | 'webhook';
  name: string;
  minutes?: number;
  sourceSessionId?: string;
  targetSessionId?: string;
  text: string;
  addedBy: string;
}

export interface Exchange {
  crewmateId: string;
  peerName?: string;
  sessionId: string;
  messages: { crewmateId: string; text: string }[];
}

export interface Dive {
  sessionId: string;
  title: string;
  source: string;
  updatedAt: number;
  launchedAt?: number;
  running: boolean;
  waitingFor?: string;
  sessionIds?: string[];
  objective?: string;
  status?: string;
  validationId?: string;
  navigationSessionId?: string;
  navigationRunning?: boolean;
  navigationWaitingFor?: string;
  navigationTurns?: Dive['turns'];
  turns: { anchor: string; revision: number }[];
  memories: Note[];
  exchanges: Exchange[];
}

export interface Revision {
  revision: number;
  at: number;
  summary: string;
  prompt: string;
  name: string;
  cocrewmateIds: string[];
  listeners: Listener[];
  flows: { id: string; name: string; definition: unknown }[];
}

export interface LogbookEntry {
  id: string;
  at: number;
  source: string;
  action: string;
  text: string;
  sessionId?: string;
  diveId?: string;
  routingId?: string;
  triggerId?: string;
  parentId?: string;
}

export interface Crewmate {
  id: string;
  name: string;
  prompt: string;
  revision: number;
  cocrewmateIds: string[];
  disabledMcps?: string[];
  flowIds: string[];
  listeners: Listener[];
  memories: Note[];
  dives: Dive[];
  sessions: Dive[];
  logbook: LogbookEntry[];
  logbookEnd?: boolean;
  revisions: Revision[];
}

export interface CrewmateState {
  crewmates: Crewmate[];
  flows: { id: string; name: string; crewmateId?: string; humanValidationCount?: number }[];
}

export interface PanelProps {
  connection: DaemonConnection;
  state: CrewmateState;
  crewmateId: string;
  section: string;
  logbookContext?: string;
  unreadDives: ReadonlySet<string>;
  waitingDives: ReadonlySet<string>;
  onselect: (crewmateId: string, section: string) => void;
  onedit: (crewmate: Crewmate) => void;
  oncommand: (action: string, fields: Record<string, unknown>) => void;
  ondive: (crewmateId: string, sessionId?: string) => void;
  onsession: (crewmateId: string, sessionId?: string) => void;
  onopenflow: (id: string) => void;
  onback?: () => void;
  onMenu?: () => void;
  error?: string;
  busy?: boolean;
  canChooseSession: boolean;
}

export function diveRunning(dive: Dive, waiting: ReadonlySet<string>) {
  if (dive.status === 'completed') return dive.running && !waiting.has(dive.sessionId);
  return diveStatus(dive, waiting.has(dive.sessionId)) === 'Running';
}

export function diveTitle(dive: Dive) {
  return dive.title || dive.objective || dive.sessionId;
}

export function olderLogbookCursor(crew: Crewmate) {
  const entries = crew.logbook ?? [];
  return (crew.logbookEnd ?? entries.length < 50) ? undefined : entries.at(-1)?.id;
}

// Only direct dives already have a human opening in their journal. Other launches
// keep the turn anchor but display only the dispatch's own verified human parent.
export function diveOpening(crew: Crewmate, dive: Dive): { text?: string; before?: string } | undefined {
  const entries = crew.logbook ?? [];
  const launch = entries.find(entry => entry.diveId === dive.sessionId && entry.action === 'Created dive');
  // A listener can have the same name as a human or Session source.
  if (launch?.routingId || launch?.triggerId) return {};
  const before = olderLogbookCursor(crew);
  if (!launch && dive.source === 'You') {
    if (entries.some(entry => entry.diveId === dive.sessionId && entry.action === 'Received message' &&
        entry.source === 'You' && entry.at === dive.launchedAt && !entry.sessionId && !entry.routingId && !entry.triggerId)) return;
    return { before };
  }
  if (!launch) return dive.source === 'Session' ? { before } : {};
  if (!launch.sessionId || !launch.parentId) return {};
  const parent = entries.find(entry => entry.id === launch.parentId);
  if (!parent) return { before };
  if (parent.sessionId !== launch.sessionId || parent.action !== 'Received message' || parent.source !== 'You' ||
      parent.routingId || parent.triggerId || parent.diveId || !parent.text.trim()) return {};
  return { text: parent.text };
}

export function diveStatus(dive: Dive, waiting = false, running = false) {
  if (dive.status === 'completed') return 'Completed';
  // An execution can stay alive while waiting for input. Its dive is paused.
  if (waiting || dive.waitingFor || dive.navigationWaitingFor || dive.status === 'paused' ||
      dive.status === 'waiting' || dive.status === 'stopped') return 'Paused';
  return dive.status === 'running' || running || dive.running || dive.navigationRunning ? 'Running' : 'Paused';
}

export function sectionLabel(section: string) {
  return section === 'cocrewmates' ? 'Co-Crewmates' : section.charAt(0).toUpperCase() + section.slice(1);
}

export function timeLabel(at: number) {
  return new Date(at).toLocaleTimeString(undefined, { hour: '2-digit', minute: '2-digit' });
}

export function dayLabel(at: number) {
  const day = new Date(at);
  const today = new Date();
  if (day.toDateString() === today.toDateString()) return 'Today';
  today.setDate(today.getDate() - 1);
  if (day.toDateString() === today.toDateString()) return 'Yesterday';
  return day.toLocaleDateString(undefined, { month: 'short', day: 'numeric', year: 'numeric' });
}

export function updatedLabel(at: number) {
  const day = dayLabel(at);
  return day === 'Today' ? timeLabel(at) : day;
}

export function listenerEvent(listener: Listener) {
  if (listener.kind === 'interval') return `Every ${listener.minutes} minute${listener.minutes === 1 ? '' : 's'}`;
  return listener.kind === 'webhook' ? 'Webhook' : 'Dive ends';
}

export function dateLabel(at: number) {
  return new Date(at).toLocaleString(undefined, { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' });
}
