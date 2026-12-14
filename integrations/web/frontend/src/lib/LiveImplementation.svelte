<script lang="ts">
  import { tick, untrack, onMount, onDestroy, type Snippet } from 'svelte';
  import Button from './Button.svelte';
  import Composer from './Composer.svelte';
  import Dictation from './Dictation.svelte';
  import SafeContent from './SafeContent.svelte';
  import LiveConversation from './LiveConversation.svelte';
  import ReadingPane from './ReadingPane.svelte';
  import Disclosure from './ui/Disclosure.svelte';
  import type { ReadingPosition } from './reading-positions';
  import ChangesTree from './ChangesTree.svelte';
  import { liveChanges, relativeDirectory, repositoryPath } from './changes';
  import type { DirectoryView } from './protocol';
  import LiveDiff from './LiveDiff.svelte';
  import Icon from './ui/Icon.svelte';
  import ResizablePanel from './ui/ResizablePanel.svelte';
  import Select from './ui/Select.svelte';
  import TaskProgress from './ui/TaskProgress.svelte';
  import CommandSuggestions from './CommandSuggestions.svelte';
  import { parseCommand } from './commands';
  import { editable, moveChoice, pageScroll, type KeyHint } from './keyboard';
  import { confirmAction } from './ui/confirmation.svelte';
  import { renderMarkdown } from './markdown';
  import { statistics } from './statistics';
  import ExecutionTiming from './ExecutionTiming.svelte';
  import StatusBox from './StatusBox.svelte';
  import type { DaemonConnection, LiveState, Payload } from './daemon';
  let { state: live, connection, onerror, initialInspection, oncommand, onfinish, onvoice, literal = $bindable({}), status, sendTimer, blockSend, attention, blocked = false, help = $bindable([]), drafts = $bindable({}), focused, memory = new Map<string, Payload>(), positions = new Map<string, number>(), reviewPositions = new Map<string, ReadingPosition>() }: {
    onvoice: () => void; literal?: Record<string, boolean>;
    state: LiveState; connection: DaemonConnection; onerror: (message: string) => void;
    initialInspection?: { substep: number; diff: number; review?: boolean };
    oncommand: (name: string) => void; help?: KeyHint[]; drafts?: Record<string, string>; focused?: HTMLElement;
    onfinish: () => Promise<void>;
    memory?: Map<string, Payload>; positions?: Map<string, number>;
    status?: Snippet;
    sendTimer?: Snippet;
    blockSend?: () => boolean;
    attention?: Snippet; reviewPositions?: Map<string, ReadingPosition>;
    blocked?: boolean;
  } = $props();
  let selected = $state(0);
  let selectedPart = $state(untrack(() => initialInspection?.substep ?? -1));
  let expanded = $state<number[]>(untrack(() => initialInspection ? [0] : []));
  let root = $state<HTMLElement>()!;
  let suggestions = $state<CommandSuggestions>();
  let suggestionsOpen = $state(false);
  let hunk = $state(0);
  let jumpToHunk = $state(false);
  let reviewSending = $state(false);
  let proposalFocus = '';
  let panel = $state<'step' | 'plan' | 'conclusion' | 'diff'>(untrack(() => initialInspection ? 'diff' : 'step'));
  let diffSelection = $state(untrack(() => ({ substep: initialInspection?.substep ?? 0, diff: initialInspection?.diff ?? 0 })));
  let diffView = $state('unified');
  let version = $state(-1);
  let busy = $state(false);
  let reviewOpen = $state(untrack(() => !!initialInspection?.review));
  let reviewExpanded = $state(false), reviewWidth = $state<number | undefined>();
  let reviewReader = $state<ReadingPane>();
  let versionsError = $state('');
  let versionsLoading = $state(false);
  let historyKey = '';
  const reviewToggleId = $props.id();
  const directories = new Map<string, DirectoryView>();
  let versionDetails = $state<Record<string, Payload>>({});
  let detailRetry = $state(0), versionError = $state(''), diffError = $state('');
  const diffCache = new Map<string, Payload>();
  let loadedDiff = $state<{ key: string; value: Payload } | null>(null);
  let readsReady = $derived(live.connected && !live.restoring);
  let versionKey = $derived(version >= 0 && live.versions[version]?.lazy ? `${live.session?.id}/${live.versions[version].revision}` : '');
  let current = $derived(version < 0 ? live.implementation : versionKey ? versionDetails[versionKey] : live.versions[version]);
  $effect(() => {
    const key = versionKey; detailRetry;
    if (!key || !readsReady || untrack(() => !!versionDetails[key])) return;
    let active = true;
    versionError = '';
    const fields = untrack(() => ({ sessionId: live.session?.id, revision: live.versions[version].revision }));
    void connection.request('implementation.version', fields).then(result => {
      if (active) versionDetails = { ...versionDetails, [key]: result.implementation };
    }).catch(error => { if (active) versionError = String(error); });
    return () => { active = false; };
  });
  let activeStarted = $state(0);
  $effect(() => {
    const step = current?.steps?.[current.work_step];
    const part = step?.substeps?.[current?.work_substep] ?? step?.validation;
    activeStarted = current?.status === 'running' && typeof current.active_duration_ms === 'number' ?
      Date.now() - ((step?.whole.duration_ms ?? 0) + current.active_duration_ms - (part?.duration_ms ?? 0)) : 0;
  });
  let revisionPlanning = $derived(!!current?.revision_planning);
  let revisionPreparing = $derived(current?.status === 'revising');
  let draftKey = $derived(`${live.session?.id}/${revisionPlanning ? 'revision' : 'step'}/${selected}`);
  let draft = $derived(drafts[draftKey] ?? '');
  function setDraft(value: string, key = draftKey) {
    drafts = { ...drafts, [key]: value };
    if (!value) delete literal[key];
  }
  let reviewThread = $derived(revisionPlanning ? live.revisionReview : live.review?.step === selected ? live.review : null);
  let reviewRunning = $derived(reviewThread?.status === 'running');
  let reviewBusy = $derived(live.reviewPending || reviewSending || reviewRunning);
  let archived = $derived(version >= 0 || !!live.info.implementation_archive);
  let built = $derived(current?.steps?.[selected]);
  let changes = $derived(liveChanges(built, selected, selectedPart));
  let definition = $derived(current?.plan?.steps?.[selected]);
   let descriptor = $derived(built?.substeps?.[diffSelection.substep]?.diffs?.[diffSelection.diff]);
   let diffKey = $derived(panel === 'diff' && descriptor?.lazy ?
     `${live.session?.id}/${current?.revision}/${selected}/${built?.generation}/${built?.progress_boundary}/${diffSelection.substep}/${descriptor.path}` : '');
   let diff = $derived(descriptor?.lazy && loadedDiff?.key === diffKey ? loadedDiff.value : descriptor);
   $effect(() => {
     const key = diffKey; detailRetry;
     if (!key || !readsReady) return;
     diffError = '';
     const cached = diffCache.get(key);
     if (cached) { loadedDiff = { key, value: cached }; return; }
     let active = true;
     const fields = untrack(() => ({ sessionId: live.session?.id, revision: current?.revision, step: selected,
       substep: diffSelection.substep, path: descriptor.path, generation: built.generation, boundary: built.progress_boundary }));
      void connection.implementationDiff(fields, () => active && diffKey === key).then(result => {
        if (!active) return;
        if (diffCache.size >= 8) diffCache.delete(diffCache.keys().next().value!);
        diffCache.set(key, result); loadedDiff = { key, value: result };
     }).catch(error => { if (active) diffError = String(error); });
     return () => { active = false; };
   });
  let diffOptions = $derived((built?.substeps?.[selectedPart]?.diffs ?? []).map((item: Payload, index: number) => ({ value: String(index), label: item.path })));
  let validationStep = $derived(archived || current?.proposed_rework || current?.status === 'revising' ? -1 :
    (current?.steps.findIndex((step: Payload) => !step.whole.reviewed) ?? -1));
  let eligible = $derived(!!built?.whole.complete && selected === validationStep);
  let humanValidation = $derived(selectedPart >= 0 && selectedPart === built?.substeps.length);
  let inspectedPart = $derived(built?.substeps?.[selectedPart]);
  let canReview = $derived(!archived && (!!built?.whole.complete || revisionPlanning || (revisionPreparing && !!current?.proposed_rework)) && selected === current?.review_step);
  let reviewVisible = $derived(reviewOpen && canReview && (panel === 'step' || panel === 'diff'));
  let ready = $derived(live.connected && !live.restoring && !busy && !blocked);
  let canMutate = $derived(ready && !live.permission && !live.question);
  let canFinish = $derived(!archived && current?.status === 'completed' && current.steps.every((step: Payload) => step.whole.complete && step.whole.reviewed));
  let finishReady = $derived(canFinish && canMutate && !live.running && !reviewBusy);
  let constructionAction = $derived(!archived && selected === current?.work_step && !built?.whole.complete ?
    current?.status === 'running' ? 'Cancel' : ['interrupted', 'failed'].includes(current?.status) ? 'Continue' : '' : '');
  let rows = $derived<{ step: number; part: number }[]>((current?.steps ?? []).flatMap((step: Payload, index: number) => [
    { step: index, part: -1 }, ...(expanded.includes(index) && step.whole.complete ?
      [...step.substeps.flatMap((part: Payload, partIndex: number) => part.complete && part.diffs?.length && !part.unnecessary ? [{ step: index, part: partIndex }] : []),
        ...(index === validationStep ? [{ step: index, part: step.substeps.length }] : [])] : [])]));
  let zones = $derived<{ index: number; hunk: number }[]>((inspectedPart?.diffs ?? []).flatMap((file: Payload, index: number) =>
    Array.from({ length: Math.max(1, file.hunk_count ?? (file.patch?.match(/^@@/gm) ?? []).length) }, (_, hunk) => ({ index, hunk }))));
  let chatKeyAvailable = $derived(!focused || focused === document.body || focused === root || focused.id === 'live-review-draft' ||
    (!!root?.contains(focused) && !focused.closest('input, select, [role="tablist"], [aria-haspopup], .version-controls')));
  onMount(() => {
    const saved = memory.get(`${live.session?.id}/last-selection`);
    if (saved && saved.revision === live.implementation?.revision) {
      selected = saved.selected; selectedPart = saved.selectedPart; version = saved.version;
      panel = saved.panel; diffSelection = saved.diffSelection; hunk = saved.hunk; expanded = saved.expanded;
      diffView = saved.diffView;
      reviewWidth = saved.reviewWidth; reviewExpanded = saved.reviewExpanded ?? false;
    } else if (!initialInspection && canFinish) void showConclusion();
    else if (!initialInspection && ['running', 'interrupted', 'failed'].includes(live.implementation?.status)) selected = live.implementation?.work_step ?? 0;
  });
  onDestroy(() => {
    remember();
    memory.set(`${live.session?.id}/last-selection`, { revision: live.implementation?.revision, selected, selectedPart, version, panel,
      diffSelection: { ...diffSelection }, hunk, expanded: [...expanded], diffView, reviewWidth, reviewExpanded });
  });
  $effect(() => {
    const key = reviewVisible && current?.proposed_rework ? `${current.revision}/${current.proposed_rework}` : '';
    if (key && key !== proposalFocus) void tick().then(() => root?.querySelector<HTMLButtonElement>('.review-actions button:not(:disabled)')?.focus());
    proposalFocus = key;
  });
  $effect(() => {
    if (focused?.closest('.version-controls')) {
      help = [...(live.versions.length && !versionsLoading ? [['←/→', 'Version']] as KeyHint[] : []), ['Enter', 'Versions'], ['Tab', 'Focus']]; return;
    }
    const hints: KeyHint[] = [['↑/↓', 'Steps']];
    if (suggestionsOpen) hints.splice(0, hints.length, ['Tab / ↑/↓', 'Suggestion'], ['Enter', 'Insert'], ['Esc', 'Dismiss']);
    else {
      if (reviewVisible && current?.proposed_rework) hints.push(['←/→', 'Proposal choices']);
      else if (zones.length && (panel === 'step' || panel === 'diff')) hints.push([reviewVisible ? 'Ctrl+←/→' : '←/→', 'Diff']);
      if (canReview && (ready || reviewVisible) && chatKeyAvailable && (panel === 'step' || panel === 'diff')) hints.push(['Tab', reviewVisible ? 'Close chat' : 'Chat']);
      if (reviewVisible && focused?.id === 'live-review-draft' && ready) {
        if (!reviewBusy) hints.push(['Enter', 'Send']);
        hints.push(['Shift+Enter', 'New line']);
      }
      else if (!reviewVisible && (panel === 'step' || panel === 'diff') && (focused?.closest('.live-step-menu') || focused === root || !focused || focused === document.body)) {
        const label = constructionAction || (selectedPart < 0 && built?.whole.complete ? 'Expand / collapse' : eligible && !current?.proposed_rework ? selectedPart === built?.substeps.length ? 'Validate step' : 'Mark reviewed' : '');
        if (label && (canMutate || label === 'Expand / collapse')) hints.push(['Enter', label]);
      }
      else if (focused?.matches('button:not(:disabled)')) hints.push(['Enter', 'Activate']);
      hints.push(['PgUp/PgDn', reviewVisible ? 'Chat scroll' : 'Scroll']);
      if (reviewVisible && ready && reviewBusy) hints.push(['Esc', 'Cancel response']);
    }
    help = hints;
  });
  async function action(type: string, fields: Payload = {}) {
    busy = true;
    connection.clearError();
    try { return await connection.request(type, { sessionId: live.session?.id, ...fields }); }
    catch (error) { onerror(String(error)); }
    finally { busy = false; }
  }
  async function history() {
    versionsLoading = true; versionsError = '';
    try { await connection.request('implementation.history', { sessionId: live.session?.id, all: true }); }
    catch (error) { versionsError = String(error); }
    finally { versionsLoading = false; }
  }
  $effect(() => {
    // Load once per version boundary, not on progress updates or every menu open.
    const key = `${live.session?.id}/${live.implementation?.version_count ?? live.implementation?.revision ?? 0}`;
    if (live.connected && !live.restoring && key !== historyKey) untrack(() => { historyKey = key; void history(); });
  });
  function select(index: number, part = -1) {
    remember();
    if (selected !== index) reviewOpen = false;
    selected = index; selectedPart = part; panel = 'step'; jumpToHunk = false;
    const saved = memory.get(selectionKey());
    if (part >= 0 && saved?.diffSelection.substep === part && current?.steps[index]?.substeps[part]?.diffs?.[saved.diffSelection.diff]) {
      diffSelection = saved.diffSelection; hunk = saved.hunk; panel = 'diff';
    } else if (part >= 0 && current?.steps[index]?.substeps[part]?.diffs?.length) { diffSelection = { substep: part, diff: 0 }; hunk = 0; panel = 'diff'; }
  }
  function toggleStep(index: number) {
    select(index);
    if (current?.steps[index]?.whole.complete)
      expanded = expanded.includes(index) ? expanded.filter(step => step !== index) : [...expanded, index];
  }
  function selectionKey() { return `${live.session?.id}/${current?.revision}/${version}/${selected}/${selectedPart}`; }
  function remember() { memory.set(selectionKey(), { diffSelection: { ...diffSelection }, hunk, panel }); }
  function inspect(substep: number, index: number) {
    if (!built?.whole.complete || !built.substeps[substep]?.diffs?.[index]) return;
    remember();
    if (!expanded.includes(selected)) expanded = [...expanded, selected];
    selectedPart = substep; diffSelection = { substep, diff: index }; hunk = 0; panel = 'diff'; jumpToHunk = false;
  }
  function selectVersion(value: number) {
    remember(); memory.set(`${live.session?.id}/version/${version}`, { selected, selectedPart, expanded, panel, diffSelection, hunk });
    version = value; reviewOpen = false; jumpToHunk = false;
    const saved = memory.get(`${live.session?.id}/version/${value}`);
    selected = saved?.selected ?? 0; selectedPart = saved?.selectedPart ?? -1; expanded = saved?.expanded ?? [];
    panel = saved?.panel ?? 'plan'; diffSelection = saved?.diffSelection ?? { substep: 0, diff: 0 }; hunk = saved?.hunk ?? 0;
  }
  async function toggleReview() {
    if (reviewVisible) { await closeReview(); return; }
    if (!canReview || !ready || !['step', 'diff'].includes(panel)) { onerror('Review is available only on the first built, unvalidated step in the current version.'); return; }
    reviewOpen = !reviewOpen;
    await tick();
    (root.querySelector<HTMLButtonElement>('.review-actions button:not(:disabled)') ?? document.getElementById('live-review-draft'))?.focus({ preventScroll: true });
  }
  async function closeReview() { reviewOpen = false; await tick(); document.getElementById(reviewToggleId)?.focus(); }
  async function showConclusion() {
    panel = 'conclusion'; reviewOpen = false;
    await tick();
    root?.querySelector<HTMLButtonElement>('.finish-implementation')?.focus({ preventScroll: true });
  }
  async function finish() {
    if (!finishReady) return;
    busy = true;
    try { await onfinish(); }
    finally { busy = false; }
  }
  async function validate(substep: number, reviewed: boolean) {
    const whole = substep === built?.substeps.length;
    if (!current || !canMutate || !eligible || (whole ? !humanValidation || reviewBusy : !inspectedPart?.diffs?.length || inspectedPart.unnecessary)) return;
    const revision = current.revision, step = selected;
    if (whole && !await confirmAction('Validate and import this step into your workspace? This is human validation, separate from technical checks.')) return;
    if (revision !== current?.revision || step !== selected || substep !== selectedPart || !canMutate || !eligible || (whole && reviewBusy)) return;
    const result = await action(reviewed ? 'implementation.unvalidate' : 'implementation.validate', { step, substep, revision });
    if (!whole || !result?.implementation?.steps?.[step]?.whole.reviewed) return;
    expanded = expanded.filter(index => index !== step);
    if (selected !== step || archived || current?.revision !== result.implementation.revision) return;
    if (canFinish) await showConclusion();
    else {
      select(Math.min(step + 1, current.steps.length - 1));
      await tick();
      const active = root?.querySelector<HTMLElement>('.live-step-menu .live-step[aria-pressed="true"]');
      active?.focus({ preventScroll: true }); active?.scrollIntoView({ block: 'nearest' });
    }
  }
  async function review() {
    const text = draft, key = draftKey;
    // Review is an independent read-only branch, not the construction awaiting approval.
    if (!text.trim() || !ready || !canReview || revisionPreparing) return;
    const command = literal[key] ? {} : parseCommand(text, live.info, true);
    if (command.error) { onerror(command.error); return; }
    if (command.local) { setDraft('', key); oncommand(command.local); return; }
    if (reviewBusy || blockSend?.()) return;
    reviewSending = true;
    try {
      const result = await action(revisionPlanning ? 'implementation.revision.review' : 'implementation.review', {
        step: selected, substep: panel === 'diff' && diff ? diffSelection.substep : built.substeps.length,
        ...(panel === 'diff' && diff ? { path: diff.path, ...(/^@@/m.test(diff.patch ?? '') ? { hunk } : {}) } : {}), text, ...(command.skills ? { skills: command.skills } : {}) });
      if (result && drafts[key] === text) setDraft('', key);
      if (result && draftKey === key) reviewReader?.jumpToLatest();
    } finally { reviewSending = false; }
  }
  async function directory(snapshot: string, path: string): Promise<DirectoryView> {
    if (snapshot !== changes.snapshot || !relativeDirectory(path)) throw new Error('This directory is outside the selected historical snapshot.');
    const key = `${snapshot}/${path}`, cached = directories.get(key);
    if (cached) return cached;
    const step = selected, displayedVersion = version;
    const result = await connection.request('implementation.directory', { sessionId: live.session?.id, step, tree: snapshot, path });
    if (step !== selected || displayedVersion !== version || snapshot !== changes.snapshot || result.tree !== snapshot || result.path !== path)
      throw new Error('The displayed historical snapshot changed.');
    const listing = { snapshot, path, entries: result.entries, hidden: 0 };
    directories.set(key, listing);
    return listing;
  }
  async function proposal(accept: boolean) {
    if (!current || !canMutate || !canReview || reviewBusy) return;
    if (revisionPreparing && !accept) return;
    const revision = current.revision;
    if (!await confirmAction(accept ? 'Accept these corrections? Construction will resume with current permissions.' : 'Decline this proposal?')) return;
    if (revision !== current?.revision || !canMutate || !canReview || reviewBusy) return;
    await action(accept ? current.proposed_plan_markdown && !revisionPreparing ? 'implementation.revision.open' : 'implementation.rework' : 'implementation.rework.reject', { revision: current.revision });
  }
  async function construction() {
    if (!canMutate || !constructionAction) return;
    const revision = current?.revision, step = selected, command = constructionAction;
    if (command === 'Cancel' && !await confirmAction('Cancel current construction? Partial changes are preserved.')) return;
    if (!canMutate || revision !== current?.revision || step !== selected || command !== constructionAction) return;
    await action(command === 'Cancel' ? 'execution.cancel' : 'implementation.resume');
  }
  function enterSelection() {
    if (panel === 'plan' || panel === 'conclusion') return;
    if (constructionAction) { void construction(); return; }
    if (selectedPart < 0 && built?.whole.complete) {
      expanded = expanded.includes(selected) ? expanded.filter(index => index !== selected) : [...expanded, selected];
    } else if (selectedPart >= 0) void validate(selectedPart, !!built?.substeps[selectedPart]?.reviewed);
  }
  function openValidation() {
    if (!eligible) return;
    if (!expanded.includes(selected)) expanded = [...expanded, selected];
    select(selected, built.substeps.length);
    void tick().then(() => root?.querySelector<HTMLElement>('.live-step-menu .live-part[aria-pressed="true"]')?.focus());
  }
  async function moveStep(direction: number) {
    const position = panel === 'plan' ? -1 : panel === 'conclusion' ? rows.length : rows.findIndex(row => row.step === selected && row.part === selectedPart);
    const next = Math.max(-1, Math.min(rows.length - (current?.conclusion ? 0 : 1), position + direction));
    if (next === position) return;
    if (next < 0) { panel = 'plan'; reviewOpen = false; }
    else if (next === rows.length) { panel = 'conclusion'; reviewOpen = false; }
    else select(rows[next].step, rows[next].part);
    await tick();
    const active = root.querySelector<HTMLElement>('.live-step-menu [aria-pressed="true"]');
    active?.focus({ preventScroll: true }); active?.scrollIntoView({ block: 'nearest' });
  }
  function moveDiff(direction: number) {
    if (panel !== 'diff') return;
    const position = zones.findIndex(zone => zone.index === diffSelection.diff && zone.hunk === hunk);
    const next = zones[Math.max(0, Math.min(zones.length - 1, position + direction))];
    if (!next) return;
    inspect(selectedPart, next.index); hunk = next.hunk; jumpToHunk = true;
  }
  function recap(description: string) {
    return description.split('\n').map(line => line.trim()).filter(Boolean)
      .map(line => /^[-*•] /.test(line) ? line.replace(/^• /, '- ') : `- ${line}`).join('\n');
  }
  $effect(() => {
    if (!jumpToHunk) return;
    if (panel !== 'diff') { jumpToHunk = false; return; }
    if (!diff || diff.lazy) return;
    const target = hunk, view = diffView, patch = diff.patch ?? '';
    // Let the matching detail mount and restore its saved position before jumping.
    let active = true;
    void tick().then(() => requestAnimationFrame(() => {
      if (!active || !root) return;
      jumpToHunk = false;
      if (view === 'split') {
        const start = [...patch.matchAll(/^@@ -(\d+)(?:,\d+)? \+(\d+)/gm)][target];
        if (!start) return;
        const afterLine = Math.max(1, Number(start[2]));
        const line = [...root.querySelectorAll<HTMLElement>('[aria-label="After"] .split-code-line')]
          .find(row => Number(row.querySelector('.split-gutter > span')?.textContent) === afterLine);
        line?.scrollIntoView({ block: 'start' });
      } else {
        const headers = [...root.querySelectorAll<HTMLElement>('.live-code-view .ds-code-line')].filter(line => line.textContent?.startsWith('@@'));
        headers[target]?.scrollIntoView({ block: 'start' });
      }
    }));
    return () => { active = false; };
  });
  function reviewKey(event: KeyboardEvent) {
    if (event.repeat && event.key === 'Enter' && !event.shiftKey) { event.preventDefault(); return; }
    if (suggestions?.handleKey(event) || event.isComposing) return;
    if (event.key === 'Enter' && !event.shiftKey && !event.ctrlKey && !event.metaKey && !event.altKey) {
      event.preventDefault(); void review();
    } else if (event.key === 'j' && event.ctrlKey && !event.metaKey && !event.altKey) {
      event.preventDefault(); const field = event.target as HTMLTextAreaElement;
      field.setRangeText('\n', field.selectionStart, field.selectionEnd, 'end'); setDraft(field.value);
    }
  }
  export function handleKey(event: KeyboardEvent) {
    const target = event.target as HTMLElement;
    if (event.defaultPrevented || event.isComposing || event.metaKey || event.altKey || !root) return;
    if (target !== document.body && !root.contains(target)) return;
    const typing = editable(target);
    if (!event.ctrlKey && (event.key === 'PageUp' || event.key === 'PageDown')) {
      event.preventDefault(); pageScroll(root.querySelector(reviewVisible ? '.review-thread .reading-pane' : panel === 'diff' ? '.live-code-view pre' : '.live-implementation-content'), event.key === 'PageUp' ? -1 : 1); return;
    }
    if (event.key === 'Escape' && reviewVisible && ready && reviewBusy) { event.preventDefault(); void action('implementation.review.cancel'); return; }
    if (target.closest('.ds-resize-handle, .review-header, .reading-jump, .diff-explanation-toggle')) return;
    if (target.closest('[role="tablist"], [aria-haspopup], .version-controls')) {
      if (target.closest('.version-controls') && ['ArrowLeft', 'ArrowRight'].includes(event.key) && !event.ctrlKey && !versionsLoading) {
        event.preventDefault();
        const position = version < 0 ? live.versions.length : version;
        const next = Math.max(0, Math.min(live.versions.length, position + (event.key === 'ArrowLeft' ? -1 : 1)));
        selectVersion(next === live.versions.length ? -1 : next);
      }
      return;
    }
    if (event.key === 'Tab' && !event.shiftKey && !event.ctrlKey && chatKeyAvailable &&
        canReview && (ready || reviewVisible) && ['step', 'diff'].includes(panel)) {
      event.preventDefault(); void toggleReview();
    } else if (['ArrowUp', 'ArrowDown'].includes(event.key) && !event.shiftKey) {
      if (typing && !event.ctrlKey) return;
      event.preventDefault(); void moveStep(event.key === 'ArrowUp' ? -1 : 1);
    } else if (['ArrowLeft', 'ArrowRight'].includes(event.key) && !event.shiftKey) {
      if (!event.ctrlKey && typing && (target as HTMLTextAreaElement).value !== '') return;
      event.preventDefault();
      if (reviewVisible && current?.proposed_rework) moveChoice(root.querySelector('.review-actions'), event.key === 'ArrowLeft' ? -1 : 1);
      else void moveDiff(event.key === 'ArrowLeft' ? -1 : 1);
    } else if (typing || event.ctrlKey || event.shiftKey) return;
    else if (event.key === 'Enter' && !reviewVisible && (target === root || target === document.body ||
        target.closest('.live-step-menu :is(.live-step, .live-part)[aria-pressed="true"]'))) {
      event.preventDefault(); enterSelection();
    } else if (event.key === '/') {
      event.preventDefault();
      if (!canReview || !ready || !['step', 'diff'].includes(panel)) { onerror('Review is unavailable for this selection.'); return; }
      reviewOpen = true; setDraft(draft + '/'); void tick().then(() => document.getElementById('live-review-draft')?.focus());
    }
  }
</script>

{#if current}
<section class="implementation-workspace" aria-label="Implement workspace" bind:this={root} tabindex="-1">
  <ResizablePanel label="implementation navigation"><aside class="implementation-sidebar">
    <div class="live-implementation-navigation">
    <div class="version-controls">
      <Select label="Version" variant="inline" disabled={versionsLoading} value={String(version)} options={[{ value: '-1', label: live.info.implementation_archive ? 'Archived · read-only' : 'Current' }, ...live.versions.map((_, index) => ({ value: String(index), label: `Version ${index + 1} · read-only` }))]}
        onchange={value => selectVersion(Number(value))} />
      {#if versionsError}<p class="secondary" role="alert">{versionsError}</p><Button variant="ghost" onclick={history}>Retry versions</Button>{/if}
    </div>
    <nav class="live-step-menu" aria-label="Implementation steps">
      <Button aria-pressed={panel === 'plan'} onclick={() => panel = 'plan'}>Implementation plan</Button>
      {#each current.plan.steps as step, index}
        {@const state = current.steps[index]?.whole.reviewed ? 'reviewed' : current.steps[index]?.whole.complete ? 'built' : current.status === 'running' && index === current.work_step ? 'active' : 'pending'}
        <Button class="live-step" data-state={state} aria-expanded={current.steps[index]?.whole.complete ? expanded.includes(index) : undefined} aria-pressed={(panel === 'step' || panel === 'diff') && selected === index && selectedPart < 0} onclick={() => toggleStep(index)}>
          <span class="step-chevron" class:expanded={expanded.includes(index)}>{#if current.steps[index]?.whole.complete}<Icon name="chevronRight" size="sm" />{/if}</span><span class="live-step-number">{index + 1}.</span><span>{step.title}</span>
        </Button>
        {#if !archived && current.work_step === index && activeStarted}<p><ExecutionTiming startedAt={activeStarted} /></p>
        {:else if current.steps[index]?.whole.duration_ms != null}<p class="secondary statistics">{statistics(current.steps[index].whole.duration_ms, current.steps[index].whole.model_statistics)}</p>{/if}
        {#if expanded.includes(index) && current.steps[index]?.whole.complete}
           {#each step.substeps as partDefinition, partIndex}
             {@const part = current.steps[index].substeps[partIndex]}
             {#if !part?.complete || part.diffs?.length || part.unnecessary}
               <Button class="live-part" data-state={part?.unnecessary ? 'unnecessary' : part?.reviewed ? 'reviewed' : 'built'} disabled={!part?.complete || part.unnecessary || !part.diffs?.length} aria-pressed={selected === index && selectedPart === partIndex && (panel === 'step' || panel === 'diff')} onclick={() => select(index, partIndex)}>{partDefinition.title}</Button>
               {#if part?.duration_ms != null}<p class="secondary statistics">{statistics(part.duration_ms, part.model_statistics)}</p>{/if}
             {/if}
           {/each}
           {#if index === validationStep}<Button class="live-part" data-state="validation" aria-pressed={selected === index && humanValidation && panel === 'step'} onclick={() => select(index, current.steps[index].substeps.length)}>Human validation</Button>{/if}
        {/if}
      {/each}
      {#if current.conclusion}<Button aria-pressed={panel === 'conclusion'} onclick={() => panel = 'conclusion'}>Conclusion</Button>{/if}
    </nav>
    </div>
    {#if panel === 'step' || panel === 'diff'}{#key `${version}/${selected}/${changes.snapshot}`}
      <ChangesTree {changes} selected={panel === 'diff' && diff ? repositoryPath(diff.path, built?.repository_root) : ''} load={directory}
        onselect={target => inspect(target.substep, target.diff)} />
    {/key}{/if}
  </aside></ResizablePanel>
  <div class="implementation-main live-inspection" class:has-review={reviewVisible} class:inspecting={panel === 'diff'}>
    {#if current.error}<p role="alert">{current.error}</p>{/if}
    <div class="inspection-notices">{@render status?.()}</div>
    {#if live.permission || (live.question && live.question.type !== 'bash_prompt.requested')}
      <div class="implementation-attention">
        {#if reviewVisible}
          {#key live.permission?.permissionId || live.question?.questionId}
            <Disclosure title={live.permission ? 'Approval needed · construction is paused' : 'Answer needed · construction is paused'}>{@render attention?.()}</Disclosure>
          {/key}
        {:else}{@render attention?.()}{/if}
      </div>
    {/if}
    <div class="inspection-layout" class:review-expanded={reviewVisible && reviewExpanded}>
     {#key `${version}/${selected}/${panel}/${selectedPart}`}
     <div class="live-implementation-content" class:inspecting={panel === 'diff'}>
      {#if panel === 'plan'}<SafeContent html={renderMarkdown(current.accepted_plan_markdown ?? '')} />
       {:else if panel === 'conclusion'}
         <SafeContent html={renderMarkdown(current.conclusion ?? '')} />
         {#if canFinish}<div class="implementation-finish"><Button class="finish-implementation" implementGlow disabled={!finishReady} onclick={finish}>Finish implementation</Button></div>{/if}
      {:else if panel === 'diff'}
        <div class="diff-inspection">
          <header class="diff-toolbar">
             <Button variant="ghost" onclick={() => select(selected)}>Step overview</Button>
             <Select label="Changed file" variant="inline" value={String(diffSelection.diff)} options={diffOptions}
               onchange={value => inspect(selectedPart, Number(value))} />
             {#if eligible && inspectedPart?.diffs?.length && !inspectedPart.unnecessary}<Button variant="ghost" class="substep-review-action" disabled={!canMutate} onclick={() => validate(selectedPart, !!inspectedPart.reviewed)}>{inspectedPart.reviewed ? 'Clear validation indicator' : 'Mark reviewed'}</Button>{/if}
            {#if canReview}<Button variant="ghost" id={reviewToggleId} disabled={!ready} aria-expanded={reviewOpen} onclick={toggleReview}>Discuss changes</Button>{/if}
          </header>
          {#if diff?.lazy}
            {#if diffError}<p role="alert">{diffError}</p><Button onclick={() => detailRetry++}>Retry historical diff</Button>
            {:else}<p role="status">Loading historical diff…</p>{/if}
          {:else if diff}
            {#key `${version}/${selected}/${diffSelection.substep}/${diffSelection.diff}`}<LiveDiff {diff} bind:view={diffView} {positions} positionKey={`${live.session?.id}/${current.revision}/${version}/${selected}/${diffSelection.substep}/${diffSelection.diff}`} />{/key}
          {:else}<p class="secondary">This diff is no longer available in the displayed version. Return to the step overview.</p>{/if}
        </div>
       {:else if built && definition && humanValidation}
         <div class="human-validation-recap">
           <h2 class="live-step-title">{definition.title}</h2>
           {#each definition.substeps as substep, index}
             {@const part = built.substeps[index]}
             <section class="validation-part" class:reviewed={built.whole.reviewed || part?.reviewed}>
               <h3 class:unnecessary={part?.unnecessary}><span class="substep-number">{index + 1}.</span> {substep.title}</h3>
               {#if part?.unnecessary}<p>Previous changes make this substep unnecessary.</p>
               {:else if part?.explanation}<SafeContent html={renderMarkdown(recap(part.explanation))} />{/if}
             </section>
           {/each}
           <div class="live-controls">
             {#if canReview}<Button variant="ghost" id={reviewToggleId} disabled={!ready} aria-expanded={reviewOpen} onclick={toggleReview}>Toggle review</Button>{/if}
             {#if eligible}<Button variant="ghost" implementGlow disabled={!canMutate || reviewBusy} onclick={() => validate(selectedPart, false)}>Validate step</Button>{/if}
           </div>
         </div>
       {:else if built && definition && inspectedPart}
         <SafeContent html={renderMarkdown(recap(inspectedPart.explanation ?? ''))} />
       {:else if built && definition}
        <h2 class="live-step-title"><span>{selected + 1}.</span> {definition.title}</h2>
        <div class="live-step-summary"><SafeContent html={renderMarkdown(built.correction_request || built.whole.explanation || definition.objective)} /></div>
         <TaskProgress compact complete={built.substeps.filter((part: Payload) => part.finalized || part.unnecessary || part.complete).length} total={definition.substeps.length}
          active={!archived && current.status === 'running' && selected === current.work_step}
          label={built.validation?.complete ? 'Technical validation complete' : built.validation?.started ? 'Validating' : 'Construction'} />
        <div class="live-controls">
          {#if constructionAction}
            <Button variant="ghost" disabled={!canMutate} onclick={construction}>{constructionAction}</Button>
          {/if}
            {#if canReview}<Button variant="ghost" id={reviewToggleId} disabled={!ready} aria-expanded={reviewOpen} onclick={toggleReview}>Toggle review</Button>{/if}
           {#if eligible && !expanded.includes(selected)}<Button variant="ghost" onclick={openValidation}>Review step for validation</Button>{/if}
         </div>
         {#each definition.substeps as substep, index}
           {@const part = built.substeps[index]}
           <section class="live-substep">
             <h3 class:unnecessary={part?.unnecessary}><span class="substep-number">{index + 1}.</span> {substep.title}</h3>
             <LiveConversation records={part?.activity ?? []} {connection} sessionId={live.session?.id} readonly bundleActivities permissions={archived ? {} : live.activityPermissions} animate={!archived && current.status === 'running' && current.work_step === selected && current.work_substep === index} />
             {#if part?.unnecessary}<p class="secondary">Previous changes make this substep unnecessary.</p>
             {:else if part?.explanation}<SafeContent html={renderMarkdown(part.explanation)} />{/if}
          </section>
        {/each}
        {#if built.validation?.started}
          <section class="live-substep technical-validation"><h3>Validating the step</h3>
              <LiveConversation records={built.validation.activity ?? []} {connection} sessionId={live.session?.id} readonly bundleActivities permissions={archived ? {} : live.activityPermissions} animate={!archived && current.status === 'running' && current.work_step === selected && current.work_substep === built.substeps.length} />
          </section>
        {/if}
      {/if}
     </div>
     {/key}
    {#if reviewVisible}<ResizablePanel label="review" side="right" class="review-dock" bind:width={reviewWidth}>{@render reviewPanel()}</ResizablePanel>{/if}
    </div>
  </div>
</section>
{:else if versionKey}
  <section class="stack"><Button onclick={() => selectVersion(-1)}>Current version</Button>
    {#if versionError}<p role="alert">{versionError}</p><Button onclick={() => detailRetry++}>Retry version</Button>
    {:else}<p role="status">Loading historical version…</p>{/if}
  </section>
{/if}

{#snippet reviewPanel()}
  {#if current}
    <section class="live-review" aria-label="Step review">
      <header class="review-header"><div class="review-heading"><h2>Read-only review</h2>
        {#if panel === 'diff' && diff}<span class="review-context" title={diff.path}>{diff.path}</span>{/if}</div>
        <button type="button" class="icon-control review-expand" aria-label={reviewExpanded ? 'Restore review size' : 'Expand review'} aria-pressed={reviewExpanded} onclick={() => reviewExpanded = !reviewExpanded}><Icon name={reviewExpanded ? 'restore' : 'expand'} size="sm" /></button>
        <button type="button" class="icon-control" aria-label="Close review" onclick={closeReview}><Icon name="close" size="sm" /></button>
      </header>
      <div class="review-thread">
        <ReadingPane bind:this={reviewReader} viewKey={`${draftKey}/${current.revision}`} positions={reviewPositions} label="Review conversation" showJump>
        <LiveConversation records={reviewThread?.records ?? []} {connection} sessionId={live.session?.id} readonly />
        {#if current.proposed_rework && !revisionPlanning}
          <div class="review-proposal">
            <SafeContent html={renderMarkdown(current.proposed_plan_markdown || current.proposed_rework)} />
            <div class="review-actions">
              <Button disabled={!canMutate || reviewBusy} onclick={() => proposal(true)}>{revisionPreparing ? 'Retry accepting corrections' : current.proposed_plan_markdown ? 'Discuss revised plan' : 'Accept corrections'}</Button>
              <Button variant="ghost" disabled={!canMutate || reviewBusy || revisionPreparing} onclick={() => proposal(false)}>Decline</Button>
            </div>
          </div>
        {/if}
        {#if revisionPlanning}
          <div class="review-proposal">
            <SafeContent html={renderMarkdown(current.proposed_plan_markdown ?? '')} />
            <div class="review-actions"><Button disabled={!canMutate || reviewBusy} onclick={async () => {
              const revision = current.revision;
              if (await confirmAction('Accept the revised plan and resume construction?') && revision === current?.revision && revisionPlanning && canMutate && !reviewBusy)
                void action('implementation.rework', { revision });
            }}>{revisionPreparing ? 'Retry accepting revised plan' : 'Accept revised plan'}</Button>
            <Button variant="ghost" disabled={!canMutate || reviewBusy || revisionPreparing} onclick={() => proposal(false)}>Decline</Button></div>
          </div>
        {/if}
        </ReadingPane>
      </div>
      <div class="review-notices">
        {#if reviewRunning}<StatusBox>{revisionPlanning ? 'Discussing revised plan…' : 'Reviewing…'}</StatusBox>{/if}
        {#if reviewThread?.error || reviewThread?.status === 'failed'}<StatusBox error>{reviewThread?.error || 'Review failed. You can try again.'}</StatusBox>
        {:else if reviewThread?.status === 'interrupted'}<StatusBox>Review interrupted. You can continue the discussion.</StatusBox>{/if}
      </div>
      <CommandSuggestions bind:this={suggestions} bind:value={() => draft, setDraft} bind:open={suggestionsOpen} info={live.info} target="live-review-draft" review literal={literal[draftKey]} />
      <Composer id="live-review-draft" label="Review draft" bind:value={() => draft, setDraft} disabled={!live.connected || live.restoring} mode={null} hint="" busy={reviewBusy}
        busyLabel={reviewRunning ? 'Reviewing…' : 'Sending…'} submitDisabled={!ready || !canReview || revisionPreparing || !draft.trim()}
        onkeydown={reviewKey} onsubmit={review}>
        {#snippet secondaryActions()}
          {#if live.info.voice?.version === 1 && live.connected && !live.restoring && !blocked && canReview && !revisionPreparing}
            {#key draftKey}
              <Dictation {connection} voice={live.info.voice} target="live-review-draft" onsettings={onvoice} {onerror}
                oninsert={(value, asText) => { setDraft(value); literal[draftKey] ||= asText; }} />
            {/key}
          {/if}
          {@render sendTimer?.()}
          {#if reviewBusy}<Button variant="ghost" disabled={!ready} aria-label="Cancel review response" onclick={() => action('implementation.review.cancel')}>Stop</Button>{/if}
        {/snippet}
      </Composer>
    </section>
  {/if}
{/snippet}
<style>
  .implementation-finish { margin-top: var(--space-5); }
  .inspection-notices, .review-notices { display: grid; gap: var(--space-2); }
  .inspection-notices { flex: none; max-height: 30%; overflow: auto; padding: var(--space-4); }
  .inspection-notices:not(:has(:global(*))), .review-notices:not(:has(:global(*))) { display: none; }
</style>
