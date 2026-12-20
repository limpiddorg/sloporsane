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
  graph?: boolean;
  stages: Agent[][];
  paused: boolean;
}

export interface FlowRun {
  id: string;
  flowId: string;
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

export function runNumberLabel(run: FlowRun) {
  return `#${run.runNumber ?? run.taskId}`;
}

export function isUnreadResult(run: FlowRun) {
  return run.unread && (run.status === 'success' || run.status === 'failure' || run.status === 'error');
}

export interface FlowTask { id: string; flowId: string; request: string; status: string }
export interface FlowQueue { flowId: string; agentId: string; sourceId: string; runIds: string[] }
export interface FlowState { flows: Flow[]; tasks: FlowTask[]; runs: FlowRun[]; queues: FlowQueue[] }
