<script lang="ts">
  import { onMount, untrack, tick } from 'svelte';
  import Button from './lib/Button.svelte';
  import WorkspaceWaves from './lib/WorkspaceWaves.svelte';
  import ModelPicker from './lib/ModelPicker.svelte';
  import WorktreeDialog from './lib/WorktreeDialog.svelte';
  import PermissionsDialog from './lib/PermissionsDialog.svelte';
  import McpsDialog from './lib/McpsDialog.svelte';
  import ProvidersDialog from './lib/ProvidersDialog.svelte';
  import ModelsDialog from './lib/ModelsDialog.svelte';
  import ResumeDialog from './lib/ResumeDialog.svelte';
  import BtwDialog from './lib/BtwDialog.svelte';
  import BashPromptDialog from './lib/BashPromptDialog.svelte';
  import AttachmentDialog from './lib/AttachmentDialog.svelte';
  import RetryStatus from './lib/RetryStatus.svelte';
  import StatusBox from './lib/StatusBox.svelte';
  import WaitStatus from './lib/WaitStatus.svelte';
  import UpdateStatus from './lib/UpdateStatus.svelte';
  import { HostUpdates, RESUME_KEY, updating, type UpdateState } from './lib/updates';
  import ExecutionTiming from './lib/ExecutionTiming.svelte';
  import { RecapIdle } from './lib/recap-idle';
  import ModePicker from './lib/ModePicker.svelte';
  import Icon from './lib/ui/Icon.svelte';
  import Select from './lib/ui/Select.svelte';
  import AgentStatus from './lib/ui/AgentStatus.svelte';
  import Sidebar from './lib/ui/Sidebar.svelte';
  import ConfirmDialog from './lib/ui/ConfirmDialog.svelte';
  import Disclosure from './lib/ui/Disclosure.svelte';
  import TabBar from './lib/ui/TabBar.svelte';
  import PacePicker from './lib/ui/PacePicker.svelte';
  import Choice from './lib/ui/Choice.svelte';
  import { confirmAction } from './lib/ui/confirmation.svelte';
  import { modal } from './lib/ui/overlays';
  import { resize } from './lib/ui/motion';
  import wordmark from './assets/logomark-white.png';
  import ReadingPane from './lib/ReadingPane.svelte';
  import SafeContent from './lib/SafeContent.svelte';
  import LiveConversation from './lib/LiveConversation.svelte';
  import LiveImplementation from './lib/LiveImplementation.svelte';
  import KeyboardHelp from './lib/KeyboardHelp.svelte';
  import CommandSuggestions from './lib/CommandSuggestions.svelte';
  import { parseCommand } from './lib/commands';
  import { contextUsage } from './lib/context-usage';
  import { editable, moveChoice, overlayOwnsKeys, pageScroll, type KeyHint } from './lib/keyboard';
  import { DaemonConnection, emptyState } from './lib/daemon';
  import type { LiveState, Payload, RecordMessage } from './lib/daemon';
  import { renderMarkdown, textContent } from './lib/markdown';
  import { ACCEPT_ATTACHMENTS, messageWithAttachments, readAttachments } from './lib/attachments';
  import type { Attachment } from './lib/attachments';
  import './live.css';

  let live = $state.raw(emptyState());
  let { createConnection = (changed: (state: LiveState) => void) => new DaemonConnection(changed), initialInspection }: {
    createConnection?: (changed: (state: LiveState) => void) => DaemonConnection;
    initialInspection?: { substep: number; diff: number; review?: boolean };
  } = $props();
  // Source-only previews supply a transport without importing fixtures into the app.
  const connection = untrack(() => createConnection(next => { live = next; }));
  let update = $state<UpdateState>({ enabled: false, phase: 'idle' });
  const updates = new HostUpdates((type, offerId) => connection.hostUpdate(type, offerId), state => update = state);
  let identity = '';
  let displayedSession = '';
  let reloadConfirmed = false;
  let error = $state('');
  let busy = $state(false);
  let draft = $state('');
  let literalDraft = false;
  let queued = $state<{ text: string; attachments: Attachment[]; literal: boolean } | null>(null);
  let queuedReady = $state(false), dispatching = false;
  let feature = $state(''), btwBranch = $state(''), btwDrafts = $state<Record<string, string>>({});
  let expandedThreads = $state<string[]>([]), pendingThread = '';
  let attachmentDetail = $state<Attachment | null>(null);
  const recapIdle = new RecapIdle();
  let idleSession = '';
  // Review drafts belong to the page, not the conditionally mounted Implement tab.
  let reviewDrafts = $state<Record<string, string>>({});
  let mode = $state<'sane' | 'slop'>('sane');
  let tab = $state<'discussion' | 'implement'>('discussion');
  let preview = $state<RecordMessage[]>([]);
  let previewPage = $state<Payload>({});
  let previewLoaded = $state(false);
  let pace = $state('step_by_step');
  let autoObjective: { id: string; branch: string } | null = null;
  let paceDialog: HTMLDialogElement;
  let settings = $state(false);
  let showKeyboardHelp = $state(true);
  let worktreesOpen = $state(false);
  let credentialsOpen = $state(false);
  let sidebarOpen = $state(false);
  let sidebarCollapsed = $state(false);
  let settingsDialog: HTMLDialogElement;
  let provider = $state('openai');
  let model = $state('');
  let key = $state('');
  let auth = $state<Payload | null>(null);
  let attachments = $state<Attachment[]>([]);
  let readingFiles = $state(false);
  let fileInput = $state<HTMLInputElement>();
  let inspection = $state<LiveImplementation>();
  let implementationHelp = $state<KeyHint[]>([]);
  let focused = $state<HTMLElement>();
  let suggestions = $state<CommandSuggestions>();
  let suggestionsOpen = $state(false);
  const positions = new Map();
  const inspectionMemory = new Map<string, Payload>();
  const inspectionPositions = new Map<string, number>();
  let updateBlocked = $derived(updating(update) || (update.phase === 'completed' && update.current?.replace(/^v/, '') !== __SOS_VERSION__.replace(/^v/, '')));
  let ready = $derived(live.connected && !live.restoring && !live.navigating && !busy && !updateBlocked);
  let implementing = $derived(!!live.info.implementation_view);
  let frozenDiscussion = $derived(implementing && tab === 'discussion' && (!!live.implementation || live.running));
  let archived = $derived(!!live.info.implementation_archive);
  let complete = $derived(live.implementation?.status === 'completed' && live.implementation.steps.every((step: Payload) => step.whole.reviewed));
  let displayMessages = $derived(frozenDiscussion ? preview : live.messages);
  let page = $derived(frozenDiscussion ? previewPage : live.page);
  let home = $derived(!live.session && !implementing && !displayMessages.length);
  let working = $derived(live.running || !!live.summary);
  let canNavigateTurn = $derived(ready && !working && !implementing && !!live.session && !readingFiles && !queued &&
    !Object.values(live.threads).some(thread => thread.branch.status === 'running'));
  let waiting = $derived.by(() => {
    if (!live.running) return [];
    const implementation = live.implementation, step = implementation?.steps?.[implementation.work_step];
    const records: RecordMessage[] = implementing && implementation?.status === 'running' ?
      (step?.substeps?.[implementation.work_substep] ?? step?.validation)?.activity ?? [] : live.messages;
    const parts = records.flatMap(record => record.content ?? []), completed = new Set(parts.filter(part => part.type === 'tool_result').map(part => part.callId));
    return parts.filter(part => part.type === 'tool_call' && part.toolName === 'wait' && !completed.has(part.callId));
  });
  let canSend = $derived(ready && !readingFiles && (!!draft.trim() || !!attachments.length));
  let inspecting = $derived(implementing && tab === 'implement' && !!live.implementation);
  let help = $derived<KeyHint[]>(live.question?.type === 'bash_prompt.requested' ? [['Enter', 'Confirm input'], ['Esc', 'Cancel']] :
    live.permission || live.question ? [['←/→', 'Choose'], ['Enter', 'Confirm'], ['Esc', 'Cancel']] :
    inspecting ? implementationHelp : suggestionsOpen ? [['Tab / ↑/↓', 'Suggestion'], ['Enter', 'Insert'], ['Esc', 'Dismiss']] :
    [['PgUp/PgDn', 'Scroll'], ...(!frozenDiscussion && !archived && ready ?
      [...(!live.running ? [['Enter', 'Send'], ['Shift+Enter', 'New line']] as KeyHint[] : [['Esc', 'Cancel']] as KeyHint[]),
        ...(!implementing && !live.running && focused?.id === 'live-draft' ? [['Tab', 'Sane / Slop']] as KeyHint[] : [])] : [])]);

  function start() { error = ''; connection.connect(identity); }
  onMount(() => {
    identity = sessionStorage.getItem('sos.web.client') || crypto.randomUUID();
    sessionStorage.setItem('sos.web.client', identity);
    start();
    updates.resume(); void updates.poll();
    const unsubscribe = connection.subscribe(event => {
      if (event.type === 'btw.accepted') { expandedThreads = [event.branchId]; pendingThread = event.branchId; }
      if (event.type === 'btw.finished' && event.header?.branch?.id === pendingThread) {
        pendingThread = ''; void revealThread(event.header.branch);
      }
      if (['execution.failed', 'execution.cancelled', 'compaction.failed', 'compaction.cancelled', 'recap.cancelled', 'connection.closed', 'provider.selected'].includes(event.type) ||
          (event.type === 'request.failed' && !connection.state.running && !connection.state.summary)) restoreQueued();
      if (['execution.completed', 'recap.completed'].includes(event.type) || (event.type === 'compaction.completed' && !event.automatic)) queuedReady = !!queued;
      if (['message.accepted', 'session.created', 'execution.preparing'].includes(event.type)) { expandedThreads = []; recapIdle.activity(); }
    });
    const recapTimer = setInterval(() => {
      if (idleSession !== (live.session?.id ?? '') || live.running) { idleSession = live.session?.id ?? ''; recapIdle.activity(); }
      if (!live.session || !ready || working || implementing || queued || feature || settings || overlayOwnsKeys() || document.hidden) { recapIdle.pause(); return; }
      if (!live.info.last_history_is_recap && recapIdle.due(performance.now())) {
        recapIdle.markRequested(); void request('session.recap');
      }
    }, 1000);
    const refresh = () => { if (connection.state.connected) void connection.request('session.list').catch(() => {}); };
    window.addEventListener('focus', refresh);
    return () => { window.removeEventListener('focus', refresh); clearInterval(recapTimer); unsubscribe(); updates.close(); connection.close(); };
  });
  async function revealThread(branch: Payload) {
    if (!live.messages.some(item => item.id === branch.anchor)) await request('session.history', { sessionId: live.session?.id, direction: 'before', anchor: branch.pageAnchor || branch.anchor });
    await tick();
    document.querySelector(`[data-btw-id="${CSS.escape(branch.id)}"]`)?.scrollIntoView({ block: 'nearest' });
  }
  $effect(() => {
    if (queuedReady && queued && ready && !working && !dispatching) untrack(() => void dispatchQueue());
  });
  $effect(() => {
    if (ready && update.phase === 'completed' && update.current?.replace(/^v/, '') === __SOS_VERSION__.replace(/^v/, '')) untrack(() => {
      const saved = sessionStorage.getItem(RESUME_KEY);
      if (!saved) return;
      sessionStorage.removeItem(RESUME_KEY);
      try {
        const resume = JSON.parse(saved);
        if (!live.session && resume.offerId === update.offerId && resume.version === update.current &&
            Date.now() - resume.created < 86400000 && typeof resume.sessionId === 'string') void request('session.attach', { sessionId: resume.sessionId });
      } catch { /* Invalid resume metadata never becomes a daemon request. */ }
    });
  });
  async function reloadUpdate() {
    if ((draft || attachments.length || queued || Object.values(reviewDrafts).some(Boolean) || Object.values(btwDrafts).some(Boolean)) &&
        !await confirmAction('Reload the interface? Unsent drafts and attachments will be discarded.')) return;
    reloadConfirmed = true;
    window.location.reload();
  }
  function restoreQueued() {
    if (!queued) return;
    draft = [queued.text, draft].filter(Boolean).join('\n');
    attachments = [...queued.attachments, ...attachments]; literalDraft ||= queued.literal;
    queued = null; queuedReady = false;
  }
  async function dispatchQueue() {
    if (!queued) return;
    const next = queued; queued = null; queuedReady = false; dispatching = true;
    try { if (!await submitMessage(next.text, next.attachments, next.literal)) {
      draft = [next.text, draft].filter(Boolean).join('\n'); attachments = [...next.attachments, ...attachments]; literalDraft ||= next.literal;
    } } finally { dispatching = false; }
  }
  function beforeUnload(event: BeforeUnloadEvent) {
    // Leaving disconnects this tab from sosd, so the browser asks natively before closing.
    if (!reloadConfirmed && (live.connected || draft || attachments.length || queued || Object.values(reviewDrafts).some(Boolean) || Object.values(btwDrafts).some(Boolean))) { event.preventDefault(); event.returnValue = ''; }
  }
  // pagehide follows only a confirmed unload; a reload of this tab resumes within the server grace period.
  function pageHide() { connection.releaseOnUnload(); }
  function pageShow(event: PageTransitionEvent) { if (event.persisted) start(); }
  $effect(() => { document.title = `${live.running ? '[Running] ' : ''}${live.session?.title ?? 'New session'} · SOS`; });
  $effect(() => {
    const id = live.session?.id;
    untrack(() => {
      if (id && id !== displayedSession) {
        displayedSession = id; mode = live.session?.mode ?? 'sane';
        if (live.info.implementation_view) tab = 'implement';
      }
    });
  });
  async function request(type: string, fields: Payload = {}) {
    error = ''; busy = true;
    connection.clearError();
    try { return await connection.request(type, fields); }
    catch (failure) { error = failure instanceof Error ? failure.message : String(failure); }
    finally { busy = false; }
  }
  async function navigate(id: string | null) {
    if (queued) restoreQueued();
    if (live.running && !await confirmAction('Switching conversations cancels the current execution. Continue?')) return false;
    if ((draft || attachments.length) && !await confirmAction('Discard this unsent draft and its attachments?')) return false;
    const previousDraft = draft, previousAttachments = attachments;
    const result = await request(id ? 'session.attach' : 'session.new', id ? { sessionId: id } : {});
    if (result) {
      sidebarOpen = false;
      if (draft === previousDraft) { draft = ''; literalDraft = false; }
      if (attachments === previousAttachments) attachments = [];
      preview = []; previewLoaded = false;
      mode = live.session?.mode ?? 'sane'; tab = live.info.implementation_view ? 'implement' : 'discussion';
    }
    return !!result;
  }
  async function send() {
    if (!ready || readingFiles) return;
    const text = draft, submitted = attachments;
    const command = literalDraft ? {} : parseCommand(text, live.info);
    if (command.error) { error = command.error; return; }
    if (command.local) {
      if (submitted.length && !['undo', 'redo'].includes(command.local)) { error = 'Remove attachments before running a local command.'; return; }
      const done = await localCommand(command.local, command.input);
      if (done && draft === text && !['undo', 'redo'].includes(command.local)) draft = '';
      return;
    }
    if (!canSend) return;
    if (working) {
      try {
        const next = { text: [queued?.text, text].filter(Boolean).join('\n'), attachments: [...(queued?.attachments ?? []), ...submitted], literal: literalDraft || !!queued?.literal };
        messageWithAttachments(next.text, next.attachments);
        queued = next; draft = ''; attachments = []; literalDraft = false;
      } catch (failure) { error = String(failure); }
      return;
    }
    if (await submitMessage(text, submitted, literalDraft)) {
      if (draft === text) { draft = ''; literalDraft = false; }
      if (attachments === submitted) attachments = [];
    }
  }
  async function submitMessage(text: string, submitted: Attachment[], literal = false) {
    const command = literal ? {} : parseCommand(text, live.info);
    if (command.error || command.local) { error = command.error || 'A pending message cannot run a local command.'; return false; }
    let message: ReturnType<typeof messageWithAttachments>;
    try { message = messageWithAttachments(text, submitted); }
    catch (failure) { error = String(failure); return false; }
    if (live.page.hasNewer) {
      const refreshed = await request('session.history', { sessionId: live.session?.id, direction: 'latest' });
      if (!refreshed) return false;
    }
    const result = await request('message.send', { ...message, mode: implementing ? 'sane' : mode, ...(command.skills ? { skills: command.skills } : {}) });
    return !!result && ['session.created', 'message.accepted'].includes(result.type);
  }
  async function changeMode(value: 'sane' | 'slop') {
    const result = await request('mode.set', { mode: value });
    if (result?.type !== 'mode.updated') return false;
    mode = result.mode;
    return true;
  }
  async function objective(objectiveId: string, branchId: string, auto: boolean, confirmed = false) {
    if (auto && !confirmed) {
      autoObjective = { id: objectiveId, branch: branchId }; paceDialog.showModal(); return;
    }
    const result = await request(branchId ? 'implementation.view' : 'implementation.open', {
      sessionId: live.info.discussion_id || live.session?.id, ...(branchId ? { branchId } : { objectiveId }) });
    if (!result) return;
    tab = 'implement'; previewLoaded = false;
    if (!branchId) await request(auto ? 'implementation.auto_plan' : 'message.send', auto ?
      { sessionId: live.session?.id, pace } : { text: 'Implementation plan request', mode: 'sane', implementation_request: true });
  }
  async function discussion() {
    if (!implementing) { tab = 'discussion'; return; }
    if (complete || (archived && !live.info.active_implementation_id) || (!live.implementation && !live.running)) {
      const result = await request(complete && !archived ? 'implementation.close' : 'implementation.view', { sessionId: live.info.discussion_id });
      if (result) { tab = 'discussion'; previewLoaded = false; }
    } else {
      if (!previewLoaded) {
        const result = await request('session.history', { sessionId: live.info.discussion_id, direction: 'latest' });
        if (!result) return;
        preview = result.records; previewPage = result.header.page; previewLoaded = true;
      }
      tab = 'discussion';
    }
  }
  async function paginate(direction: string) {
    if (!ready || !live.session) return false;
    const result = await request('session.history', { sessionId: frozenDiscussion ? live.info.discussion_id : live.session?.id,
      direction, ...(direction !== 'latest' ? { anchor: direction === 'before' ? page.first : page.last } : {}) });
    if (result && frozenDiscussion) { preview = result.records; previewPage = result.header.page; }
    return !!result;
  }
  async function attachFiles(list: Iterable<File> | null, clipboard = false) {
    if (!list || readingFiles) return;
    readingFiles = true;
    error = '';
    try {
      const additions = await readAttachments(list, []);
      const next = [...attachments, ...additions.map(item => clipboard && item.kind === 'image' ? { ...item, origin: 'clipboard' } : item)];
      messageWithAttachments(draft, next); attachments = next;
    } catch (failure) { error = String(failure); }
    finally { readingFiles = false; }
  }
  function paste(event: ClipboardEvent) {
    const files = event.clipboardData?.files;
    if (files?.length) { event.preventDefault(); void attachFiles(files, true); return; }
    const text = event.clipboardData?.getData('text/plain') ?? '';
    if (text.length > 1000 || text.split('\n').length > 8) {
      event.preventDefault();
      const item: Attachment = { id: crypto.randomUUID(), kind: 'text', pasted: true, text, name: `Pasted text (${text.split('\n').length} lines)`, size: new TextEncoder().encode(text).length };
      try { messageWithAttachments(draft, [...attachments, item]); attachments = [...attachments, item]; } catch (failure) { error = String(failure); }
    } else if (!draft.trim() && text.trimStart().startsWith('/')) literalDraft = true;
  }
  async function cancel() {
    if (await confirmAction('Cancel the current execution? Partial effects may already exist.')) void request('execution.cancel');
  }
  async function saveKey() { const secret = key; key = ''; await request('auth.api', { provider, key: secret }); }
  async function oauth() { auth = await request('auth.start', { provider: 'openai', method: 'device' }) ?? null; }
  function openSettings() {
    provider = live.info.provider || 'openai'; model = ''; key = '';
    credentialsOpen = !!auth;
    settings = true; settingsDialog.showModal();
    settingsDialog.querySelector('.settings-body')?.scrollTo(0, 0);
  }
  async function localCommand(name: string, input = '') {
    if (name === 'connect' || name === 'model') {
      feature = name;
    } else if (['permissions', 'mcps', 'resume'].includes(name)) feature = name;
    else if (name === 'btw') {
      if (!live.session) { error = 'Start a principal conversation before using /btw.'; return false; }
      const continuation = /^(btw-[1-9][0-9]*)\s+([\s\S]+)$/.exec(input);
      if (input) {
        if (/^btw-[1-9][0-9]*$/.test(input)) { error = 'Add a message after the BTW branch ID.'; return false; }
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
    else if (['worktree', 'undo', 'redo'].includes(name)) {
      if (working || !ready) { error = `Wait for the current operation to finish before using /${name}.`; return false; }
      if (name === 'worktree') worktreesOpen = true;
      else {
        if (!live.session) { error = 'Start a conversation before using undo/redo.'; return false; }
        const previousDraft = draft, previousAttachments = attachments;
        const result = await request(`session.${name}`);
        if (!result) return false;
        if (draft === previousDraft) draft = name === 'undo' ? result.draft.text : '';
        if (attachments === previousAttachments) attachments = name === 'undo' ? result.draft.attachments : [];
        mode = live.session?.mode ?? mode;
        preview = []; previewLoaded = false;
      }
    }
    return true;
  }
  async function disconnect() {
    if (!ready) return;
    if (await confirmAction('Disconnect this web integration? Its active execution will be cancelled. Other clients are unaffected.')) {
      settingsDialog.close(); connection.release();
    }
  }
  async function navigateTurn(direction: 'undo' | 'redo') {
    if (!canNavigateTurn) return;
    if ((draft || attachments.length) && !await confirmAction('Replace the current draft and attachments by navigating this turn?')) return;
    if (!canNavigateTurn) return;
    await localCommand(direction);
  }
  function composerKey(event: KeyboardEvent) {
    if (event.repeat && event.key === 'Enter' && !event.shiftKey) { event.preventDefault(); return; }
    if (suggestions?.handleKey(event) || event.isComposing) return;
    if (event.key === 'Enter' && !event.shiftKey && !event.ctrlKey && !event.metaKey && !event.altKey) {
      event.preventDefault(); void send();
    } else if (event.key === 'j' && event.ctrlKey && !event.metaKey && !event.altKey) {
      event.preventDefault(); const field = event.target as HTMLTextAreaElement;
      field.setRangeText('\n', field.selectionStart, field.selectionEnd, 'end'); draft = field.value;
    }
  }
  function keydown(event: KeyboardEvent) {
    if (event.defaultPrevented || event.isComposing || event.metaKey || event.altKey) return;
    if (event.repeat && !event.shiftKey && ['Enter', 'Tab', 'Escape'].includes(event.key)) { event.preventDefault(); return; }
    const target = event.target as HTMLElement;
    if (overlayOwnsKeys()) {
      if (!editable(target) && !event.ctrlKey && ['ArrowLeft', 'ArrowRight'].includes(event.key)) {
        const actions = target.closest('.dialog-actions, .settings-actions, .settings-inline-actions');
        if (actions) { event.preventDefault(); moveChoice(actions, event.key === 'ArrowLeft' ? -1 : 1); }
      }
      return;
    }
    if (event.ctrlKey && event.key === 'q') { event.preventDefault(); if (!event.repeat) void disconnect(); return; }
    if (live.permission || live.question) {
      const card = document.querySelector(live.permission ? '[aria-label="Permission requested"]' : '[aria-label="Question"]');
      if (!ready || editable(target) || event.ctrlKey) return;
      if (['ArrowLeft', 'ArrowUp', 'ArrowRight', 'ArrowDown'].includes(event.key)) {
        event.preventDefault(); moveChoice(card, ['ArrowLeft', 'ArrowUp'].includes(event.key) ? -1 : 1);
      } else if (event.key === 'Enter' && !card?.contains(target)) {
        event.preventDefault(); card?.querySelector<HTMLButtonElement>('button:not(:disabled)')?.focus();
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
    } else if (event.key === 'Escape' && working && ready && !frozenDiscussion) {
      event.preventDefault(); void cancel();
    } else if (event.key === 'Tab' && !event.shiftKey && target.id === 'live-draft' && !implementing && !live.running && ready) {
      event.preventDefault(); void changeMode(mode === 'sane' ? 'slop' : 'sane');
    }
  }
</script>

<svelte:window onkeydown={keydown} onbeforeunload={beforeUnload} onpagehide={pageHide} onpageshow={pageShow} onfocusin={event => focused = event.target as HTMLElement} />
<main class="native-shell live-shell">
  <ConfirmDialog />
  {#if feature === 'permissions'}<PermissionsDialog {connection} info={live.info} onclose={() => feature = ''} />
  {:else if feature === 'mcps'}<McpsDialog {connection} initialAuth={live.mcpAuth} onclose={() => feature = ''} />
  {:else if feature === 'connect'}<ProvidersDialog {connection} initialAuth={live.providerAuth} onclose={() => feature = ''} onselected={() => { mode = 'sane'; tab = 'discussion'; preview = []; }} />
  {:else if feature === 'model'}<ModelsDialog {connection} info={live.info} onclose={() => feature = ''} />
  {:else if feature === 'resume'}<ResumeDialog {connection} sessions={live.sessions} workspace={live.info.workspace} {navigate} onclose={() => feature = ''} />
  {:else if feature === 'btw'}<BtwDialog {connection} {live} bind:branchId={btwBranch} bind:drafts={btwDrafts} onclose={() => feature = ''} />{/if}
  {#if attachmentDetail}<AttachmentDialog attachment={attachmentDetail} onclose={() => attachmentDetail = null} />{/if}
  {#if worktreesOpen}<WorktreeDialog {connection} info={live.info} {mode} onclose={() => worktreesOpen = false} />{/if}
  {#if live.connected && live.question?.type === 'bash_prompt.requested'}
    {#key `${live.question.sessionId}/${live.question.questionId}`}
      <BashPromptDialog prompt={live.question} {connection} disabled={!ready} />
    {/key}
  {/if}
  <dialog bind:this={settingsDialog} use:modal class="settings-dialog" aria-labelledby="settings-title"
    onclose={() => { settings = false; key = ''; credentialsOpen = false; }}
    onclick={event => {
      if (event.target !== settingsDialog) return;
      const box = settingsDialog.getBoundingClientRect();
      if (event.clientX < box.left || event.clientX > box.right || event.clientY < box.top || event.clientY > box.bottom) settingsDialog.close();
    }} onkeydown={event => { if (event.key === 'Escape') { event.preventDefault(); settingsDialog.close(); } }}>
    <header class="settings-header">
      <h2 id="settings-title">Settings</h2>
      <button type="button" class="icon-control" aria-label="Close settings" onclick={() => settingsDialog.close()}>
        <Icon name="close" />
      </button>
    </header>
    <div class="settings-resize" use:resize={{ throttle: false }}><div class="settings-body">
      {#if settings && (error || live.error)}<StatusBox error title={error || live.error} />{/if}
      <section class="settings-section" aria-labelledby="provider-heading">
        <h3 id="provider-heading">Account</h3>
        <div class="settings-row"><span>Provider</span><Select label="Provider" variant="inline" bind:value={provider} options={[
          { value: 'openai', label: 'OpenAI' }, { value: 'openrouter', label: 'OpenRouter' },
          ...(live.info.provider && !['openai', 'openrouter'].includes(live.info.provider) ? [{ value: live.info.provider, label: live.info.provider_name || live.info.provider }] : [])]} /></div>
        <Disclosure class="settings-credentials" title="Connect provider" bind:open={credentialsOpen} onchange={open => { if (!open) key = ''; }}>
        {#if ['openai', 'openrouter'].includes(provider)}
          <div class="settings-field"><label for="settings-api-key">API key</label>
            <div class="settings-field-control"><input id="settings-api-key" type="password" bind:value={key} autocomplete="off" placeholder="Enter an API key" />
              <Button variant="ghost" aria-label="Connect API key" disabled={!ready || !key} onclick={saveKey}>Connect</Button>
            </div>
          </div>
          {#if provider === 'openai'}<div class="settings-actions"><Button variant="ghost" disabled={!ready} onclick={oauth}>Connect with device code</Button></div>{/if}
        {/if}
        {#if auth}
          <SafeContent html={renderMarkdown(`${auth.instructions ?? ''}\n\n${auth.url ? `[Open authorization page](${auth.url})` : ''}`)} />
          <div class="settings-actions">
            <Button variant="ghost" disabled={!ready} onclick={async () => { const result = await request('auth.poll', { authId: auth?.authId }); if (result?.type === 'auth.saved') auth = null; }}>Check authorization</Button>
            <Button variant="ghost" disabled={!ready} onclick={async () => { await request('auth.cancel', { authId: auth?.authId }); auth = null; }}>Cancel authorization</Button>
          </div>
        {/if}
        <p class="settings-hint">Credentials stay with sosd, never in browser storage or chat.</p>
        </Disclosure>
      </section>
      <section class="settings-section" aria-labelledby="model-heading">
        <h3 id="model-heading">Model</h3>
        <div class="settings-field"><label for="settings-model-id">Model ID</label>
          <div class="settings-field-control"><input id="settings-model-id" bind:value={model} placeholder={live.info.model ?? 'Model ID'} />
            <Button variant="ghost" aria-label="Select model" disabled={!ready || !model.trim()} onclick={() => request('model.select', { provider, model: model.trim() })}>Apply</Button>
          </div>
        </div>
        <div class="settings-row"><span>Reasoning</span><div class="settings-inline-actions">
          <span class="settings-hint">{live.info.reasoning === 'none' ? 'No reasoning' : live.info.reasoning || 'Default'}</span>
          <Button variant="ghost" disabled={!ready} onclick={() => request('reasoning.next')}>Next level</Button></div>
        </div>
        <div class="settings-row"><span>Implementation pace</span><PacePicker bind:value={pace} /></div>
        <div class="settings-actions"><Button onclick={() => { settingsDialog.close(); feature = 'connect'; }}>Manage providers</Button><Button onclick={() => { settingsDialog.close(); feature = 'model'; }}>Full model catalog</Button></div>
        <div class="settings-actions"><Button onclick={() => { settingsDialog.close(); feature = 'permissions'; }}>Permissions</Button><Button onclick={() => { settingsDialog.close(); feature = 'mcps'; }}>MCP servers</Button></div>
        <p class="settings-hint">Permission policy: {live.info.permission_mode ?? 'ask'}.</p>
      </section>
      <section class="settings-section" aria-labelledby="display-heading">
        <h3 id="display-heading">Display</h3>
        <Choice kind="switch" label="Show keyboard shortcuts" bind:checked={showKeyboardHelp} />
      </section>
      <section class="settings-section" aria-labelledby="connection-heading">
        <h3 id="connection-heading" class="sr-only">Connection</h3>
        <div class="settings-row"><span class="settings-connection" class:connected={live.connected}><span class="connection-dot" aria-hidden="true"></span>{live.connected ? 'Connected to sosd' : 'Disconnected'}</span>
          <Button variant="ghost" disabled={!ready} onclick={disconnect} aria-label="Release connection">Disconnect</Button></div>
        {#if live.info.workspace}<p class="settings-workspace">{live.info.workspace}</p>{/if}
      </section>
    </div></div>
  </dialog>
  <dialog bind:this={paceDialog} use:modal class="ds-modal" aria-label="Choose implementation pace">
    <div class="ds-dialog-resize" use:resize={{ throttle: false }}><div class="ds-dialog-content">
    <h2>Implementation pace</h2>
    <PacePicker bind:value={pace} />
    <p>Generate the plan and start construction. Human validation remains separate.</p>
    <Button onclick={() => { paceDialog.close(); if (autoObjective) void objective(autoObjective.id, autoObjective.branch, true, true); }}>Start auto plan</Button>
    <Button onclick={() => paceDialog.close()}>Cancel</Button>
    </div></div>
  </dialog>
  <Sidebar collapsed={sidebarCollapsed} open={sidebarOpen} id="session-sidebar">
    <h1 class="sidebar-brand"><img src={wordmark} alt="SOS" /><button class="icon-control desktop-sidebar-toggle" type="button" aria-label={sidebarCollapsed ? 'Expand sidebar' : 'Collapse sidebar'} aria-expanded={!sidebarCollapsed} onclick={() => sidebarCollapsed = !sidebarCollapsed}><Icon name="menu" /></button><button class="icon-control mobile-sidebar-close" type="button" aria-label="Close sessions" onclick={() => sidebarOpen = false}><Icon name="close" /></button></h1>
    <Button class="sidebar-action" aria-label="New chat" title="New chat" disabled={!ready || readingFiles} onclick={() => navigate(null)}>
      <Icon name="newChat" />
      <span class="sidebar-label">New chat</span>
    </Button>
    <h2 class="recents-heading" id="recents-heading">Recents</h2>
    <Button variant="ghost" class="sidebar-action" aria-label="Resume session" title="Resume session" onclick={() => feature = 'resume'}><Icon name="resume" /><span class="sidebar-label">Resume session</span></Button>
    <nav class="recent-sessions" aria-labelledby="recents-heading">
      {#each live.sessions as session (session.id)}
        <button class="recent-session" disabled={!ready || readingFiles} title={session.title}
          aria-current={session.id === (live.info.discussion_id || live.session?.id) ? 'page' : undefined}
          onclick={() => navigate(session.id)}>{session.title}</button>
      {/each}
    </nav>
    <Button class="sidebar-action settings-toggle" aria-label="Settings" title="Settings" aria-haspopup="dialog" onclick={openSettings}><Icon name="settings" /><span class="sidebar-label">Settings</span></Button>
  </Sidebar>
  <div class="native-workspace">
    <span class="web-version" aria-label="Version">{update.enabled ? update.current || __SOS_VERSION__ : __SOS_VERSION__}</span>
    <div class="mobile-toolbar"><button class="icon-control" type="button" aria-label="Saved sessions" aria-expanded={sidebarOpen} aria-controls="session-sidebar" onclick={() => sidebarOpen = !sidebarOpen}><Icon name="menu" /></button><span>SOS</span></div>
    {#if live.session?.title}<div class="session-heading"><h1 class="session-title" title={live.session.title}>{live.session.title}</h1></div>{/if}
    {#if implementing}<header class="workspace-header">
      <TabBar id="workspace-tab" panelId="workspace-panel" label="Workspace tabs" value={tab} disabled={!ready}
        items={[{ id: 'discussion', label: 'Discussion' }, { id: 'implement', label: 'Implement' }]}
        onselect={value => { if (value === 'discussion') void discussion(); else tab = 'implement'; }} />
    </header>{/if}
    {#if !feature && live.providerAuth}<Button onclick={() => feature = 'connect'}>Continue provider authorization</Button>{/if}
    {#if !feature && live.mcpAuth?.url}<Button onclick={() => feature = 'mcps'}>Continue MCP authorization</Button>{/if}
    <div class="workspace-body" id="workspace-panel" role={implementing ? 'tabpanel' : undefined} aria-labelledby={implementing ? `workspace-tab-${tab}` : undefined}>
      {#if implementing && tab === 'implement' && live.implementation}
        {#key live.session?.id}<LiveImplementation bind:this={inspection} bind:help={implementationHelp} bind:drafts={reviewDrafts} {focused} state={live} {connection} {initialInspection} {status} blocked={updateBlocked} memory={inspectionMemory} positions={inspectionPositions} oncommand={localCommand} onerror={message => error = message} />{/key}
      {:else}
        <div class="discussion-column" class:empty-home={home}>
          {#if home}<div class="home-intro" aria-live="polite"><p>{mode === 'sane' ? 'Build together, step by step.' : 'Describe it. Let SOS build.'}</p></div>
          {:else}<ReadingPane viewKey={`${live.session?.id ?? 'new'}/${tab}`} {positions} followLatest={!page.hasNewer}
            hasOlder={!!page.hasOlder} hasNewer={!!page.hasNewer} loadPage={paginate}>
            <LiveConversation records={displayMessages} info={live.info} {connection} threads={frozenDiscussion ? {} : live.threads} bind:expandedThreads
              onbtw={id => { btwBranch = id; feature = 'btw'; }}
              animate={live.running && !frozenDiscussion}
              sessionId={frozenDiscussion ? live.info.discussion_id : live.session?.id ?? ''}
              readonly={frozenDiscussion || archived || !ready || live.running} onobjective={objective} />
          </ReadingPane>{/if}
          {#if Object.keys(live.threads).length && !frozenDiscussion}<Button variant="ghost" onclick={() => feature = 'btw'}>Browse side conversations</Button>{/if}
          {#if !frozenDiscussion && !archived}
            <div class="composer-host chat-composer-host">
              <div class="composer-notices">{@render status()}
              {#if queued}<div aria-label="Pending message"><StatusBox><Disclosure title="Pending message"><p class="plain-message">{queued.text}</p><p>{queued.attachments.length} attachments</p></Disclosure>{#snippet actions()}<Button variant="ghost" onclick={restoreQueued}>Restore pending draft</Button>{/snippet}</StatusBox></div>{/if}
               {#if working && !live.permission && !live.question}<StatusBox title={live.summary ? live.summary.kind === 'recap' ? 'Conversation Recap' : 'Compaction' : undefined}>
                {#if live.summary}<span>Working{live.summary.attempt > 1 ? ` · ${live.summary.attempt} / ${live.summary.limit}` : ''}…</span>
                {:else if live.retry}<RetryStatus retry={live.retry} />
                {:else if waiting.length}{#each waiting as item}<WaitStatus status={item.arguments?.status || 'Waiting for external operation'} />{/each}
                {:else}<AgentStatus active={!live.permission && !live.question} label={live.permission ? 'Waiting for permission' : live.question ? 'Waiting for your answer' : 'Working'} />{/if}
                {#if live.running}<div class="execution-meta"><span>{live.info.execution_model || live.info.model} · {live.info.execution_reasoning || live.info.reasoning}</span><ExecutionTiming startedAt={live.startedAt} /></div>{/if}
              </StatusBox>{/if}</div>
              <div class="composer-input-region">
              <WorkspaceWaves />
              <div class="ds-resize" use:resize><div class="ds-resize-content">
                <form class="chat-composer" onsubmit={event => { event.preventDefault(); void send(); }}>
                  <div class="composer-location"><p class="chat-workspace" aria-label="Session workspace" title={live.info.workspace || live.session?.workspace || ''}>{live.info.workspace || live.session?.workspace || 'Workspace unavailable'}</p>
                    {#if live.session && !implementing}<div class="turn-navigation" role="group" aria-label="Turn navigation">
                      <button type="button" class="icon-control" aria-label="Undo last turn" title="Undo last turn and supported file changes" disabled={!canNavigateTurn} onclick={() => navigateTurn('undo')}><Icon name="undo" size="sm" /></button>
                      <button type="button" class="icon-control" aria-label="Redo last turn" title="Redo last turn and supported file changes without replaying tools" disabled={!canNavigateTurn} onclick={() => navigateTurn('redo')}><Icon name="redo" size="sm" /></button>
                    </div>{/if}
                  </div>
                  <CommandSuggestions bind:this={suggestions} bind:value={draft} bind:open={suggestionsOpen} info={live.info} target="live-draft"
                    quotes={displayMessages.filter(item => ['user', 'assistant'].includes(item.role)).map(textContent).filter(Boolean)} />
                {#if attachments.length}<div class="draft-attachments" aria-label="Attachments">
                  {#each attachments as attachment (attachment.id)}
                    <button type="button" class="attachment-chip" aria-label={`View ${attachment.name}`} onclick={() => attachmentDetail = attachment}>{attachment.kind === 'image' ? 'Image' : attachment.pasted ? 'Pasted text' : 'Document'} · {attachment.name}</button>
                    <button type="button" class="attachment-chip" title={attachment.name} aria-label={`Remove ${attachment.name}`} disabled={readingFiles || busy}
                      onclick={() => attachments = attachments.filter(item => item.id !== attachment.id)}><span>{attachment.name}</span><span aria-hidden="true">×</span></button>
                  {/each}
                </div>{/if}
                <textarea id="live-draft" aria-label={implementing ? 'Planning draft' : 'Discussion draft'} data-composer
                   bind:value={draft} placeholder="What would you like to build?" rows="3" disabled={!live.connected || live.restoring || live.navigating}
                   oninput={event => { if (!event.currentTarget.value) literalDraft = false; }}
                   onpaste={paste} ondragover={event => { if (event.dataTransfer?.types.includes('Files')) event.preventDefault(); }}
                   ondrop={event => { if (event.dataTransfer?.files.length) { event.preventDefault(); void attachFiles(event.dataTransfer.files); } }}
                   onkeydown={composerKey}></textarea>
                <div class="chat-composer-toolbar">
                  <div class="composer-toolbar-start">
                  <input bind:this={fileInput} type="file" accept={ACCEPT_ATTACHMENTS} multiple hidden aria-label="Choose attachments"
                    onchange={event => { void attachFiles(event.currentTarget.files); event.currentTarget.value = ''; }} />
                  <button type="button" class="icon-control attach-control" aria-label="Add attachments" title="Add text documents or images"
                    disabled={!ready || readingFiles} onclick={() => fileInput?.click()}>
                    <Icon name="plus" size="lg" />
                  </button>
                  <ModePicker mode={implementing ? 'sane' : mode} disabled={!ready || live.running || implementing} onselect={changeMode} />
                  </div>
                  <span class="chat-context-usage statistics" aria-label="Context usage" title={`${contextUsage(live.info)} · Latest provider context / effective limit. Excludes later additions and unsent input. A dash means unavailable.`}>{contextUsage(live.info, true)}</span>
                  <div class="composer-toolbar-end">
                  <ModelPicker {connection} info={live.info} {ready} onsettings={openSettings}
                    onselect={async (provider, model) => !!await request('model.select', { provider, model })} />
                  {#if working}<button type="submit" class="icon-control" aria-label="Queue message" title="Queue message" disabled={!canSend}><Icon name="arrowUp" /></button><button type="button" class="icon-control send-control" aria-label="Cancel execution" title="Cancel execution" disabled={!ready} onclick={cancel}>
                    <Icon name="stop" />
                  </button>{:else}<button type="submit" class="icon-control send-control" aria-label="Send" title="Send (Enter) · New line (Shift+Enter)" disabled={!canSend}>
                    <Icon name="arrowUp" size="lg" />
                  </button>{/if}
                  </div>
                </div>
                {#if readingFiles}<span class="attachment-loading" role="status">Reading files…</span>{/if}
              </form>
              </div></div>
              </div>
            </div>
          {:else}{@render status()}<p class="secondary">{archived ? 'Historical implementation · read-only.' : 'Finish implementation before sending a Discussion message.'}</p>{/if}
        </div>
        {#if implementing && tab === 'implement' && live.info.implementation_plan}
          <aside class="live-plan"><h2>Implementation plan</h2><SafeContent html={renderMarkdown(textContent(live.info.implementation_plan))} />
            <div class="planning-actions"><PacePicker bind:value={pace} />
            <Button implementGlow disabled={!ready || live.running || archived || !live.info.implementation_plan_ready} onclick={() => request('implementation.start', { sessionId: live.session?.id, pace })}>Implement</Button>
            </div>
          </aside>
        {/if}
      {/if}
    </div>
    {#if showKeyboardHelp}<KeyboardHelp items={help} />{/if}
  </div>
</main>
{#snippet status()}
  <UpdateStatus state={update} onstart={() => { restoreQueued(); void updates.start(live.session?.id); }} onreload={reloadUpdate} />
  {#if live.permission}
    <section class="live-permission" aria-label="Permission requested">
      <h2>Allow {live.permission.tool}?</h2><p>{live.permission.permission}</p>
      <pre>{JSON.stringify(live.permission.arguments ?? live.permission.details, null, 2)}</pre>
      <p class="secondary">Workspace: {live.permission.working_directory ?? live.info.workspace}</p>
      <div class="actions">
        <Button disabled={!ready} onclick={() => request('permission.reply', { permissionId: live.permission?.permissionId, decision: 'yes' })}>Allow once</Button>
        <Button disabled={!ready} onclick={() => request('permission.reply', { permissionId: live.permission?.permissionId, decision: 'no' })}>Deny and cancel</Button>
        <Button disabled={!ready} onclick={async () => { const permissionId = live.permission?.permissionId;
          if (await confirmAction(`Remember approval for: ${JSON.stringify(live.permission?.always ?? [])}?`) && live.permission?.permissionId === permissionId)
            void request('permission.reply', { permissionId, decision: 'always' }); }}>Always for displayed scopes</Button>
      </div>
    </section>
  {/if}
  {#if live.question && live.question.type !== 'bash_prompt.requested'}
    <section class="live-permission" aria-label="Question"><h2>{live.question.question}</h2><div class="actions">
      {#each live.question.options ?? [] as option, index}<Button disabled={!ready} onclick={() => request('question.reply', { questionId: live.question?.questionId, choice: index })}>{typeof option === 'string' ? option : option.label}</Button>{/each}
      <Button disabled={!ready} onclick={() => request('question.reject', { questionId: live.question?.questionId })}>Cancel question</Button>
    </div></section>
  {/if}
  {#if implementing && live.implementation && tab === 'implement' && (live.retry || waiting.length)}<StatusBox>{#if live.retry}<RetryStatus retry={live.retry} />{:else}{#each waiting as item}<WaitStatus status={item.arguments?.status || 'Waiting for external operation'} />{/each}{/if}</StatusBox>{/if}
  {#if !live.connected && !updateBlocked}<StatusBox title="Daemon connection">{live.error || 'Connecting to the shared sosd…'}{#snippet actions()}<Button onclick={start}>Reconnect</Button>{/snippet}</StatusBox>
  {:else if live.restoring}<StatusBox title="Restoring history">Waiting for the complete daemon snapshot…</StatusBox>
  {:else if live.navigating}<StatusBox title="Updating conversation">Waiting for the complete undo/redo snapshot…</StatusBox>{/if}
  {#if live.info.auto_plan_pending}<StatusBox title={live.info.auto_plan_running ? 'Generating implementation plan' : 'Auto plan paused'}>{live.info.auto_plan_error || 'Construction starts only after a finalized plan.'}
    {#snippet actions()}{#if !live.info.auto_plan_running}<Button disabled={!ready} onclick={() => request('implementation.auto_plan', { sessionId: live.session?.id, pace: live.info.auto_plan_pace || pace })}>Retry auto plan</Button>{/if}{/snippet}</StatusBox>{/if}
  {#if !settings && (error || (live.connected && live.error))}<StatusBox error title={error || live.error} />{/if}
{/snippet}
<style>
  .web-version { position: absolute; top: var(--space-3); right: var(--space-4); color: var(--color-text-secondary); font-size: var(--text-control); pointer-events: none; }
  .composer-notices { display: grid; gap: var(--space-2); padding-inline: max(var(--panel-padding), calc((100% - var(--conversation-max-width)) / 2)); margin-bottom: var(--space-2); }
  .composer-notices:not(:has(:global(*))) { display: none; }
  .execution-meta { display: flex; gap: var(--space-3); margin-top: var(--space-1); color: var(--color-text-secondary); font-size: var(--text-description); }
  @media (max-width: 700px) { .composer-notices { padding-inline: var(--space-3); } }
</style>
