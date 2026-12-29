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
  running: boolean;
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

export interface Navigator {
  id: string;
  name: string;
  prompt: string;
  revision: number;
  conavigatorIds: string[];
  flowIds: string[];
  listeners: Listener[];
  memories: Note[];
  voyages: Voyage[];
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
  unreadVoyages: ReadonlySet<string>;
  waitingVoyages: ReadonlySet<string>;
  onselect: (navigatorId: string, section: string) => void;
  oncommand: (action: string, fields: Record<string, unknown>) => void;
  onvoyage: (navigatorId: string, sessionId?: string) => void;
  onopenflow: (id: string) => void;
  onback?: () => void;
  onMenu?: () => void;
  error?: string;
  busy?: boolean;
  canChooseSession: boolean;
}

export function voyageTitle(voyage: Voyage) {
  return voyage.title || voyage.sessionId;
}

export function listenerEvent(listener: Listener) {
  if (listener.kind === 'interval') return `Every ${listener.minutes} minute${listener.minutes === 1 ? '' : 's'}`;
  return listener.kind === 'webhook' ? 'Webhook' : 'Voyage ends';
}

export function dateLabel(at: number) {
  return new Date(at).toLocaleString(undefined, { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' });
}
