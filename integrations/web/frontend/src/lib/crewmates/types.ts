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
