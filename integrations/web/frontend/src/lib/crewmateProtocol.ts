import type { Payload } from './daemon';
import type { Crewmate } from './crewmates/types';

// Translate only protocol fields. IDs, names, message text and saved flow definitions are opaque.
export function legacyCrewmateRequest(request: Payload): Payload {
  const command = request.type.startsWith('crewmate.');
  if (!command && !(request.type === 'message.send' && request.crewmateId)) return request;
  const { crewmateId, crewmateSession, cocrewmateIds, ...wire } = request;
  if (command) wire.type = 'navigator.' + request.type.slice('crewmate.'.length);
  if (crewmateId !== undefined) wire.navigatorId = crewmateId;
  if (crewmateSession !== undefined) wire.navigatorSession = crewmateSession;
  if (cocrewmateIds !== undefined) wire.conavigatorIds = cocrewmateIds;
  if (request.type === 'crewmate.listen' && wire.listener?.kind === 'dive')
    wire.listener = { ...wire.listener, kind: 'voyage' };
  return wire;
}

export function withCrewmateId(item: Payload): Payload {
  if (!('navigatorId' in item)) return item;
  const { navigatorId, ...rest } = item;
  return { ...rest, crewmateId: rest.crewmateId ?? navigatorId };
}

function profile({ conavigatorIds, ...item }: Payload): Payload {
  if (conavigatorIds) item.cocrewmateIds ??= conavigatorIds;
  if (item.listeners) item.listeners = item.listeners.map((listener: Payload) =>
    listener.kind === 'voyage' ? { ...listener, kind: 'dive' } : listener);
  return item;
}

const revisionLabels = new Map([
  ['Created navigator', 'Created crewmate'], ['Updated navigator', 'Updated crewmate'], ['Deleted navigator', 'Deleted crewmate'],
  ['Unlinked deleted conavigator', 'Unlinked deleted Co-Crewmate'],
  ['Removed listeners for deleted voyage', 'Removed listeners for deleted dive'],
]);

function sharedSource(source: string) {
  return source?.replace(/^Co-navigator: (?=.)/, 'Co-Crewmate: ');
}

function logEntry({ voyageId, ...entry }: Payload): Payload {
  if (voyageId) entry.diveId ??= voyageId;
  if (entry.action === 'Created voyage') entry.action = 'Created dive';
  if (entry.action === 'Updated voyage') entry.action = 'Updated dive';
  if (['Added memory', 'Updated memory', 'Deleted memory'].includes(entry.action)) {
    if (entry.text === 'Navigator memory') entry.text = 'Crewmate memory';
    if (entry.text === 'Voyage memory') entry.text = 'Dive memory';
  }
  if (entry.action === 'Requested stop' && entry.text === 'Voyage was not running') entry.text = 'Dive was not running';
  if (entry.diveId && !entry.sessionId && !entry.routingId && !entry.triggerId) {
    if (entry.source === 'Voyage') entry.source = 'Dive';
    // Older daemons recorded a reason instead of the dive's public status.
    if (['Awaiting validation', 'Waiting for input', 'Cancelled', 'Stopped', 'Interrupted', 'Failed'].includes(entry.action)) {
      entry.action = 'Paused';
      entry.text = '';
    }
  }
  if (entry.action === 'Received message' && entry.routingId && !entry.triggerId) entry.source = sharedSource(entry.source);
  return entry;
}

// Resolve after merging pages: a listener can have the same name as a shared-message source.
export function projectDiveOrigins(crew: Crewmate): Crewmate {
  const shares = new Map<string, string>();
  for (const entry of crew.logbook ?? []) {
    if (entry.action === 'Received message' && entry.routingId && !entry.triggerId && entry.source?.startsWith('Co-Crewmate: '))
      shares.set(entry.routingId, entry.source);
  }
  if (!shares.size) return crew;
  const origins = new Map<string, string>();
  const logbook = crew.logbook.map(entry => {
    if (entry.action !== 'Created dive' || !entry.diveId || !entry.routingId || entry.triggerId) return entry;
    const source = shares.get(entry.routingId);
    if (!source || sharedSource(entry.source) !== source) return entry;
    origins.set(entry.diveId, source);
    return { ...entry, source };
  });
  if (!origins.size) return crew;
  const dives = crew.dives.map(dive => {
    const source = origins.get(dive.sessionId);
    return source && sharedSource(dive.source) === source ? { ...dive, source } : dive;
  });
  return { ...crew, logbook, dives };
}

function conversation(item: Payload): Payload {
  if (!item.exchanges?.length) return item;
  return { ...item, exchanges: item.exchanges.map((exchange: Payload) => ({
    ...withCrewmateId(exchange), messages: exchange.messages.map(withCrewmateId),
  })) };
}

function revision(item: Payload): Payload {
  const result = profile(item);
  if (revisionLabels.has(result.summary)) result.summary = revisionLabels.get(result.summary);
  if (result.flows) result.flows = result.flows.map(withCrewmateId);
  return result;
}

function crewmate({ voyages, ...item }: Payload): Payload {
  const result = profile(item);
  if (voyages) result.dives ??= voyages;
  if (result.dives) result.dives = result.dives.map(conversation);
  if (result.sessions) result.sessions = result.sessions.map(conversation);
  if (result.logbook) result.logbook = result.logbook.map(logEntry);
  if (result.revisions) result.revisions = result.revisions.map(revision);
  return result;
}

export function crewmateReply(event: Payload): Payload {
  const { navigators, ...state } = event.state;
  state.crewmates = (state.crewmates ?? navigators).map(crewmate);
  if (state.flows) state.flows = state.flows.map(withCrewmateId);
  return { ...withCrewmateId(event), type: 'crewmate.state', state };
}
