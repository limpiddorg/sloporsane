export interface Note { id: string; text: string }
export interface Listener {
  id: string;
  kind: 'interval' | 'voyage' | 'webhook';
  name: string;
  minutes?: number;
  sourceSessionId?: string;
  targetSessionId?: string;
  text: string;
  addedBy: string;
}

export interface Exchange {
  navigatorId: string;
  sessionId: string;
  messages: { navigatorId: string; text: string }[];
}

export interface Voyage {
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
  pauseReason?: 'validation' | 'interrupted';
  navigationSessionId?: string;
  navigationRunning?: boolean;
  navigationWaitingFor?: string;
  navigationTurns?: Voyage['turns'];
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
  conavigatorIds: string[];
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
  voyageId?: string;
  routingId?: string;
  triggerId?: string;
  parentId?: string;
}

export interface Navigator {
  id: string;
  deleted?: boolean;
  name: string;
  prompt: string;
  revision: number;
  conavigatorIds: string[];
  flowIds: string[];
  listeners: Listener[];
  memories: Note[];
  voyages: Voyage[];
  sessions: Voyage[];
  logbook: LogbookEntry[];
  logbookEnd?: boolean;
  revisions: Revision[];
}

export interface NavigatorState {
  navigators: Navigator[];
  flows: { id: string; name: string; navigatorId?: string; humanValidationCount?: number }[];
}

export interface PanelProps {
  state: NavigatorState;
  navigatorId: string;
  section: string;
  logbookContext?: string;
  unreadVoyages: ReadonlySet<string>;
  waitingVoyages: ReadonlySet<string>;
  onselect: (navigatorId: string, section: string) => void;
  onedit: (navigator: Navigator) => void;
  oncommand: (action: string, fields: Record<string, unknown>) => void;
  onvoyage: (navigatorId: string, sessionId?: string) => void;
  onsession: (navigatorId: string, sessionId?: string) => void;
  onopenflow: (id: string) => void;
  onback?: () => void;
  onMenu?: () => void;
  error?: string;
  busy?: boolean;
  canChooseSession: boolean;
}

export function voyageRunning(voyage: Voyage, waiting: ReadonlySet<string>) {
  return voyageStatus(voyage, waiting.has(voyage.sessionId)) === 'Running';
}

export function voyageTitle(voyage: Voyage) {
  return voyage.title || voyage.objective || voyage.sessionId;
}

export function voyageStatus(voyage: Voyage, waiting = false, running = false) {
  if (voyage.status === 'completed') return 'Completed';
  // An execution can stay alive while waiting for input. Its voyage is paused.
  if (waiting || voyage.waitingFor || voyage.navigationWaitingFor || voyage.status === 'paused' ||
      voyage.status === 'waiting' || voyage.status === 'stopped') return 'Paused';
  return voyage.status === 'running' || running || voyage.running || voyage.navigationRunning ? 'Running' : 'Paused';
}

export function sectionLabel(section: string) {
  return section === 'conavigators' ? 'Co-Navigators' : section.charAt(0).toUpperCase() + section.slice(1);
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
  return listener.kind === 'webhook' ? 'Webhook' : 'Voyage ends';
}

export function dateLabel(at: number) {
  return new Date(at).toLocaleString(undefined, { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' });
}
