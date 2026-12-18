import hljs from 'highlight.js/lib/common';

export const escapeCode = (text: string) => text.replaceAll('&', '&amp;').replaceAll('<', '&lt;').replaceAll('>', '&gt;').replaceAll('"', '&quot;');
const languages: Record<string, string> = { js: 'javascript', jsx: 'javascript', ts: 'typescript', tsx: 'typescript', py: 'python',
  cpp: 'cpp', hpp: 'cpp', c: 'c', h: 'c', rs: 'rust', go: 'go', sh: 'bash', bash: 'bash', html: 'xml', svelte: 'xml', xml: 'xml',
  css: 'css', json: 'json', yml: 'yaml', yaml: 'yaml', md: 'markdown', java: 'java', rb: 'ruby', sql: 'sql', diff: 'diff' };
export function highlightLines(text: string, path: string): string[] {
  const extension = path.split('.').at(-1)?.toLowerCase() ?? '';
  const language = Object.hasOwn(languages, extension) ? languages[extension] : extension;
  if (!language || !hljs.getLanguage(language) || text.length > 2000000) return text.split('\n').map(escapeCode);
  const html = hljs.highlight(text, { language, ignoreIllegals: true }).value;
  // Reopen lexical spans on every line without retokenizing the source. All
  // markup comes from highlight.js; original code is escaped by the library.
  const stack: string[] = [], lines: string[] = []; let line = '', offset = 0;
  for (const match of html.matchAll(/<span class="[\w -]+">|<\/span>|\n/g)) {
    line += html.slice(offset, match.index);
    if (match[0] === '\n') { lines.push(line + '</span>'.repeat(stack.length)); line = stack.join(''); }
    else { line += match[0]; if (match[0] === '</span>') stack.pop(); else stack.push(match[0]); }
    offset = match.index! + match[0].length;
  }
  lines.push(line + html.slice(offset)); return lines;
}
export function highlightPatch(patch: string, path: string, before: string, after: string) {
  const oldLines = highlightLines(before, path), newLines = highlightLines(after, path);
  let old = 0, next = 0, hunk = false;
  return patch.split('\n').map(line => {
    const header = /^@@ -(\d+)(?:,\d+)? \+(\d+)/.exec(line);
    if (header) { old = Number(header[1]) - 1; next = Number(header[2]) - 1; hunk = true; return escapeCode(line); }
    if (!hunk) return escapeCode(line);
    if (line.startsWith('-')) return '-' + (oldLines[old++] ?? escapeCode(line.slice(1)));
    if (line.startsWith('+')) return '+' + (newLines[next++] ?? escapeCode(line.slice(1)));
    if (line.startsWith(' ')) { old++; return ' ' + (newLines[next++] ?? escapeCode(line.slice(1))); }
    return escapeCode(line);
  });
}
