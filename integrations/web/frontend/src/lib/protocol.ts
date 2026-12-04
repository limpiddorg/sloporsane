// Native preview v1. Positions are one-based; saved hunk IDs remain zero-based.
// These envelopes carry navigation only. Draft text and attachment bytes are not requests.
export type Json = null | boolean | number | string | Json[] | { [key: string]: Json };
export type HistoryRecord = { [key: string]: Json | ActivitySummary | undefined };
export type Mode = 'sane' | 'slop';
export type Panel = 'step' | 'plan' | 'conclusion';
export type UnavailableAction = 'send' | 'approve' | 'validate' | 'cancel' | 'continue' | 'accept' | 'decline' | 'close' | 'settings' | 'implement';

export type Action =
  | { action: 'navigate'; data: { fragment: string } }
  | { action: 'select_session'; data: { session: string } }
  | { action: 'new_session'; data: Record<string, never> }
  | { action: 'select_tab'; data: { tab: 'discussion' | 'implement' } }
  | { action: 'select_version'; data: { version: number } }
  | { action: 'select_item'; data: { step: number; substep?: number } }
  | { action: 'toggle_step'; data: { step: number } }
  | { action: 'select_panel'; data: { panel: Panel } }
  | { action: 'select_diff'; data: { diff: number } }
  | { action: 'set_review'; data: { open: boolean } }
  | { action: 'set_explanations'; data: { visible: boolean } }
  | { action: 'unavailable'; data: { action: UnavailableAction } };

export type ClientEnvelope =
  | ({ v: 1; id: number; type: 'action' } & Action)
  | { v: 1; id: number; type: 'detail'; detail: string }
  | { v: 1; id: number; type: 'syntax'; syntax: string }
  | { v: 1; id: number; type: 'directory'; snapshot: string; path: string; show_all: boolean };

export interface SessionSummary {
  id: string; title: string; mode: Mode; status: 'Idle' | 'Running' | 'Needs attention';
  has_implementation: boolean;
}
export interface ActivitySummary {
  id: string; count: number; kinds: string[];
  tools: { id: string; name: string; label: string; refused: boolean }[];
}
export interface ObjectivePlanView {
  id: string; title: string; html: string; stack: string; branch: string;
}
export interface ConversationRecord {
  id: string; role: string; kind: 'message' | 'activity' | 'compaction'; html: string;
  footer: string; objective: ObjectivePlanView | null; detail?: ActivitySummary;
}
export type ActivityDetail =
  | { kind: 'reasoning' | 'compaction'; id: string; html: string }
  | { kind: 'tool'; id: string; name: string; label: string; arguments: string; output: string;
      status: 'Running' | 'Complete' | 'Error' | 'Refused'; refused: boolean; confidence: string };
export interface PartView {
  complete: boolean; reviewed: boolean; finalized: boolean; unnecessary: boolean;
  started: boolean; explanation: string; explanation_html: string; performance: string; activity: ActivitySummary;
}
export interface StepView {
  identity: string; title: string; objective: string; validation_plan: string[];
  overview_html: string; correction_html: string;
  expandable: boolean; whole: PartView; substeps: (PartView & { title: string })[];
  validation: PartView; progress: { done: number; total: number; validating: boolean }; active: boolean;
}
export interface Zone {
  path: string; hunk: number; label: string; center: number; end: number | null; explanation: string;
}
export interface DiffView extends Zone {
  syntax: string;
  rows: { number: number | null; text: string; kind: 'added' | 'removed' | 'context' }[];
}
export interface ChangesView {
  snapshot: string | null; initial_directories: string[]; ancestors: string[];
  files: { path: string; added: boolean; removed: boolean;
    target: { step: number; substep: number; diff: number } | null }[];
}
export interface DirectoryView {
  snapshot: string; path: string; entries: { name: string; directory: boolean }[]; hidden: number;
}
export interface ImplementationView {
  version: number; version_count: number; archive: boolean; status: string; pace: string; error: string;
  plan: string; conclusion: string; plan_html: string; conclusion_html: string; steps: StepView[];
  content_kind: 'step' | 'human' | 'diff' | 'plan' | 'conclusion';
  menu: MenuRow[];
  zones: Zone[]; diff: DiffView | null; changes: ChangesView;
  review: { messages: ConversationRecord[]; proposal: string; proposal_html: string };
}
export interface MenuRow {
  step: number; substep: number | null; disabled: boolean; kind: 'step' | 'substep' | 'human';
  title: string; status: 'unnecessary' | 'validated' | 'active' | 'ready' | 'pending'; summary: string; expandable: boolean;
}
export type SyntaxLines = { role: 'text' | 'comment' | 'keyword' | 'function' | 'decorator' | 'builtin' | 'string' | 'number'; text: string }[][];
export interface PreviewState {
  synthetic: true;
  sessions: SessionSummary[];
  session: Omit<SessionSummary, 'has_implementation'>;
  view: { fragment: string; tab: 'discussion' | 'implement'; panel: Panel; discussion_readonly: boolean;
    selection: { step: number; substep: number | null } | null; expanded: number[]; diff: number;
    review_open: boolean; explanations_visible: boolean };
  draft: { key: string; label: string; seed: string } | null;
  messages: ConversationRecord[];
  objective_plans: HistoryRecord[];
  objective_plan_turns: { message_id: string; objective_id: string; updated: boolean }[];
  implementation_branches: { id: string; objective_id: string }[];
  planning: { html: string } | null;
  implementation: ImplementationView | null;
  capabilities: { review: boolean; conclusion: boolean; previous_version: boolean; next_version: boolean;
    previous_diff: boolean; next_diff: boolean };
  actions: Record<UnavailableAction, { visible: boolean; enabled: false; reason: string }>;
}
export type ServerEnvelope = { v: 1; revision: number } & (
  | { type: 'state'; id: number | null; state: PreviewState; feedback: string }
  | { type: 'detail'; id: number; detail: string; records: ActivityDetail[] }
  | { type: 'directory'; id: number; directory: DirectoryView }
  | { type: 'syntax'; id: number; syntax: string; lines: SyntaxLines }
  | { type: 'error'; id: number | null; error: string }
);
