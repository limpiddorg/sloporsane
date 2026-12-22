import type { Mode } from '../protocol';

export interface Rule {
  agentId: string;
  event: 'input' | 'success' | 'failure' | 'finished' | 'contains';
  count: number;
  match: string;
  required: boolean;
}

export interface TriggerLeaf {
  agentId: string;
  event: 'success' | 'failure' | 'finished';
  count: number;
}

export interface TriggerTimer {
  timerId: string;
  durationSeconds: number;
}

export type TriggerCondition = TriggerLeaf | TriggerTimer;

export interface TriggerGroup {
  op: 'and' | 'or';
  children: (TriggerGroup | TriggerCondition)[];
}

export interface Agent {
  id: string;
  input?: boolean;
  humanValidation?: boolean;
  notifyArrival?: boolean;
  name: string;
  mode: Mode;
  selection?: { provider: string; model: string; contextLimit?: number; reasoning?: string };
  icon: string;
  color: string;
  instructions: string;
  criterion: string;
  onSuccess: string;
  onFailure: string;
  notify: boolean;
  notifySuccess: boolean;
  notifyFailure: boolean;
  scope?: 'task' | 'flow'; // Wire compatibility only. Saves always use 'flow'.
  policy: 'all' | 'any' | 'minimum';
  minimum: number;
  rules: Rule[];
  trigger?: TriggerGroup;
}

export interface Flow {
  id: string;
  name: string;
  version?: number;
  graph?: boolean;
  stages: Agent[][];
}

// Discussion flows are turn-local summaries, not editable flows or catalog jobs.
export interface DiscussionNode {
  id: string;
  name: string;
  dependsOn: string[];
  status: 'waiting' | 'running' | 'blocked' | 'success' | 'error' | 'cancelled';
  preview: string;
  job?: { id: string; name: string; running: boolean; duration_ms: number; messages: number; revision: number };
}

export interface DiscussionFlow {
  id: string;
  name: string;
  after: string;
  running: boolean;
  duration_ms: number;
  status: 'running' | 'paused' | 'success' | 'error' | 'cancelled';
  completed: number;
  nodes: DiscussionNode[];
}

export function statusLabel(status: DiscussionNode['status'] | DiscussionFlow['status'] | FlowRun['status']) {
  return status.charAt(0).toUpperCase() + status.slice(1);
}

export interface FlowRun {
  id: string;
  flowId: string;
  flowVersion?: number;
  taskId: string;
  runNumber?: number;
  agentId: string;
  agentName: string;
  humanValidation?: boolean;
  sourceName?: string;
  awaitingDecision?: boolean;
  sessionId: string;
  anchor: string;
  parents: string[];
  status: 'queued' | 'waiting' | 'running' | 'success' | 'failure' | 'error';
  output: string;
  unread: boolean;
  manual?: boolean;
  canResume?: boolean;
  canDelete?: boolean;
}

export function flowVersionLabel(version = 0) {
  return Number.isSafeInteger(version) && version > 0 ? `v${version}` : '';
}

export function runNumberLabel(run: FlowRun) {
  const number = `#${run.runNumber ?? run.taskId}`;
  const version = flowVersionLabel(run.flowVersion);
  return version ? `${number} · Flow ${version}` : number;
}

export function runStatusLabel(run: FlowRun) {
  if (run.humanValidation) {
    if (run.awaitingDecision) return 'Awaiting decision';
    if (run.status === 'success') return 'Approved';
    if (run.status === 'failure') return 'Rejected';
  }
  return statusLabel(run.status);
}

export function isUnreadResult(run: FlowRun) {
  return run.unread && (run.humanValidation === true || run.status === 'success' || run.status === 'failure' || run.status === 'error');
}

export interface FlowTask { id: string; flowId: string; request: string; status: string }
export interface FlowQueue { flowId: string; agentId: string; sourceId: string; runIds: string[] }

export interface TriggerProgressLeaf extends TriggerLeaf {
  humanValidation?: boolean;
  name: string;
  icon: string;
  color: string;
  received: number;
  satisfied: boolean;
}

export interface TriggerTimerProgress extends TriggerTimer {
  deadlineMs: number;
  serverNowMs: number;
  satisfied: boolean;
}

export interface TriggerProgressGroup {
  op: TriggerGroup['op'];
  children: (TriggerProgressGroup | TriggerProgressLeaf | TriggerTimerProgress)[];
  satisfied: boolean;
}

export interface FlowBatch {
  flowId: string;
  agentId: string;
  agentName: string;
  version: number;
  provider: string;
  taskId: string;
  runIds: string[];
  trigger: TriggerProgressGroup;
  hint: string;
  canTrigger: boolean;
}

export interface FlowState {
  flows: Flow[]; tasks: FlowTask[]; runs: FlowRun[]; queues: FlowQueue[]; batches?: FlowBatch[];
  receivedAt?: number;
}
