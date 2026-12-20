import type { Mode } from '../protocol';

export interface Rule {
  agentId: string;
  event: 'input' | 'success' | 'failure' | 'finished' | 'contains';
  count: number;
  match: string;
  required: boolean;
}

export interface Agent {
  id: string;
  input?: boolean;
  name: string;
  mode: Mode;
  icon: string;
  color: string;
  instructions: string;
  criterion: string;
  onSuccess: string;
  onFailure: string;
  notify: boolean;
  notifySuccess: boolean;
  notifyFailure: boolean;
  scope: 'task' | 'flow';
  policy: 'all' | 'any' | 'minimum';
  minimum: number;
  rules: Rule[];
}

export interface Flow {
  id: string;
  name: string;
  version?: number;
  graph?: boolean;
  stages: Agent[][];
  paused: boolean;
}

export interface FlowRun {
  id: string;
  flowId: string;
  flowVersion?: number;
  taskId: string;
  runNumber?: number;
  agentId: string;
  agentName: string;
  sessionId: string;
  anchor: string;
  parents: string[];
  status: 'queued' | 'running' | 'success' | 'failure' | 'error';
  output: string;
  unread: boolean;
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

export function isUnreadResult(run: FlowRun) {
  return run.unread && (run.status === 'success' || run.status === 'failure' || run.status === 'error');
}

export interface FlowTask { id: string; flowId: string; request: string; status: string }
export interface FlowQueue { flowId: string; agentId: string; sourceId: string; runIds: string[] }
export interface FlowState { flows: Flow[]; tasks: FlowTask[]; runs: FlowRun[]; queues: FlowQueue[] }
