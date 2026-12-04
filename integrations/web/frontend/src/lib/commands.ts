import type { Payload } from './daemon';

// Native commands must never accidentally become ordinary model instructions.
export const nativeCommands = ['worktree', 'mcps', 'btw', 'compact', 'connect', 'daemon', 'model', 'new', 'permissions', 'recap', 'resume', 'undo', 'redo'];
export const localCommands = nativeCommands.filter(name => name !== 'daemon');
export function commandSuggestions(text: string, info: Payload, review = false) {
  if (!/^\s*\/[^\s]*$/.test(text)) return [];
  const prefix = text.trim().slice(1);
  return [...(info.skills ?? []).map((skill: Payload) => skill.name).filter((name: string) => !nativeCommands.includes(name)).sort(),
    ...localCommands.filter(name => !review || ['connect', 'model', 'permissions', 'mcps'].includes(name)).sort()]
    .filter((name: string) => name.startsWith(prefix));
}
export function completionAt(text: string, cursor: number, info: Payload, review = false) {
  const before = text.slice(0, cursor), match = /(?:^|\s)\/([^\s/]*)$/.exec(before);
  if (!match) return null;
  const start = cursor - match[1].length - 1;
  const end = cursor + (/^[^\s]*/.exec(text.slice(cursor))?.[0].length ?? 0);
  return { start, end, options: commandSuggestions('/' + match[1], info, review) };
}
export function parseCommand(text: string, info: Payload, review = false): { local?: string; input?: string; skills?: { name: string; input: string }[]; error?: string } {
  const first = /^\s*\/(\S+)(?:\s|$)/.exec(text)?.[1];
  if (!first) return {};
  if (nativeCommands.includes(first)) {
    if (review && !['connect', 'model', 'permissions', 'mcps'].includes(first)) return { error: `/${first} is not available during review.` };
    if (!localCommands.includes(first)) return { error: `/${first} is not available: the browser uses its launch-time local daemon.` };
    if (first === 'btw') return { local: first, input: text.trimStart().slice(first.length + 1).trim() };
    if (text.trim() !== `/${first}`) return { error: `/${first} does not accept arguments here.` };
    return { local: first };
  }
  const catalog = new Set((info.skills ?? []).map((skill: Payload) => skill.name));
  if (!catalog.has(first)) return { error: `Unknown command or unavailable skill: /${first}.` };
  const names: string[] = [];
  let rest = text.trimStart();
  while (true) {
    const match = /^\/(\S+)(?:\s+|$)/.exec(rest);
    if (!match || !catalog.has(match[1]) || nativeCommands.includes(match[1])) break;
    names.push(match[1]); rest = rest.slice(match[0].length);
  }
  if (names.length > 6) return { error: 'At most six skills can be invoked together.' };
  return { skills: names.map(name => ({ name, input: rest })) };
}
