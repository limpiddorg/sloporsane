import { plainMarkdown, renderOfflineMarkdown } from './markdown';
import { gitPatchPath, inlineChanges, matchesGitFile, patchLineSources, patchRows, splitGitPatch, type LineSource } from './review-patch';
import { highlightLines } from './syntax';

interface RecordedCommand {
  order: number;
  program: string;
  purpose: string | null;
  elapsedMs: number | null;
  exitCode: number | null;
  status: 'succeeded' | 'failed' | 'timed-out' | 'unknown';
  outputTruncated: boolean;
  laterSuccess: number | null;
  sourceEvent?: string;
  details: { command: string | null; output: string | null; state: 'available' | 'withheld' | 'unavailable' | 'redacted';
    outputState: 'available' | 'withheld' | 'unavailable' | 'redacted' | 'truncated' };
}

interface ReviewFile {
  // An absolute path is not a portable identifier, regardless of how it was captured.
  path: string | null;
  fallback?: true;
  unavailableAtLimit?: true;
  evidence?: { patch: string; explanations: readonly string[] };
}

interface ReviewSubstep {
  title: string;
  intention: string;
  changes: string;
  explanation: string;
  unnecessary: boolean;
  files: ReviewFile[] | null;
}

interface Construction {
  title: string;
  objective: string;
  explanation: string;
  substeps: ReviewSubstep[];
  commands: RecordedCommand[];
  commandsOmitted: boolean;
  validationScope: { generation: number | null; boundary: number | null; authorValidated: boolean | null };
}

interface SavedConstruction extends Construction { revision: number }
interface Correction { revision: number | null; request: string; target: string | null; targetTitle?: string;
  delta?: { toRevision: number; patch: string } }
interface StepHistory { identity: string; title: string; versions: SavedConstruction[] }

interface ReviewStep extends Construction, StepHistory {
  plannedChecks: string[];
  technicalCompletion: boolean | null;
  authorValidation: boolean | null;
  rebuiltAfter?: number;
  originalUnavailable?: boolean;
}


interface DiscussionMessage { author: 'User' | 'Assistant'; text: string }
interface ReviewDiscussion { messages: DiscussionMessage[]; notice?: string }
type ReviewResult = { name: string } & (
  { kind: 'terminal'; command: string; output: string; exitCode: number; commit: string } |
  { kind: 'image'; mime: string; data: string } |
  { kind: 'text'; text: string }
);

export interface ReviewDocument {
  title?: string;
  objective?: string;
  revision: number;
  conclusion: string;
  corrections: Correction[];
  steps: ReviewStep[];
  removedSteps: StepHistory[];
  historyNotice?: string;
  discussion?: ReviewDiscussion;
  git?: FinalGitChange;
  analysis?: { status: string; brief: unknown; architecture?: { svg: string; mobileSvg?: string } };
  results?: ReviewResult[];
}

export interface FinalGitFile { path: string; previousPath: string; type: string; added: number | null; removed: number | null;
  provenance: string; steps: number[] }
export interface FinalGitChange { base: string; head: string; mergeBase: string; patch: string; files?: FinalGitFile[] }

function saneCoverage(files?: readonly FinalGitFile[]) {
  if (!files) return { covered: 0, total: null, label: 'Sane coverage unavailable' };
  const covered = files.filter(file => file.provenance === 'attributed').length;
  const total = files.length;
  return { covered, total, label: !total ? 'No final changes' : covered === total ? 'Full Sane coverage' : 'Incomplete Sane coverage' };
}

function projectDesign(review: ReviewDocument) {
  return review.steps.flatMap((step, index) => step.substeps.flatMap((part, substep) => {
    if (!part.intention.trim() || !part.changes.trim() || part.unnecessary) return [];
    // The plan establishes a constraint and an approach, not runtime relationships or rejected alternatives.
    const identity = step.identity && /^[\w-]+$/.test(step.identity) ? step.identity : `saved-${review.revision}-${index + 1}`;
    return [{ id: `decision-${identity}-${substep + 1}`, step: index, substep, title: part.title,
      constraint: part.intention, approach: part.changes, recordedRationale: part.explanation || null, source: 'accepted-plan' }];
  }));
}

function projectDesignResponsibilities(review: ReviewDocument) {
  type Decision = ReturnType<typeof projectDesign>[number];
  const byStep = new Map<number, Map<string, Decision[]>>();
  for (const decision of projectDesign(review)) {
    let choices = byStep.get(decision.step);
    if (!choices) byStep.set(decision.step, choices = new Map());
    // Equal recorded intent and approach within one responsibility are shared;
    // titles, construction notes and code references remain source-specific.
    const key = JSON.stringify([decision.constraint, decision.approach]);
    const related = choices.get(key);
    if (related) related.push(decision);
    else choices.set(key, [decision]);
  }
  return [...byStep].map(([step, choices]) => ({
    step, title: review.steps[step].title, objective: review.steps[step].objective,
    recordedOutcome: review.steps[step].explanation || null,
    choices: [...choices.values()].map(([first, ...related]) => ({
      id: first.id, title: decisionTitle(first.approach, first.constraint, first.title), constraint: first.constraint, approach: first.approach,
      evidence: [first, ...related].map(item => ({
        id: item.id, title: item.title, recordedExplanation: item.recordedRationale,
        notes: `step-${step + 1}-substep-${item.substep + 1}-notes`,
        files: (review.steps[step].substeps[item.substep].files ?? []).flatMap((file, index) =>
          file.path !== null && !patchNotice(file) ? [{ path: file.path, anchor: `step-${step + 1}-substep-${item.substep + 1}-evidence-${index + 1}` }] : []),
      })),
    })),
  }));
}

function decisionTitle(approach: string, constraint: string, fallback: string) {
  for (const source of [approach, constraint]) {
    const line = plainMarkdown(source.split(/\r?\n/, 1)[0]);
    const sentence = line.split(/[.!?](?=\s|$)/, 1)[0];
    if (sentence.length >= 24 && sentence.length <= 110 && !/^(?:add|update|write|document)\s/i.test(sentence)) return sentence;
  }
  return fallback;
}

function uniqueStep(steps: StepHistory[], identity: string) {
  if (!identity) return -1;
  const index = steps.findIndex(step => step?.identity === identity);
  return index >= 0 && !steps.slice(index + 1).some(step => step?.identity === identity) ? index : -1;
}

function projectStepVerification(review: ReviewDocument, index: number) {
  const step = review.steps[index];
  const { generation, boundary } = step.validationScope;
  const pinned = uniqueStep(review.steps, step.identity) === index && generation !== null && generation >= 0 && boundary !== null && boundary > 0;
  const retained = pinned && step.rebuiltAfter === undefined && step.authorValidation === true ? step.versions.find(version =>
    version.validationScope.generation === generation && version.validationScope.boundary === boundary && version.validationScope.authorValidated === true) : undefined;
  const historical = step.versions.find(version => version.validationScope.authorValidated === true);
  const author = step.authorValidation === true ? retained ? { kind: 'retained', revision: retained.revision } as const :
      { kind: pinned ? 'accepted' : 'scope-unavailable' } as const : historical ? { kind: 'historical', revision: historical.revision } as const :
      { kind: 'not-recorded' } as const;
  const earlierExecutions = new Map<number, { revision: number; order: number }>();
  const archivedEvents = new Map<string, { revision: number; order: number }>();
  // An exact saved event can reappear with retained activity. Command text and
  // exit status alone cannot establish that two records are the same execution.
  for (const version of step.versions) for (const command of version.commands) {
    if (command.sourceEvent && !archivedEvents.has(command.sourceEvent))
      archivedEvents.set(command.sourceEvent, { revision: version.revision, order: command.order });
  }
  for (const command of step.commands) {
    const earlier = command.sourceEvent ? archivedEvents.get(command.sourceEvent) : undefined;
    if (earlier) earlierExecutions.set(command.order, earlier);
  }
  return { author, earlierExecutions };
}

export const MAX_REVIEW_BYTES = 16 * 1024 * 1024;
const absolutePath = /^(?:[/\\]|[a-z]:)/i;
const tooLarge = () => new Error('The review exceeds the 16 MiB HTML limit. No file was created.');
const entities: Record<string, string> = { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;', '\r': '&#13;' };

function escapeText(value: string) {
  if (value.length > MAX_REVIEW_BYTES) throw tooLarge();
  return value.replace(/[&<>"'\r]/g, character => entities[character]);
}

function markCode(html: string, [start, end]: [number, number], title: string) {
  let offset = 0;
  // Highlight.js spans have zero width; escaped entities count as one source character.
  return html.replace(/<[^>]+>|[^<]+/g, chunk => {
    if (chunk.startsWith('<')) return chunk;
    const chars = chunk.includes('&') ? chunk.match(/&(?:#[\da-fx]+|[a-z]+);|[\s\S]/gi) : null;
    const length = chars?.length ?? chunk.length;
    const from = Math.max(0, start - offset), to = Math.min(length, end - offset);
    offset += length;
    if (from >= to) return chunk;
    const slice = (a: number, b?: number) => chars ? chars.slice(a, b).join('') : chunk.slice(a, b);
    return `${slice(0, from)}<mark${title}>${slice(from, to)}</mark>${slice(to)}`;
  });
}

type PatchNotice = { state: 'Excluded' | 'Unavailable' | 'Unsupported' | 'Empty'; message: string };

function patchNotice(file: ReviewFile): PatchNotice | null {
  if (file.path === null) return { state: 'Excluded', message: file.fallback ?
    'Excluded: this fallback edit was recorded outside the repository snapshot.' :
    'Excluded: the saved path is not repository-relative.' };
  const patch = file.evidence?.patch;
  if (patch === undefined) return { state: 'Unavailable', message: file.unavailableAtLimit ?
    'Historical patch unavailable at the export or transport limit.' : 'Historical patch unavailable.' };
  if (patch === '') return { state: 'Empty', message: 'The saved patch is empty.' };
  if (patch.includes('\0') || /^(?:GIT binary patch|Binary files .* differ|(?:Binary|Non-UTF-8) contents changed \(preserved in snapshot blobs\)\.)\r?$/m.test(patch))
    return { state: 'Unsupported', message: 'Unsupported: binary or non-UTF-8 content is not included.' };
  // Inspect headers only: a changed line can itself start with `---` or `+++`.
  const headers = patch.split(/^@@ /m, 1)[0];
  for (const [, path] of headers.matchAll(/^(?:---|\+\+\+) "?([^\r\n]*)/gm)) {
    if (absolutePath.test(path) && !/^\/dev\/null(?:["\t]|$)/.test(path))
      return { state: 'Excluded', message: 'Excluded: the saved patch headers contain a machine-local path.' };
  }
  return null;
}

function indexHistoricalEvidence(review: ReviewDocument) {
  const gaps: { anchor: string; label: string }[] = [];
  const fileIndex = new Map<string, { anchor: string; location: string; state: string }[]>();
  const knownStepPaths = new Set<string>();
  const files = new Map<string, { notice: PatchNotice | null; canonicalPatch?: string; notes: { text: string; anchor: string; canonical: string }[] }>();
  const noteTargets = new Map<string, string>();
  const notesByStep = new Map<string, Map<string, string>>();
  const patchesByPath = new Map<string, Map<string, string>>();

  function index(construction: Construction, stepAnchor: string, anchor: string, context: string, revision: number) {
    let sharedNotes = notesByStep.get(stepAnchor);
    if (!sharedNotes) notesByStep.set(stepAnchor, sharedNotes = new Map());
    // Sharing prose within a step does not make the saved records interchangeable.
    const noteTarget = (text: string, anchor: string) => {
      const canonical = sharedNotes.get(text) ?? anchor;
      sharedNotes.set(text, canonical);
      return canonical;
    };
    for (const [partIndex, part] of construction.substeps.entries()) {
      const location = `${context}${stepAnchor !== anchor ? ` · Saved revision ${revision}` : ''} · Substep ${partIndex + 1}`;
      const partAnchor = `${anchor}-substep-${partIndex + 1}`;
      const notes = `${partAnchor}-notes`;
      if (part.explanation) noteTargets.set(notes, noteTarget(part.explanation, notes));
      if (part.files === null) gaps.push({ anchor: partAnchor, label: `${location} · Unavailable` });
      for (const [index, file] of (part.files ?? []).entries()) {
        const fileAnchor = `${partAnchor}-evidence-${index + 1}`;
        const notice = patchNotice(file);
        if (notice && notice.state !== 'Empty') gaps.push({ anchor: fileAnchor, label: `${location} · Entry ${index + 1} · ${notice.state}` });
        const entry: NonNullable<ReturnType<typeof files.get>> = { notice, notes: [] };
        files.set(fileAnchor, entry);
        if (file.path !== null) knownStepPaths.add(file.path);
        if (notice?.state === 'Excluded' || file.path === null) continue;
        if (stepAnchor === anchor) {
          if (!fileIndex.has(file.path)) fileIndex.set(file.path, []);
          fileIndex.get(file.path)!.push({ anchor: fileAnchor, location, state: notice?.state ?? 'Patch available' });
        }
        for (const [i, text] of (file.evidence?.explanations ?? []).entries()) {
          if (!text.trim()) continue;
          const note = `${fileAnchor}-explanation-${i + 1}`;
          entry.notes.push({ text, anchor: note, canonical: noteTarget(text, note) });
        }
        if (!notice && file.evidence) {
          let byText = patchesByPath.get(file.path);
          if (!byText) patchesByPath.set(file.path, byText = new Map());
          const canonical = byText.get(file.evidence.patch) ?? `${fileAnchor}-patch`;
          byText.set(file.evidence.patch, canonical);
          entry.canonicalPatch = canonical;
        }
      }
    }
  }
  // Prefer the accepted construction as the canonical location for shared code.
  review.steps.forEach((step, i) => index(step, `step-${i + 1}`, `step-${i + 1}`, `Step ${i + 1}`, review.revision));
  for (const [groups, prefix, label] of [[review.steps, 'step', 'Step'], [review.removedSteps, 'removed-step', 'Removed step']] as const)
    groups.forEach((step, i) => step.versions.forEach(version => index(version, `${prefix}-${i + 1}`,
      `${prefix}-${i + 1}-version-${version.revision}`, `${label} ${i + 1}`, version.revision)));
  return { gaps, fileIndex, files, noteTargets, knownStepPaths };
}

const htmlStart = `<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src data:; style-src 'unsafe-inline'; font-src data:; base-uri 'none'; form-action 'none'">`;

function briefExcerpt(value: string) {
  const first = value.trim().split(/\r?\n\s*\r?\n/, 1)[0];
  const excerpt = plainMarkdown(first);
  const limit = 260;
  const shortened = first.length < value.trim().length || excerpt.length > limit;
  if (excerpt.length <= limit) return excerpt + (excerpt && shortened ? '…' : '');
  const prefix = excerpt.slice(0, limit);
  const space = prefix.lastIndexOf(' ');
  return (space > 0 ? prefix.slice(0, space) : Array.from(excerpt).slice(0, limit).join('')) + '…';
}

function objectiveExcerpt(objective: string, request: string) {
  // Keep the accepted objective's lead and surface an explicit requirement, not setup prose.
  const first = plainMarkdown(objective.trim().split(/\r?\n\s*\r?\n/, 1)[0]);
  const lead = first.split(/(?<=[.!?])\s+/).filter(sentence =>
    !/\b(?:workspace|checkout|repository|directory)\s+(?:is|was|starts?)\s+(?:currently\s+)?empty\b/i.test(sentence)).join(' ');
  const constraint = objective.split(/\r?\n/).flatMap(line => /^\s*[-*+]\s+/.test(line) ? plainMarkdown(line).split(/(?<=[.!?])\s+/) : [])
    .find(sentence => /^(?:Do not|Must not|Never|Without)\b/i.test(sentence));
  return { lead: briefExcerpt(lead || request || objective), constraint: constraint ? briefExcerpt(constraint) : '' };
}

export function renderReviewDocument(review: ReviewDocument, style: string): string {
  const encoder = new TextEncoder();
  const body: string[] = [];
  let bytes = 0;
  const { gaps, fileIndex, files, noteTargets, knownStepPaths } = indexHistoricalEvidence(review);
  const historicalFiles = [...fileIndex.entries()].sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0);
  const finalFiles = review.git?.files ?? [];
  const finalPatches = splitGitPatch(review.git?.patch ?? '');
  const aligned = finalPatches.length === finalFiles.length && finalPatches.every((patch, i) => matchesGitFile(patch, finalFiles[i].path, finalFiles[i].previousPath));
  function finalCitation(path: string, side: 'old' | 'new', line: number) {
    if (!aligned) return;
    const index = finalFiles.findIndex(file => file.path === path);
    if (index < 0) return;
    const row = patchRows(finalPatches[index]).find(row => row[side === 'old' ? 'old' : 'next'] === line);
    if (row) return `delivered-file-${index + 1}-${row.next ? `R${row.next}` : `L${row.old}`}`;
  }
  const caseLabels = new Map([['handled', 'Handled in code'], ['gap', 'Observed gap'], ['check', 'Check to run']]);
  function findings(key: 'delivered' | 'edgeCases') {
    const brief = review.analysis?.brief;
    if (!brief || typeof brief !== 'object') return [];
    const list = (brief as Record<string, unknown>)[key];
    if (!Array.isArray(list)) return [];
    return list.slice(0, 4).flatMap(item => {
      if (!item || typeof item.text !== 'string' || !item.text.trim() || item.text.length > 360 ||
          typeof item.path !== 'string' || (item.side !== 'old' && item.side !== 'new') ||
          !Number.isSafeInteger(item.line) || item.line < 1) return [];
      const anchor = finalCitation(item.path, item.side, item.line);
      const label = key === 'edgeCases' ? caseLabels.get(item.status) : '';
      const testPath = item.test?.path;
      const test = typeof testPath === 'string' && /(?:^|\/)(?:(?:tests?|__tests__)\/|(?:test|spec)_)|[._-](?:test|spec)\./.test(testPath) &&
        Number.isSafeInteger(item.test?.line) && item.test.line > 0 ? finalCitation(testPath, 'new', item.test.line) : undefined;
      return anchor && label !== undefined ? [{ anchor, label, text: item.text as string, status: item.status,
        cite: `${item.path}:${item.line}${item.side === 'old' ? ' (old)' : ''}`, test }] : [];
    });
  }
  const finalOrder = finalFiles.map((file, index) => ({ file, index })).sort((a, b) =>
    Number(a.file.provenance === 'attributed') - Number(b.file.provenance === 'attributed') || a.index - b.index);
  const outsideSteps = (file: FinalGitFile) => file.provenance === 'unattributed' && !file.steps.length &&
    !knownStepPaths.has(file.path) && !knownStepPaths.has(file.previousPath);
  const coverage = saneCoverage(review.git?.files);
  const uncovered = coverage.total === null ? null : coverage.total - coverage.covered;
  const uncoveredLabel = `${uncovered} of ${coverage.total} final ${uncovered === 1 ? 'files lacks' : 'files lack'} full Sane validation`;
  const stepPatches = new Map<string, { patch: string; source: LineSource }[]>();
  review.steps.forEach((step, index) => step.substeps.forEach((part, substep) => {
    if (!part.explanation.trim()) return;
    for (const file of part.files ?? []) if (file.path && file.evidence && !patchNotice(file)) {
      const entries = stepPatches.get(file.path) ?? [];
      entries.push({ patch: file.evidence.patch, source: { cite: `${index + 1}.${substep + 1}`, anchor: `step-${index + 1}-substep-${substep + 1}-notes` } });
      stepPatches.set(file.path, entries);
    }
  }));
  const unchangedPatches = new Set<string>();
  const finalSources = aligned ? finalFiles.map((file, index) => {
    const evidence = stepPatches.get(file.path) ?? [];
    const exact = file.provenance === 'attributed';
    const sources = patchLineSources(patchRows(finalPatches[index]), evidence, exact);
    if (!exact || file.previousPath) return sources;
    const matched = new Map<string, number>();
    for (const { anchor } of sources.values()) matched.set(anchor, (matched.get(anchor) ?? 0) + 1);
    for (const { patch, source } of evidence) {
      const changed = patchRows(patch).filter(row => row.kind === 'added' || row.kind === 'removed').length;
      if (changed && matched.get(source.anchor) === changed) unchangedPatches.add(`${file.path}\0${source.anchor}`);
    }
    return sources;
  }) : [];
  const title = review.title?.trim() || 'Implementation review';
  const responsibilities = projectDesignResponsibilities(review);
  const verification = review.steps.map((_, index) => projectStepVerification(review, index));
  const correctionAnchors = new Map(review.corrections.map((item, index) =>
    [item, item.revision === null ? `correction-unscoped-${index + 1}` : `correction-${item.revision}`]));
  const hasHistory = !!(review.corrections.length || review.removedSteps.length || review.steps.some(step => step.versions.length));
  const concerns = (review.conclusion.match(/[^\n.!?]+[.!?]?/g) ?? []).map(line => line.trim())
    .filter(line => /\b(unverified|not verified|not tested|not run|could not verify|could not be verified)\b/i.test(line));
  const commandLabel = (command: RecordedCommand) => ({
    succeeded: 'Succeeded', failed: 'Failed', 'timed-out': 'Timed out', unknown: 'Result unavailable',
  })[command.status];
  const openChecks = review.steps.flatMap((step, index) => {
    const earlier = verification[index].earlierExecutions;
    return step.commands.flatMap(command => command.status !== 'succeeded' && !earlier.has(command.order) &&
      (command.laterSuccess === null || earlier.has(command.laterSuccess)) ? [{ step, index, command }] : []);
  });
  const missingRuns = review.steps.flatMap((step, index) => step.commands.some(command =>
    command.status !== 'unknown' && !verification[index].earlierExecutions.has(command.order)) ? [] : [index]);
  function count(html: string) {
    if (html.length > MAX_REVIEW_BYTES - bytes) throw tooLarge();
    bytes += encoder.encode(html).byteLength;
    if (bytes > MAX_REVIEW_BYTES) throw tooLarge();
  }
  function write(html: string) { count(html); body.push(html); }
  function prose(value: string) {
    if (!value) return;
    if (value.length > MAX_REVIEW_BYTES - bytes) throw tooLarge();
    write(`<div class="rich-content" dir="auto">${renderOfflineMarkdown(value)}</div>`);
  }
  function patchBlock(patch: string, label: string, anchor: string, path: string, sources?: Map<number, LineSource>) {
    const kind = label === 'Final Git patch' ? 'final' : label === 'Correction delta' ? 'correction' : 'historical';
    const rows = patchRows(patch);
    const hasOld = rows.some(row => row.old), hasNew = rows.some(row => row.next);
    const metadataOnly = kind === 'final' && !hasOld && !hasNew;
    const exceptions = kind === 'final' && rows.some((row, i) => (row.kind === 'added' || row.kind === 'removed') && (!sources?.has(i) || sources.get(i)?.edited));
    const digits = String(rows.reduce((max, row) => Math.max(max, row.old, row.next), 0)).length;
    const columns = metadataOnly ? ' data-metadata-only' : !hasOld && hasNew ? ' data-no-old' : hasOld && !hasNew ? ' data-no-new' : '';
    const heading = metadataOnly ? '' : `<div class="patch-heading"><span>Old</span><span>New</span>${kind === 'final' ? '' : `<strong>${label}</strong>`}</div>`;
    write(`<div class="ds-code review-patch" data-patch-kind="${kind}"${columns}${exceptions ? ' data-exceptions' : ''}${digits > 4 ? ` style="--review-number-column: ${digits + .6}ch"` : ''}>${heading}<pre class="patch" aria-label="${label}" tabindex="0"><code>`);
    const marks = inlineChanges(rows);
    const color = (side: 'old' | 'next') => path && highlightLines(rows.filter(row => row[side]).map(row => row.text.slice(1).replace(/\r?\n$/, '')).join('\n'), path);
    const old = color('old'), next = color('next');
    let oi = 0, ni = 0;
    let binary = false;
    for (const [index, row] of rows.entries()) {
      const line = row.text;
      if (row.kind === 'meta' && /^(?:diff --git |index |--- |\+\+\+ )/.test(line)) continue;
      if (row.kind === 'meta' && kind === 'final' && sources && /^(?:new|deleted) file mode 100644\r?\n?$/.test(line)) continue;
      if (row.kind === 'meta' && kind === 'final' && sources && /^(?:rename from |rename to )/.test(line)) continue;
      if (row.kind === 'meta' && /^(?:GIT binary patch|Binary files )/.test(line)) {
        binary = true;
        write('<span class="ds-code-line meta">Binary change. The full patch is available in the review data.</span>');
        continue;
      }
      if (binary) continue;
      const changed = row.kind === 'added' || row.kind === 'removed', source = sources?.get(index);
      const classes = `ds-code-line ${row.kind}${changed && kind === 'final' ? source?.edited ? ' edited-line' : source ? ' explained-line' : ' unexplained-line' : ''}`;
      const id = anchor && (row.next || row.old) ? `${anchor}-${row.next ? 'R' + row.next : 'L' + row.old}` : '';
      const cite = (side: string, number: number) => !number || !id ? '' : `<a class="line-number ${side}" href="#${id}" data-number="${number}" aria-label="Cite ${escapeText(path || 'patch')} ${side} line ${number}" title="${escapeText(path || 'Patch')}:${number} (${side})"></a>`;
      const before = row.old && old ? old[oi++] : '';
      const after = row.next && next ? next[ni++] : '';
      const highlighted = row.next ? after : before;
      const mark = source?.edited?.range ?? marks.get(index);
      const ending = /\r?\n$/.exec(line)?.[0] ?? '';
      const code = highlighted ? escapeText(line[0]) + highlighted : escapeText(line.slice(0, line.length - ending.length));
      const title = source?.edited ? ` title="was ${escapeText(source.edited.previous)}"` : '';
      const content = (mark ? markCode(code, mark, title) : code) + escapeText(ending);
      const evidence = source?.edited ? `<a class="line-source" href="#${source.anchor}" data-label="*" aria-label="Edited since step ${source.cite}"${title}></a>` :
        !source && changed && kind === 'final' ? '<span class="line-source" data-label="?" aria-label="Unexplained" title="Unexplained"></span>' : '';
      write(`<span class="${classes}"${id ? ` id="${id}"` : ''} data-old="${row.old || ''}" data-new="${row.next || ''}">${cite('old', row.old)}${cite('new', row.next)}${evidence}${content}</span>`);
    }
    write('</code></pre></div>');
  }

  function commandEvidence(item: Construction, anchor: string, earlier?: Map<number, { revision: number; order: number }>) {
    if (!item.commands.length) write('<p class="muted">Checked: no result available.</p>');
    else {
      write('<ol class="review-list verification-list">');
      for (const command of item.commands) {
        const id = `${anchor}-check-${command.order}`;
        const source = earlier?.get(command.order);
        const label = commandLabel(command);
        const rerun = !source && command.laterSuccess !== null && !earlier?.has(command.laterSuccess);
      write(`<li id="${id}" tabindex="-1"><details><summary class="ds-disclosure-toggle"><bdi>${escapeText(command.purpose ?? command.program)}</bdi><span class="file-action check-${command.status}">${source ? 'Earlier execution · ' : ''}${label}${command.exitCode === null ? '' : ` · Exit ${command.exitCode}`}${rerun ? ' · Rerun succeeded' : ''}</span></summary><div class="ds-disclosure-body">`);
        if (source) write(`<p class="caption"><a href="#${anchor}-revision-${source.revision}-check-${source.order}">View the execution in saved revision ${source.revision}</a>. This record does not show a new execution for the accepted construction.</p>`);
        write(`<p class="caption">Run ${command.order}${command.elapsedMs === null ? '' : ` · ${(command.elapsedMs / 1000).toFixed(2)} s into the turn`}.</p>`);
        if (command.outputTruncated) write('<p class="caption">The original output was truncated by SOS.</p>');
        if (command.details.command) write(`<pre tabindex="0" aria-label="Recorded command"><code>${escapeText(command.details.command)}</code></pre>`);
        else write(`<p class="muted">${command.details.state === 'redacted' ? 'Exact command redacted.' : command.details.state === 'withheld' ? 'Exact command withheld from the export.' : 'Exact command unavailable in the saved record.'}</p>`);
        if (command.details.output) write(`<pre tabindex="0" aria-label="Recorded output"><code>${escapeText(command.details.output)}</code></pre>`);
        else write(`<p class="muted">${{ redacted: 'Recorded output redacted.', withheld: 'Recorded output withheld from the export.', unavailable: 'Output unavailable in the saved record.', truncated: 'Truncated output was not exported.', available: 'No complete recorded output included.' }[command.details.outputState]}</p>`);
        if (rerun)
          write(`<p class="caption"><a href="#${anchor}-check-${command.laterSuccess}">The same recorded command later succeeded in this validation activity.</a></p>`);
        write('</div></details></li>');
      }
      write('</ol>');
    }
    if (item.commandsOmitted) write('<p class="notice">Additional recorded executions were omitted at the export limit.</p>');
  }

  function authorScope(index: number) {
    const { author } = verification[index];
    if (author.kind === 'retained') return `Validation retained for the unchanged construction; already recorded in saved revision ${author.revision}.`;
    if (author.kind === 'scope-unavailable') return 'Author validation is recorded, but the saved evidence does not establish its construction boundary.';
    if (author.kind === 'historical') return `Validation is recorded in saved revision ${author.revision}, not for the displayed construction.`;
    return '';
  }
  function authorLabel(index: number) {
    const { kind } = verification[index].author;
    if (kind === 'retained') return 'Validation retained for this unchanged construction';
    if (kind === 'accepted') return 'Current construction explicitly validated';
    if (kind === 'historical') return 'Historical author validation recorded';
    if (kind === 'scope-unavailable') return 'Author validation recorded · Current applicability unknown';
    return 'No author validation recorded';
  }

  function substeps(parts: ReviewSubstep[], prefix: string, anchor: string, parent?: Construction) {
    const single = parts.length === 1 ? parent : undefined;
    parts.forEach((part, number) => {
      const substepAnchor = `${anchor}-substep-${number + 1}`;
      write(`<section class="substep" id="${substepAnchor}-notes" tabindex="-1"><h3 dir="auto"><span class="number">${prefix}${number + 1}</span> ${escapeText(single?.title === part.title ? 'Code and evidence' : part.title)}</h3>`);
      if (!part.unnecessary) write(`<p class="type-metadata">${part.explanation.trim() ? 'Explained' : 'Unexplained'}</p>`);
      if (part.unnecessary) write('<p class="muted">Recorded as unnecessary.</p>');
      else if (!part.explanation) write('<p class="muted">No substep explanation recorded.</p>');
      if (part.explanation && part.explanation.trim() !== single?.explanation.trim()) {
        const canonical = noteTargets.get(`${substepAnchor}-notes`);
        if (canonical && canonical !== `${substepAnchor}-notes`) write(`<p class="caption"><a href="#${canonical}">See the matching recorded explanation</a></p>`);
        else prose(part.explanation);
      }
      if (part.intention || part.changes) {
        const choice = responsibilities.flatMap(item => item.choices).find(item => item.evidence.some(source => source.notes === `${substepAnchor}-notes`));
        const source = choice?.evidence.find(item => item.notes === `${substepAnchor}-notes`);
        write('<div class="plan">');
        if (source && choice) write(`<p class="label" id="${source.id}">${escapeText(choice.title)}</p>`);
        for (const text of [part.intention, part.changes])
          if (text.trim() !== single?.objective.trim() && (!choice || choice.title !== plainMarkdown(text).replace(/[.!?]$/, ''))) prose(text);
        write('</div>');
      }
      if (part.files === null) {
        write(`<p id="${substepAnchor}" tabindex="-1" class="muted evidence-gap">Historical patch records unavailable for this substep.</p>`);
      } else if (!part.files.length && !part.unnecessary) write('<p class="muted">No patch for this substep.</p>');
      for (const [fileNumber, file] of (part.files ?? []).entries()) {
        const fileAnchor = `${substepAnchor}-evidence-${fileNumber + 1}`;
        const { notice, canonicalPatch, notes } = files.get(fileAnchor)!;
        const gap = notice && notice.state !== 'Empty';
        if (notice?.state === 'Excluded') {
          write(`<p id="${fileAnchor}" tabindex="-1" class="file evidence-gap">${notice.message}</p>`);
          continue;
        }
        const label = escapeText(file.path!);
        const delivered = finalFiles.find(item => item.path === file.path || item.previousPath === file.path);
        const deliveredIndex = delivered ? finalFiles.indexOf(delivered) : -1;
        const sharedWithFinal = aligned && !notice && !anchor.includes('-version-') && delivered?.path === file.path &&
          delivered?.provenance === 'attributed' && file.evidence?.patch === finalPatches[deliveredIndex];
        const status = !review.git || anchor.includes('-version-') ? 'Code at this step' : !delivered ? 'Not in final diff' :
          sharedWithFinal || unchangedPatches.has(`${file.path}\0${substepAnchor}-notes`) ? 'Shipped unchanged' : 'Changed later or unconfirmed';
        write(`<article class="file review-file"><header class="review-file-header"><bdi class="file-name">${label}</bdi> <span class="file-action${gap ? ' unavailable' : ''}">${notice?.message ?? status}</span></header>`);
        write(`<div class="ds-disclosure-body${gap ? ' evidence-gap' : ''}" id="${fileAnchor}" tabindex="-1">`);
        const noteGroups = new Map<string, typeof notes>();
        for (const note of notes) {
          const group = noteGroups.get(note.canonical);
          if (group) group.push(note);
          else noteGroups.set(note.canonical, [note]);
        }
        if (noteGroups.size) for (const [note, ...repeated] of noteGroups.values()) {
          write(`<div id="${note.anchor}" tabindex="-1">`);
          for (const alias of repeated) write(`<span id="${alias.anchor}" tabindex="-1"></span>`);
          if (note.anchor === note.canonical) prose(note.text);
          else if (note.text !== part.explanation) write(`<p class="caption"><a href="#${note.canonical}">Open the shared patch explanation</a>${repeated.length ? ` · ${repeated.length + 1} references` : ''}</p>`);
          write('</div>');
        }
        if (delivered) write(`<p class="caption"${sharedWithFinal ? ` id="${fileAnchor}-patch" tabindex="-1"` : ''}><a href="#delivered-record-${deliveredIndex + 1}">${sharedWithFinal ? 'View identical final diff' : 'See final file'}</a></p>`);
        write('</div>');
        if (canonicalPatch && !sharedWithFinal) {
          const ownPatch = `${fileAnchor}-patch`;
          write(`<div id="${ownPatch}" tabindex="-1">`);
          if (canonicalPatch !== ownPatch) write(`<p class="muted ds-disclosure-body"><a href="#${canonicalPatch}">Open the shared historical patch</a></p>`);
           else patchBlock(file.evidence!.patch, status, ownPatch, file.path!);
          write('</div>');
        }
        write('</article>');
      }
      write('</section>');
    });
  }
  const targets = [...review.steps, ...review.removedSteps];
  function correctionBlock(correction: Correction, source?: string) {
    const anchor = ` id="${correctionAnchors.get(correction)}" tabindex="-1"`;
    write(`<aside class="correction"${anchor}><h3 class="label">Recorded correction request${correction.revision === null ? '' : ` · after saved revision ${correction.revision}`}</h3>`);
    if (source) write(`<p class="caption"><a href="#${source}">Before the correction</a></p>`);
    else if (correction.target === null) write('<p class="caption">Correction scope unknown.</p>');
    else if (correction.targetTitle) write(`<p class="caption">Recorded review target: ${escapeText(correction.targetTitle)}</p>`);
    prose(correction.request);
    if (correction.delta) {
      const { toRevision, patch } = correction.delta;
      write(`<p class="caption">Changed between saved revisions ${correction.revision} and ${toRevision}. This compares the two saved step results, not the original construction patch.</p>`);
      if (patch) for (const [index, section] of splitGitPatch(patch).entries()) {
        const path = gitPatchPath(section);
        const id = `${correctionAnchors.get(correction)}-delta${index ? `-${index + 1}` : ''}`;
        write(`<div class="file correction-delta"><h4>${path ? `<bdi>${escapeText(path)}</bdi>` : 'Correction delta'}</h4>`);
        patchBlock(section, 'Correction delta', id, path);
        write('</div>');
      } else write('<p class="caption">No repository tree change in the recorded correction.</p>');
      const index = uniqueStep(review.steps, correction.target ?? '');
      if (index >= 0 && (toRevision === review.revision || review.steps[index].versions.some(version => version.revision === toRevision)))
        write(`<p class="caption"><a href="#check-step-${index + 1}${toRevision === review.revision ? '' : `-revision-${toRevision}`}">Verification for the corrected construction</a></p>`);
    } else write('<p class="caption">Correction delta unavailable from the saved evidence.</p>');
    write('</aside>');
  }
  function stepCorrections(group: StepHistory, anchor: string) {
    if (uniqueStep(targets, group.identity) < 0) return;
    for (const correction of review.corrections) if (correction.target === group.identity) {
      const source = group.versions.some(item => item.revision === correction.revision) ? `${anchor}-version-${correction.revision}` : undefined;
      correctionBlock(correction, source);
    }
  }
  function archivedConstruction(group: StepHistory, anchor: string, accepted?: Construction) {
    const explanations = new Map<string, string>();
    if (accepted?.explanation) explanations.set(accepted.explanation, `${anchor}-outcome`);
    for (const version of group.versions) {
      write(`<section class="review-history ds-disclosure-body" id="${anchor}-version-${version.revision}" tabindex="-1"><h4>Earlier build · revision ${version.revision}</h4>`);
      if (version.title !== group.title) prose(version.title);
      if (version.objective && version.objective !== accepted?.objective) { write('<p class="label">Planned objective at this revision</p>'); prose(version.objective); }
      const explanationAnchor = `${anchor}-version-${version.revision}-explanation`;
      write(`<p class="label" id="${explanationAnchor}" tabindex="-1">Recorded explanation at this revision</p>`);
      const priorExplanation = explanations.get(version.explanation);
      if (priorExplanation) write(`<p class="caption"><a href="#${priorExplanation}">Read the matching recorded explanation</a></p>`);
      else {
        prose(version.explanation || 'No original rationale recorded.');
        if (version.explanation) explanations.set(version.explanation, explanationAnchor);
      }
      substeps(version.substeps, '', `${anchor}-version-${version.revision}`, version);
      write('</section>');
    }
  }

  review.steps.forEach((step, index) => {
    const anchor = `step-${index + 1}`;
    write(`<section class="step" id="${anchor}" tabindex="-1"><header class="step-heading"><p class="type-metadata step-position">Step ${index + 1} of ${review.steps.length}</p><h2 dir="auto"><span class="sr-only">${index + 1}. </span>${escapeText(step.title)}</h2></header>`);
    write(`<h3 class="sr-only" id="${anchor}-outcome" tabindex="-1">Accepted result · saved revision ${review.revision}</h3>`);
    prose(step.explanation || 'No step explanation recorded.');
    const checks = `check-step-${index + 1}`;
    const currentChecks = step.commands.filter(command => command.status !== 'unknown' && !verification[index].earlierExecutions.has(command.order));
    const failed = currentChecks.filter(command => command.status === 'failed' || command.status === 'timed-out').length;
    const passed = currentChecks.length - failed;
    const checkSummary = !currentChecks.length ? 'No check result recorded' : [passed && `${passed} succeeded`, failed && `${failed} failed or timed out`].filter(Boolean).join(' · ');
    write('<dl class="status step-status">');
    write(`<div><dt>Build</dt><dd>${step.technicalCompletion === null ? 'Unknown' : step.technicalCompletion ? 'Completed' : 'Not completed'}</dd></div>`);
    write(`<div><dt>Author validation (not independent review)</dt><dd>${authorLabel(index)}</dd></div>`);
    write(`<div><dt>Recorded checks</dt><dd><a class="${failed ? 'check-failed' : passed ? 'check-succeeded' : 'check-unknown'}" href="#${checks}">${checkSummary}</a></dd></div></dl>`);
    if (authorScope(index)) write(`<p class="caption">${authorScope(index)}</p>`);
    if (step.rebuiltAfter !== undefined)
      write(`<p class="caption">This result was built or replayed after the correction from saved revision ${step.rebuiltAfter}. It was not the recorded review target.</p>`);
    if (step.objective) {
      write('<details class="plan step-objective"><summary class="ds-disclosure-toggle">Planned objective</summary><div class="ds-disclosure-body">');
      prose(step.objective);
      write('</div></details>');
    }
    if (step.substeps.length >= 4 || step.substeps.reduce((count, part) => count + (part.files?.length ?? 0), 0) >= 8) {
      write('<details class="plan step-evidence-index"><summary class="ds-disclosure-toggle">Evidence in this step</summary><ol class="ds-disclosure-body">');
      step.substeps.forEach((part, i) => {
        const n = part.files?.length ?? 0;
        write(`<li><a href="#${anchor}-substep-${i + 1}-notes">${escapeText(part.title)}</a>${n ? ` · ${n} ${n === 1 ? 'file record' : 'file records'}` : ''}</li>`);
      });
      write('</ol></details>');
    }
    substeps(step.substeps, `${index + 1}.`, anchor, step);
    write(`<section class="review-block" id="${checks}"><h3>Checked · step ${index + 1}</h3>`);
    commandEvidence(step, checks, verification[index].earlierExecutions);
    if (step.plannedChecks.length) {
      write('<details class="plan"><summary class="ds-disclosure-toggle">Planned checks (not recorded test results)</summary><div class="ds-disclosure-body rich-content"><ul>');
      for (const check of step.plannedChecks) { write('<li>'); prose(check); write('</li>'); }
      write('</ul></div></details>');
    }
    write('</section>');
    stepCorrections(step, anchor);
    if (step.versions.length || step.originalUnavailable) {
      write('<section class="step-history"><h3>Supporting history</h3>');
      if (step.versions.length) archivedConstruction(step, anchor, step);
      else write('<p class="caption">Original construction is unavailable; only the accepted result is shown.</p>');
      for (const version of step.versions) {
        const historical = `${checks}-revision-${version.revision}`;
        write(`<div class="review-history" id="${historical}"><h4>Checks from revision ${version.revision}</h4>`);
        commandEvidence(version, historical);
        write('</div>');
      }
      write('</section>');
    }
    write('<nav class="page-links" aria-label="Step navigation">');
    write(index === 0 ? '<a class="control ghost" href="#overview">Overview</a>' : `<a class="control ghost" href="#step-${index}">Previous step</a>`);
    if (index + 1 < review.steps.length) write(`<a class="control ghost" href="#step-${index + 2}">Next step</a>`);
    write('</nav>');
    write('</section>');
  });
  const steps = body.splice(0);
  write(htmlStart);
  write(`<title>${escapeText(title)} | Sane Review</title>`);
  write(`<style>${style}`);
  if (review.steps.length) write(`\n${review.steps.map((_, index) => {
    const id = `#step-${index + 1}`;
    return `body:has(${id}:target, ${id} :target) .rail a[href="${id}"]`;
  }).join(',\n')} { color: var(--review-accent-ink); background: var(--review-selected); font-weight: 650; }`);
  if (finalFiles.length) write(`\n${finalFiles.map((_, index) => {
    const id = `#delivered-record-${index + 1}`;
    return `body:has(${id}:target, ${id} :target) .file-jump-list a[href="${id}"]`;
  }).join(',\n')} { color: var(--review-accent-ink); background: var(--review-selected); border-inline-start-color: var(--review-accent); font-weight: 650; }`);
  write('</style></head><body>');
  write(`<nav class="review-primary-nav" aria-label="Review navigation"><div class="review-chrome"><strong class="review-brand">Sane <span>Review</span></strong><div class="review-tabs"><a class="overview-link" href="#overview">${review.git ? 'Summary' : 'Walkthrough'}</a>`);
  if (fileIndex.size || review.git) write('<a href="#changes">Files</a>');
  if (review.git) write('<a href="#sane-history">Walkthrough</a>');
  write(`</div><span class="review-revision">Revision ${review.revision}</span></div></nav><div class="layout"><nav class="rail review-step-navigation" aria-label="Implementation steps">`);
  const stepLinks = review.steps.map((step, index) => `<li><a class="control ghost" href="#step-${index + 1}"><span class="number">${index + 1}.</span><bdi>${escapeText(step.title)}</bdi></a></li>`).join('');
  write(`<ol class="desktop-steps">${stepLinks}</ol><details class="mobile-steps"><summary class="ds-disclosure-toggle">Steps</summary><ol>${stepLinks}</ol></details></nav>`);
  if (historicalFiles.length || finalFiles.length) {
    const wrapPath = (path: string) => path.split('/').map(escapeText).join('/<wbr>');
    const finalLinks = finalOrder.map(({ file, index }) => `<li><a href="#delivered-record-${index + 1}" title="${escapeText(file.path)}">${wrapPath(file.path)}</a></li>`).join('');
    const historicalLinks = historicalFiles.map(([path], index) => `<li><a href="#historical-file-${index + 1}" title="${escapeText(path)}">${wrapPath(path)}</a></li>`).join('');
    const fileLinks = `${review.git ? '<a class="rail-index-link" href="#final-changes">Final Git comparison</a>' : ''}${finalLinks ? `<ol class="file-jump-list">${finalLinks}</ol>` : ''}${historicalLinks ?
      `<details class="rail-history"${finalLinks ? '' : ' open'}><summary class="ds-disclosure-toggle">Files by step</summary><a class="rail-index-link" href="#historical-changes">Historical file index</a><ol class="file-jump-list">${historicalLinks}</ol></details>` : ''}`;
    write(`<nav class="rail review-comparison-navigation" aria-label="Comparison views"><div class="desktop-files"><p class="rail-label">Changed files${finalFiles.length ? ` · ${finalFiles.length}` : ''}</p>${fileLinks}</div><details class="mobile-files"><summary class="ds-disclosure-toggle">Jump to a file${finalFiles.length ? ` · ${finalFiles.length}` : ''}</summary>${fileLinks}</details></nav>`);
  }
  write('<main>');
  if (review.git) {
    const delivered = findings('delivered'), edgeCases = findings('edgeCases');
    const ref = (oid: string) => `<code title="${escapeText(oid)}">${escapeText(oid.slice(0, 7))}</code>`;
    write(`<section class="hero delivery-brief" id="overview" tabindex="-1"><header class="delivery-heading"><h1>${escapeText(title)}</h1>`);
    const goal = objectiveExcerpt(review.objective ?? '', '').lead;
    if (goal) write(`<p class="review-objective"><strong>Goal:</strong> ${escapeText(goal.split(/(?<=[.!?])\s+/, 1)[0])}</p>`);
    write(`<div class="delivery-meta"><span class="review-scope">Git <a href="#final-changes" aria-label="Final Git comparison, merge base to head">${ref(review.git.mergeBase)} <span aria-hidden="true">→</span> ${ref(review.git.head)}</a></span>`);
    if (review.git.files) {
      const counted = finalFiles.filter(file => file.added !== null && file.removed !== null);
      const uncounted = finalFiles.length - counted.length;
      const stats = counted.length ? ` · +${counted.reduce((sum, file) => sum + file.added!, 0)} −${counted.reduce((sum, file) => sum + file.removed!, 0)}${uncounted ? ' text lines' : ''}` : '';
      write(`<p class="type-metadata">${finalFiles.length} ${finalFiles.length === 1 ? 'file' : 'files'}${stats}${uncounted ? ` · ${uncounted} without line counts` : ''}</p>`);
    }
    write('</div>');
    const status: string[] = [];
    if (uncovered) {
      const outside = finalOrder.filter(({ file }) => outsideSteps(file));
      status.push(uncovered === 1 && outside.length === 1 ? `<a href="#delivered-record-${outside[0].index + 1}">${escapeText(outside[0].file.path)}</a> is not covered by any step` : `<a href="#changes">${uncoveredLabel}</a>`);
    }
    if (missingRuns.length === 1) status.push(`<a href="#check-step-${missingRuns[0] + 1}">Step ${missingRuns[0] + 1}: no check result</a>`);
    else if (missingRuns.length) status.push(`<a href="#verification">${missingRuns.length} of ${review.steps.length} steps have no check result</a>`);
    if (openChecks.length) status.push(`<a href="#verification">${openChecks.length} unresolved ${openChecks.length === 1 ? 'check' : 'checks'}</a>`);
    if (status.length) write(`<div class="delivery-status"><strong>Needs attention</strong><ul>${status.map(item => `<li>${item}</li>`).join('')}</ul></div>`);
    write('</header><section><div class="finding-heading"><h2>What shipped</h2>');
    if (delivered.length) write('<p aria-hidden="true">Source</p>');
    write('</div>');
    const findingList = (items: typeof delivered, edge = false) => {
      write('<ul class="review-list finding-list">');
      for (const { anchor, cite, label, text, test } of items)
        write(`<li><p>${label ? `<strong>${label}:</strong> ` : ''}${escapeText(text)}</p><span class="finding-references"><a class="finding-cite" href="#${anchor}">${escapeText(cite)}</a>${edge ? test ? `<a href="#${test}">Covered by test</a>` : '<a href="#test-evidence">No test cited</a>' : ''}</span></li>`);
      write('</ul>');
    };
    if (delivered.length) findingList(delivered);
    else if (!review.git.patch) write('<p>No changes between the merge base and head.</p>');
    else write(`<p class="muted">${review.analysis?.status === 'over-limit' ? 'The diff exceeds the synthesis limit. The complete diff is still available.' :
      review.analysis ? 'No model summary with usable citations was available.' : 'No model synthesis requested.'}</p>`);
    write('<p class="view-all"><a href="#changes">Inspect the final diff</a></p></section>');
    const decisions = responsibilities.slice(0, 3).map(item => item.choices[0]);
    if (review.analysis?.architecture || decisions.length) {
      write('<section><h2>How</h2><div class="review-how">');
      if (review.analysis?.architecture) {
        const { svg, mobileSvg } = review.analysis.architecture;
        const artwork = mobileSvg ? `<div class="architecture-wide">${svg}</div><div class="architecture-narrow">${mobileSvg}</div>` : svg;
        write(`<figure class="review-architecture"><div class="architecture-graphic" role="group" aria-label="Module dependency diagram" tabindex="0">${artwork}</div><figcaption>Static dependencies between changed modules. “New” marks added files and imports.</figcaption></figure>`);
      }
      if (decisions.length) {
        write('<div class="review-decisions"><h3>Recorded design decisions</h3><ul class="review-list">');
        for (const decision of decisions) write(`<li><a href="#${decision.id}">${escapeText(decision.title)}</a></li>`);
        write('</ul></div>');
      }
      write('</div></section>');
    }
    write('<section><h2>Results</h2>');
    let captured = false;
    write('<div class="review-result-grid">');
    for (const result of review.results?.slice(0, 3) ?? []) {
      const name = escapeText(result.name);
      if (result.kind === 'terminal') {
        if (result.commit !== review.git.head && result.commit !== review.git.mergeBase) continue;
        captured = true;
        write(`<figure class="review-result"><figcaption><strong>${name}</strong> · <code title="${escapeText(result.commit)}">${escapeText(result.commit.slice(0, 7))}</code> · Exit ${escapeText(String(result.exitCode))}</figcaption><pre tabindex="0"><code>$ ${escapeText(result.command)}\n${escapeText(result.output)}</code></pre></figure>`);
      } else if (result.kind === 'image') {
        if (!/^image\/(?:png|jpeg|webp)$/.test(result.mime) || !/^[A-Za-z0-9+/]+={0,2}$/.test(result.data)) continue;
        captured = true;
        write(`<figure class="review-result review-result-image"><img src="data:${result.mime};base64,${result.data}" alt="${name}"><figcaption>${name} · Author-supplied screenshot</figcaption></figure>`);
      } else {
        captured = true;
        write(`<figure class="review-result"><figcaption>${name} · Author-supplied log</figcaption><pre tabindex="0"><code>${escapeText(result.text)}</code></pre></figure>`);
      }
    }
    write('</div>');
    if (!captured) write('<p class="muted">No output capture was attached for this comparison.</p>');
    const successfulTests = review.steps.flatMap((step, index) => step.commands
      .filter(command => command.purpose === 'Tests' && command.status === 'succeeded' && !verification[index].earlierExecutions.has(command.order))
      .map(command => ({ index, command })));
    if (successfulTests.length === 1) {
      const { index, command } = successfulTests[0];
      const reported = /^ℹ tests (\d+)$/m.exec(command.details.output ?? '')?.[1];
      const passed = /^ℹ pass (\d+)$/m.exec(command.details.output ?? '')?.[1];
      const count = /^node --test(?: |$)/.test(command.details.command ?? '') && reported === passed && passed && Number(passed) > 0 ? Number(passed) : 0;
      write(`<p class="caption">Recorded in Sane: <a href="#check-step-${index + 1}-check-${command.order}">Step ${index + 1}: ${count ? `${count} ${count === 1 ? 'test' : 'tests'} passed` : 'test run succeeded'}</a>.</p>`);
    } else if (successfulTests.length) write(`<p class="caption"><a href="#sane-history">${successfulTests.length} successful test runs recorded in Sane</a>.</p>`);
    if (edgeCases.length) {
      write('<h3>Edge cases</h3><p class="caption" id="test-evidence" tabindex="-1">Test links cite assertions, not a run on this commit.</p>');
      const verified = edgeCases.filter(item => item.status === 'handled' && item.test);
      const open = edgeCases.filter(item => !verified.includes(item));
      if (verified.length) {
        write('<h4>Covered by tests</h4>');
        findingList(verified, true);
      }
      if (open.length) {
        write('<div class="open-findings"><h4>Not verified</h4>');
        findingList(open, true);
        write('</div>');
      }
    }
    write('</section><p class="caption">Inspect the export before sharing.</p></section>');
    write('<div id="sane-history" class="sane-history-view" tabindex="-1">');
    write(`<header class="walkthrough-heading" id="historical-overview" tabindex="-1"><h1>Sane walkthrough</h1><p class="type-metadata">Revision ${review.revision} · ${review.steps.length} ${review.steps.length === 1 ? 'step' : 'steps'} <a href="#walkthrough-material">Supporting material</a></p></header>`);
  }
  const supportingStart = body.length;
  if (review.git) write('<section class="walkthrough-material" id="walkthrough-material" tabindex="-1"><h2>Supporting material</h2>');
  else write(`<section class="hero" id="overview" tabindex="-1"><h1>${escapeText(title)}</h1><p class="review-scope">Historical evidence only</p>`);
  write('<section class="review-block verification-attention" id="verification"><h2>Needs attention</h2><ul>');
  if (uncovered) write(`<li><a href="#changes">${uncoveredLabel}</a>.</li>`);
  else if (uncovered === null) write('<li>No final file coverage available.</li>');
  if (missingRuns.length) write(`<li>${missingRuns.length} of ${review.steps.length} steps ${missingRuns.length === 1 ? 'has' : 'have'} no check result for this build.</li>`);
  for (const concern of concerns) write(`<li>${escapeText(concern)}</li>`);
  for (const { step, index, command } of openChecks)
    write(`<li><a href="#check-step-${index + 1}-check-${command.order}">${escapeText(step.title)} · ${escapeText(command.purpose ?? command.program)}</a> · ${commandLabel(command)}</li>`);
  if (!uncovered && !missingRuns.length && !concerns.length && !openChecks.length) write('<li>No gaps identified in the available evidence.</li>');
  write('</ul></section>');
  write('<details class="plan" id="legend"><summary class="ds-disclosure-toggle">Review legend and correction template</summary><div class="ds-disclosure-body"><p>SOS is the coding tool. Sane captures planned steps for author validation; Slop allows direct edits without that process.</p><dl><dt>Explained</dt><dd>A change matches a step’s patch and has an explanation. A question mark means no matching explanation. An asterisk links a likely earlier version and highlights the edit, not validated final code. Neither proves line authorship.</dd><dt>Checked</dt><dd>A saved check result applies to this build, not necessarily every requirement or later edit.</dd><dt>Shipped unchanged</dt><dd>The final code matches validated Sane changes. Author validation is not independent approval.</dd></dl><p>Use a line link for the file and side. Paste this request into the PR or SOS:</p><pre>At [file]:[old or new line] ([step ID if shown]), please change [current behavior] to [expected behavior].</pre></div></details>');
  const substepCount = review.steps.reduce((sum, step) => sum + step.substeps.length, 0);
  const [prompt, ...exchanges] = review.discussion?.messages ?? [];
  const intent = objectiveExcerpt(review.objective ?? '', prompt?.text ?? '');
  const outcome = review.conclusion.trim();
  if (!review.git) {
  write(`<p class="caption">${review.steps.length} ${review.steps.length === 1 ? 'step' : 'steps'} · ${substepCount} ${substepCount === 1 ? 'substep' : 'substeps'}</p>`);
  write('<div class="review-brief-grid"><div class="review-brief-main">');
  if (intent.lead) {
    write(`<section class="review-brief-block"><h2>Intent</h2><p class="type-metadata">Excerpt from the ${review.objective ? 'accepted objective' : 'recorded request'}</p><p class="review-excerpt" dir="auto">${escapeText(intent.lead)}</p>`);
    if (intent.constraint) write(`<p class="review-excerpt" dir="auto">${escapeText(intent.constraint)}</p>`);
    write('</section>');
  }
  write('<section class="review-brief-block"><h2>Recorded outcome</h2>');
  if (outcome.length > 400) {
    write(`<p class="review-excerpt" dir="auto">${escapeText(briefExcerpt(outcome))}</p><details class="plan"><summary class="ds-disclosure-toggle">Full recorded outcome</summary><div class="ds-disclosure-body">`);
    prose(outcome);
    write('</div></details>');
  } else if (outcome) prose(outcome);
  else write('<p class="muted">No conclusion recorded for this revision.</p>');
  write('</section>');
  if (review.steps.length) write('<nav class="page-links" aria-label="Start review"><a class="control primary" href="#step-1">Read the first step</a></nav>');
  write('</div><aside class="review-brief-context" aria-label="Review context"><h2>Evidence and scope</h2>');
  write('<p class="caption">No final Git comparison attached. Historical implementation evidence, not the final delivered Git diff.</p>');
  const correctionCount = review.corrections.length;
  if (correctionCount) {
    write(`<h3>${correctionCount} recorded human ${correctionCount === 1 ? 'correction' : 'corrections'}</h3>`);
    write('<ul class="review-brief-choices">');
    for (const correction of review.corrections.slice(0, 3)) {
      const target = uniqueStep(targets, correction.target ?? '');
      const label = target >= 0 ? targets[target].title : correction.targetTitle || 'Scope unknown';
      write(`<li><a href="#${correctionAnchors.get(correction)}">${escapeText(label)}${correction.revision === null ? '' : ` · after revision ${correction.revision}`}</a></li>`);
    }
    write('</ul>');
    if (correctionCount > 3) write('<p class="caption"><a href="#history">See all corrections</a></p>');
  }
  if (responsibilities.length) {
    write('<h3 id="design">Key decisions</h3><ul class="review-brief-choices">');
    for (const responsibility of responsibilities.slice(0, 3)) {
      const choice = responsibility.choices[0];
      write(`<li><a href="#${choice.id}">${escapeText(choice.title)}</a></li>`);
    }
    write('</ul>');
  }
  write('</aside></div>');
  }
  write('<div class="review-source"><h2>Source material</h2>');
  if (review.git && outcome) {
    write('<details class="plan"><summary class="ds-disclosure-toggle">Recorded Sane conclusion</summary><div class="ds-disclosure-body">');
    prose(outcome);
    write('</div></details>');
  }
  if (review.objective) {
    write('<details class="plan"><summary class="ds-disclosure-toggle">Accepted objective</summary><div class="ds-disclosure-body">');
    prose(review.objective);
    write('</div></details>');
  }
  if (prompt || review.discussion?.notice || !review.git) {
    write(`<details class="plan"><summary class="ds-disclosure-toggle">${review.discussion?.notice && prompt ? 'Recorded objective request' : 'Original request'}</summary><div class="ds-disclosure-body">`);
    if (prompt) write(`<p class="review-prompt" dir="auto">${escapeText(prompt.text)}</p>`);
    if (review.discussion?.notice || !prompt) write(`<p class="caption">${escapeText(review.discussion?.notice ?? 'The original pre-plan discussion is unavailable in this history.')}</p>`);
    write('</div></details>');
  }
  if (exchanges.length) {
    write('<details class="plan review-discussion"><summary class="ds-disclosure-toggle">Source discussion</summary><div class="ds-disclosure-body">');
    for (const exchange of exchanges) {
      write(`<article><p class="type-description">${exchange.author}</p>`);
      if (exchange.author === 'User') write(`<p class="review-prompt" dir="auto">${escapeText(exchange.text)}</p>`);
      else prose(exchange.text);
      write('</article>');
    }
    write('</div></details>');
  }
  write('</div>');
  if (review.historyNotice) write(`<p class="notice">${escapeText(review.historyNotice)}</p>`);
  if (gaps.length) {
    write('<aside class="notice" aria-labelledby="evidence-gaps"><strong id="evidence-gaps">Incomplete patch evidence.</strong><ul>');
    for (const { anchor, label } of gaps) write(`<li><a href="#${anchor}">${label}</a></li>`);
    write('</ul></aside>');
  }
  write('<p class="caption">This file can contain private code or saved text. Inspect it before sharing.</p></section>');
  const support = review.git ? body.splice(supportingStart) : [];
  write(`<section id="implementation"${review.git ? ' class="walkthrough-index"' : ''} tabindex="-1"><h2>Steps</h2><ol class="review-list">`);
  for (const [index, step] of review.steps.entries()) {
    write(`<li><a href="#step-${index + 1}">${escapeText(step.title)}</a>`);
    write('</li>');
  }
  write('</ol></section>');
  for (const step of steps) body.push(step);
  writeEarlierRevisions();
  if (review.git) {
    for (const part of support) body.push(part);
    write('</div>');
  }
  if (fileIndex.size || review.git) {
    write('<section class="review-page" id="changes" tabindex="-1"><h1>Files</h1>');
    if (review.git) {
      write(`<section class="review-block" id="final-changes" tabindex="-1"><div class="comparison-heading"><h2>Final Git comparison</h2><details class="comparison-scope"><summary class="ds-disclosure-toggle">Commit range and coverage</summary><dl class="status"><div><dt>Base</dt><dd><code>${escapeText(review.git.base)}</code></dd></div><div><dt>Head</dt><dd><code>${escapeText(review.git.head)}</code></dd></div><div><dt>Merge base</dt><dd><code>${escapeText(review.git.mergeBase)}</code></dd></div></dl>`);
      write('<p class="caption">Git compared the merge base to head. Full coverage requires exact validated SOS file transitions. A gap does not establish that the change was made manually or in Slop.</p></details></div>');
      if (finalFiles.length) {
        for (const { file, index } of finalOrder) {
          const anchor = `delivered-file-${index + 1}`;
          const label = `${file.previousPath ? `${file.previousPath} → ` : ''}${file.path}`;
          const stats = file.added === null || file.removed === null ? 'No textual line count' : `+${file.added} −${file.removed}`;
          write(`<article class="final-file-record review-file" id="delivered-record-${index + 1}" tabindex="-1"><header class="review-file-header file-record-heading" id="${anchor}"><code title="${escapeText(label)}">${escapeText(label)}</code><span class="type-metadata">${escapeText(file.type)} · ${stats}</span>${aligned ? '<label class="viewed"><input type="checkbox" autocomplete="off" /> Viewed</label>' : ''}</header><div class="file-review-body">`);
          write(`<p class="caption">${file.provenance === 'attributed' ? 'Shipped unchanged' : outsideSteps(file) ? 'Not covered by any step' : 'Changed later or unconfirmed'}`);
          for (const step of file.steps) if (review.steps[step]) write(` · <a href="#step-${step + 1}">Step ${step + 1}</a>`);
          write('</p>');
          if (aligned) patchBlock(finalPatches[index], 'Final Git patch', anchor, file.path, finalSources[index]);
          write('</div></article>');
        }
        if (aligned) write(`<p class="viewed-count caption"> of ${finalFiles.length} files viewed. A linked line stays open.</p>`);
      }
      if (review.git.patch && !aligned) {
        write('<p class="caption">File-by-file associations could not be verified. No lines are attributed.</p>');
        finalPatches.forEach((patch, index) => {
           const path = gitPatchPath(patch);
           write(`<article class="review-file"><header class="review-file-header">${escapeText(path || `Patch ${index + 1}`)}</header>`);
           patchBlock(patch, 'Final Git patch', `git-patch-${index + 1}`, path);
          write('</article>');
        });
      } else if (!review.git.patch) write('<p class="caption">No changes between the merge base and head.</p>');
      write('</section>');
    }
    write('<section class="review-block" id="historical-changes" tabindex="-1"><h2>Files by step</h2><ul class="review-list files-list">');
    for (const [index, [path, occurrences]] of historicalFiles.entries()) {
      write(`<li id="historical-file-${index + 1}"><bdi class="file-name">${escapeText(path)}</bdi><ul>`);
      for (const item of occurrences) write(`<li><a href="#${item.anchor}">${item.location}</a> <span class="type-metadata">${item.state}</span></li>`);
      write('</ul></li>');
    }
    write('</ul></section></section>');
  }
  function writeEarlierRevisions() {
    if (!hasHistory) return;
    const timeline = new Map<number, { versions: { anchor: string; title: string }[]; corrections: Correction[] }>();
    function at(revision: number) {
      let entry = timeline.get(revision);
      if (!entry) timeline.set(revision, entry = { versions: [], corrections: [] });
      return entry;
    }
    for (const [groups, prefix] of [[review.steps, 'step'], [review.removedSteps, 'removed-step']] as const)
      groups.forEach((group, i) => group.versions.forEach(version => at(version.revision).versions.push({
        anchor: `${prefix}-${i + 1}-version-${version.revision}`, title: version.title,
      })));
    for (const correction of review.corrections) if (correction.revision !== null) at(correction.revision).corrections.push(correction);
    at(review.revision);
    write('<section id="history" tabindex="-1"><h2>Earlier revisions</h2><ol class="revision-timeline">');
    for (const [revision, entry] of [...timeline].sort(([a], [b]) => a - b)) {
      write(`<li id="history-revision-${revision}" tabindex="-1"><h2>Saved revision ${revision}</h2><ul>`);
      if (revision === review.revision) write('<li><a href="#implementation">Accepted implementation</a></li>');
      for (const version of entry.versions) write(`<li><a href="#${version.anchor}">${escapeText(version.title)} · Historical construction</a></li>`);
      for (const correction of entry.corrections) {
        const index = uniqueStep(targets, correction.target ?? '');
        if (index >= 0) write(`<li><a href="#correction-${revision}">${escapeText(targets[index].title)} · Correction after saved revision ${revision}</a></li>`);
        else { write('<li>'); correctionBlock(correction); write('</li>'); }
      }
      write('</ul></li>');
    }
    write('</ol>');
    for (const correction of review.corrections) if (correction.revision === null) correctionBlock(correction);
    if (review.removedSteps.length) {
      write('<section class="plan"><h3>Steps absent from the accepted result</h3><div class="ds-disclosure-body">');
      review.removedSteps.forEach((group, index) => {
        write(`<section><h3 dir="auto">${escapeText(group.title)}</h3>`);
        const anchor = `removed-step-${index + 1}`;
        stepCorrections(group, anchor);
        archivedConstruction(group, anchor);
        write('</section>');
      });
      write('</div></section>');
    }
    write('</section>');
  }
  const end = '</main></div></body></html>';
  count(end);
  return body.join('') + end;
}
