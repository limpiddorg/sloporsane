import type { Payload } from './daemon';

// Native commands must never accidentally become ordinary model instructions.
export const commandHelp: Record<string, string> = {
  btw: 'Ask a side question without interrupting the main conversation.',
  compact: 'Summarize the conversation to free up context. The visible chat history is kept.',
  connect: 'Connect a model provider or update its credentials.',
  daemon: 'Choose a local or remote daemon and manage connections.',
  mcps: 'Manage MCP servers, connections and credentials.',
  model: 'Choose a model, reasoning level and context limit.',
  new: 'Start a new conversation. Reopen this one later with /resume.',
  permissions: 'Review and manage permissions for tool actions.',
  recap: 'Get a summary of the conversation to pick up where you left off.',
  redo: 'Restore an undone turn and its recorded edits without running tools again.',
  resume: 'Browse saved sessions and reopen a conversation.',
  undo: 'Undo the last turn and its recorded edits. Changes made through Bash are not restored.',
  walkthrough: 'Create, update or open a walkthrough of changes in the current Git repository.',
  worktree: 'Switch to an existing Git worktree or create one from committed HEAD.',
};
export const nativeCommands = Object.keys(commandHelp);
const reviewCommands = ['connect', 'mcps', 'model', 'permissions'];

export function skillCatalog(info: Payload) {
  const skills = new Map<string, Payload>();
  for (const skill of info.skills ?? []) {
    if (!nativeCommands.includes(skill.name)) skills.set(skill.name, skill);
  }
  return skills;
}

// Match the entire token around the caret, excluding paths, extensions and URLs.
function slashTokens(text: string) {
  return text.matchAll(/(?<![\w./\\-])(?<!\w:)\/([\w-]*)(?![\w/\\-]|\.\w)/g);
}

// Color references while editing, but only offer argument help for a leading invocation.
export function draftMarkup(text: string, info: Payload, review = false) {
  const tokens: { start: number; end: number; skill: boolean }[] = [];
  if (!text.includes('/')) return { tokens, hint: '' };
  const skills = skillCatalog(info);
  const native = review ? reviewCommands : nativeCommands;
  for (const match of slashTokens(text)) {
    const skill = skills.has(match[1]);
    if (skill || (native.includes(match[1]) && !text.slice(0, match.index).trim())) {
      tokens.push({ start: match.index, end: match.index + match[0].length, skill });
    }
  }
  const last = parseCommand(text, info, review).skills?.at(-1);
  const hint = last && !last.input ? skills.get(last.name)?.['argument-hint'] ?? '' : '';
  return { tokens, hint };
}

export function commandSuggestions(text: string, info: Payload, review = false) {
  if (!/^\s*\/[^\s]*$/.test(text)) return [];
  const prefix = text.trim().slice(1);
  return [...skillCatalog(info).keys()].sort().concat(review ? reviewCommands : nativeCommands)
    .filter((name: string) => name.startsWith(prefix));
}
export function completionAt(text: string, cursor: number, info: Payload, review = false) {
  for (const token of slashTokens(text)) {
    const start = token.index, end = start + token[0].length;
    if (start >= cursor) break;
    if (end >= cursor) return { start, end, options: commandSuggestions(text.slice(start, cursor), info, review) };
  }
  return null;
}
export function parseCommand(text: string, info: Payload, review = false): { local?: string; input?: string; skills?: { name: string; input: string }[]; error?: string } {
  const first = /^\s*\/(\S+)(?:\s|$)/.exec(text)?.[1];
  if (!first) return {};
  if (nativeCommands.includes(first)) {
    if (review && !reviewCommands.includes(first)) return { error: `/${first} is not available during review.` };
    if (first === 'btw') return { local: first, input: text.trimStart().slice(first.length + 1).trim() };
    if (text.trim() !== `/${first}`) return { error: `/${first} does not accept arguments here.` };
    return { local: first };
  }
  const catalog = skillCatalog(info);
  if (!catalog.has(first)) return { error: `Unknown command or unavailable skill: /${first}.` };
  const names: string[] = [];
  let rest = text.trimStart();
  while (true) {
    const match = /^\/(\S+)(?:\s+|$)/.exec(rest);
    if (!match || !catalog.has(match[1])) break;
    names.push(match[1]); rest = rest.slice(match[0].length);
  }
  if (names.length > 6) return { error: 'At most six skills can be invoked together.' };
  return { skills: names.map(name => ({ name, input: rest })) };
}
