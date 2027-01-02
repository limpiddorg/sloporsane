<script lang="ts">
  import { onMount, untrack, tick } from 'svelte';
  import { MediaQuery, SvelteMap } from 'svelte/reactivity';
  import Button from './lib/Button.svelte';
  import WorkspaceWaves from './lib/WorkspaceWaves.svelte';
  import DesktopViewer from './lib/DesktopViewer.svelte';
  import Spyglass from './lib/Spyglass.svelte';
  import { watchDesktop } from './lib/desktop.svelte';
  import ModelPicker from './lib/ModelPicker.svelte';
  import ModelLabel from './lib/ModelLabel.svelte';
  import WorktreeDialog from './lib/WorktreeDialog.svelte';
  import FolderDialog from './lib/FolderDialog.svelte';
  import buoy from './assets/logo-white.png';
  import openai from './assets/openai.svg?url';
  import WalkthroughDialog from './lib/WalkthroughDialog.svelte';
  import PermissionsDialog from './lib/PermissionsDialog.svelte';
  import McpsDialog from './lib/McpsDialog.svelte';
  import ProvidersDialog from './lib/ProvidersDialog.svelte';
  import ModelsDialog from './lib/ModelsDialog.svelte';
  import ResumeDialog from './lib/ResumeDialog.svelte';
  import ConnectionDialog from './lib/ConnectionDialog.svelte';
  import SessionsDialog from './lib/SessionsDialog.svelte';
  import { compactSessions, orderSessions } from './lib/session-search';
  import { legacyTags, forgetLegacyTags, splitTags } from './lib/session-tags';
  import BtwDialog from './lib/BtwDialog.svelte';
  import BashPrompt from './lib/BashPrompt.svelte';
  import PermissionCard from './lib/PermissionCard.svelte';
  import AttachmentDialog from './lib/AttachmentDialog.svelte';
  import AnnotationEditor from './lib/AnnotationEditor.svelte';
  import type { Annotation } from './lib/annotation';
  import FileViewer from './lib/FileViewer.svelte';
  import type { TurnPreview } from './lib/turnFiles';
  import RetryStatus from './lib/RetryStatus.svelte';
  import StatusBox from './lib/StatusBox.svelte';
  import { waitStatuses } from './lib/activity';
  import UpdateStatus from './lib/UpdateStatus.svelte';
  import { HostUpdates, RESUME_KEY, sidebarVersion, updating, type UpdateState } from './lib/updates';
  import { RecapIdle } from './lib/recap-idle';
  import ModePicker from './lib/ModePicker.svelte';
  import Icon from './lib/ui/Icon.svelte';
  import Tooltip from './lib/ui/Tooltip.svelte';
  import IconMenu from './lib/ui/IconMenu.svelte';
  import Toast from './lib/ui/Toast.svelte';
  import AgentStatus from './lib/ui/AgentStatus.svelte';
  import LoadingBuoy from './lib/ui/LoadingBuoy.svelte';
  import FlowPanel from './lib/flows/FlowPanel.svelte';
  import CrewmatePanel from './lib/crewmates/CrewmatePanel.svelte';
  import ExchangeView from './lib/crewmates/ExchangeView.svelte';
  import CrewmateSections from './lib/crewmates/CrewmateSections.svelte';
  import CrewmatePicker from './lib/crewmates/CrewmatePicker.svelte';
  import CrewmateRowDialog from './lib/crewmates/CrewmateRowDialog.svelte';
  import DiveStatus from './lib/crewmates/DiveStatus.svelte';
  import { diveOpening, diveRunning, diveStatus, diveTitle, type Crewmate, type Dive } from './lib/crewmates/types';
  import RetentionDialog from './lib/flows/RetentionDialog.svelte';
  import FlowSharingDialog from './lib/flows/FlowSharingDialog.svelte';
  import FeatureDialog from './lib/FeatureDialog.svelte';
  import Notice from './lib/Notice.svelte';
  import RunHeader from './lib/flows/RunHeader.svelte';
  import AgentIcon from './lib/flows/AgentIcon.svelte';
  import FlowSignals from './lib/flows/FlowSignals.svelte';
  import ValidationBar from './lib/flows/ValidationBar.svelte';
  import FlowContext from './lib/flows/FlowContext.svelte';
  import { isUnreadResult, needsDecision, pausedCheck, runDestination, type Flow, type FlowContextOutput, type FlowRun } from './lib/flows/types';
  import Sidebar from './lib/ui/Sidebar.svelte';
  import ConfirmDialog from './lib/ui/ConfirmDialog.svelte';
  import Disclosure from './lib/ui/Disclosure.svelte';
  import TabBar from './lib/ui/TabBar.svelte';
  import PacePicker from './lib/ui/PacePicker.svelte';
  import ImplementationSettings, { implementationDefaults } from './lib/ImplementationSettings.svelte';
  import Choice from './lib/ui/Choice.svelte';
  import SubsessionSettings from './lib/SubsessionSettings.svelte';
  import MemoryMode from './lib/MemoryMode.svelte';
  import MemorySettings from './lib/MemorySettings.svelte';
  import { confirmAction } from './lib/ui/confirmation.svelte';
  import { modal } from './lib/ui/overlays';
  import { appear, loop, resize } from './lib/ui/motion';
  import { exitCompactRow, expireRow, sail, signalMotion, swapSignal } from './lib/ui/sessionMotion';
  import wordmark from './assets/logomark-white.png';
  import ReadingPane from './lib/ReadingPane.svelte';
  import SafeContent from './lib/SafeContent.svelte';
  import LiveConversation from './lib/LiveConversation.svelte';
  import SubsessionReader from './lib/SubsessionReader.svelte';
  import { subsessionItem } from './lib/subsessionDrawers';
  import LiveImplementation from './lib/LiveImplementation.svelte';
  import KeyboardHelp from './lib/KeyboardHelp.svelte';
  import CommandSuggestions from './lib/CommandSuggestions.svelte';
  import CommandDraft from './lib/CommandDraft.svelte';
  import { parseCommand } from './lib/commands';
  import { contextUsage } from './lib/context-usage';
  import { workspaceLabel } from './lib/workspace-label';
  import { editable, moveChoice, overlayOwnsKeys, pageScroll, type KeyHint } from './lib/keyboard';
  import { DaemonConnection, emptyState, isTurnRequest } from './lib/daemon';
  import type { LiveState, Payload, RecordMessage, WorktreeCleanup } from './lib/daemon';
  import { renderMarkdown, textContent } from './lib/markdown';
  import { ACCEPT_DOCUMENTS, annotatedDraft, imageUrl, messageWithAttachments, readAttachments, restoredDraft } from './lib/attachments';
  import type { AnnotationSource, Attachment, ImageAttachment } from './lib/attachments';
  import './live.css';

  let live = $state.raw(emptyState());
  let { createConnection = (changed: (state: LiveState) => void) => new DaemonConnection(changed), initialInspection }: {
    createConnection?: (changed: (state: LiveState) => void) => DaemonConnection;
    initialInspection?: { substep: number; diff: number; review?: boolean };
  } = $props();
  type PendingDraft = { text: string; attachments: Attachment[]; literal: boolean; queueId?: string };
  type ComposerDraft = PendingDraft & { queued: PendingDraft | null };
  type Retraction = { draft: PendingDraft; requestId: string; sessionId: string; messageId: string; deadline: number };
  let retraction = $state.raw<Retraction>();
  let undoSeconds = $state(0);
  $effect(() => {
    if (!retraction) return;
    const { deadline } = retraction;
    let timer: ReturnType<typeof setTimeout>;
    function countdown() {
      const remaining = deadline - performance.now();
      if (remaining <= 0) { retraction = undefined; return; }
      undoSeconds = Math.ceil(remaining / 1000);
      timer = setTimeout(countdown, Math.ceil(remaining) % 1000 || 1000);
    }
    countdown();
    return () => clearTimeout(timer);
  });
  const emptyDraft = (): ComposerDraft => ({ text: '', attachments: [], literal: false, queued: null });
  let composer = $state<ComposerDraft>(emptyDraft());
  let composerSession = '';
  const composerDrafts = new Map<string, ComposerDraft>();
  const questionRecommendationId = $props.id();
  // Source-only previews supply a transport without importing fixtures into the app.
  const connection = untrack(() => createConnection(receiveState));
  let update = $state<UpdateState>({ enabled: false, phase: 'idle' });
  let version = $derived(sidebarVersion(update, __SOS_VERSION__));
  const updates = new HostUpdates((type, offerId) => connection.hostUpdate(type, offerId), state => update = state);
  let identity = '';
  let savedSession = '';
  let reloadConfirmed = false;
  let reconnectOnShow = false;
  const managedView = document.querySelector<HTMLMetaElement>('meta[name="sos-managed"]')?.content;
  let portalStatus = $derived(live.connected ? 'Connected to portal' :
    live.connecting || live.reconnecting ? 'Connecting to portal…' : 'Portal disconnected');
  let switchingDaemon = false;
  let remoteDaemon = $state(false);
  let selectingDaemon = $state(false);
  let daemonMode = $state('local');
  let daemonUrl = $state(''), daemonToken = $state(''), daemonNotice = $state('');
  let daemonConnecting = $state(false);
  let error = $state('');
  let busy = $state(false);
  let sending = $state(false);
  let loadingHistory = $state(false);
  let sendWait = $state(0);
  let pulse = $state(0);
  function blockSend() {
    if (performance.now() >= live.sendDeadline) return false;
    pulse++;
    return true;
  }
  $effect(() => {
    const deadline = live.sendDeadline;
    const refresh = () => { sendWait = Math.max(0, Math.ceil((deadline - performance.now()) / 1000)); };
    refresh();
    if (!deadline || deadline <= performance.now()) return;
    const timer = setInterval(() => { refresh(); if (!sendWait) clearInterval(timer); }, 100);
    return () => clearInterval(timer);
  });
  let switchingSession = $state(false);
  // null means no complete view yet; the empty string is the loaded new-chat view.
  let joinedSession = $state<string | null>(null);
  let resumeSwitch = $state<(proceed: boolean) => void>();
  let recoveryDetails = $state(false), showBuoy = $state(false);
  let departingActivity = $state.raw<(typeof live.sessionActivity)[string] | undefined>();
  let workspaceWidth = $state(0);
  let destination: string | null = null;
  let queuedReady = $state(false), dispatching = false;
  let queueRevision = 0;
  let feature = $state(''), btwBranch = $state(''), btwDrafts = $state<Record<string, string>>({});
  let expandedThreads = $state<string[]>([]), pendingThread = '';
  let attachmentDetail = $state<Attachment | null>(null);
  type AnnotationEdit = AnnotationSource & { draft: ComposerDraft; target?: ImageAttachment; previewKey?: string };
  let editingImage = $state.raw<AnnotationEdit>();
  const recapIdle = new RecapIdle();
  let idleSession = '';
  // Review drafts belong to the page, not the conditionally mounted Implement tab.
  let reviewDrafts = $state<Record<string, string>>({});
  let mode = $state<'sane' | 'slop'>('sane');
  let modeChange = $state<Promise<boolean> | null>(null);
  let tab = $state<'discussion' | 'implement'>('discussion');
  let preview = $state<RecordMessage[]>([]);
  let previewPage = $state<Payload>({});
  let previewLoaded = $state(false);
  let previewFailed = $state(false);
  let pace = $state(implementationDefaults().pace);
  let conversationReader = $state<ReadingPane>();
  let previewWidth = $state<number | undefined>();
  let filePreview = $state.raw<TurnPreview & { sessionId: string; workspace: string; fileKey: string }>();
  let implementationSettings = $state(false);
  let settings = $state(false);
  let settingsSection = $state('general');
  let showKeyboardHelp = $state(true);
  let worktreesOpen = $state(false);
  let worktreeCleanups = $state<WorktreeCleanup[]>([]);
  let foldersOpen = $state(false);
  let git = $state.raw<{ path: string; repository: string; label: string }>();
  let walkthroughOpen = $state(false);
  let sidebarOpen = $state(false);
  let sidebarCollapsed = $state(false);
  const desktopSidebar = new MediaQuery('(min-width: 701px)');
  const sidebarRail = $derived(sidebarCollapsed && desktopSidebar.current);
  let flowId = $state<string | null>(null);
  let crewmateId = $state<string | null>(null);
  let crewmateSection = $state('dives');
  let flowReturnDive = $state<string>();
  let newConversation = $state<{ crewmateId: string; crewmateSession?: true }>();
  let crewmateFocus = $state<string>();
  let sessionPicker = $state('');
  const crewmates = $derived(live.crewmates.crewmates);
  const canDeleteCrewmate = $derived(live.info.crewmate_permanent_delete === true);
  let crewmateChange = $state.raw<{ crewmate: Crewmate; deleting: boolean }>();
  const pickerOwner = $derived(crewmates.find(item => item.id === sessionPicker));
  function attachedDive(dive: Dive) {
    const id = live.session?.id;
    return !!id && (dive.sessionId === id || dive.navigationSessionId === id);
  }
  const diveOwner = $derived(live.info.crewmates && !live.info.implementation_view ? crewmates.find(item =>
    live.session ? item.dives.some(attachedDive) || item.sessions?.some(attachedDive) : item.id === newConversation?.crewmateId) : undefined);
  const globalSession = $derived(diveOwner?.sessions?.find(attachedDive));
  const crewmateSession = $derived(!!globalSession || !!newConversation?.crewmateSession);
  const dive = $derived(diveOwner?.dives.find(attachedDive));
  const navigation = $derived(!!dive?.navigationSessionId && dive.navigationSessionId === live.session?.id);
  // Completed dives accept direct messages, not history changes or conversation settings.
  const diveActionsLocked = $derived(navigation || dive?.status === 'completed');
  const unavailableCommands = $derived(diveActionsLocked ? ['btw', 'compact', 'model', 'recap', 'redo', 'undo', 'worktree'] : []);
  const diveTabs = $derived(!navigation && !!dive?.exchanges.length);
  let diveTab = $state<'discussion' | 'peers'>('discussion');
  function selectDiveTab(value: string) {
    if (value === diveTab) return;
    filePreview = undefined;
    desktop.close();
    diveTab = value === 'peers' ? 'peers' : 'discussion';
  }
  $effect.pre(() => {
    if (diveTabs) return;
    diveTab = 'discussion';
    if (dive && !navigation && document.activeElement?.closest('.dive-views [role="tab"], .dive-pane')) {
      void tick().then(() => document.querySelector<HTMLElement>('.discussion-column .reading-pane')?.focus({ preventScroll: true }));
    }
  });
  const exchanges = $derived(dive?.exchanges.map(exchange => ({ exchange,
    peer: crewmates.find(item => item.id === exchange.crewmateId) })) ?? []);
  const linkedSessions = $derived.by(() => {
    if (!dive || !diveOwner) return [];
    const links = new Set(diveOwner.logbook?.filter(entry => entry.diveId === dive.sessionId).map(entry => entry.sessionId));
    return diveOwner.sessions?.filter(s => dive.sessionIds?.includes(s.sessionId) || links.has(s.sessionId)) ?? [];
  });
  let initialAgentId = $state('');
  let initialEditing = $state(false);
  // Keep the parent panel (including its selected node or editor draft) mounted during a visit.
  let inboxParent = $state.raw<{ sessionId: string | null; temporary: boolean }>();
  let inboxVisit = $state.raw<{ runId: string; sessionId: string }>();
  // The chosen view can change while the single daemon attachment is still moving.
  let choice = $state.raw<{ id: string | null; temporary: boolean }>();
  const choiceTitle = $derived(choice?.id ? live.sessions.find(item => item.id === choice?.id)?.title ??
    live.flows.runs.find(item => item.sessionId === choice?.id)?.agentName ?? 'Conversation' :
    choice?.temporary ? 'New temporary chat' : 'New session');
  const inboxOpen = $derived(!!inboxParent && !inboxVisit);
  let retentionOpen = $state(false);
  const retention = $derived(live.info.flow_retention === true ? live.flows.retention : undefined);
  const canShareFlows = $derived(live.info.agent_flows && live.info.flow_sharing === true);
  let sharingFlowId = $state<string | null>(null); // Empty for import, like creation.
  let removingFlowId = $state('');
  const removingFlow = $derived(live.flows.flows.find(flow => flow.id === removingFlowId));
  const flowPanelOpen = $derived((inboxParent || flowId !== null) && live.info.agent_flows);
  const crewmatePanelOpen = $derived(crewmateId !== null && !inboxParent && live.info.crewmates);
  const inChat = $derived(!choice && (!!inboxVisit || (!flowPanelOpen && !crewmatePanelOpen)));
  const selectedCrewmate = $derived(inChat ? diveOwner?.id : !choice && !inboxParent ? crewmateId : null);
  const selectedSection = $derived(inChat ? crewmateSession ? 'sessions' : 'dives' : crewmateSection);
  const runsById = $derived(new Map(live.flows.runs.map(item => [item.id, item])));
  const run = $derived(live.flows.runs.find(item => item.sessionId && item.sessionId === live.session?.id));
  // The local send and execution events can precede the running flow snapshot.
  const flowDashboard = $derived.by(() => {
    const state = live.flows;
    if (!working || !run || !needsDecision(run)) return state;
    return { ...state, runs: state.runs.map(item => item === run ? { ...item, status: 'running' as const } : item) };
  });
  function flowOwner(flow: Flow) {
    return live.crewmates.crewmates.find(item => item.id === flow.crewmateId)?.name ?? flow.crewmateId;
  }
  const flowMenu = $derived(flowDashboard.flows.map(flow => {
    const runs = flowDashboard.runs.filter(run => run.flowId === flow.id);
    const running = runs.some(run => run.status === 'running');
    const alerts = runs.filter(run => run.awaitingDecision ? needsDecision(run) : isUnreadResult(run)).reverse();
    return { flow, running, alerts };
  }));
  const inbox = $derived(flowMenu.filter(item => item.alerts.length));
  const inboxPending = $derived(inbox.some(group => group.alerts.some(run => run.awaitingDecision)));
  const inboxUnread = $derived(inbox.some(group => group.alerts.some(run => !run.awaitingDecision)));
  const fromInbox = $derived(!!inboxVisit && inboxVisit.runId === run?.id);
  // Forks keep the original message IDs, but never inherit run navigation or execution.
  const historyRun = $derived.by(() => {
    if (run || !live.flows.runs.length) return run;
    const anchors = new Set(live.messages.filter(message => message.role === 'user').map(message => message.id));
    return live.flows.runs.find(item => item.anchor && anchors.has(item.anchor));
  });
  function parentsOf(job?: FlowRun) {
    return job?.parents.map(id => runsById.get(id)).filter(item => item !== undefined) ?? [];
  }
  const inputs = $derived(parentsOf(historyRun));
  // The daemon orders the consumed outputs, including jobs no longer in the trigger graph.
  const previousContext = $derived(historyRun?.humanValidation ? [] : historyRun?.previousContext
    ?.map(id => live.flows.contextOutputs?.[id] ?? runsById.get(id))
    .filter((item): item is FlowContextOutput => item?.status === 'success' || item?.status === 'failure') ?? []);
  // Only legacy validations contain a copy of the source's work message.
  const copiedWork = $derived(historyRun?.humanValidation && !historyRun.validationContext);
  const workInputs = $derived(copiedWork ? parentsOf(inputs[0]) : historyRun?.previousContext ? [] : inputs);
  const workSources = $derived((copiedWork ? inputs[0] : historyRun)?.conditionSources);
  const outputs = $derived(run ? live.flows.runs.filter(item => item.parents.includes(run!.id)) : []);
  const switchJob = $derived(run?.switchNode ? run : undefined);
  const runTask = $derived(live.flows.tasks.find(item => item.id === historyRun?.taskId) ??
    (switchJob ? { request: `Task #${switchJob.taskId}` } : undefined));
  // Execution can finish before flow.state replaces the accepted activation.
  const acceptedSwitches = new SvelteMap<string, string>();
  function selectCrewmate(id: string, section = 'dives', focusId?: string) {
    if (!canBrowse) return;
    if (section === 'sessions') {
      sessionPicker = id;
      refreshCrewmates();
      return;
    }
    selectFlow(null);
    crewmateId = id;
    crewmateSection = section;
    crewmateFocus = focusId;
    flowReturnDive = section === 'flows' && dive && diveOwner?.id === id ? live.session?.id : undefined;
    // The daemon records a completion as unread only after the viewer has left.
    // Reset releases the conversation without cancelling its turn or discarding its draft.
    if ((dive || globalSession) && canSwitch && !readingFiles) void request('session.new');
    refreshCrewmates();
  }
  function refreshCrewmates() {
    void connection.request('crewmate.list').catch(failure => {
      if (crewmatePanelOpen || diveOwner) error = failure.message;
    });
  }
  async function crewmateCommand(action: string, fields: Record<string, unknown>) {
    if (!ready) return;
    const result = await request(`crewmate.${action}`, fields);
    if (action === 'save' && result?.crewmateId) {
      crewmateId = result.crewmateId;
      crewmateSection = 'dives';
    }
  }
  function changeCrewmate(crewmate: Crewmate, deleting = false) {
    crewmateChange = { crewmate, deleting };
  }
  async function confirmCrewmateChange(fields: Record<string, unknown>) {
    const { crewmate, deleting } = crewmateChange!;
    if (deleting && !canDeleteCrewmate) return 'Update the daemon to permanently delete Crewmates.';
    const result = await request(deleting ? 'crewmate.delete' : 'crewmate.save', fields);
    if (result?.type !== 'crewmate.state' || (deleting && crewmates.some(item => item.id === crewmate.id))) {
      const failure = error || 'The Crewmate change was not confirmed.';
      error = '';
      connection.clearError();
      refreshCrewmates();
      return failure;
    }
    batchNotice = deleting ? `“${crewmate.name}” permanently deleted.` : 'Changes saved.';
  }
  function closeCrewmateChange() {
    crewmateChange = undefined;
    void tick().then(() => {
      if (document.activeElement === document.body) document.querySelector<HTMLElement>('.more-crewmate, .crewmate-heading button')?.focus();
    });
  }
  // Both the delete acknowledgement and another client's refresh replace the catalog.
  $effect.pre(() => {
    const missing = (id: string) => !crewmates.some(item => item.id === id);
    if (crewmateChange && (missing(crewmateChange.crewmate.id) || (crewmateChange.deleting && !canDeleteCrewmate))) closeCrewmateChange();
    if (sessionPicker && missing(sessionPicker)) sessionPicker = '';
    if (crewmateId && missing(crewmateId)) {
      crewmateId = crewmates[0]?.id ?? null;
      crewmateSection = 'dives';
      crewmateFocus = flowReturnDive = undefined;
    }
    if (newConversation && missing(newConversation.crewmateId)) {
      newConversation = undefined;
      composerDrafts.delete('');
      composer = emptyDraft();
      editingImage = undefined;
      attachmentDetail = null;
    }
  });
  async function openDive(id: string, sessionId?: string, asSession = false) {
    if (!canChooseSession || !crewmates.some(item => item.id === id)) return;
    sessionPicker = '';
    if (sessionId && sessionId === live.session?.id && !switchingSession && !live.restoring) {
      selectFlow(null);
      refreshCrewmates();
    } else if (await navigate(sessionId ?? null) && !sessionId) {
      newConversation = asSession ? { crewmateId: id, crewmateSession: true } : { crewmateId: id };
      await tick();
      document.getElementById('live-draft')?.focus();
    }
  }
  function openCrewmateSession(id: string, sessionId?: string) {
    return openDive(id, sessionId, true);
  }
  function openCrewmateFlow(id: string) {
    if (!canBrowse) return;
    if (!live.info.agent_flows || !live.flows.flows.some(flow => flow.id === id)) {
      error = 'This flow is unavailable. Refresh to see the latest flows.';
      return;
    }
    selectFlow(id, '', true);
  }
  function selectFlow(id: string | null, agentId = '', edit = false) {
    choice = undefined;
    diveTab = 'discussion';
    crewmateId = null;
    inboxParent = inboxVisit = undefined;
    if (flowId !== id) initialEditing = edit;
    error = ''; flowId = id; initialAgentId = agentId; sidebarOpen = false;
  }
  function openInbox() {
    inboxParent ??= choice ? { sessionId: choice.id, temporary: choice.temporary } :
      { sessionId: live.session?.id ?? (live.restoring && savedSession || null), temporary: !!live.info.ephemeral };
    choice = undefined;
    inboxVisit = undefined;
    error = ''; sidebarOpen = false;
  }
  function leaveInbox() {
    if (!inboxParent) return;
    if (crewmateId !== null) {
      inboxParent = inboxVisit = undefined;
    } else if (flowId === null && (switchingSession || inboxParent.sessionId !== (live.session?.id ?? null))) {
      void navigate(inboxParent.sessionId, inboxParent.temporary);
    } else selectFlow(flowId, initialAgentId);
  }
  // Both local removals and changes from another client arrive as full snapshots.
  $effect.pre(() => {
    if (!canShareFlows) sharingFlowId = null;
    if (removingFlowId && !removingFlow) removingFlowId = '';
    if (flowId && !live.flows.flows.some(flow => flow.id === flowId)) {
      flowId = live.flows.flows[0]?.id ?? null;
      initialAgentId = '';
      initialEditing = false;
    }
  });
  function removalBlock(flow: Flow) {
    if (flow.canDelete === true) return '';
    return flow.canDelete === false ? 'Wait for queued or running jobs to finish and resolve any pending human validations.'
      : 'Update the daemon to delete flows.';
  }
  function removeFlow() {
    if (removingFlow?.canDelete === true) void flowRequest('flow.remove', { flowId: removingFlow.id });
  }
  async function flowRequest(type: string, fields: Payload) {
    if (!ready) return false;
    const result = await request(type, fields);
    if (result && type === 'flow.save' && flowId === '') selectFlow(result.flowId);
    return !!result;
  }
  function openRun(item: FlowRun, viaInbox = false) {
    const sessionId = runDestination(item);
    if (!canChooseSession || !sessionId) return;
    const visit = viaInbox && !item.crewmateCheck ? { runId: item.id, sessionId } : undefined;
    if (switchingSession || live.session?.id !== sessionId) void navigate(sessionId, false, visit);
    else if (visit) { error = ''; inboxVisit = visit; }
    else selectFlow(null);
  }
  function backFromRun() {
    if (fromInbox) openInbox();
    else if (run) selectFlow(run.flowId, run.humanValidation ? run.agentId : '');
  }
  function canDecide(item: FlowRun) {
    return live.info.flow_human_validation === true && needsDecision(item) && !!item.sessionId &&
      (item.sessionId !== live.session?.id || (!working && !live.question && !live.permission));
  }
  const decisionDraft = $derived(live.info.flow_decision_text === true && composer.text.trim() ? composer.text : undefined);
  async function decide(approved: boolean, item = run) {
    if (!ready || !item || runsById.get(item.id) !== item || !canDecide(item)) return;
    const visit = inboxVisit, source = composer, text = inboxOpen ? undefined : decisionDraft;
    const decided = await flowRequest('flow.decide', {
      runId: item.id, sessionId: item.sessionId, approved, ...(inboxOpen && { inbox: true }), ...(text && { text })
    });
    if (!decided) return;
    if (text && source.text === text) source.text = '';
    if (visit && inboxVisit === visit && fromInbox && !child && !settings && !sidebarOpen) openInbox();
  }
  // A Running notification and its result share a run ID but need separate acknowledgements.
  const unreadRun = $derived(inChat && !switchingSession && run && isUnreadResult(run) && !live.restoring && live.connected ? run.id : '');
  const unreadStatus = $derived(run?.status);
  $effect(() => {
    if (unreadRun) void connection.request('flow.read', { runId: unreadRun, status: unreadStatus }).catch(failure => error = failure.message);
  });
  let allSessions = $state(false);
  let sessionsDialog = $state<SessionsDialog>();
  let renameDialog: HTMLDialogElement;
  let renameInput: HTMLInputElement;
  let renameId = '';
  let renameTitle = $state('');
  const pinsKey = 'sos.web.pinnedSessions';
  const legacyPins = readPins();
  const attemptedImports = new Set<string>();
  let importingPin = $state(false);
  // The daemon also marks conversations outside the launch workspace. Use the
  // local catalog for older daemons and for legacy worker journals.
  const dives = $derived(crewmates.flatMap(nav => [...nav.dives, ...(nav.sessions ?? [])]));
  const diveIds = $derived(new Set(dives.flatMap(v => v.navigationSessionId ? [v.sessionId, v.navigationSessionId] : [v.sessionId])));
  const catalog = $derived(live.sessions.filter(session => !session.dive && !diveIds.has(session.id)));
  const unreadDives = $derived(new Set(live.sessions.filter(s => s.unseenCompletion && diveIds.has(s.id)).map(s => s.id)));
  const waitingDives = $derived(new Set(dives.filter(v => (v.status === 'paused' && v.validationId) || v.status === 'waiting' || v.waitingFor || v.navigationWaitingFor ||
    live.sessionActivity[v.sessionId]?.waitingFor || (v.navigationSessionId && live.sessionActivity[v.navigationSessionId]?.waitingFor))
    .map(v => v.sessionId)));
  // Streaming the current reply must not re-sort the full session catalog.
  const supportsPins = $derived(live.info.session_pins);
  const pinnedSessions = $derived(supportsPins
    ? new Set<string>(catalog.filter(session => session.pinned).map(session => session.id)) : legacyPins);
  let tagFilter = $state<string[]>([]);
  let filterInput = $state<HTMLInputElement>();
  let filtering = $state(false);
  let filterText = $state('');
  let selecting = $state(false);
  let selected = $state<string[]>([]);
  let deletingSelection: HTMLDialogElement;
  let batchNotice = $state('');
  let batchError = $state('');
  const selectionLabel = $derived(`${selected.length} conversation${selected.length === 1 ? '' : 's'}`);
  const availableTags = $derived([...new Set<string>(catalog.flatMap(session => session.tags ?? []))].sort());
  const filteredSessions = $derived(!tagFilter.length ? catalog : catalog.filter(session =>
    tagFilter.every(tag => session.tags?.includes(tag))));
  const sessionLists = $derived(orderSessions(filteredSessions, pinnedSessions));
  const hasSessionFilters = $derived(tagFilter.length > 0);
  const activityById = $derived(live.sessionActivity);
  const working = $derived(!!live.outgoing || live.running || !!live.summary);
  function conversationStatus(id: string, running?: boolean, waitingFor?: string) {
    const attached = id === live.session?.id;
    if (attached ? live.permission || live.question : waitingFor || activityById[id]?.waitingFor) return 'Waiting for you';
    return (attached ? working : running || activityById[id]?.working) ? 'Running' : undefined;
  }
  function navigationStatus(item: Dive) {
    return item.navigationSessionId && conversationStatus(item.navigationSessionId, item.navigationRunning, item.navigationWaitingFor);
  }
  const currentDiveStatus = $derived(dive && diveStatus(dive, !!live.permission || !!live.question, working));
  // Follow-up turns can run without changing a completed objective's status.
  const activeExecution = $derived(working && (navigation || currentDiveStatus !== 'Paused'));
  const diveValidation = $derived(!navigation && !working && !live.question && !live.permission &&
    dive?.status === 'paused' && !dive.running && !dive.waitingFor ? dive.validationId : undefined);
  const attachedId = $derived(live.info.discussion_id || live.session?.id);
  const currentSessionId = $derived(choice ? choice.id : inChat ? attachedId : null);
  const runningId = $derived(working ? attachedId : undefined);
  let expiryTick = $state(0);
  const compact = $derived.by(() => {
    expiryTick;
    return compactSessions(sessionLists.conversations, activityById, runningId, Date.now(), currentSessionId);
  });
  $effect(() => {
    if (!Number.isFinite(compact.nextExpiry)) return;
    const timer = setTimeout(() => expiryTick++, Math.max(0, compact.nextExpiry - Date.now()));
    return () => clearTimeout(timer);
  });
  const compactIds = $derived(new Set(compact.rows.map(row => row.id)));
  let displayedRows = $state.raw<Payload[]>([]);
  $effect.pre(() => {
    // Retain departing rows in catalog order, but never retain a deleted, filtered or pinned row.
    const departing = new Set(untrack(() => displayedRows).map(row => row.id).filter(id => !compactIds.has(id)));
    displayedRows = departing.size
      ? sessionLists.conversations.filter(row => compactIds.has(row.id) || departing.has(row.id))
      : compact.rows;
  });
  function finishExit(id: string) {
    if (!compactIds.has(id)) displayedRows = displayedRows.filter(row => row.id !== id);
  }
  const showFlowList = $derived(live.info.agent_flows && !selecting && !hasSessionFilters);
  const pendingTitle = $derived(!choice && !live.session && !newConversation && !!live.outgoing && !hasSessionFilters && !selecting);
  let tagsDialog: HTMLDialogElement;
  let tagInput: HTMLInputElement;
  let taggingId = $state('');
  let draftTags = $state<string[]>([]);
  let pendingTag = $state('');
  let hasLocalTags = $state(false);
  let tagError = $state('');
  let pullHint = $state('');
  function pullSessions(node: HTMLElement) {
    let start: Touch | undefined;
    let armed = false, refreshing = false;
    function cancel() {
      start = undefined; armed = false;
      if (!refreshing) pullHint = '';
    }
    function begin(event: TouchEvent) {
      cancel();
      const target = event.target as Element;
      if (refreshing || !live.connected || event.touches.length !== 1 || target.closest('input, [role="menu"]')) return;
      // Pinned and Sessions scroll independently. Never take over a scroll back to the top.
      if (node.scrollTop > 0 || (target.closest('nav')?.scrollTop ?? 0) > 0) return;
      start = event.touches[0];
    }
    function move(event: TouchEvent) {
      if (!start) return;
      if (event.touches.length !== 1) return cancel();
      const dx = event.touches[0].clientX - start.clientX;
      const dy = event.touches[0].clientY - start.clientY;
      if (!pullHint && Math.max(Math.abs(dx), Math.abs(dy)) <= 8) return;
      if (dy < 0 || Math.abs(dx) > Math.max(8, dy)) return cancel();
      if (event.cancelable) event.preventDefault();
      armed = dy >= 64;
      pullHint = armed ? 'Release to refresh' : dy > 8 ? 'Pull to refresh' : '';
    }
    async function end() {
      if (!armed) return cancel();
      cancel(); refreshing = true; pullHint = 'Refreshing…';
      try { await connection.refreshSessions(); }
      catch (failure) { if (live.connected) error = String(failure); }
      finally { refreshing = false; pullHint = ''; }
    }
    const listeners = new AbortController();
    const { signal } = listeners;
    node.addEventListener('touchstart', begin, { signal, passive: true });
    node.addEventListener('touchmove', move, { signal, passive: false });
    node.addEventListener('touchcancel', cancel, { signal });
    node.addEventListener('touchend', end, { signal });
    return { destroy: () => listeners.abort() };
  }
  let settingsDialog: HTMLDialogElement;
  let readingFiles = $state(false);
  let imageInput = $state<HTMLInputElement>();
  let fileInput = $state<HTMLInputElement>();
  let inspection = $state<LiveImplementation>();
  let implementationHelp = $state<KeyHint[]>([]);
  let focused = $state<HTMLElement>();
  let suggestions = $state<CommandSuggestions>();
  let bashPrompt = $state<BashPrompt>();
  let suggestionsOpen = $state(false);
  const positions = new Map();
  const reviewPositions = new Map();
  const inspectionMemory = new Map<string, Payload>();
  const inspectionPositions = new Map<string, number>();
  let updateBlocked = $derived(updating(update) || (update.phase === 'completed' && update.current?.replace(/^v/, '') !== __SOS_VERSION__.replace(/^v/, '')));
  const canBrowse = $derived(live.connected && !live.navigating && !busy && !updateBlocked && (!live.recovery || live.recovery === 'restoring'));
  const canSwitch = $derived(canBrowse && !live.restoring && !loadingHistory && !switchingSession);
  const recoveringHere = $derived(!!live.recovery && joinedSession === (live.session?.id ?? '') && !updateBlocked);
  const recoveryFailed = $derived(live.recovery === 'lost' || live.recovery === 'failed' || live.recovery === 'expired');
  const inlineRecovery = $derived(recoveringHere && !resumeSwitch && !recoveryDetails);
  const canChooseSession = $derived(!readingFiles && (canBrowse || (inlineRecovery && !busy)));
  const connectionPhase = $derived(daemonConnecting ? 'connecting' : selectingDaemon ? 'select' :
    updateBlocked || inlineRecovery || (live.connected && live.recovery === 'restoring') ? null : live.recovery);
  const draftDisabled = $derived(switchingSession || live.navigating || (!recoveringHere && (!live.connected || live.restoring)));
  $effect(() => {
    if (resumeSwitch && (canSwitch || !choice || recoveryFailed)) {
      resumeSwitch(canSwitch && !!choice);
      resumeSwitch = undefined;
    }
  });
  $effect(() => {
    if (!inlineRecovery) { showBuoy = false; return; }
    const timer = setTimeout(() => showBuoy = true, 500);
    return () => clearTimeout(timer);
  });
  let ready = $derived(canSwitch && !choice && !sending);
  const canEditSelection = $derived(ready && !readingFiles && selected.length > 0);
  let implementing = $derived(!!live.info.implementation_view);
  let inspecting = $derived(implementing && tab === 'implement' && !!live.implementation);
  let frozenDiscussion = $derived(implementing && tab === 'discussion');
  let archived = $derived(!!live.info.implementation_archive);
  let complete = $derived(live.implementation?.status === 'completed' && live.implementation.steps.every((step: Payload) => step.whole.reviewed));
  // Only the saved user record can confirm a decision, not an optimistic draft.
  let displayMessages = $derived(frozenDiscussion ? preview : live.outgoing && !live.outgoing.diveDecision && !live.page.hasNewer
    ? [...live.messages, live.outgoing] : live.messages);
  const planning = $derived(implementing && tab === 'implement' && !live.implementation);
  const opening = $derived.by(() => {
    const first = live.messages[0];
    if (!diveOwner || !dive || navigation || live.page.hasOlder || first?.role !== 'user' ||
        first.crewmateFlowEvent || first.diveDecision || first.id.startsWith('steer_')) return;
    const anchor = dive.turns?.[0]?.anchor;
    if (anchor && first.id !== anchor) return;
    return diveOpening(diveOwner, dive);
  });
  // Catalog refreshes can race older pages. Try each cursor only once per attachment.
  const requestedLogbookPages = new Set<string>();
  $effect(() => {
    const before = opening?.before;
    if (!before || !diveOwner || !inChat || !canSwitch || showPeers || child || requestedLogbookPages.has(before)) return;
    requestedLogbookPages.add(before);
    void connection.request('crewmate.list', { crewmateId: diveOwner.id, before }).catch(() => {});
  });
  const conversationMessages = $derived.by(() => {
    // Switch history comes entirely from flow.state, even when the work anchor
    // is outside the current journal page. Never repeat the raw session turns.
    if (switchJob && runTask) return [{ id: switchJob.anchor, role: 'user', content: [{ type: 'text', text: runTask.request }] }];
    if (opening) {
      const content = opening.text ? [{ type: 'text', text: opening.text }] : [];
      return [{ ...displayMessages[0], content, images: undefined }, ...displayMessages.slice(1)];
    }
    if (!planning) return displayMessages;
    // The daemon also journals the plan as a Markdown message. Keep just its current anchor.
    const plan = live.info.implementation_plan;
    const records = displayMessages.filter(record => !record.implementation_plan || record.id === plan?.id);
    if (plan && !live.page.hasNewer && !records.some(record => record.id === plan.id)) records.push(plan);
    return records;
  });
  const diveChecks = $derived.by(() => {
    if (!dive || navigation) return [];
    const checks = live.flows.runs.filter(item => pausedCheck(item) && item.diveId === dive?.sessionId);
    return checks.map(check => {
      const flow = live.flows.flows.find(item => item.id === check.flowId);
      const task = live.flows.tasks.find(item => item.id === check.taskId);
      const title = `${flow?.name ?? check.flowId} / #${task?.taskNumber ?? check.taskId} / ${check.agentName}`;
      const event = displayMessages.find(record => record.id === `flow_event_check-${check.id}` &&
        record.role === 'user' && record.crewmateFlowEvent === 'check');
      return { check, title, eventId: event?.id };
    });
  });
  const discussionId = $derived(frozenDiscussion ? live.info.discussion_id : live.session?.id ?? '');
  let reading = $state.raw<{ sessionId: string; turn: string; id: string; trigger: Element | null }>();
  let nested = $state.raw<{ turn: string; job: Payload; trigger: Element | null }>();
  const summary = $derived(reading && reading.sessionId === discussionId && !inspecting ?
    displayMessages.find(record => record.subsessions?.turn === reading?.turn)?.subsessions : undefined);
  const child = $derived(reading && subsessionItem(summary, reading.id));
  const showPeers = $derived(!child && diveTabs && diveTab === 'peers');
  // Keep the caller mounted while reading its job. Earlier turns only exist in the caller's transcript.
  const readers = $derived.by(() => {
    if (!reading || !child) return [];
    const stack = [{ turn: reading.turn, item: child }];
    if (nested) {
      const item = nested.turn === reading.turn ? subsessionItem(summary, nested.job.id) : nested.job;
      if (item) stack.push({ turn: nested.turn, item });
    }
    return stack;
  });
  const activeReader = $derived(readers.at(-1));
  const title = $derived(activeReader?.item.name ?? live.session?.title);
  $effect(() => {
    if (reading && !child) reading = undefined;
    if (nested && readers.length < 2) nested = undefined;
  });
  function backToParent() {
    const trigger = (nested ?? reading)?.trigger;
    filePreview = undefined;
    if (nested) nested = undefined;
    else reading = undefined;
    if (trigger instanceof HTMLElement) void tick().then(() => trigger.focus({ preventScroll: true }));
  }
  let page = $derived(switchJob ? { first: '', last: '', hasOlder: false, hasNewer: false } : frozenDiscussion ? previewPage : live.page);
  const canQueueRun = $derived(!run?.humanValidation && !run?.switchNode && run?.status === 'running' && live.running && live.info.flow_message_queue === true &&
    (!live.summary || live.summary.automatic) && !live.question && !live.permission);
  const canValidate = $derived(run && canDecide(run));
  const idleRun = $derived(!working && !live.question && !live.permission);
  const canResumeRun = $derived(idleRun && !run?.humanValidation && !run?.switchNode && run?.canResume === true &&
    (run.status === 'failure' || run.status === 'error'));
  const canReevaluate = $derived(idleRun && switchJob?.canReevaluate === true && !!switchJob.anchor?.trim() &&
    ['success', 'error', 'cancelled'].includes(switchJob.status) && typeof switchJob.switchActivation === 'string' &&
    !!switchJob.switchActivation.trim() && acceptedSwitches.get(switchJob.sessionId) !== switchJob.switchActivation);
  const canSendRun = $derived(canQueueRun || canResumeRun || canReevaluate || canValidate);
  const canQuickResume = $derived(canResumeRun && run?.status === 'error');
  const runAction = $derived(canQueueRun ? 'Queue message' : canResumeRun ? 'Resume job' :
    canReevaluate ? 'Re-evaluate Switch' : run?.awaitingDecision ? 'Send' : '');
  const decisionText = $derived(run?.humanValidation && !run.awaitingDecision && (run.status === 'success' || run.status === 'failure')
    ? run.decisionText : undefined);
  let home = $derived(!dive && !switchJob && !run?.validationContext && !decisionText && !live.info.ephemeral && !implementing && !displayMessages.length && !working && !live.restoring && !live.navigating);
  let workspace = $derived(live.info.workspace || live.session?.workspace || '');
  const gitLabel = $derived(git?.path === workspace ? git?.label : '');
  const gitQuery = $derived(live.connected && !live.restoring && !live.navigating && !working && !worktreesOpen ? workspace : '');
  $effect(() => {
    const path = gitQuery;
    if (!path) return;
    let active = true;
    void connection.request('workspace.info').then(reply => {
      if (active && reply.workspace === path) {
        git = { path, repository: reply.repository ?? '',
          label: reply.branch ? `${reply.repository} · ${reply.branch.replace(/^refs\/heads\//, '')}` : '' };
      }
    }).catch(() => {});
    return () => { active = false; };
  });
  const fileKey = $derived(live.connected && !live.restoring && !live.navigating && !switchingSession && live.session &&
    !live.session.frozen && !implementing && !archived && !live.info.active_implementation_id ? live.fileKey : undefined);
  const desktopPanelId = 'agent-desktop';
  let desktopTrigger = $state<HTMLButtonElement>();
  let visible = $state(!document.hidden);
  // A historical Read is capped at its parent turn, even if the child has since been reused.
  const latestTurn = $derived(live.messages.filter(record => record.role === 'user' && !record.id.startsWith('steer_')).at(-1)?.id
    ?? live.messages[0]?.subsessions?.turn);
  // Reader summaries refresh during capture. Only a change of identity should reset the viewer.
  const desktopAnchor = $derived(activeReader?.turn);
  const desktopGroupId = $derived(activeReader?.item.id);
  const desktopSession = $derived(visible && live.connected && !live.restoring && !live.recovery && !live.navigating &&
    !switchingSession && inChat && !implementing && !archived && !page.hasNewer && live.info.desktop_view === true &&
    (!reading || (desktopAnchor && desktopGroupId && desktopAnchor === latestTurn)) ? discussionId : '');
  const desktop = watchDesktop(connection, () => desktopSession ? {
    sessionId: desktopSession, ...(desktopAnchor && { anchor: desktopAnchor, groupId: desktopGroupId }),
  } : undefined);
  function closeDesktop() {
    desktop.close();
    if (!editable(document.activeElement)) void tick().then(() => desktopTrigger?.focus({ preventScroll: true }));
  }
  function viewFile(preview: TurnPreview) {
    desktop.close();
    diveTab = 'discussion';
    if (fileKey && live.session) filePreview = { ...preview, sessionId: live.session.id, workspace, fileKey };
  }
  function selectFile(index: number) {
    if (filePreview?.files[index]) filePreview = { ...filePreview, index };
  }
  function closePreview() {
    const trigger = filePreview?.trigger;
    filePreview = undefined;
    if (!editable(document.activeElement)) void tick().then(() => trigger?.focus({ preventScroll: true }));
  }
  $effect(() => {
    if (filePreview && (filePreview.fileKey !== fileKey || filePreview.sessionId !== live.session?.id || filePreview.workspace !== workspace)) filePreview = undefined;
  });
  const context = $derived(contextUsage(live.info));
  const codexRemaining = $derived(live.info.provider === 'openai' && live.info.model?.trim()
    ? live.info.codex_remaining_percent : null);
  let canNavigateTurn = $derived(ready && !working && !implementing && !diveActionsLocked && !!live.session && !readingFiles && !composer.queued &&
    !Object.values(live.threads).some(thread => thread.branch.status === 'running'));
  const waiting = $derived(live.running && live.connected && !inspecting ? waitStatuses(live.messages, live.commands) : []);
  const liveTail = $derived(!frozenDiscussion && !archived && !page.hasNewer && (live.connected || recoveringHere));
  const compaction = $derived(live.summary?.kind === 'compaction' ? live.summary : null);
  let generating = $derived(liveTail && (!live.restoring || recoveringHere) &&
    (live.running || !!live.outgoing) && !live.summary && !live.retry && !live.permission && !live.question);
  let canSend = $derived(ready && !navigation && !frozenDiscussion && !archived && !readingFiles && (!!composer.text.trim() || !!composer.attachments.length));
  const canDecideDive = $derived(diveValidation && ready && !modeChange && !readingFiles && !composer.attachments.length &&
    !composer.queued && !frozenDiscussion && !archived);
  let help = $derived<KeyHint[]>(showPeers ? [['PgUp/PgDn', 'Scroll'], ['Esc', 'Discussion']] :
    live.question?.type === 'bash_prompt.requested' ? [['Enter', 'Confirm input'], ['Esc', 'Cancel']] :
    (filePreview || desktop.expanded) && !suggestionsOpen ? [['Esc', 'Close preview']] :
    child ? [['PgUp/PgDn', 'Scroll'], ['Esc', 'Back']] :
    inspecting && !focused?.closest('.implementation-attention') ? implementationHelp :
    live.permission || live.question ? [['←/→', 'Choose'], ['Enter', 'Confirm'], ['Esc', 'Cancel']] :
    currentDiveStatus === 'Paused' && live.running && !navigation ? [['PgUp/PgDn', 'Scroll']] :
    inspecting ? implementationHelp : suggestionsOpen ? [['Tab / ↑/↓', 'Suggestion'], ['Enter', 'Insert'], ['Esc', 'Dismiss']] :
    navigation ? [['PgUp/PgDn', 'Scroll'], ...(ready && working ? [['Esc', 'Cancel']] as KeyHint[] : [])] :
    run ? [['Tab', 'Focus'], ...(ready && canSendRun ?
      [['Enter', runAction], ['Shift+Enter', 'New line']] as KeyHint[] : []), ...(ready && working ? [['Esc', 'Cancel']] as KeyHint[] : [])] :
    [['PgUp/PgDn', 'Scroll'], ...(!frozenDiscussion && !archived && ready ?
      [...(!live.running ? [['Enter', 'Send'], ['Shift+Enter', 'New line']] as KeyHint[] : [['Esc', 'Cancel']] as KeyHint[]),
        ...(!implementing && !live.running && focused?.id === 'live-draft' ? [['Tab', 'Sane / Slop']] as KeyHint[] : [])] : [])]);

  function readPins(): Set<string> {
    try {
      const ids = JSON.parse(localStorage.getItem(pinsKey) ?? '[]');
      if (Array.isArray(ids)) return new Set(ids.filter(id => typeof id === 'string'));
    } catch { /* Missing or invalid preferences must not block the sidebar. */ }
    return new Set();
  }
  function forgetLegacyPin(id: string) {
    if (!legacyPins.delete(id)) return;
    const remaining = readPins();
    if (!remaining.delete(id)) return;
    try {
      if (remaining.size) localStorage.setItem(pinsKey, JSON.stringify([...remaining]));
      else localStorage.removeItem(pinsKey);
    } catch { /* The daemon's saved choice takes precedence on the next visit. */ }
  }
  $effect(() => {
    if (!legacyPins.size || !ready || !live.info.session_pins || importingPin) return;
    for (const { id, pinned } of catalog) {
      if (!legacyPins.has(id)) continue;
      if (typeof pinned === 'boolean') { forgetLegacyPin(id); continue; }
      if (attemptedImports.has(id)) continue;
      if (live.sessionActivity[id]?.openedBy && id !== (live.info.discussion_id || live.session?.id)) continue;
      attemptedImports.add(id);
      importingPin = true;
      void connection.request('session.set_pinned', { sessionId: id, pinned: true, ifUnset: true })
        .catch(failure => error = String(failure)).finally(() => importingPin = false);
      break;
    }
  });
  async function togglePin(id: string, pinned: boolean) {
    if (!await request('session.set_pinned', { sessionId: id, pinned: !pinned })) return;
    // Moving between lists replaces the focused button.
    await tick();
    if (sessionsDialog) return sessionsDialog.focusPin(id);
    (document.getElementById(`session-pin-${id}`) ?? document.querySelector<HTMLElement>('.sessions-more'))?.focus();
  }
  async function showFilter() {
    filtering = true;
    await tick();
    filterInput?.focus();
  }
  function applyFilter(words: string[]) {
    if (!words.length) return;
    const matches = new Set(tagFilter);
    for (const word of words) {
      const match = availableTags.find(tag => tag.toLowerCase() === word.toLowerCase());
      if (!match) return;
      matches.add(match);
    }
    tagFilter = [...matches];
    filtering = false;
    filterText = '';
  }
  function selectMode(enabled: boolean) {
    selecting = enabled;
    filtering = false;
    filterText = '';
    selected = [];
    batchError = '';
    batchNotice = '';
  }
  function editTags(session?: Payload) {
    taggingId = session?.id ?? '';
    const saved: string[] = session?.tags ?? [];
    draftTags = session ? [...new Set([...saved, ...legacyTags(session.id)])] : [];
    hasLocalTags = draftTags.length > saved.length;
    tagError = '';
    pendingTag = '';
    tagsDialog.showModal();
    tagInput.focus();
  }
  function typeTags(value: string) {
    const words = value.split(/\s+/);
    pendingTag = words.pop() ?? '';
    if (words.length) draftTags = splitTags([...draftTags, ...words].join(' '));
  }
  async function submitTags(event: SubmitEvent) {
    event.preventDefault();
    if (!ready || !live.info.session_tags) return;
    tagError = '';
    const tags = splitTags([...draftTags, pendingTag].join(' '));
    if (!taggingId) {
      if (tags.length && selected.length) await applySelection({ tags });
      return;
    }
    const reply = await request('session.set_tags', { sessionId: taggingId, tags });
    if (!reply) { tagError = error || 'Could not save tags.'; return; }
    forgetLegacyTags(taggingId);
    tagsDialog.close();
  }
  async function applySelection(action: 'delete' | { tags: string[] }) {
    if (!canEditSelection) return;
    const ids = selected;
    const label = selectionLabel;
    batchError = '';
    if (action === 'delete') {
      deletingSelection.close();
      const current = live.info.discussion_id || live.session?.id;
      if (ids.includes(current) && !await navigate(null)) return;
    }
    // Finish deleting conversations before previewing their impact on each other's worktrees.
    const deleted: Payload[] = [];
    for (const id of ids) {
      const reply = action === 'delete' ? await deleteConfirmedSession(id)
        : await request('session.add_tags', { sessionId: id, tags: action.tags });
      if (!reply) {
        batchError = `${selected.length} remaining. ${error || 'Could not update conversations.'}`;
        if (action !== 'delete') tagError = batchError;
        break;
      }
      if (action === 'delete') deleted.push(reply);
      selected = selected.filter(other => other !== id);
    }
    if (deleted.length) void offerWorktreeCleanup(deleted);
    if (batchError) return;
    if (action !== 'delete') tagsDialog.close();
    selectMode(false);
    batchNotice = action === 'delete' ? `Deleted ${label}` : `Added ${action.tags.map(tag => `“${tag}”`).join(', ')} to ${label}`;
  }
  $effect(() => {
    if (!selecting || busy || !live.connected) return;
    const ids = new Set(catalog.map(session => session.id));
    if (selected.some(id => !ids.has(id))) selected = selected.filter(id => ids.has(id));
  });
  $effect(() => {
    if (tagFilter.some(tag => !availableTags.includes(tag))) tagFilter = tagFilter.filter(tag => availableTags.includes(tag));
  });
  function rememberSession(id: string) {
    if (id === savedSession) return;
    savedSession = id;
    if (id) sessionStorage.setItem(`sos.web.session.${identity}`, id);
    else sessionStorage.removeItem(`sos.web.session.${identity}`);
  }
  function executionMode({ info, session }: { info?: Payload; session?: Payload | null }) {
    return (info?.mode ?? session?.mode) === 'slop' ? 'slop' : 'sane';
  }
  function receiveState(next: LiveState) {
    const id = next.session?.id ?? '';
    if (!next.recovery) joinedSession = next.connected && !next.restoring ? id : null;
    else if (next.recovery === 'released' || switchingSession || id !== joinedSession) joinedSession = null;
    // The bridge can finish a switch while disconnected, without navigate() completing here.
    if (inboxVisit && id !== inboxVisit.sessionId && !switchingSession) selectFlow(null);
    if (!next.connected) retentionOpen = false;
    if (!next.connected && inboxParent) selectFlow(inboxVisit ? null : flowId, initialAgentId);
    if (!next.connected || next.session?.id !== live.session?.id) requestedLogbookPages.clear();
    if (next.session?.id !== live.session?.id) {
      diveTab = 'discussion';
      preview = []; previewPage = {}; previewLoaded = previewFailed = false;
      if (id && next.info.implementation_view) tab = 'implement';
    }
    if (feature === 'context' && (!next.connected || next.restoring || next.navigating || next.info.implementation_archive ||
        id !== (live.session?.id ?? '') || next.info.provider !== live.info.provider || next.info.model !== live.info.model)) feature = '';
    // Only a confirmed attachment or New session replaces the tab's restore target.
    if (next.connected && !next.restoring) {
      rememberSession(id);
      if (id || !next.info.crewmates) newConversation = undefined;
      if (id !== composerSession || live.recovery || !live.connected) mode = executionMode(next);
    }
    if (live.recovery && live.restoring && next.connected && !next.restoring && !id) {
      composerDrafts.delete(composerSession);
      composerSession = ''; composer = emptyDraft(); queuedReady = false;
      retraction = undefined; error = '';
      if (inChat) showConversation(next);
    }
    // Keep the current input with the last confirmed view during partial restoration.
    if (id !== composerSession && next.connected && !next.restoring) {
      editingImage = undefined;
      attachmentDetail = null;
      retraction = undefined;
      if (composer.queued?.queueId) composer.queued = null;
      else restoreQueued();
      composerDrafts.set(composerSession, composer);
      // The first message or worktree selection names the same conversation.
      const created = !composerSession && id !== destination && !next.info.implementation_view &&
        (next.outgoing || !composerDrafts.has(id));
      if (created) composerDrafts.delete('');
      else composer = composerDrafts.get(id) ?? emptyDraft();
      composerDrafts.set(id, composer); composerSession = id; queuedReady = false;
    }
    if (next.crewmates !== live.crewmates && (composerDrafts.size || inboxParent?.sessionId)) {
      const current = new Set(next.crewmates.crewmates.map(owner => owner.id));
      for (const owner of crewmates) {
        if (current.has(owner.id)) continue;
        for (const chat of [...owner.dives, ...(owner.sessions ?? [])]) {
          composerDrafts.delete(chat.sessionId);
          if (chat.navigationSessionId) composerDrafts.delete(chat.navigationSessionId);
          const back = inboxParent?.sessionId;
          if (back && (back === chat.sessionId || back === chat.navigationSessionId)) {
            inboxParent = { sessionId: null, temporary: false };
          }
        }
      }
    }
    // A replacement socket can announce empty live state before its snapshot arrives.
    // Keep the mounted conversation, but use the new connection's action locks.
    live = next.recovery && joinedSession === id ? { ...next, info: live.info, implementation: live.implementation,
      running: live.running, summary: live.summary, retry: live.retry, startedAt: live.startedAt } : next;
    if (!recoveryFailed) recoveryDetails = false;
  }
  function hasDrafts() {
    return [composer, ...composerDrafts.values()].some(item => item.text || item.attachments.length || item.queued) ||
      Object.values(reviewDrafts).some(Boolean) || Object.values(btwDrafts).some(Boolean);
  }
  function start() { error = ''; connection.connect(identity, remoteDaemon, updateBlocked ? '' : savedSession); }
  function foreground() {
    visible = !document.hidden;
    if (visible && !switchingDaemon && !daemonConnecting) connection.foreground();
  }
  function retryConnection() {
    if (managedView && live.recovery === 'expired') { location.assign('/webapp/'); return; }
    if (live.connected && live.sessionLost) { error = ''; connection.resumeSession(); }
    else if (!live.connected) start();
  }
  onMount(() => {
    const storageKey = managedView ? `sos.web.managed.${managedView}` : 'sos.web.client';
    identity = sessionStorage.getItem(storageKey) || crypto.randomUUID();
    sessionStorage.setItem(storageKey, identity);
    savedSession = sessionStorage.getItem(`sos.web.session.${identity}`) ?? '';
    remoteDaemon = !managedView && sessionStorage.getItem('sos.web.remote') === '1';
    updates.resume(); start(); void updates.poll();
    const unsubscribe = connection.subscribe(event => {
      // New session can replace another empty draft without changing the session ID.
      if (event.type === 'session.reset' || event.type === 'provider.selected') mode = executionMode(event);
      if (event.type === 'session.reset') newConversation = undefined;
      if (event.type === 'connection.closed') worktreeCleanups = [];
      if (event.type === 'session.deleted') {
        forgetLegacyPin(event.sessionId);
        forgetLegacyTags(event.sessionId);
        if (taggingId === event.sessionId) tagsDialog.close();
      }
      if (event.code === 'send_cooldown') pulse++;
      if (event.type === 'request.failed' && event.code === 'crewmate_cleanup_pending') {
        // Deletion already committed. Keep the warning visible after the catalog refresh closes the dialog.
        if (crewmateChange?.deleting) closeCrewmateChange();
        batchNotice = event.error || 'Crewmate deleted. Cleanup will resume when the daemon restarts.';
      }
      if (event.type === 'connection.closed' || event.continued || event.header?.purpose === 'navigation' ||
          event.type === 'message.accepted' || event.type === 'session.created') retraction = undefined;
      if (retraction && event.type === 'harness.message_arrived' && retraction.messageId.startsWith('outgoing:')) {
        const saved = event.messages.find((record: RecordMessage) => record.role === 'user' && !record.id.startsWith('steer_'));
        if (saved) retraction = { ...retraction, messageId: saved.id };
      }
      if (event.type === 'message.retracted' && event.sessionId === composerSession) {
        retraction = undefined; composer.queued = null; queuedReady = false;
      }
      const snapshot = event.type === 'message.queue_changed' ? event : event.type === 'session.attached' ? event.live : null;
      if (event.continued) {
        queueRevision++; composer.queued = null; queuedReady = false;
      } else if (snapshot && event.sessionId === composerSession) {
        queueRevision++;
        const pending = snapshot.queued ?? snapshot.draft;
        if (pending) {
          const draft = restoredDraft({ role: 'user', content: [{ type: 'text', text: pending.text }], images: pending.images });
          composer.queued = { ...draft, literal: !pending.interpretCommands, queueId: pending.requestId };
          if (snapshot.draft) { restoreQueued(); error = pending.error || ''; }
        } else if (composer.queued?.queueId) {
          // A steer is part of the original turn. Keep its local files until Undo expires.
          if (retraction && event.type === 'message.queue_changed') {
            retraction = { ...retraction, draft: mergeDrafts(retraction.draft, composer.queued) };
          }
          composer.queued = null; queuedReady = false;
        }
      }
      if ('queueError' in event) restoreQueued();
      if (composer.queued?.queueId && ['connection.closed', 'compaction.failed', 'compaction.cancelled'].includes(event.type)) return;
      if (event.type === 'btw.accepted') { expandedThreads = [event.branchId]; pendingThread = event.branchId; }
      if (event.type === 'btw.finished' && event.header?.branch?.id === pendingThread) {
        pendingThread = ''; void revealThread(event.header.branch);
      }
      if (['execution.failed', 'execution.cancelled', 'compaction.failed', 'compaction.cancelled', 'recap.cancelled', 'connection.closed', 'provider.selected'].includes(event.type) ||
          (event.type === 'request.failed' && !connection.state.running && !connection.state.summary)) restoreQueued();
      if (['execution.completed', 'recap.completed'].includes(event.type) || (event.type === 'compaction.completed' && !event.automatic)) queuedReady = !!composer.queued && !composer.queued.queueId;
      if (['message.accepted', 'session.created', 'execution.preparing'].includes(event.type)) { expandedThreads = []; recapIdle.activity(); }
    });
    const recapTimer = setInterval(() => {
      if (idleSession !== (live.session?.id ?? '') || live.running) { idleSession = live.session?.id ?? ''; recapIdle.activity(); }
      if (!live.session || !ready || working || implementing || diveActionsLocked || composer.queued || feature || settings || overlayOwnsKeys() || document.hidden) { recapIdle.pause(); return; }
      if (!live.info.last_history_is_recap && recapIdle.due(performance.now())) {
        recapIdle.markRequested(); void request('session.recap');
      }
    }, 1000);
    return () => { clearInterval(recapTimer); unsubscribe(); updates.close(); connection.close(); };
  });
  async function revealThread(branch: Payload) {
    if (!live.messages.some(item => item.id === branch.anchor)) await request('session.history', { sessionId: live.session?.id, direction: 'before', anchor: branch.pageAnchor || branch.anchor });
    await tick();
    document.querySelector(`[data-btw-id="${CSS.escape(branch.id)}"]`)?.scrollIntoView({ block: 'nearest' });
  }
  $effect(() => {
    if (queuedReady && composer.queued && ready && !navigation && !working && !dispatching) untrack(() => void dispatchQueue());
  });
  $effect(() => {
    if (ready && update.phase === 'completed' && update.current?.replace(/^v/, '') === __SOS_VERSION__.replace(/^v/, '')) untrack(() => {
      const saved = sessionStorage.getItem(RESUME_KEY);
      if (!saved) return;
      sessionStorage.removeItem(RESUME_KEY);
      try {
        const resume = JSON.parse(saved);
        if (!live.session && resume.offerId === update.offerId && resume.version === update.current &&
            Date.now() - resume.created < 86400000 && typeof resume.sessionId === 'string') {
          if (connection.resumeSession(resume.sessionId)) rememberSession(resume.sessionId);
        }
      } catch { /* Invalid resume metadata never becomes a daemon request. */ }
    });
  });
  async function reloadUpdate() {
    if (hasDrafts() &&
        !await confirmAction('Reload the interface? Unsent drafts and attachments will be discarded.')) return;
    reloadConfirmed = true;
    window.location.reload();
  }
  async function recallQueued() {
    const queued = composer.queued;
    if (queued?.queueId && !await request('message.unqueue', { previousQueueId: queued.queueId })) return;
    if (queued === composer.queued) restoreQueued();
  }
  function restoreQueued() {
    if (!composer.queued) return;
    Object.assign(composer, mergeDrafts(composer.queued, composer));
    composer.queued = null; queuedReady = false;
  }
  function mergeDrafts(...drafts: PendingDraft[]): PendingDraft {
    return { text: drafts.map(item => item.text).filter(Boolean).join('\n'), attachments: drafts.flatMap(item => item.attachments),
      literal: drafts.some(item => item.literal) };
  }
  async function retract() {
    if (!ready || !retraction || retraction.sessionId !== composerSession || performance.now() >= retraction.deadline) return;
    const { sessionId, requestId, draft } = retraction;
    const source = composer, queued = source.queued;
    const reply = await request('message.retract', { sessionId, afterRequestId: requestId });
    if (reply?.type !== 'message.retracted' || reply.sessionId !== sessionId) return;
    Object.assign(source, mergeDrafts(draft, ...(queued ? [queued] : []), source));
    await tick();
    if (source === composer) document.getElementById('live-draft')?.focus();
  }
  async function dispatchQueue() {
    if (!composer.queued) return;
    if (run) return restoreQueued();
    const source = composer, next = source.queued!; source.queued = null; queuedReady = false; dispatching = true;
    try { if (!await submitMessage(next)) Object.assign(source, mergeDrafts(next, source)); }
    finally { dispatching = false; }
  }
  function beforeUnload(event: BeforeUnloadEvent) {
    // Leaving disconnects this tab from sosd, so the browser asks natively before closing.
    if (!reloadConfirmed && (live.connected || hasDrafts())) { event.preventDefault(); event.returnValue = ''; }
  }
  // pagehide follows only a confirmed unload; a reload of this tab resumes within the server grace period.
  function pageHide() { if (switchingDaemon) connection.close(); else reconnectOnShow = connection.releaseOnUnload(); }
  function pageShow(event: PageTransitionEvent) { if (event.persisted && reconnectOnShow) start(); }
  $effect(() => { document.title = choice ? `${choiceTitle} · SOS` : `${live.running && activeExecution && currentDiveStatus !== 'Completed' ? '[Running] ' : ''}${live.session?.title ?? 'New session'} · SOS`; });
  async function request(type: string, fields: Payload = {}) {
    error = '';
    // The daemon processes a session switch after the send, preserving the running turn.
    // Keep their locks independent so either acknowledgement releases only its own lock.
    const message = isTurnRequest(type);
    if (type === 'message.send' && live.session) {
      const id = live.session.id;
      if (diveIds.has(id) || diveIds.has(live.info.discussion_id) || live.session.dive || live.sessions.some(s => s.id === id && s.dive)) {
        fields = { ...fields, expectedSessionId: id };
      }
    }
    const history = type === 'session.history' || type === 'implementation.view';
    const source = composer;
    const sourceTab = tab;
    if (message) sending = true;
    else if (history) loadingHistory = true;
    else busy = true;
    connection.clearError();
    try {
      const reply = await connection.request(type, fields);
      if (type === 'flow.decide') {
        const job = runsById.get(fields.runId);
        if (reply.type !== 'flow.state' || !job || job.sessionId !== fields.sessionId || job.awaitingDecision ||
            job.status !== (fields.approved ? 'success' : 'failure') || (fields.text && job.decisionText !== fields.text))
          throw new Error('The daemon did not confirm the decision.');
      }
      return reply;
    } catch (failure) {
      const messageText = failure instanceof Error ? failure.message : String(failure);
      if ((!message && !history) || (source === composer && inChat && sourceTab === tab)) error = messageText;
      else if (live.connected && live.error === messageText) connection.clearError();
      // Another viewer may have decided. Refresh before allowing retry, without hiding the rejection.
      if (type === 'flow.decide' && fields.inbox) await connection.request('flow.list').catch(() => {});
    } finally {
      if (message) sending = false;
      else if (history) loadingHistory = false;
      else busy = false;
    }
  }
  function showConversation(state: LiveState, visit?: typeof inboxVisit) {
    if (visit && inboxParent && state.connected && state.session?.id === visit.sessionId) inboxVisit = visit;
    else { crewmateId = flowId = null; inboxParent = inboxVisit = undefined; }
    if (state.session) mode = executionMode(state);
    diveTab = 'discussion';
    tab = state.info.implementation_view ? 'implement' : 'discussion';
  }
  async function navigate(id: string | null, temporary = false, visit?: typeof inboxVisit) {
    if (!canChooseSession) return false;
    if (choice?.id === id && choice.temporary === temporary) { sidebarOpen = false; return false; }
    const source = composer;
    // The per-session draft map keeps input across visits to legacy worker history.
    const confirmDraft = !choice && !(id && dive && (id === dive.navigationSessionId || id === dive.sessionId));
    if (confirmDraft) {
      if (source.queued && !source.queued.queueId) restoreQueued();
      if ((source.text || source.attachments.length) && !await confirmAction('Discard this unsent draft and its attachments?')) return false;
      if (!canChooseSession || source !== composer) return false;
    }
    const previousDraft = source.text, previousAttachments = source.attachments;
    sidebarOpen = false;
    if (feature === 'resume') feature = '';
    error = '';
    const target = { id, temporary };
    choice = target;
    if (id && sessionsDialog) {
      sessionsDialog.close();
      // The selected row may be below the fold even in the compact list.
      void tick().then(() => document.querySelector('#session-sidebar .recent-session-row [aria-current="page"]')
        ?.scrollIntoView({ block: 'nearest' }));
    }
    // Supersede only unsent choices. Never cancel or replay a request already on the wire.
    resumeSwitch?.(false);
    if (!canSwitch) {
      const proceed = await new Promise<boolean>(resolve => {
        if (inlineRecovery) foreground();
        resumeSwitch = resolve;
      });
      if (choice !== target) return false;
      if (!proceed || !canSwitch) { choice = undefined; return false; }
      // Another selection or automatic recovery may already have reached this destination.
      if (id && (live.session?.id === id || live.info.discussion_id === id)) {
        choice = undefined;
        showConversation(live, visit);
        return true;
      }
    }
    departingActivity = live.sessionActivity[attachedId];
    switchingSession = true; destination = id;
    connection.clearError();
    try {
      await connection.request(id ? 'session.attach' : 'session.new', id ? { sessionId: id } : temporary ? { ephemeral: true } : {});
      if (confirmDraft && source.text === previousDraft) { source.text = ''; source.literal = false; }
      if (confirmDraft && source.attachments === previousAttachments) source.attachments = [];
      if (choice !== target) return false;
      showConversation(live, visit);
      return true;
    } catch (failure) {
      if (choice === target) {
        error = failure instanceof Error ? failure.message : String(failure);
        // A return request may beat the catalog update that invalidates its destination.
        if (id && inboxParent?.sessionId === id && error === 'Session not found') inboxParent = { sessionId: null, temporary: false };
      } else if (live.connected) connection.clearError();
      return false;
    } finally {
      switchingSession = false; destination = null;
      if (choice === target) choice = undefined;
    }
  }
  async function editTitle(id: string, title: string) {
    renameId = id;
    renameTitle = title;
    await tick();
    renameDialog.showModal();
    renameInput.select();
  }
  function renameSession(event: SubmitEvent) {
    event.preventDefault();
    const title = renameTitle.trim();
    if (!title || !ready) return;
    renameDialog.close();
    void request('session.rename', { sessionId: renameId, title });
  }
  async function deleteSession(id: string, title: string) {
    if (!await confirmAction(`Permanently delete “${title || 'Untitled session'}” and its implementation history? Any running work in this conversation will stop. Project files will be kept.`)) return;
    if (id === (live.info.discussion_id || live.session?.id) && !await navigate(null)) return;
    const reply = await deleteConfirmedSession(id);
    if (reply) await offerWorktreeCleanup([reply]);
  }
  async function deleteConfirmedSession(id: string) {
    const reply = await request('session.delete', { sessionId: id, stopRunning: true });
    if (reply?.type === 'session.deleted' && reply.sessionId === id) return reply;
  }
  async function offerWorktreeCleanup(deleted: Payload[]) {
    const groups = deleted.flatMap(reply => Array.isArray(reply.createdWorktrees) ? reply.createdWorktrees : [])
      .filter(group => typeof group?.cleanup === 'string' && group.cleanup && Array.isArray(group.paths) && group.paths.length);
    if (!live.connected || !groups.length) return;
    // Both the cleanup tokens and the preview belong to this connection only.
    const queue = worktreeCleanups;
    if (deleted.some(reply => reply.requiresSlop)) {
      if (!await confirmAction('Switch to Slop to review worktrees created by the deleted conversation? Cancel to keep them.')) return;
      if (queue !== worktreeCleanups || !await changeMode('slop')) return;
    }
    if (mode === 'slop') queue.push(...groups);
  }
  async function decideDive(accepted: boolean) {
    if (!canDecideDive || !dive || blockSend()) return;
    const sessionId = dive.sessionId, validationId = diveValidation, source = composer, text = source.text;
    if (live.page.hasNewer) {
      if (!await request('session.history', { sessionId, direction: 'latest' })) return;
      if (!canDecideDive || dive?.sessionId !== sessionId || diveValidation !== validationId || source !== composer || source.text !== text) return;
    }
    // A decision comment is literal. Only ordinary sends can run commands or invoke skills.
    const reply = await request('dive.decide', { sessionId, validationId, mode, verdict: accepted ? 'accepted' : 'refused',
      ...(text.trim() && { text }) });
    if (reply?.type === 'message.accepted' && source.text === text) { source.text = ''; source.literal = false; }
  }
  async function send(quickResume = false) {
    if (modeChange) {
      const draft = composer, text = draft.text, files = draft.attachments;
      if (!await modeChange || composer !== draft || draft.text !== text || draft.attachments !== files) return;
    }
    if (readingFiles || frozenDiscussion || archived || navigation) return;
    if (!ready && (run || !canChooseSession)) return;
    if (quickResume && !canQuickResume) return;
    const source = composer, text = quickResume ? 'Resume' : source.text, submitted = source.attachments;
    if (run) {
      if (!canSendRun || !text.trim() || submitted.length || source.queued?.attachments.length || blockSend()) return;
      if (canQueueRun) return queueDraft(source);
      const { id: runId, sessionId, humanValidation } = run;
      const switchActivation = switchJob?.switchActivation;
      if (page.hasNewer && !await request('session.history', { sessionId, direction: 'latest' })) return;
      if (run?.id !== runId || (humanValidation && !canValidate) || source !== composer) return;
      // The submitted text is not an unsent draft when switching away from a job.
      if (!quickResume && source.text === text) source.text = '';
      const result = await request(humanValidation ? 'flow.chat' : 'flow.resume', { runId, sessionId, text, switchActivation });
      if (result?.type === 'message.accepted') {
        if (switchActivation) acceptedSwitches.set(sessionId, switchActivation);
      } else if (!quickResume) source.text = [text, source.text].filter(Boolean).join('\n');
      return;
    }
    const command = source.literal ? {} : parseCommand(text, live.info);
    if (!ready && command.local !== 'new' && command.local !== 'resume') return;
    if (command.error) { error = command.error; return; }
    if (command.local) {
      if (submitted.length && !['undo', 'redo'].includes(command.local)) { error = 'Remove attachments before running a local command.'; return; }
      const done = await localCommand(command.local, command.input);
      if (done && source.text === text && !['undo', 'redo'].includes(command.local)) source.text = '';
      return;
    }
    if (!canSend || blockSend()) return;
    if (working) return queueDraft(source);
    const draft = { text, attachments: submitted, literal: source.literal };
    source.text = ''; source.attachments = []; source.literal = false;
    if (!await submitMessage(draft, !implementing)) Object.assign(source, mergeDrafts(draft, source));
  }
  async function queueDraft(source: ComposerDraft) {
    const { text, attachments } = source;
    const draft = { text, attachments, literal: !!run || source.literal };
    const next = source.queued ? mergeDrafts(source.queued, draft) : draft;
    try {
      const payload = messageWithAttachments(next.text, next.attachments);
      if (run || (live.info.message_queue && (!live.summary || live.summary.automatic))) {
        const parsed = next.literal ? {} : parseCommand(next.text, live.info);
        if (parsed.error || parsed.local) { error = parsed.error || 'A pending message cannot run a local command.'; return; }
        const revision = queueRevision;
        const result = await request('message.queue', { ...payload, previousQueueId: source.queued?.queueId ?? '',
          interpretCommands: !next.literal, ...(parsed.skills ? { skills: parsed.skills } : {}) });
        if (!result || 'queueError' in result) return;
        // A shared update can already have consumed or replaced this revision.
        if (!result.continued && revision === queueRevision) source.queued = { ...next, queueId: result.requestId };
      } else source.queued = next;
      if (source.text === text) { source.text = ''; source.literal = false; }
      if (source.attachments === attachments) source.attachments = [];
    } catch (failure) { error = String(failure); }
  }
  async function submitMessage(draft: PendingDraft, retractable = false) {
    const source = composer;
    const { text, attachments: submitted, literal } = draft;
    const command = literal ? {} : parseCommand(text, live.info);
    if (command.error || command.local) { error = command.error || 'A pending message cannot run a local command.'; return false; }
    let message: ReturnType<typeof messageWithAttachments>;
    try { message = messageWithAttachments(text, submitted); }
    catch (failure) { error = String(failure); return false; }
    if (live.page.hasNewer) {
      const refreshed = await request('session.history', { sessionId: live.session?.id, direction: 'latest' });
      if (!refreshed || source !== composer) return false;
    }
    if (navigation) return false;
    const result = await request('message.send', { ...message, mode: implementing ? 'sane' : mode,
      ...(!live.session && newConversation),
      ...(retractable ? { retractable: true } : {}), ...(command.skills ? { skills: command.skills } : {}) });
    if (!result || !['session.created', 'message.accepted'].includes(result.type)) return false;
    if (result.type === 'session.created') {
      const id = result.session.id;
      if (inboxParent?.sessionId === null) inboxParent = { ...inboxParent, sessionId: id };
      if (composerDrafts.get('') === source) {
        composerDrafts.delete('');
        composerDrafts.set(id, source);
      }
    }
    if (retractable && result.retractMs > 0 && composerSession && source === composer) {
      retraction = { draft, sessionId: composerSession, requestId: result.requestId, messageId: `outgoing:${result.requestId}`,
        deadline: performance.now() + Math.min(result.retractMs, 5000) };
    }
    return true;
  }
  function changeMode(value: 'sane' | 'slop') {
    if (modeChange) return modeChange;
    const state = connection.state, id = live.session?.id;
    const current = () => connection.state === state && live.session?.id === id;
    error = ''; connection.clearError();
    modeChange = connection.request('mode.set', { mode: value }).then(result => {
      if (!current() || result.type !== 'mode.updated' || result.mode !== value) return false;
      mode = result.mode;
      return true;
    }).catch(failure => {
      if (current()) error = failure instanceof Error ? failure.message : String(failure);
      return false;
    }).finally(() => { modeChange = null; });
    return modeChange;
  }
  async function objective(objectiveId: string, branchId: string) {
    const defaults = implementationDefaults();
    const result = await request(branchId ? 'implementation.view' : 'implementation.open', {
      sessionId: live.info.discussion_id || live.session?.id, ...(branchId ? { branchId } : { objectiveId }) });
    if (!result) return;
    tab = 'implement'; previewLoaded = false;
    if (branchId) return;
    pace = defaults.pace;
    if (defaults.plan === 'auto') await request('implementation.auto_plan', { sessionId: live.session?.id, pace });
    else await request('message.send', { text: 'Implementation plan request', mode: 'sane', implementation_request: true });
  }
  async function discussion() {
    if (!canBrowse) return;
    if (!implementing) { tab = 'discussion'; return; }
    if (ready && complete && !archived) {
      if (await request('implementation.close', { sessionId: live.info.discussion_id })) tab = 'discussion';
      return;
    }
    tab = 'discussion'; previewFailed = false;
    if (ready && ((archived && !live.info.active_implementation_id) || (!live.implementation && !working))) {
      await attachDiscussion();
    }
  }
  async function attachDiscussion() {
    const sessionId = live.info.discussion_id, branchId = live.session?.id;
    const result = await request('implementation.view', { sessionId });
    if (!result) { previewFailed = true; return; }
    // A switch back during this transfer still needs the branch attached, not just its tab selected.
    if (inChat && tab === 'implement' && branchId) {
      await request('implementation.view', { sessionId, branchId });
    }
  }
  // Select the tab synchronously. A late preview only fills its own history, never selects it.
  $effect(() => {
    if (frozenDiscussion && inChat && canSwitch && !previewLoaded && !previewFailed && live.info.discussion_id)
      untrack(() => void loadDiscussion());
  });
  async function loadDiscussion() {
    const sessionId = live.info.discussion_id;
    const result = await request('session.history', { sessionId, direction: 'latest' });
    if (sessionId !== live.info.discussion_id) return;
    if (!result) { previewFailed = true; return; }
    preview = result.records; previewPage = result.header.page; previewLoaded = true;
  }
  async function paginate(direction: string) {
    if (!ready || !live.session) return false;
    const discussionPage = frozenDiscussion;
    const result = await request('session.history', { sessionId: frozenDiscussion ? live.info.discussion_id : live.session?.id,
      direction, ...(direction !== 'latest' ? { anchor: direction === 'before' ? page.first : page.last } : {}) });
    if (result && discussionPage) { preview = result.records; previewPage = result.header.page; }
    return !!result;
  }
  function annotatePreview(source: string, filename: string) {
    if (!fileKey || filePreview?.fileKey !== fileKey || filePreview.sessionId !== composerSession) return;
    editingImage = { source, filename, draft: composer, previewKey: fileKey };
    filePreview = undefined;
  }
  function annotateAttachment(target: ImageAttachment) {
    attachmentDetail = null;
    const { source, filename } = target.annotation ?? { source: imageUrl(target), filename: target.name };
    editingImage = { source, filename, draft: composer, target };
  }
  async function saveAnnotation(edit: AnnotationEdit, strokes: Annotation, file: File) {
    try {
      const [image] = await readAttachments([file], [], 'image');
      if (edit !== editingImage || composer !== edit.draft || (edit.previewKey && edit.previewKey !== fileKey) ||
          draftDisabled || !inChat || run || child || archived || navigation || frozenDiscussion || inspecting || switchingSession)
        return 'The original conversation is unavailable. Reopen the image to try again.';
      composer.attachments = annotatedDraft(composer.text, composer.attachments, image, edit, strokes, edit.target);
      editingImage = undefined;
      error = '';
      await tick();
      if (composer === edit.draft) document.getElementById('live-draft')?.focus();
      return null;
    } catch (failure) { return failure instanceof Error ? failure.message : String(failure); }
  }
  function chooseAttachments(input: HTMLInputElement, kind: 'image' | 'file') {
    if (input.files?.length) void attachFiles(input.files, kind);
    input.value = '';
  }
  async function attachFiles(list: FileList, from: 'image' | 'file' | 'clipboard' = 'file') {
    if (readingFiles) return;
    const source = composer;
    readingFiles = true;
    error = '';
    try {
      const additions = await readAttachments(list, [], from);
      const next = [...source.attachments, ...additions];
      messageWithAttachments(source.text, next); source.attachments = next;
    } catch (failure) { error = String(failure); }
    finally { readingFiles = false; }
  }
  function paste(event: ClipboardEvent) {
    const files = event.clipboardData?.files;
    if (files?.length) { event.preventDefault(); void attachFiles(files, 'clipboard'); return; }
    const text = event.clipboardData?.getData('text/plain') ?? '';
    if (text.length > 1000 || text.split('\n').length > 8) {
      event.preventDefault();
      const item: Attachment = { id: crypto.randomUUID(), kind: 'text', pasted: true, text, name: `Pasted text (${text.split('\n').length} lines)`, size: new TextEncoder().encode(text).length };
      try { messageWithAttachments(composer.text, [...composer.attachments, item]); composer.attachments = [...composer.attachments, item]; } catch (failure) { error = String(failure); }
    } else if (!composer.text.trim() && text.trimStart().startsWith('/')) composer.literal = true;
  }
  async function cancel() {
    if (await confirmAction('Cancel the current execution? Partial effects may already exist.')) void request('execution.cancel');
  }
  function settingsPage(section: string) {
    settingsSection = section;
    settingsDialog.querySelector('.settings-body')?.scrollTo(0, 0);
  }
  function openSettings(section = live.providerAuth ? 'providers' : 'general') {
    settingsPage(section);
    if (!settingsDialog.open) { settings = true; settingsDialog.showModal(); }
  }
  function openDaemonDialog() {
    daemonMode = remoteDaemon ? 'remote' : 'local'; daemonUrl = daemonToken = daemonNotice = '';
    selectingDaemon = true;
  }
  function closeDaemonDialog() { daemonToken = ''; selectingDaemon = false; }
  async function switchDaemon(event: SubmitEvent) {
    event.preventDefault();
    if (managedView || daemonConnecting) return;
    if (working || implementing || busy) { daemonNotice = 'Finish the current operation before switching daemons.'; return; }
    if (hasDrafts() && !await confirmAction('Switch daemons and discard unsent drafts and attachments?')) return;
    daemonConnecting = true; daemonNotice = '';
    const remote = daemonMode === 'remote';
    const body = JSON.stringify({ client: identity, mode: daemonMode,
      ...(remote ? { url: daemonUrl.trim(), token: daemonToken } : {}) });
    daemonToken = '';
    try {
      const response = await fetch('/host/daemon', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body,
        signal: AbortSignal.timeout(30000) });
      if (!response.ok) { daemonNotice = await response.text(); return; }
      if (remote) sessionStorage.setItem('sos.web.remote', '1');
      else sessionStorage.removeItem('sos.web.remote');
      rememberSession('');
      sessionStorage.removeItem(RESUME_KEY);
      switchingDaemon = reloadConfirmed = true;
      location.reload();
    } catch { daemonNotice = 'The daemon switch could not be confirmed. Select a daemon to reconnect.'; }
    finally { if (!switchingDaemon) daemonConnecting = false; }
  }
  async function localCommand(name: string, input = '') {
    if (unavailableCommands.includes(name)) { error = `/${name} is not available in a completed dive.`; return false; }
    if (name === 'daemon') {
      if (managedView) { error = 'This web app is connected to your portal daemon.'; return false; }
      if (working || implementing) { error = 'Finish the current operation before switching daemons.'; return false; }
      openDaemonDialog();
    } else if (name === 'connect') openSettings('providers');
    else if (name === 'permissions') openSettings('permissions');
    else if (['model', 'mcps', 'resume'].includes(name)) feature = name;
    else if (name === 'btw') {
      if (!live.session) { error = 'Start a principal conversation before using /btw.'; return false; }
      const continuation = /^(btw-[1-9][0-9]*)\s+([\s\S]+)$/.exec(input);
      if (input) {
        if (/^btw-[1-9][0-9]*$/.test(input)) { error = 'Add a message after the BTW branch ID.'; return false; }
        if (blockSend()) return false;
        const result = await request('btw.send', { sessionId: live.session.id, text: continuation?.[2] ?? input, ...(continuation ? { branchId: continuation[1] } : {}) });
        if (!result) return false;
        btwBranch = result.branchId;
      } else btwBranch = '';
      feature = 'btw';
    } else if (name === 'compact' || name === 'recap') {
      if (working || !live.session) { error = 'This command requires an idle attached conversation.'; return false; }
      if (name === 'recap') recapIdle.markRequested();
      return !!await request(`session.${name}`);
    } else if (name === 'new') return await navigate(null);
    else if (['worktree', 'walkthrough', 'undo', 'redo'].includes(name)) {
      if ((working && name !== 'worktree') || !ready) { error = `Wait for the current operation to finish before using /${name}.`; return false; }
      if (name === 'worktree' && newConversation) { error = 'Send the first message before switching worktrees.'; return false; }
      if (name === 'worktree') worktreesOpen = true;
      else if (name === 'walkthrough') walkthroughOpen = true;
      else return navigateTurn(name as 'undo' | 'redo', undefined, true);
    }
    return true;
  }
  async function disconnect() {
    if (!ready) return;
    if (await confirmAction('Disconnect this web integration? Its active execution will be cancelled. Other clients are unaffected.')) {
      settingsDialog.close(); rememberSession(''); connection.release();
    }
  }
  function questionChoice(option: string | { label: string }) {
    const label = typeof option === 'string' ? option : option.label;
    // Protocol 7 carries option labels, not a separate recommendation field.
    const match = /^(.*?)\s*\(recommended\)\s*$/is.exec(label);
    const recommended = !!match?.[1].trim();
    return { label: recommended ? match![1].trimEnd() : label, recommended };
  }
  async function navigateTurn(direction: 'undo' | 'redo', anchor?: string, typedCommand = false) {
    if (!canNavigateTurn) return false;
    const sessionId = live.session?.id;
    const replaceDraft = composer.attachments.length || (composer.text && !(typedCommand && !composer.literal && composer.text.trim() === `/${direction}`));
    const confirmation = anchor ? 'Undo this turn and all later turns, including supported file changes?' :
      replaceDraft ? 'Replace the current draft and attachments by navigating this turn?' : '';
    if (confirmation && !await confirmAction(confirmation + (anchor && replaceDraft ? ' This also replaces your current draft and attachments.' : ''))) return false;
    if (!canNavigateTurn || live.session?.id !== sessionId) return false;
    const source = composer, previousDraft = source.text, previousAttachments = source.attachments;
    const result = await request(`session.${direction}`, anchor ? { sessionId, anchor } : {});
    if (!result) return false;
    if (source.text === previousDraft) {
      source.text = direction === 'undo' ? result.draft.text : '';
      source.literal = direction === 'undo';
    }
    if (source.attachments === previousAttachments) source.attachments = direction === 'undo' ? result.draft.attachments : [];
    mode = executionMode(live);
    preview = []; previewLoaded = false;
    if (result.navigationWarning) error = result.navigationWarning;
    return true;
  }
  async function forkTurn(anchor: string) {
    if (!canNavigateTurn && !(run && ready && live.running)) return;
    if (await request('session.fork', { sessionId: live.session?.id, anchor })) {
      sidebarOpen = false;
      preview = []; previewLoaded = false;
      tab = 'discussion';
    }
  }
  function composerKey(event: KeyboardEvent) {
    if (event.repeat && event.key === 'Enter' && !event.shiftKey) { event.preventDefault(); return; }
    if (suggestions?.handleKey(event) || event.isComposing) return;
    if (event.key === 'Enter' && !event.shiftKey && !event.ctrlKey && !event.metaKey && !event.altKey) {
      event.preventDefault(); void send();
    } else if (event.key === 'j' && event.ctrlKey && !event.metaKey && !event.altKey) {
      event.preventDefault(); const field = event.target as HTMLTextAreaElement;
      field.setRangeText('\n', field.selectionStart, field.selectionEnd, 'end'); composer.text = field.value;
    }
  }
  function keydown(event: KeyboardEvent) {
    if (event.defaultPrevented || event.isComposing || event.metaKey || event.altKey) return;
    if (event.repeat && !event.shiftKey && ['Enter', 'Tab', 'Escape'].includes(event.key)) { event.preventDefault(); return; }
    const target = event.target as HTMLElement;
    if (overlayOwnsKeys()) {
      if (!editable(target) && !event.ctrlKey && ['ArrowLeft', 'ArrowRight'].includes(event.key)) {
        const actions = target.closest('.dialog-actions');
        if (actions) { event.preventDefault(); moveChoice(actions, event.key === 'ArrowLeft' ? -1 : 1); }
      }
      return;
    }
    if (event.ctrlKey && event.key === 'q') { event.preventDefault(); if (!event.repeat) void disconnect(); return; }
    if (!inChat) return;
    if (event.key === 'Escape' && (selecting || filtering)) {
      event.preventDefault();
      if (!busy) selectMode(false);
      return;
    }
    if (event.key === 'Enter' && target.closest('.session-sidebar, .dive-heading, .dive-toolbar, .dive-link, .dive-pane button')) return;
    if (filePreview && event.key === 'Escape' && document.fullscreenElement) return;
    if (filePreview && event.key === 'Escape') { event.preventDefault(); closePreview(); return; }
    if (desktop.expanded && event.key === 'Escape') { event.preventDefault(); closeDesktop(); return; }
    if (target.closest('.image-dock') || (event.key === 'Enter' && target.closest('[data-workspace-preview], [data-open-screenshot]'))) return;
    if (child) {
      if (event.key === 'Escape') { event.preventDefault(); backToParent(); }
      else if (event.key === 'PageUp' || event.key === 'PageDown') {
        event.preventDefault(); pageScroll(document.querySelector('.subsession-reader:not([inert]) .reading-pane'), event.key === 'PageUp' ? -1 : 1);
      }
      return;
    }
    if (showPeers && !event.ctrlKey) {
      if (event.key === 'Escape') {
        event.preventDefault();
        diveTab = 'discussion';
        document.getElementById('dive-tab-discussion')?.focus();
      } else if (event.key === 'PageUp' || event.key === 'PageDown') {
        event.preventDefault(); pageScroll(document.querySelector('.dive-pane'), event.key === 'PageUp' ? -1 : 1);
      }
      return;
    }
    if (inspecting && !target.closest('.implementation-attention')) { inspection?.handleKey(event); return; }
    if (live.question?.type === 'bash_prompt.requested') {
      if (event.key === 'Escape' && !event.ctrlKey) { event.preventDefault(); bashPrompt?.cancel(); }
      return;
    }
    if (live.permission || live.question) {
      const card = document.querySelector(live.permission ? '[aria-label="Permission requested"]' : '[aria-label="Question"]');
      if (!ready || editable(target) || event.ctrlKey) return;
      if (target.closest('.ds-disclosure-toggle')) return;
      if (target.closest('.permission-body') && event.key !== 'Escape') return;
      const actions = card?.querySelector('.actions') ?? null;
      if (['ArrowLeft', 'ArrowUp', 'ArrowRight', 'ArrowDown'].includes(event.key)) {
        event.preventDefault(); moveChoice(actions, ['ArrowLeft', 'ArrowUp'].includes(event.key) ? -1 : 1);
      } else if (event.key === 'Enter' && !card?.contains(target)) {
        event.preventDefault(); actions?.querySelector<HTMLButtonElement>('button:not(:disabled)')?.focus();
      } else if (event.key === 'Escape') {
        event.preventDefault();
        if (live.permission) void request('permission.reply', { permissionId: live.permission.permissionId, decision: 'no' });
        else void request('question.reject', { questionId: live.question?.questionId });
      }
      return;
    }
    if (inspecting) { inspection?.handleKey(event); return; }
    if (event.ctrlKey) return;
    if (event.key === 'PageUp' || event.key === 'PageDown') {
      event.preventDefault(); pageScroll(document.querySelector('.reading-pane'), event.key === 'PageUp' ? -1 : 1);
    } else if (event.key === 'Escape' && activeExecution && ready && !frozenDiscussion) {
      event.preventDefault(); void cancel();
    } else if (event.key === 'Tab' && !event.shiftKey && target.id === 'live-draft' && !implementing && !live.running && ready) {
      event.preventDefault(); void changeMode(mode === 'sane' ? 'slop' : 'sane');
    }
  }
</script>

<svelte:document onvisibilitychange={foreground} />
<svelte:window onkeydown={keydown} onbeforeunload={beforeUnload} onpagehide={pageHide} onpageshow={pageShow}
  onfocus={foreground} onfocusin={event => focused = event.target as HTMLElement} />
<main class="native-shell live-shell"
  class:sidebar-busy={live.connected && !updateBlocked && (!ready || readingFiles)}>
  <ConfirmDialog />
  {#if retentionOpen && retention}
    <RetentionDialog {connection} {ready} saved={retention} automaticError={live.flows.retentionError} onclose={() => retentionOpen = false} />
  {/if}
  {#if sharingFlowId !== null}
    <FlowSharingDialog flowId={sharingFlowId} {connection} {ready} onclose={() => sharingFlowId = null} onImported={selectFlow} />
  {/if}
  {#if removingFlow}
    <FeatureDialog title="Delete flow?" {busy} showClose={false} onclose={() => removingFlowId = ''}>
      {#if removingFlow.crewmateId}<p>Crewmate: {flowOwner(removingFlow)}</p>{/if}
      <p>This permanently deletes “{removingFlow.name}” and all its jobs, tasks and pending triggers. Conversations are kept.</p>
      {#if !busy && removalBlock(removingFlow)}<p role="alert">{removalBlock(removingFlow)}</p>{/if}
      {#if error}<Notice title={error} tone="error" />{/if}
      {#snippet actions()}
        <Button disabled={busy} onclick={() => removingFlowId = ''}>Cancel</Button>
        <button type="button" class="icon-control trash" aria-label="Delete flow" title="Delete flow"
          disabled={!ready || removingFlow.canDelete !== true} onclick={removeFlow}><Icon name="trash" /></button>
      {/snippet}
    </FeatureDialog>
  {/if}
  {#snippet selectionNotice()}
    {#if batchNotice}
      <div class="selection-notice"><Toast message={batchNotice} onclose={() => batchNotice = ''} /></div>
    {/if}
  {/snippet}
  {#if !allSessions}{@render selectionNotice()}{/if}
  <dialog bind:this={deletingSelection} use:modal class="ds-modal selection-delete" aria-labelledby="delete-selection-title">
    <h2 id="delete-selection-title">Delete {selectionLabel}?</h2>
    <p>Any running work will stop. The selected conversations and their implementation history will be permanently deleted. Project files will be kept.</p>
    <div class="dialog-actions">
      <Button onclick={() => deletingSelection.close()}>Cancel</Button>
      <Button class="delete-confirm" disabled={!canEditSelection} onclick={() => applySelection('delete')}>Delete</Button>
    </div>
  </dialog>
  {#snippet tagChips(tags: string[], label: string, remove: (tag: string) => void)}
    {#if tags.length}
      <div class="tag-chips">
        {#each tags as tag (tag)}
          <Button aria-label={`${label}: ${tag}`} onclick={() => remove(tag)}><span>{tag}</span><Icon name="close" size="xs" /></Button>
        {/each}
      </div>
    {/if}
  {/snippet}
  {#snippet tagSuggestions(chosen: string[], pending: string, add: (tag: string) => void, filter = false)}
    {@const options = availableTags.filter(tag => !chosen.includes(tag) && tag.toLowerCase().startsWith(pending.toLowerCase()))}
    {#if options.length}
      <div class="tag-chips tag-suggestions" role="group" aria-label="Suggested tags">
        {#each options as tag (tag)}
          <Button variant="ghost" aria-label={`Add tag: ${tag}`} onclick={() => add(tag)}><span>{tag}</span><Icon name="plus" size="xs" /></Button>
        {/each}
      </div>
    {:else if filter}
      <p class="session-search-empty secondary" role="status">No matching tags</p>
    {/if}
  {/snippet}
  <dialog bind:this={tagsDialog} use:modal class="ds-modal tag-editor" aria-labelledby="tags-title" oncancel={event => { if (busy) event.preventDefault(); }}>
    <form class="daemon-form" onsubmit={submitTags}>
      <h2 id="tags-title">{taggingId ? 'Tags' : `Tag ${selectionLabel}`}</h2>
      <fieldset disabled={busy}>
        <label>Add tags <input bind:this={tagInput} autocomplete="off" autocapitalize="none" spellcheck="false"
          bind:value={() => pendingTag, typeTags} /></label>
        <p class="secondary">Press Space after each tag.{!taggingId ? ' Existing tags will be kept.' : ''}</p>
        {@render tagChips(draftTags, 'Remove tag', tag => draftTags = draftTags.filter(t => t !== tag))}
        {#if hasLocalTags}<p class="secondary">Includes tags from this browser. Save to share them on this daemon.</p>{/if}
        {@render tagSuggestions(draftTags, pendingTag, tag => { draftTags = [...draftTags, tag]; pendingTag = ''; tagInput.focus(); })}
      </fieldset>
      {#if !live.info.session_tags}<p role="alert">Update the daemon to save tags.</p>
      {:else if tagError}<p role="alert">{tagError}</p>{/if}
      <div class="dialog-actions">
        <Button disabled={busy} onclick={() => tagsDialog.close()}>Cancel</Button>
        <Button type="submit" disabled={!ready || !live.info.session_tags || (!taggingId && (!selected.length || (!draftTags.length && !pendingTag.trim())))}>{taggingId ? 'Save' : 'Apply'}</Button>
      </div>
    </form>
  </dialog>
  <dialog bind:this={renameDialog} use:modal class="ds-modal" aria-label="Rename session">
    <form class="daemon-form" onsubmit={renameSession}>
      <h2>Rename session</h2>
      <label>Session title <input bind:this={renameInput} bind:value={renameTitle} required /></label>
      <div>
        <Button type="submit" disabled={!ready || !renameTitle.trim()}>Save</Button>
        <Button type="button" onclick={() => renameDialog.close()}>Cancel</Button>
      </div>
    </form>
  </dialog>
  <ConnectionDialog phase={connectionPhase}
    ondismiss={recoveringHere && recoveryFailed ? () => { recoveryDetails = false; resumeSwitch?.(false); } : undefined}
    error={live.error} onretry={retryConnection} onselect={managedView ? undefined : openDaemonDialog} onback={closeDaemonDialog}>
    <form class="daemon-form daemon-selection" onsubmit={switchDaemon}>
      <h2>Daemon connection</h2>
      <label>Connection <select bind:value={daemonMode}>
        <option value="local">Local</option><option value="remote">Remote</option>
      </select></label>
      {#if daemonMode === 'remote'}
        <label>WebSocket URL <input type="url" placeholder="wss://daemon.example.com/sos" maxlength="270" bind:value={daemonUrl} required /></label>
        <label>Bearer token <input type="password" placeholder="Enter token" autocomplete="off" maxlength="256" bind:value={daemonToken} required /></label>
      {/if}
      {#if daemonNotice}<p role="alert">{daemonNotice}</p>{/if}
      <div class="dialog-actions">
        <Button variant="ghost" onclick={closeDaemonDialog}>Back</Button>
        <Button type="submit" variant="primary">Connect</Button>
      </div>
    </form>
  </ConnectionDialog>
  {#if feature === 'mcps'}<McpsDialog {connection} initialAuth={live.mcpAuth} onclose={() => feature = ''} />
  {:else if feature === 'model' || feature === 'context'}<ModelsDialog {connection} info={live.info} editContext={feature === 'context'} onclose={() => feature = ''} />
  {:else if feature === 'resume'}<ResumeDialog {connection} sessions={catalog} workspace={live.info.workspace} {navigate} onclose={() => feature = ''} />
  {:else if feature === 'btw'}<BtwDialog {connection} {live} {sendTimer} {blockSend} bind:branchId={btwBranch} bind:drafts={btwDrafts} onclose={() => feature = ''} />{/if}
  {#if editingImage}
    {@const edit = editingImage}
    <AnnotationEditor source={edit.source} filename={edit.filename} previous={edit.target?.annotation?.strokes}
      onCancel={() => editingImage = undefined} onSave={(strokes, file) => saveAnnotation(edit, strokes, file)} />
  {:else if attachmentDetail}
    <AttachmentDialog attachment={attachmentDetail} onAnnotate={annotateAttachment} onclose={() => attachmentDetail = null} />
  {/if}
  {#if worktreesOpen}
    <WorktreeDialog {connection} info={live.info} {mode} onclose={() => worktreesOpen = false} onerror={message => error = message} />
  {:else if worktreeCleanups.length}
    {#key worktreeCleanups[0].cleanup}
      <WorktreeDialog {connection} info={live.info} {mode} cleanup={worktreeCleanups[0]}
        onclose={() => worktreeCleanups.shift()} onerror={message => error = message} />
    {/key}
  {/if}
  {#if foldersOpen}<FolderDialog {connection} {workspace} {mode} onclose={() => foldersOpen = false} onerror={message => error = message} />{/if}
  {#if walkthroughOpen}<WalkthroughDialog {connection} onclose={() => walkthroughOpen = false} />{/if}
  <dialog bind:this={settingsDialog} use:modal class="settings-dialog" aria-labelledby="settings-title"
    onbeforetoggle={event => { if (event.newState === 'closed') settings = false; }}
    onclose={() => { if (!settingsDialog.open) settings = false; }}
    onclick={event => {
      if (event.target !== settingsDialog) return;
      const box = settingsDialog.getBoundingClientRect();
      if (event.clientX < box.left || event.clientX > box.right || event.clientY < box.top || event.clientY > box.bottom) settingsDialog.close();
     }}>
    <header class="settings-header">
      <h2 id="settings-title">Settings</h2>
      <button type="button" class="icon-control" aria-label="Close settings" onclick={() => settingsDialog.close()}>
        <Icon name="close" />
      </button>
    </header>
    <div class="settings-layout">
      <nav class="settings-nav" aria-label="Settings sections">
        {#each [{ id: 'general', label: 'General' }, { id: 'permissions', label: 'Permissions' }, { id: 'memory', label: 'Memory' }, { id: 'providers', label: 'Providers' }] as section}
          <button type="button" aria-current={settingsSection === section.id ? 'page' : undefined}
            aria-controls="settings-content" onclick={() => settingsPage(section.id)}>
            {#if section.id === 'memory'}<Icon name="book" />{/if}{section.label}
          </button>
        {/each}
      </nav>
      <div class="settings-body" id="settings-content">
        {#if settings && (error || live.error)}<StatusBox error title={error || live.error} />{/if}
        {#if settingsSection === 'general'}
          <section class="settings-section" aria-label="General">
            <div class="settings-row settings-shortcuts">
              <div class="settings-copy"><h4>Keyboard help</h4><p>Show shortcut hints at the bottom of this page. Shortcuts stay active when hidden.</p></div>
              <Choice kind="switch" label="Show keyboard shortcuts" bind:checked={showKeyboardHelp} />
            </div>
            {#if settings && live.info.subsessions_enabled !== undefined}
              <SubsessionSettings {connection} {ready} info={live.info} />
            {/if}
            <div class="settings-row">
              <div class="settings-copy"><h4>MCP servers</h4><p>Connect external tools and control which are enabled.</p></div>
              <Button disabled={!ready} onclick={() => { settingsDialog.close(); feature = 'mcps'; }}>MCP servers<Icon name="chevronRight" size="sm" /></Button>
            </div>
          </section>
        {:else if settings && settingsSection === 'permissions'}
          {#if ready}<PermissionsDialog inline {connection} info={live.info} onclose={() => settingsDialog.close()} />
          {:else}<p class="secondary">Permissions are unavailable while SOS is reconnecting or busy.</p>{/if}
        {:else if settings && settingsSection === 'memory'}
          {#if live.info.memoryMode === undefined}<p class="secondary">Update the daemon to use memory.</p>
          {:else}
            {#key workspace}<MemorySettings {connection} {ready} repository={git?.path === workspace ? git?.repository : ''} />{/key}
          {/if}
        {:else if settings && settingsSection === 'providers'}
          {#if ready}<ProvidersDialog inline {connection} managed={!!managedView} initialAuth={live.providerAuth} currentProvider={live.info.provider} onclose={() => settingsDialog.close()}
            onselected={() => { tab = 'discussion'; preview = []; }} />
          {:else}<p class="secondary">Providers are unavailable while SOS is reconnecting or busy.</p>{/if}
        {/if}
      </div>
    </div>
  </dialog>
  {#if implementationSettings}<ImplementationSettings onclose={() => implementationSettings = false} />{/if}
  {#snippet selection()}
    {#if selecting}
      <div class="selection-actions">
        <span aria-live="polite">{selected.length} selected</span>
        <div class="selection-tools">
          <button class="icon-control selection-tag" aria-label="Tag selected conversations" title="Tag selected conversations"
            disabled={!canEditSelection || !live.info.session_tags} onclick={() => editTags()}><Icon name="tag" /></button>
          <button class="icon-control selection-trash" aria-label="Delete selected conversations" title="Delete selected conversations"
            disabled={!canEditSelection} onclick={() => deletingSelection.showModal()}><Icon name="trash" /></button>
        </div>
        <button class="icon-control selection-cancel" aria-label="Cancel selection" title="Cancel selection" disabled={busy} onclick={() => selectMode(false)}><Icon name="close" /><span>Cancel</span></button>
      </div>
      {#if batchError}<p class="selection-error" role="alert">{batchError}</p>{/if}
    {/if}
    {#if allSessions}{@render selectionNotice()}{/if}
  {/snippet}
  {#snippet sessionActions()}
    {#if !selecting}
      <IconMenu class="conversation-actions" label="Conversation actions" title="Conversation actions" align="end" disabled={!ready}
        items={[
          { label: 'Filter by tag', icon: 'tag', onselect: showFilter },
          { label: 'Select', icon: 'select', onselect: () => selectMode(true) },
        ]}><Icon name="more" /></IconMenu>
    {/if}
  {/snippet}
  {#snippet sessionFilters()}
    {#if filtering}
      <form class="session-filters tag-editor" onsubmit={event => { event.preventDefault(); applyFilter(splitTags(filterText)); }}>
        <input class="session-search" bind:this={filterInput} aria-label="Filter by tag" placeholder="Filter by tag" autocapitalize="none" autocomplete="off" spellcheck="false"
          value={filterText} oninput={event => {
            filterText = event.currentTarget.value;
            if (/\s$/.test(filterText)) applyFilter(splitTags(filterText));
          }} />
        <button type="button" class="icon-control" aria-label="Clear tag filter" onclick={() => { filtering = false; filterText = ''; tagFilter = []; }}><Icon name="close" /></button>
      </form>
      {@render tagSuggestions(tagFilter, filterText, tag => applyFilter([tag]), true)}
    {/if}
    {@render tagChips(tagFilter, 'Remove filter', tag => tagFilter = tagFilter.filter(t => t !== tag))}
  {/snippet}
  {#snippet sessionRow(session: Payload, pinned: boolean, popup = false)}
    {@const prefix = popup ? 'all-session' : 'session'}
    {@const attached = session.id === attachedId}
    {@const current = session.id === currentSessionId}
    {@const activity = live.sessionActivity[session.id]}
    {@const openElsewhere = !attached && !!activity?.openedBy}
    {@const exclusive = openElsewhere && !live.info.shared_sessions}
    {@const active = !!activity?.working || (attached && working)}
    {@const unseen = !current && !openElsewhere && session.unseenCompletion}
    {@const waiting = activity?.waitingFor === 'permission' ? 'Approval needed' : activity?.waitingFor === 'question' ? 'Reply needed' : activity?.waitingFor === 'bash_prompt' ? 'Input needed' : ''}
    {@const expiry = session.ephemeral && !openElsewhere && !current ? activity?.expiry : undefined}
    {@const signal = waiting ? 'waiting' : active ? 'working' : unseen ? 'unseen' : expiry != null ? 'sail' : undefined}
    {@const status = [openElsewhere ? `Open in another integration (${activity.openedBy})` : '', waiting || (active ? 'Working' : '')].filter(Boolean).join(' · ')}
    {@const description = [session.ephemeral ? 'Temporary chat' : '', status || (unseen ? 'Finished while away' : signal === 'sail' ? 'Deletion countdown' : '')].filter(Boolean).join(' · ')}
    {@const title = session.title || 'Untitled session'}
    {#if selecting}
      <label class="recent-session-row recent-session selectable-session" class:open-elsewhere={openElsewhere} title={status || title}>
        <input type="checkbox" disabled={!ready || readingFiles || (openElsewhere && !selected.includes(session.id))} checked={selected.includes(session.id)}
          onchange={event => selected = event.currentTarget.checked ? [...selected, session.id] : selected.filter(id => id !== session.id)} />
        <span class="selection-check"><Icon name="check" size="sm" /></span>
        <span class="recent-session-title">{title}</span>
      </label>
    {:else}
      <div class="recent-session-row" class:pinned class:departing={openElsewhere && activity === departingActivity}
        data-activity={signal} out:expireRow|global={() => !catalog.some(item => item.id === session.id)}>
        <button class="recent-session" class:open-elsewhere={openElsewhere} class:exclusive
          disabled={!canChooseSession || exclusive} title={[session.title, description].filter(Boolean).join(' · ')}
          aria-describedby={description ? `${prefix}-status-${session.id}` : undefined}
          aria-current={current ? 'page' : undefined}
          onclick={() => {
            if (popup && (attached || current)) sessionsDialog?.close();
            const item = live.flows.runs.find(run => run.sessionId === session.id);
            if (item) void openRun(item);
            else if (attached && !switchingSession && !live.restoring) selectFlow(null);
            else void navigate(session.id);
          }}>
          {#if signal}
            <span class="session-signal" aria-hidden="true" in:signalMotion out:signalMotion>
              {#key signal}
                <span class="signal-icon" in:swapSignal={-8} out:swapSignal={10}>
                  {#if signal === 'working'}
                    <LoadingBuoy active={live.connected} />
                  {:else if signal === 'sail'}
                    <span class="session-sail" use:sail={{ expiry: expiry!, active: live.connected }}></span>
                  {:else}
                    <span class="session-sprite" class:anchor={signal === 'unseen'} use:loop={{ kind: 'buoy', active: live.connected }}></span>
                  {/if}
                </span>
              {/key}
            </span>
          {/if}
          {#if session.ephemeral}<Icon name="temporaryChat" size="sm" />{/if}
          <span class="recent-session-title">{title}</span>
        </button>
        {#if description}<span hidden id={`${prefix}-status-${session.id}`}>{description}</span>{/if}
        <button id={`${prefix}-pin-${session.id}`} class="icon-control pin-session" class:unsupported={!live.info.session_pins} type="button"
          title={!live.info.session_pins ? 'Update the daemon to pin conversations' : pinned ? 'Unpin session' : 'Pin session'}
          disabled={!ready || !live.info.session_pins || openElsewhere}
          aria-label={`Pin session: ${title}`} aria-pressed={pinned}
          onclick={() => togglePin(session.id, pinned)}><Icon name="pin" size="sm" /></button>
        <IconMenu class="more-session" label={`More actions: ${title}`} title={status || 'More actions'} align="end" side={pinned ? 'top' : 'bottom'}
          disabled={!ready || readingFiles || openElsewhere} items={[
            { label: 'Rename', icon: 'pencil', onselect: () => editTitle(session.id, session.title ?? '') },
            { label: 'Tags', icon: 'tag', onselect: () => editTags(session) },
            { label: 'Delete', icon: 'trash', danger: true, onselect: () => deleteSession(session.id, session.title) },
        ]}><Icon name="more" /></IconMenu>
      </div>
    {/if}
  {/snippet}
  {#snippet newChatActions()}
    <div class="new-chat-actions">
      <Button class="sidebar-action" aria-label="New session" title="New session" disabled={!canChooseSession} onclick={() => navigate(null)}>
        <Icon name="newChat" />
        <span class="sidebar-label">New session</span>
      </Button>
      {#if live.info.temporary_chats}
        <Tooltip label="New temporary chat" align="end">
          <button type="button" class="icon-control temporary-chat" aria-label="New temporary chat" disabled={!canChooseSession} onclick={() => navigate(null, true)}>
            <Icon name="temporaryChat" />
          </button>
        </Tooltip>
      {/if}
    </div>
  {/snippet}
  {#if allSessions}
    <SessionsDialog bind:this={sessionsDialog} sessions={sessionLists.all} pins={pinnedSessions} tags={tagFilter}
      {sessionRow} actions={sessionActions} filters={sessionFilters} {selection} onclose={() => allSessions = false} />
  {/if}
  <Sidebar collapsed={sidebarCollapsed} open={sidebarOpen} id="session-sidebar">
    <h1 class="sidebar-brand"><img src={wordmark} alt="SOS" /><button class="icon-control desktop-sidebar-toggle" type="button" aria-label={sidebarCollapsed ? 'Expand sidebar' : 'Collapse sidebar'} aria-expanded={!sidebarCollapsed} onclick={() => sidebarCollapsed = !sidebarCollapsed}><Icon name="menu" /></button><button class="icon-control mobile-sidebar-close" type="button" aria-label="Close sessions" onclick={() => sidebarOpen = false}><Icon name="close" /></button></h1>
    <span class="web-version sidebar-label" class:with-portal-status={managedView} aria-label="Version">
      {version.current}{#if version.available}{' '}<span>[{version.available} available]</span>{/if}
    </span>
    {#if managedView}
      <div class="sidebar-portal-status" class:portal-connected={live.connected} role="status" title={portalStatus}>
        <Icon name="link" size="sm" /><span class="portal-status-label">{portalStatus}</span>
      </div>
    {/if}
    {#if selecting}
      {#if !allSessions}{@render selection()}{/if}
    {:else}
      {#if sidebarRail}{@render newChatActions()}{/if}
      {#if showFlowList}
        <div class="flow-heading">
          <h2 class="recents-heading" id="flows-heading">
            <FlowSignals running={flowMenu.some(item => item.running)} />
            <span class="recent-session-title">Flows</span>
          </h2>
          {#if retention}
            <Button variant="ghost" disabled={!ready} aria-haspopup="dialog" onclick={() => retentionOpen = true}>Retention</Button>
          {/if}
          {#if canShareFlows}
            <Button variant="ghost" disabled={!ready} aria-haspopup="dialog" onclick={() => sharingFlowId = ''}>Import</Button>
          {/if}
          <button type="button" class="icon-control" disabled={!canBrowse} title="New flow" aria-label="New flow" onclick={() => selectFlow('')}><Icon name="plus" /></button>
        </div>
      {/if}
      {#if live.info.agent_flows}
        <Button class="sidebar-action" aria-label="Flow Inbox" title="Flow Inbox" aria-current={!choice && inboxOpen ? 'page' : undefined}
          disabled={!canBrowse} onclick={openInbox}>
          <Icon name="inbox" />
          <span class="sidebar-label">Flow Inbox</span>
          <FlowSignals pending={inboxPending} unread={inboxUnread} />
        </Button>
      {/if}
    {/if}
    <div class="sidebar-sessions" use:pullSessions>
      {#if pullHint}<span class="session-refresh" role="status">{pullHint}</span>{/if}
      {#if showFlowList}
        {#if live.flows.flows.length}
          <nav class="pinned-sessions" aria-labelledby="flows-heading">
            {#each flowMenu as { flow, running } (flow.id)}
              {@const blocked = removalBlock(flow)}
              <div class="recent-session-row">
                <button type="button" class="recent-session" disabled={!canBrowse} aria-current={!choice && !inboxParent && flowId === flow.id ? 'page' : undefined} onclick={() => selectFlow(flow.id)}>
                  {#if running}
                    <FlowSignals running />
                  {:else}
                    <span class="session-signal"><Icon name="workflow" /></span>
                  {/if}
                  <span class="recent-session-title" title={flow.name}>{flow.name}
                    {#if flow.crewmateId}
                      {@const owner = flowOwner(flow)}
                      <small class="flow-owner" title={owner}>Crewmate: {owner}</small>
                    {/if}
                  </span>
                </button>
                <button type="button" class="icon-control trash" aria-label="Delete flow" aria-haspopup="dialog"
                  title={blocked ? `${flow.name}: ${blocked}` : `Delete flow: ${flow.name}`} disabled={!ready || !!blocked}
                  onclick={() => { error = ''; removingFlowId = flow.id; }}><Icon name="trash" /></button>
              </div>
            {/each}
          </nav>
        {/if}
      {/if}
      {#if live.info.crewmates && !selecting && !hasSessionFilters}
        <div class="flow-heading crewmate-heading">
          <h2 class="recents-heading" id="crewmates-heading">Crewmates</h2>
          <button type="button" class="icon-control" disabled={!canBrowse} title="New crewmate" aria-label="New crewmate"
            onclick={() => selectCrewmate('', 'create')}><Icon name="plus" /></button>
        </div>
        {#if crewmates.length}
        <nav class="crewmate-list" aria-labelledby="crewmates-heading">
          {#each crewmates as item (item.id)}
            {@const current = selectedCrewmate === item.id}
            {@const running = item.dives.some(v => diveRunning(v, waitingDives))}
            {@const conversations = [...item.dives, ...(item.sessions ?? [])]}
            {@const unread = conversations.some(v => unreadDives.has(v.sessionId))}
            {@const pending = conversations.some(v => waitingDives.has(v.sessionId))}
            <div class="crewmate-row">
              <button type="button" class="recent-session" disabled={!canBrowse} aria-expanded={current} aria-current={current ? 'page' : undefined}
                onclick={() => selectCrewmate(item.id)}>
                {#if running}<FlowSignals running />{:else}<span class="session-signal"><Icon name="compass" /></span>{/if}
                <span class="recent-session-title" title={item.name}>{item.name}</span>
                <FlowSignals {unread} {pending} />
                {#if !unread || !pending}<Icon name={current ? 'chevronDown' : 'chevronRight'} size="sm" />{/if}
              </button>
              <IconMenu class="more-crewmate" label={`More actions: ${item.name}`} title="More actions" align="end"
                disabled={!ready || readingFiles} items={[
                  { label: 'Edit', icon: 'pencil', onselect: () => changeCrewmate(item) },
                  ...(canDeleteCrewmate ? [{ label: `Delete Crewmate: ${item.name}`, icon: 'trash' as const,
                    iconOnly: true, danger: true, onselect: () => changeCrewmate(item, true) }] : []),
                ]}><Icon name="more" /></IconMenu>
            </div>
            {#if current}
              <CrewmateSections crewmate={item} sessionId={globalSession?.sessionId} section={selectedSection}
                {canBrowse} {canChooseSession} {unreadDives} {waitingDives} {running}
                onselect={selectCrewmate} onsession={openCrewmateSession} />
            {/if}
          {/each}
        </nav>
        {/if}
      {/if}
      {#if sessionLists.pinned.length}
        <h2 class="recents-heading" id="pinned-heading">Pinned sessions</h2>
        <nav class="pinned-sessions" aria-labelledby="pinned-heading">
          {#each sessionLists.pinned as session (session.id)}
            {@render sessionRow(session, true)}
          {/each}
        </nav>
      {/if}
      <div class="flow-heading">
        <h2 class="recents-heading" id="recents-heading">Sessions</h2>
        {@render sessionActions()}
      </div>
      {#if !selecting && !sidebarRail}{@render newChatActions()}{/if}
      {#if !allSessions}{@render sessionFilters()}{/if}
      <nav class="recent-sessions" aria-labelledby="recents-heading">
        {#if pendingTitle}
          <div class="pending-session-title" role="status" aria-label="Generating title">
            <LoadingBuoy active={live.connected} />
          </div>
        {/if}
        {#each displayedRows as session (session.id)}
          {@const leaving = !compactIds.has(session.id)}
          <div inert={leaving} {@attach node => leaving ? exitCompactRow(node, () => finishExit(session.id)) : undefined}>
            {@render sessionRow(session, false)}
          </div>
        {:else}
          {#if !pendingTitle && !sessionLists.pinned.length}
            <p class="session-search-empty secondary">{hasSessionFilters ? 'No matching sessions' : 'No saved sessions'}</p>
          {/if}
        {/each}
      </nav>
      <Button class="sessions-more" aria-haspopup="dialog" onclick={() => allSessions = true}>More</Button>
    </div>
    <Button class="sidebar-action settings-toggle" aria-label="Settings" title="Settings" aria-haspopup="dialog" onclick={() => openSettings()}><Icon name="settings" /><span class="sidebar-label">Settings</span></Button>
  </Sidebar>
  {#if crewmateChange}
    <CrewmateRowDialog {...crewmateChange} current={crewmates.find(item => item.id === crewmateChange?.crewmate.id)}
      ready={ready && !readingFiles} onconfirm={confirmCrewmateChange} onclose={closeCrewmateChange} />
  {/if}
  {#if pickerOwner}
    <CrewmatePicker crewmate={pickerOwner} {canChooseSession} {unreadDives} {waitingDives}
      onsession={openCrewmateSession} onclose={() => sessionPicker = ''} />
  {/if}
  <div class="native-workspace" bind:clientWidth={workspaceWidth}>
    {#if !choice && crewmatePanelOpen && crewmateId !== null}
      <CrewmatePanel state={live.crewmates} {crewmateId} section={crewmateSection} {connection}
        {unreadDives} {waitingDives} onsession={openCrewmateSession} logbookContext={crewmateFocus}
        onselect={selectCrewmate} onedit={changeCrewmate} oncommand={crewmateCommand} ondive={openDive} onMenu={() => sidebarOpen = !sidebarOpen}
        onopenflow={openCrewmateFlow} onback={crewmateSection === 'create' ? () => selectFlow(null)
          : flowReturnDive ? () => openDive(crewmateId!, flowReturnDive) : undefined}
        {canChooseSession} busy={!ready || readingFiles} error={error || live.error} />
    {/if}
    {#if flowPanelOpen}
      <FlowPanel state={flowDashboard} {flowId} {initialAgentId} {initialEditing} inbox={inboxParent ? inbox : undefined} hidden={!!choice || !!inboxVisit} {connection}
        {ready} {canChooseSession} {canDecide} onDecide={(item, approved) => decide(approved, item)}
        onExport={canShareFlows ? id => sharingFlowId = id : undefined}
        modelSelection={live.info.flow_model_selection === true} humanValidation={live.info.flow_human_validation === true}
        switchSupport={live.info.flow_switch === true} crewmateCheckSupport={live.info.flow_crewmate_check === true}
        triggers={live.info.flow_triggers === true} timers={live.info.flow_timers === true} error={error || live.error}
        onRequest={flowRequest} onOpenRun={item => openRun(item, inboxOpen)} onSelect={selectFlow} onBack={leaveInbox} onMenu={() => sidebarOpen = !sidebarOpen} />
    {/if}
    {#if choice || inChat}
    {@const restoring = choice || (live.connected && live.recovery === 'restoring' && !recoveringHere)}
    {@const diveHeader = !restoring && !child && diveOwner}
    {@const runHeader = run && !child && !implementing}
    <div class="session-heading" class:dive-heading={!!diveHeader}>
      <div class="mobile-toolbar">
        <button class="icon-control" type="button" aria-label="Saved sessions" aria-expanded={sidebarOpen} aria-controls="session-sidebar" onclick={() => sidebarOpen = !sidebarOpen}><Icon name="menu" /></button>
        <span>SOS</span>
      </div>
      {#if restoring}
        <h1 class="session-title">{choice ? choiceTitle : title}</h1>
      {:else if diveHeader}
        <button type="button" class="recent-session dive-crumb" aria-label="Back to dives" onclick={() => selectCrewmate(diveHeader.id)}>
          <Icon name="compass" /><strong class="recent-session-title">{diveHeader.name}</strong><Icon name="chevronRight" size="sm" />
        </button>
        {#if crewmateSession}
          <button type="button" class="recent-session session-picker" aria-haspopup="dialog" onclick={() => selectCrewmate(diveHeader.id, 'sessions')}>
            <span>Sessions</span><Icon name="chevronRight" size="sm" />
            <strong class="recent-session-title">{globalSession?.title || title || 'New session'}</strong><Icon name="chevronDown" size="sm" />
          </button>
        {:else}<h1 class="session-title">{dive?.title || title || 'New dive'}</h1>{/if}
        {#if !diveActionsLocked}{@render memorySelector()}{/if}
        {#if dive || globalSession}
          {#snippet logbookLink()}
            <button type="button" class="dive-link logbook-link" onclick={() => selectCrewmate(diveHeader.id, 'logbook', dive?.sessionId ?? globalSession?.sessionId)}>
              View in Logbook <Icon name="chevronRight" size="sm" />
            </button>
          {/snippet}
          {#if dive && !navigation && !diveTabs}
            <div class="dive-actions">{@render diveActions(diveHeader.id, dive)}{@render logbookLink()}</div>
          {:else}{@render logbookLink()}{/if}
        {/if}
      {:else}
        <div class="session-title-row">
          {#if title && !runHeader}<h1 class="session-title" {title}>{title}</h1>{/if}
          {#if !run && !child}{@render memorySelector()}{/if}
        </div>
      {/if}
      {#if !restoring && child}<Button variant="ghost" aria-label="Back" onclick={backToParent}>← Back</Button>{/if}
    </div>
    {#if restoring}
      <div class="workspace-body session-loading" role="status" aria-label="Loading conversation">
        <LoadingBuoy dialog />
      </div>
    {:else}
    {#if run && runHeader}
      <RunHeader {run} task={runTask?.request} {inputs} {outputs} {fromInbox} {canChooseSession} disabled={!ready} onOpen={openRun} onBack={backFromRun}
        onFork={run.anchor ? () => forkTurn(run!.anchor) : undefined} />
    {/if}
    {#if diveHeader && dive && (navigation || diveTabs)}
      <header class="workspace-header dive-toolbar" class:dive-views={diveTabs}>
        {#if navigation}
          <Button variant="ghost" disabled={!canChooseSession} onclick={() => openDive(diveHeader.id, dive?.sessionId)}>
            <Icon name="chevronLeft" size="sm" />Back to dive
          </Button>
          <strong>Navigation history</strong>
          {#if working}<Button variant="ghost" aria-label="Cancel execution" disabled={!ready} onclick={cancel}><Icon name="stop" size="sm" />Stop</Button>{/if}
        {:else}
          <TabBar id="dive-tab" panelId="workspace-panel" label="Dive views" value={diveTab} onselect={selectDiveTab}
            items={[
              { id: 'discussion', label: 'Discussion', icon: 'review' },
              { id: 'peers', label: 'Co-Crewmates', icon: 'link' },
            ]} />
          <div class="dive-actions">{@render diveActions(diveHeader.id, dive)}</div>
        {/if}
      </header>
    {/if}
    {#if implementing && !child}<header class="workspace-header">
      <TabBar id="workspace-tab" panelId="workspace-panel" label="Workspace tabs" value={tab} disabled={!canBrowse}
        items={[{ id: 'discussion', label: 'Discussion' }, { id: 'implement', label: 'Implement' }]}
        onselect={value => { if (value === 'discussion') void discussion(); else tab = 'implement'; }} />
      {#if tab === 'implement' && inspection}
        {@const review = inspection.reviewToggle()}
        {#if review}<button type="button" class="icon-control step-review-toggle" aria-label="Toggle review" title={review['aria-expanded'] ? 'Close review (Tab)' : 'Open review (Tab)'} {...review}><Icon name="review" size="lg" /></button>{/if}
      {/if}
    </header>{/if}
    {#if !feature && live.providerAuth}<Button onclick={() => openSettings('providers')}>Continue provider authorization</Button>{/if}
    {#if !feature && live.mcpAuth?.url}<Button onclick={() => feature = 'mcps'}>Continue MCP authorization</Button>{/if}
    {@const activeTab = implementing && !child ? `workspace-tab-${tab}` : diveHeader && diveTabs ? `dive-tab-${diveTab}` : undefined}
    <div class="workspace-body" id="workspace-panel" role={activeTab ? 'tabpanel' : undefined} aria-labelledby={activeTab}>
      {#if inspecting || frozenDiscussion || archived || child || showPeers}{@render recoveryPill()}{/if}
      {#if frozenDiscussion && !previewLoaded}
        {#if previewFailed}
          <StatusBox error title={error || 'Could not load Discussion.'}>
            {#snippet actions()}<Button disabled={!canBrowse} onclick={discussion}>Retry</Button>{/snippet}
          </StatusBox>
        {:else}<StatusBox title="Loading Discussion"><LoadingBuoy /></StatusBox>{/if}
      {:else if implementing && tab === 'implement' && live.implementation}
        {#key live.session?.id}<LiveImplementation bind:this={inspection} bind:help={implementationHelp} bind:drafts={reviewDrafts} {focused} state={live} {connection} {initialInspection} status={implementationStatus} {sendTimer} {blockSend} {attention} {reviewPositions} {draftDisabled} blocked={updateBlocked} memory={inspectionMemory} positions={inspectionPositions} oncommand={localCommand} onfinish={discussion} onerror={message => error = message} />{/key}
      {:else}
        {#each readers as reader, index (`${discussionId}/${reader.turn}/${reader.item.id}`)}
          <SubsessionReader {connection} sessionId={discussionId} turn={reader.turn} item={reader.item} info={live.info} {desktopRow}
            hidden={reader !== activeReader} summary={index === 0 ? summary : undefined}
            onjob={index === 0 ? (turn, job) => { filePreview = undefined; nested = { turn, job, trigger: document.activeElement }; } : undefined}
            fileKey={managedView ? undefined : fileKey} onpreview={fileKey && !page.hasNewer && reader.turn === latestTurn ? viewFile : undefined} attention={!!live.permission || !!live.question} />
        {/each}
        <div class="discussion-column" class:empty-home={home} inert={!!child || showPeers} style:display={child || showPeers ? 'none' : undefined}>
          {#if home}
            <div class="home-intro">
              {#if diveHeader}
                <div class="crewmate-intro">
                  <Icon name="compass" size="xl" />
                  <h2>Message {diveHeader.name}</h2>
                  <p class="secondary">{crewmateSession ? 'Ask a question or describe a task.' : 'Describe the objective of this dive.'}</p>
                </div>
              {:else}<img src={buoy} alt="" />{/if}
            </div>
          {:else}<ReadingPane bind:this={conversationReader} viewKey={`${live.session?.id ?? 'new'}/${tab}`} {positions}
            followLatest={!page.hasNewer && (!run?.validationContext || displayMessages.length > 0 || !!decisionText)}
            outgoingId={frozenDiscussion ? undefined : live.outgoing?.id}
            hasOlder={!!page.hasOlder} hasNewer={!!page.hasNewer} loadPage={paginate}>
             {#if live.info.ephemeral && !page.hasOlder}
               <div class="temporary-notice">
                 <strong class="temporary-label"><Icon name="temporaryChat" />Temporary chat</strong>
                 Auto-deletes after 30 seconds with no one connected, no work in progress and no unread notifications.
               </div>
             {/if}
             {#if !page.hasOlder && !run?.validationContext && previousContext.length}
               {#key live.session?.id}<FlowContext previous={previousContext} />{/key}
             {/if}
             {#if diveHeader && dive && !navigation && !page.hasOlder}
               {#each diveChecks as { check, title, eventId } (check.id)}
                 {#if !eventId}
                   <div class="dive-check">
                     <strong><Icon name="compass" />Crewmate Check</strong>
                     <span class="secondary">{title}</span>
                     {@render pausedTask(check)}
                   </div>
                 {/if}
               {/each}
             {/if}
             <LiveConversation records={conversationMessages} planDrawer={planning ? planDrawer : undefined}
               crewmateName={diveOwner?.name} dive={!!diveOwner && !crewmateSession && !navigation} {checkContext}
               unseenReply={visible && !switchingSession && !implementing && !child ? live.unseenReply : undefined}
               info={live.info} {connection} threads={frozenDiscussion || diveActionsLocked ? {} : live.threads} bind:expandedThreads
               validationContext={page.hasOlder ? undefined : run?.validationContext} decisionText={page.hasNewer ? undefined : decisionText}
                flowWork={historyRun && runTask ? { run: historyRun, inputs: workInputs, sources: workSources, request: runTask.request } : undefined}
               onresume={canQuickResume ? () => send(true) : undefined}
               fileKey={managedView ? undefined : fileKey} onpreview={fileKey ? viewFile : undefined}
               permissions={frozenDiscussion ? {} : live.activityPermissions}
              onbtw={id => { btwBranch = id; feature = 'btw'; }}
               groupAssistant bundleActivities={!frozenDiscussion} generating={generating && !switchJob} startedAt={live.startedAt} compaction={liveTail ? compaction : null}
               waiting={liveTail ? waiting : []}
              sessionId={discussionId} onread={(turn, id) => { filePreview = undefined; reading = { sessionId: discussionId, turn, id, trigger: document.activeElement }; }}
               readonly={diveActionsLocked || frozenDiscussion || archived || !ready || live.running} onobjective={objective} onsettings={() => implementationSettings = true}
                turnActions={!diveActionsLocked && !run && !implementing && !!live.session} turnActionsEnabled={canNavigateTurn}
                retract={!navigation && !implementing && retraction && undoSeconds > 0 ? { messageId: retraction.messageId, seconds: undoSeconds, disabled: !ready, run: retract } : undefined}
                 onundo={id => navigateTurn('undo', id)} onfork={forkTurn} />
             {#if diveHeader && dive && !navigation && !page.hasNewer}
               {#each linkedSessions as linked (linked.sessionId)}
                 <button type="button" class="dive-link" disabled={!canChooseSession} onclick={() => openCrewmateSession(diveHeader.id, linked.sessionId)}>
                   Session: {diveTitle(linked)} <Icon name="chevronRight" size="sm" />
                 </button>
               {/each}
             {/if}
             {#if !child}{@render desktopRow()}{/if}
          </ReadingPane>{/if}
          {#if Object.keys(live.threads).length && !frozenDiscussion && !diveActionsLocked}<Button variant="ghost" onclick={() => feature = 'btw'}>Browse side conversations</Button>{/if}
          {#snippet jobModel()}
            {#if (live.info.model || live.info.reasoning) && (!live.info.discussion_id || live.info.discussion_id === run?.sessionId)}
              <div class="composer-model" role="group" aria-label="Job model and thinking" title={live.info.model}>
                <ModelLabel model={live.info.model} reasoning={live.info.reasoning} />
              </div>
            {/if}
          {/snippet}
          {#snippet composerActions(action: string, disabled: boolean, showStop: boolean)}
            <button type="submit" class="icon-control send-control" aria-label={action} title="{action} (Enter) · New line (Shift+Enter)"
              {disabled} aria-disabled={!!sendWait || disabled}><Icon name="arrowUp" size="lg" /></button>
            {#if showStop}
              <button type="button" class="icon-control stop-run" aria-label="Cancel execution" title="Cancel execution" disabled={!ready} onclick={cancel}>
                <Icon name="stop" size="sm" />
              </button>
            {/if}
          {/snippet}
          {#if run && live.question?.type !== 'bash_prompt.requested'}
            {@const running = working && !live.permission && !live.question}
            <div class="composer-host chat-composer-host run-host">
              <div class="composer-notices" class:evaluating={switchJob && running}>
                {@render status()}
                {#if !switchJob && run.status === 'error'}<Notice tone="error" title={run.output} />
                {:else if running && waiting.length && !live.retry}
                  {#if !runAction}<Button variant="ghost" disabled={!ready} onclick={cancel}>Cancel execution</Button>{/if}
                {:else if running && (!runAction || live.retry)}
                  <StatusBox inline>
                    {#if live.retry}<RetryStatus retry={live.retry} />
                    {:else if switchJob}<LoadingBuoy />Evaluating conditions…
                    {:else}<AgentStatus active label="Working" />{/if}
                    {#snippet actions()}
                      {#if !runAction}<Button variant="ghost" disabled={!ready} onclick={cancel}>Cancel execution</Button>{/if}
                    {/snippet}
                  </StatusBox>
                {/if}
                {#if canQueueRun}{@render pendingMessage()}{/if}
                {#if run.humanValidation && !working}
                  <ValidationBar {run} {fromInbox} withText={!!decisionDraft} disabled={!ready || !canValidate} onDecide={decide} onBack={backFromRun} />
                {/if}
                {#if !runAction && !working && composer.text.trim()}
                  <StatusBox title="Unsent draft"><p class="plain-message run-draft">{composer.text}</p></StatusBox>
                {/if}
              </div>
              <div class="composer-input-region">
                {@render recoveryPill()}
                {#if runAction}
                  {@const disabled = !canSend || (!!run.awaitingDecision && !canValidate)}
                  {@const source = !run.validationContext && run.sourceName}
                  {@const recipient = source || 'validator'}
                  {@const number = run.runNumber ?? run.taskId}
                  <WorkspaceWaves active={running && !live.retry && live.connected} />
                  <form class="chat-composer run-composer" onsubmit={event => { event.preventDefault(); void send(); }}>
                    <div class="run-target">
                      <AgentIcon icon={switchJob ? 'diamond' : run.awaitingDecision ? 'user-round' : 'bot'} color="mist" />
                      {#if run.awaitingDecision}<strong>{source || 'Validator'}</strong>
                      {:else}<strong>{number ? `${run.agentName} #${number}` : run.agentName}</strong>{/if}
                      {@render sendTimer()}
                      <span>{run.awaitingDecision ? 'Ask a question' : runAction}</span>
                    </div>
                    <CommandDraft rows={3} aria-label={switchJob ? 'Switch message' : run.awaitingDecision ? `Message ${recipient}` :
                      canQueueRun ? 'Job message' : 'Resume message'}
                      placeholder={switchJob ? 'Message Switch to re-evaluate all conditions' : run.awaitingDecision ? `Message ${recipient}…` :
                        canQueueRun ? `Message ${run.agentName}` : `Message ${run.agentName} to resume this job`}
                      bind:value={composer.text} disabled={draftDisabled} onkeydown={composerKey} />
                    <div class="chat-composer-toolbar">
                      <div class="composer-toolbar-start" role="status">
                        {#if running}{#if !waiting.length}<LoadingBuoy />Working{/if}
                        {:else if run.awaitingDecision}<AgentIcon icon="message-square" color="mist" />Message only
                        {:else}<Icon name="arrowRight" />Same job{/if}
                      </div>
                      <div class="composer-toolbar-end">
                        {@render jobModel()}
                        {@render composerActions(runAction, disabled, running)}
                      </div>
                    </div>
                  </form>
                {:else if !switchJob || !running}
                  {@render jobModel()}
                {/if}
              </div>
            </div>
          {:else if !frozenDiscussion && !archived}
            <div class="composer-host chat-composer-host">
              <div class="composer-notices">
              {@render status()}
              {#if !run && !navigation}{@render pendingMessage()}{/if}
              {#if diveValidation}
                <ValidationBar withText={!!composer.text.trim()} disabled={!canDecideDive} onDecide={decideDive} />
              {:else if !navigation && !working && currentDiveStatus === 'Paused'}
                <div class="dive-paused">Reply to resume this dive.</div>
              {/if}
              {#if working && !live.permission && !live.question && !generating && !compaction && (live.summary || live.retry || !waiting.length)}<StatusBox inline={!live.summary && !live.retry}>
                {#if live.summary}<strong class="recap-title">Conversation Recap</strong><div>Working{live.summary.attempt > 1 ? ` · ${live.summary.attempt} / ${live.summary.limit}` : ''}…</div>
                {:else if live.retry}<RetryStatus retry={live.retry} />
                {:else}<AgentStatus active label="Working" />{/if}
              </StatusBox>{/if}</div>
              <div class="composer-input-region">
                {#if !child && !showPeers}{@render recoveryPill()}{/if}
               {#if !navigation}<WorkspaceWaves active={activeExecution && !live.permission && !live.question && !live.retry && live.connected} />{/if}
              <div class="ds-resize" use:resize><div class="ds-resize-content">
                {#if live.connected && !live.recovery && live.question?.type === 'bash_prompt.requested'}
                  {#key `${live.question.sessionId}/${live.question.questionId}`}
                    <BashPrompt bind:this={bashPrompt} prompt={live.question} {connection} disabled={!ready} />
                    {#if run}{@render jobModel()}{/if}
                  {/key}
                {:else if !navigation}
                <form class="chat-composer" onsubmit={event => { event.preventDefault(); void send(); }}>
                   <div class="composer-location">
                     {@render sendTimer()}
                     <button type="button" class="chat-context-usage statistics" aria-label="Context usage" aria-haspopup="dialog"
                       aria-describedby="context-measurement"
                       title="Set context limit. Latest provider context / effective limit. Excludes later additions and unsent input. A dash means unavailable."
                       disabled={!ready || diveActionsLocked || !live.info.provider || !live.info.model} onclick={() => feature = 'context'}>
                       <span id="context-measurement">{#if context.counts}{context.counts} <strong>[{context.percent}]</strong>{:else}-{/if}</span>
                     </button>
                      {#if live.session && !implementing && !diveActionsLocked && live.info.can_redo}
                       <button type="button" class="icon-control redo-turn" aria-label="Redo last turn" title="Restore the next undone turn without replaying tools" disabled={!canNavigateTurn} onclick={() => navigateTurn('redo')}><Icon name="redo" size="sm" /></button>
                     {/if}
                  </div>
                  <CommandSuggestions bind:this={suggestions} bind:value={composer.text} bind:open={suggestionsOpen} info={live.info} target="live-draft" literal={composer.literal} {unavailableCommands}
                    quotes={displayMessages.filter(item => ['user', 'assistant'].includes(item.role)).map(textContent).filter(Boolean)} />
                {#if composer.attachments.length}<div class="draft-attachments" aria-label="Attachments">
                  {#each composer.attachments as attachment (attachment.id)}
                    {@const remove = () => composer.attachments = composer.attachments.filter(item => item.id !== attachment.id)}
                    {#if attachment.kind === 'image'}
                      {@const image = attachment}
                      <div class="attachment-chip image-chip">
                        <button type="button" class="image-thumb" aria-label={`View ${image.name}`} onclick={() => attachmentDetail = image}>
                          <img alt="" src={imageUrl(image)} />
                        </button>
                        <div class="image-info">
                          <span title={image.name}>{image.name}</span>
                          <Button disabled={readingFiles || busy} onclick={() => annotateAttachment(image)}><Icon name="pencil" size="sm" />{image.annotation ? 'Edit annotation' : 'Annotate'}</Button>
                        </div>
                        <button type="button" class="icon-control" aria-label={`Remove ${image.name}`} disabled={readingFiles || busy} onclick={remove}><Icon name="close" size="sm" /></button>
                      </div>
                    {:else}
                      <button type="button" class="attachment-chip" aria-label={`View ${attachment.name}`} onclick={() => attachmentDetail = attachment}>{attachment.pasted ? 'Pasted text' : 'Document'} · {attachment.name}</button>
                      <button type="button" class="attachment-chip" title={attachment.name} aria-label={`Remove ${attachment.name}`} disabled={readingFiles || busy}
                        onclick={remove}><span>{attachment.name}</span><span aria-hidden="true">×</span></button>
                    {/if}
                  {/each}
                </div>{/if}
                <CommandDraft id="live-draft" aria-label={implementing ? 'Planning draft' : 'Discussion draft'} data-composer info={live.info} literal={composer.literal}
                   bind:value={composer.text} placeholder={diveOwner ? `${diveValidation ? 'Reply to' : 'Message'} ${diveOwner.name}` : 'What would you like to build?'} rows={3} disabled={draftDisabled}
                   oninput={event => { if (!event.currentTarget.value) composer.literal = false; }}
                   onpaste={paste} ondragover={event => { if (event.dataTransfer?.types.includes('Files')) event.preventDefault(); }}
                   ondrop={event => { if (event.dataTransfer?.files.length) { event.preventDefault(); void attachFiles(event.dataTransfer.files); } }}
                   onkeydown={composerKey} />
                <div class="chat-composer-toolbar">
                  <div class="composer-toolbar-start">
                  <input bind:this={imageInput} type="file" accept="image/*" multiple hidden aria-label="Choose images"
                    onchange={event => chooseAttachments(event.currentTarget, 'image')} />
                  <input bind:this={fileInput} type="file" accept={ACCEPT_DOCUMENTS} multiple hidden aria-label="Choose documents"
                    onchange={event => chooseAttachments(event.currentTarget, 'file')} />
                  <IconMenu class="attach-control" label="Add to conversation" side="top" disabled={!ready} items={[
                    { label: 'Attach image', disabled: readingFiles, onselect: () => imageInput?.click() },
                    { label: 'Attach file', disabled: readingFiles, onselect: () => fileInput?.click() },
                  ]}><Icon name="plus" size="lg" /></IconMenu>
                  <ModePicker mode={implementing ? 'sane' : mode} disabled={!ready || live.running || implementing} selecting={!!modeChange} onselect={changeMode} />
                  </div>
                  <div class="composer-toolbar-end">
                    <div class="composer-model-group">
                      {#if Number.isInteger(codexRemaining) && codexRemaining >= 0 && codexRemaining <= 100}
                        <label class="codex-remaining" for="live-draft">
                          <img src={openai} alt="Codex quota remaining:" width="16" height="16" />{codexRemaining}%
                        </label>
                      {/if}
                      {#key live.session?.id}
                        <ModelPicker {connection} info={live.info} ready={ready && !diveActionsLocked} onsettings={() => openSettings('providers')} />
                      {/key}
                    </div>
                    {@render composerActions(working ? 'Queue message' : diveValidation ? 'Send without a decision' : 'Send', !canSend, activeExecution)}
                  </div>
                </div>
                {#if readingFiles}<span class="attachment-loading" role="status">Reading files…</span>{/if}
              </form>
              <div class="workspace-controls">
              <button type="button" class="chat-workspace" aria-label={`Choose workspace: ${workspace || 'Workspace unavailable'}`} aria-haspopup="dialog"
                title={workspace} disabled={!ready || working || implementing || diveActionsLocked || !workspace || !!newConversation} onclick={() => foldersOpen = true}>
                <Icon name="folder" size="sm" /><span use:workspaceLabel={workspace || 'Workspace unavailable'}></span>
              </button>
              {#if gitLabel}<button type="button" class="chat-workspace git-workspace" aria-label={`Open worktrees: ${gitLabel}`} aria-haspopup="dialog"
                title={gitLabel} disabled={!live.connected || live.restoring || live.navigating || archived || diveActionsLocked || !!newConversation} onclick={() => worktreesOpen = true}>
                <Icon name="branch" size="sm" /><span>{gitLabel}</span>
              </button>{/if}
              </div>
              {/if}
              </div></div>
              </div>
            </div>
          {:else}{@render status()}<p class="secondary">{archived ? 'Historical implementation · read-only.' : 'Finish implementation before sending a Discussion message.'}</p>{/if}
        </div>
        {#if desktop.expanded}
          <DesktopViewer id={desktopPanelId} frame={desktop.frame} compact={workspaceWidth <= 700} bind:width={previewWidth} onclose={closeDesktop} />
        {:else if filePreview}
          {#key filePreview.files}
            {@const file = filePreview.files[filePreview.index]}
            <FileViewer {connection} path={file.path} imageSource={file.imageSource} fileKey={filePreview.fileKey} sessionId={filePreview.sessionId}
              compact={workspaceWidth <= 700 || (filePreview.files.length === 1 && !!file.desktop)}
              index={filePreview.index} count={filePreview.files.length} onNavigate={selectFile}
              onAnnotate={!navigation && !run && !child && fileKey ? annotatePreview : undefined}
              bind:width={previewWidth} onclose={closePreview} />
          {/key}
        {:else if showPeers && diveHeader && dive}
          <div class="dive-pane">
            <section aria-label="Shared messages">
              {#each exchanges as shared (shared.exchange.sessionId)}
                <ExchangeView crewmate={diveHeader} {dive} {...shared} ondive={openDive} />
              {/each}
            </section>
            <button type="button" class="dive-link" onclick={() => selectCrewmate(diveHeader.id, 'cocrewmates')}>
              Manage Co-Crewmates <Icon name="chevronRight" size="sm" />
            </button>
            <p class="secondary"><Icon name="lock" /> Only shared messages are visible to Co-Crewmates.</p>
          </div>
        {/if}
      {/if}
    </div>
    {#if showKeyboardHelp}<KeyboardHelp items={help} />{/if}
    {/if}
    {/if}
  </div>
</main>
{#snippet diveActions(ownerId: string, item: Dive)}
  {#if showPeers && working && currentDiveStatus === 'Running'}
    <span class="dive-status activity" role="status"><span class="activity-label">Activity</span><LoadingBuoy /></span>
  {:else if currentDiveStatus}
    <span role="status"><DiveStatus status={currentDiveStatus} /></span>
  {/if}
  {#if item.navigationSessionId && !showPeers}
    {@const historyStatus = navigationStatus(item)}
    <button type="button" class="dive-link" disabled={!canChooseSession} onclick={() => openDive(ownerId, item.navigationSessionId)}>
      Navigation history {historyStatus ? `· ${historyStatus}` : ''} <Icon name="chevronRight" size="sm" />
    </button>
  {/if}
  <button type="button" class="dive-link" onclick={() => selectCrewmate(ownerId, 'memory', item.sessionId)}>
    Dive memory <Icon name="chevronRight" size="sm" />
  </button>
{/snippet}
{#snippet desktopRow()}
  {#if desktop.available}
    <div class="live-desktop">
      <button bind:this={desktopTrigger} type="button" class="ds-disclosure-toggle" aria-expanded={desktop.expanded}
        aria-controls={desktop.expanded ? desktopPanelId : undefined}
        onclick={() => { diveTab = 'discussion'; filePreview = undefined; if (desktop.expanded) desktop.close(); else desktop.open(); }}>
        <Spyglass /><span class="disclosure-title">Desktop is open</span>
        <span class="disclosure-chevron" class:expanded={desktop.expanded}><Icon name="chevronRight" size="sm" /></span>
      </button>
    </div>
  {/if}
{/snippet}
{#snippet memorySelector()}
  {#if !implementing && !archived}
    {#key live.session?.id}
      <MemoryMode {connection} {ready} mode={live.info.memoryMode} onmanage={() => openSettings('memory')} />
    {/key}
  {/if}
{/snippet}
{#snippet recoveryPill()}
  {#if inlineRecovery && (showBuoy || recoveryFailed)}
    <div class="recovery-pill" role="status" transition:appear={{ kind: 'status' }}>
      {#if recoveryFailed}
        <button type="button" onclick={() => recoveryDetails = true}><LoadingBuoy active={false} />Connection lost</button>
      {:else}
        <LoadingBuoy />Reconnecting…
      {/if}
    </div>
  {/if}
{/snippet}
{#snippet pendingMessage()}
  {#if composer.queued}
    <div aria-label="Pending message"><StatusBox>
      <Disclosure title="Pending message"><p class="plain-message" class:run-draft={!!run}>{composer.queued.text}</p>
        {#if !run}<p>{composer.queued.attachments.length} attachments</p>{/if}
      </Disclosure>
      {#snippet actions()}<Button variant="ghost" disabled={!ready} onclick={recallQueued}>Restore pending draft</Button>{/snippet}
    </StatusBox></div>
  {/if}
{/snippet}
{#snippet status()}
  {@render attention()}
  {@render implementationStatus()}
{/snippet}
{#snippet planDrawer()}
  <Disclosure class="live-plan" title="Implementation plan" onchange={open => { if (open) conversationReader?.pauseFollowing(); }}>
    <SafeContent html={renderMarkdown(textContent(live.info.implementation_plan))} />
    <div class="planning-actions">
      <PacePicker bind:value={pace} disabled={archived} />
      <Button implementGlow disabled={!ready || live.running || archived || !live.info.implementation_plan_ready}
        onclick={() => request('implementation.start', { sessionId: live.session?.id, pace })}>Implement</Button>
    </div>
  </Disclosure>
{/snippet}
{#snippet attention()}
  {#if live.permission}
    <PermissionCard permission={live.permission} workspace={live.info.workspace} {ready}
      onreply={(permissionId, decision) => request('permission.reply', { permissionId, decision })} />
  {/if}
  {#if live.question && live.question.type !== 'bash_prompt.requested'}
    <section class="live-permission" aria-label="Question"><h2>{live.question.question}</h2>
      <span class="sr-only" id={questionRecommendationId}>Recommended option</span>
      <div class="actions">
      {#each live.question.options ?? [] as option, index}
        {@const choice = questionChoice(option)}
        <Button class={choice.recommended ? 'question-recommended' : ''} aria-describedby={choice.recommended ? questionRecommendationId : undefined}
          disabled={!ready} onclick={() => request('question.reply', { questionId: live.question?.questionId, choice: index })}>{choice.label}</Button>
      {/each}
      <Button disabled={!ready} onclick={() => request('question.reject', { questionId: live.question?.questionId })}>Cancel question</Button>
    </div></section>
  {/if}
{/snippet}
{#snippet sendTimer()}
  {#if sendWait}
    {#key pulse}
      <span class="send-timer statistics" class:pulse={pulse > 0} onanimationend={() => pulse = 0} role="timer" aria-label="Send available in {sendWait} seconds" title="Another integration sent a message. Send in {sendWait}s.">
        <svg aria-hidden="true" width="1em" height="1em" viewBox="0 0 24 24" stroke="currentColor" stroke-width="2" fill="none" stroke-linecap="round">
          <circle cx="12" cy="14" r="8"/><path d="M10 2h4M12 2v4m6 2 2-2m-8 8 3-4"/>
        </svg>{sendWait}s
      </span>
    {/key}
  {/if}
{/snippet}
{#snippet implementationStatus()}
  <UpdateStatus state={update} onstart={() => { if (!composer.queued?.queueId) restoreQueued(); void updates.start(live.session?.id); }} onreload={reloadUpdate} />
  {#if inspecting && live.retry}<StatusBox><RetryStatus retry={live.retry} /></StatusBox>{/if}
  {#if live.restoring && !live.recovery && !switchingSession}<StatusBox title="Restoring history">Waiting for the complete daemon snapshot…</StatusBox>
  {:else if live.navigating}<StatusBox title="Updating conversation">Waiting for the complete undo/redo snapshot…</StatusBox>{/if}
  {#if live.info.auto_plan_pending}<StatusBox title={live.info.auto_plan_running ? 'Generating implementation plan' : 'Auto plan paused'}>{live.info.auto_plan_error || 'Construction starts only after a finalized plan.'}
    {#snippet actions()}{#if !live.info.auto_plan_running}<Button disabled={!ready} onclick={() => request('implementation.auto_plan', { sessionId: live.session?.id, pace: live.info.auto_plan_pace || pace })}>Retry auto plan</Button>{/if}{/snippet}</StatusBox>{/if}
  {#if !settings && !live.recovery && (error || (live.connected && live.error))}<StatusBox error title={error || live.error} />{/if}
{/snippet}
{#snippet pausedTask(check: FlowRun)}
  {#each parentsOf(check) as source (source.id)}
    {#if source.sessionId}
      <button type="button" class="dive-link" disabled={!canChooseSession} onclick={() => openRun(source)}>
        {source.agentName} · Job #{source.runNumber ?? source.taskId} <Icon name="chevronRight" size="sm" />
      </button>
    {/if}
  {/each}
  <span class="flow-status" data-status="paused">Task paused</span>
{/snippet}
{#snippet checkContext(id: string)}
  {#each diveChecks as { check, eventId } (check.id)}
    {#if eventId === id}{@render pausedTask(check)}{/if}
  {/each}
{/snippet}
<style>
  .session-loading { align-items: center; justify-content: center; }
  .daemon-form, .daemon-form label { display: grid; gap: var(--space-2); }
  .daemon-selection { text-align: left; gap: var(--space-5); overflow-wrap: anywhere; }
  .daemon-selection label { min-width: 0; font-size: var(--text-control); }
  .daemon-selection :is(input, select) { min-width: 0; width: 100%; min-height: var(--touch-target); font-size: var(--text-body); }
  .daemon-selection .dialog-actions { margin-top: var(--space-3); display: grid; grid-template-columns: 1fr 1fr; }
   .composer-notices { display: grid; grid-template-columns: minmax(0, 1fr); gap: var(--space-2); padding-inline: max(var(--panel-padding), calc((100% - var(--conversation-max-width)) / 2)); margin-bottom: var(--space-2); }
  .composer-notices:not(:has(:global(*))) { display: none; }
  .run-host .composer-notices { gap: var(--space-3); margin-bottom: var(--space-3); }
  .evaluating :global(.status-box[role="status"]) { background: none; border: 0; padding: 0; color: var(--color-text-secondary); }
  .run-host :global(.notice.error) {
    max-height: 20dvh; overflow: auto; padding: var(--space-5); border: 0; border-radius: var(--radius-sm);
  }
  .run-target { display: flex; align-items: center; gap: var(--space-3); padding-inline: var(--space-2); color: var(--color-text-secondary); font-size: var(--text-metadata); }
  .run-target strong { min-width: 0; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; margin-right: auto; }
  .run-target > span { flex: none; }
  .run-composer .composer-toolbar-start { min-height: var(--control-height); color: var(--color-text-secondary); font-size: var(--text-control); }
  .stop-run { background: var(--color-button); }
  @container composer (max-width: 260px) {
    .run-composer .chat-composer-toolbar { grid-template-columns: minmax(0, 1fr); }
  }
  .composer-model { width: fit-content; margin-left: auto; }
  .run-draft { max-height: 20dvh; overflow: auto; }
  @media (max-width: 700px) { .composer-notices { padding-inline: var(--space-3); } }
</style>
