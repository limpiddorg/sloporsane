import type { MemoryMode, Mode } from '../protocol';

export interface Rule {
  agentId: string;
  event: 'input' | 'success' | 'failure' | 'finished' | 'contains' | 'condition';
  conditionId?: string;
  count: number;
  match: string;
  required: boolean;
}

export interface TriggerLeaf {
  agentId: string;
  event: 'success' | 'failure' | 'finished' | 'condition';
  conditionId?: string;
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

export interface SwitchCondition {
  id: string;
  name: string;
  criterion: string;
}

export interface Agent {
  id: string;
  input?: boolean;
  humanValidation?: boolean;
  humanValidationEnabled?: boolean;
  crewmateCheck?: boolean;
  switchNode?: boolean;
  conditions?: SwitchCondition[];
  notifyArrival?: boolean;
  name: string;
  mode: Mode;
  memoryMode?: MemoryMode;
  selection?: { provider: string; model: string; contextLimit?: number; reasoning?: string };
  icon: string;
  color: string;
  instructions: string;
  criterion: string;
  onSuccess: string;
  onFailure: string;
  notify: boolean;
  notifyRunning?: boolean;
  notifySuccess: boolean;
  notifyFailure: boolean;
  inboxRunning?: boolean;
  inboxSuccess?: boolean;
  inboxFailure?: boolean;
  scope?: 'task' | 'flow'; // Wire compatibility only. Saves always use 'flow'.
  policy: 'all' | 'any' | 'minimum';
  minimum: number;
  rules: Rule[];
  trigger?: TriggerGroup;
}

export function isAgent(node: Agent) {
  return !node.input && !node.humanValidation && !node.crewmateCheck && !node.switchNode;
}

export function nodeMemoryMode(agent: Agent, fallback?: MemoryMode) {
  if (!fallback || !isAgent(agent)) return undefined;
  return agent.memoryMode ?? fallback;
}

export interface Flow {
  id: string;
  name: string;
  crewmateId?: string;
  version?: number;
  canDelete?: boolean;
  graph?: boolean;
  switchSupport?: boolean;
  crewmateCheckSupport?: boolean;
  memorySupport?: boolean;
  stages: Agent[][];
}

// Discussion flows are turn-local summaries, not editable flows or catalog jobs.
export interface DiscussionNode {
  id: string;
  name: string;
  dependsOn: string[];
  status: 'waiting' | 'running' | 'blocked' | 'success' | 'error' | 'cancelled';
  preview: string;
  job?: { id: string; parentId?: string; name: string; running: boolean; duration_ms: number; messages: number; revision: number };
}

export interface DiscussionFlow {
  id: string;
  name: string;
  after?: string;
  parentId?: string;
  afterOffset?: number;
  running: boolean;
  duration_ms: number;
  status: 'running' | 'paused' | 'success' | 'error' | 'cancelled';
  completed: number;
  nodes: DiscussionNode[];
}

export function statusLabel(status: DiscussionNode['status'] | DiscussionFlow['status'] | FlowRun['status']) {
  return status.charAt(0).toUpperCase() + status.slice(1);
}

export interface FlowContextOutput {
  agentName: string;
  output: string;
  status: 'success' | 'failure';
  humanValidation?: boolean;
  switchNode?: boolean;
  sourceWorkspace?: string;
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
  humanValidationEnabled?: boolean;
  crewmateCheck?: boolean;
  checkState?: 'review' | 'validation' | 'refused' | 'accepted' | 'correction' | 'continued' | 'stopped';
  diveId?: string;
  switchNode?: boolean;
  results?: { id: string; name: string; satisfied: boolean; reason: string }[];
  canReevaluate?: boolean;
  switchActivation?: string;
  switchMessage?: string;
  switchHistory?: (Pick<FlowRun, 'id' | 'status' | 'output' | 'results'> & { message?: string })[];
  sourceName?: string;
  previousContext?: string[];
  validationContext?: {
    task: string;
    outputs: FlowContextOutput[];
  };
  awaitingDecision?: boolean;
  decisionText?: string;
  sessionId: string;
  anchor: string;
  parents: string[];
  conditionSources?: { runId: string; conditionId: string; name: string }[];
  status: 'queued' | 'waiting' | 'running' | 'success' | 'failure' | 'error' | 'cancelled';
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

export function conditionSuffix(sources: FlowRun['conditionSources'], parentId: string) {
  const names = sources?.filter(source => source.runId === parentId).map(source => source.name);
  return names?.length ? ` / ${names.join(', ')}` : '';
}

export function runDestination(run: FlowRun) {
  return run.crewmateCheck ? run.diveId : run.sessionId;
}

export function pausedCheck(run: Pick<FlowRun, 'status' | 'crewmateCheck'>) {
  return run.crewmateCheck && run.status === 'waiting';
}

export function checkDetail(run: FlowRun) {
  if (!pausedCheck(run)) return '';
  switch (run.checkState) {
    case 'review': return 'Under review';
    case 'validation': return 'Waiting for your approval';
    case 'refused': return 'Refused';
    case 'accepted': return 'Accepted';
    case 'correction': return 'Correction in progress';
    default: return '';
  }
}

export function runStatusTone(run: Pick<FlowRun, 'status' | 'crewmateCheck' | 'switchNode' | 'awaitingDecision'>) {
  if (pausedCheck(run)) return 'paused';
  if (run.awaitingDecision) return 'waiting';
  return run.switchNode && run.status === 'success' ? 'evaluated' : run.status;
}

export function runStatusLabel(run: Pick<FlowRun, 'status' | 'crewmateCheck' | 'checkState' | 'switchNode' | 'humanValidation' | 'humanValidationEnabled' | 'awaitingDecision'>) {
  if (pausedCheck(run)) return 'Task paused';
  if (run.crewmateCheck && run.checkState === 'correction') return 'Correction requested';
  if (run.crewmateCheck && run.checkState === 'continued') return 'Continued';
  if (run.crewmateCheck && run.checkState === 'stopped') return 'Stopped';
  if (run.switchNode && run.status === 'success') return 'Evaluated';
  if (run.humanValidation) {
    if (run.awaitingDecision) return 'Awaiting decision';
    if (run.status === 'success') return run.humanValidationEnabled === false ? 'Automatic success' : 'Approved';
    if (run.status === 'failure') return 'Rejected';
  }
  return statusLabel(run.status);
}

export function jobTabs(agent: Agent, runs: FlowRun[]) {
  function tab(id: string, name: string, jobs: FlowRun[], verdict?: 'success' | 'failure') {
    return { id, label: `${name} ${jobs.length}`, runs: jobs, verdict };
  }
  const { humanValidation } = agent;
  const current = humanValidation
    ? tab('current', 'Awaiting decision', runs.filter(run => run.awaitingDecision))
    : tab('current', 'Running', runs.filter(run => run.status === 'running'));
  const tabs = [current];
  if (agent.switchNode) {
    for (const { id, name } of agent.conditions ?? []) {
      const matches = runs.filter(run => run.status === 'success' && run.results?.some(result => result.id === id && result.satisfied));
      tabs.push(tab(`condition-${id}`, name, matches));
    }
  } else {
    for (const status of ['success', 'failure'] as const) {
      const verdicts = runs.filter(run => run.status === status && !run.awaitingDecision);
      tabs.push(tab(status, runStatusLabel({ status, humanValidation }), verdicts, status));
    }
  }
  tabs.push(tab('all', 'All', runs));
  return tabs;
}

// A chat keeps the decision open, but only a waiting validator needs human attention.
export function needsDecision(run: FlowRun) {
  return run.humanValidation === true && run.awaitingDecision === true && run.status === 'waiting';
}

export function isUnreadResult(run: FlowRun) {
  return run.unread && (run.humanValidation === true || run.status === 'running' ||
    run.status === 'success' || run.status === 'failure' || run.status === 'error');
}

export interface FlowTask {
  id: string;
  flowId: string;
  inputId?: string;
  inputName?: string;
  taskNumber?: number;
  request: string;
  status: string;
}

export interface FlowQueue { flowId: string; agentId: string; sourceId: string; runIds: string[] }

export interface TriggerProgressLeaf extends TriggerLeaf {
  humanValidation?: boolean;
  crewmateCheck?: boolean;
  conditionName?: string;
  skipped?: boolean;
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
  skipped?: boolean;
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

export interface FlowRetention {
  amount: number;
  unit: 'days' | 'months';
  automatic: boolean;
}

export interface FlowState {
  flows: Flow[]; tasks: FlowTask[]; runs: FlowRun[]; queues: FlowQueue[]; batches?: FlowBatch[];
  defaultMemoryMode?: MemoryMode;
  contextOutputs?: Record<string, FlowContextOutput>;
  retention?: FlowRetention;
  retentionError?: string;
  receivedAt?: number;
}
