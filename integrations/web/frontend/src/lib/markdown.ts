import MarkdownIt from 'markdown-it';
import { renderToString } from 'katex';
import type { Payload } from './daemon';

function math(parser: MarkdownIt) {
  // Consume the whole expression before Markdown unescapes brackets or pairs underscores.
  parser.inline.ruler.before('escape', 'math', (state, silent) => {
    const { src, pos, posMax } = state;
    const pair = src.slice(pos, pos + 2);
    const close = pair === '\\(' ? '\\)' : pair === '\\[' ? '\\]' : pair === '$$' ? '$$' : src[pos] === '$' ? '$' : '';
    if (!close) return false;
    const start = pos + close.length;
    if (close === '$' && /\s/.test(src[start])) return false;
    const display = close === '$$' || close === '\\]';
    for (let end = start; end + close.length <= posMax && end - start <= 4096; end++) {
      if ((!display && src[end] === '\n') || src[end] === '`') return false;
      if (!src.startsWith(close, end)) {
        if (src[end] === '\\') end++;
        continue;
      }
      // Avoid interpreting prices such as "$5 to $10" as math.
      if (close === '$' && (/\s/.test(src[end - 1]) || /\d/.test(src[end + 1]))) return false;
      if (!src.slice(start, end).trim()) return false;
      if (!silent) {
        const token = state.push('math', '', 0);
        token.content = src.slice(pos, end + close.length);
        token.markup = close;
      }
      state.pos = end + close.length;
      return true;
    }
    return false;
  });
  parser.renderer.rules.math = (tokens, index) => {
    const { content, markup } = tokens[index];
    try {
      return renderToString(content.slice(markup.length, -markup.length), {
        displayMode: markup === '$$' || markup === '\\]', trust: false, maxSize: 20, maxExpand: 500,
      });
    } catch { return parser.utils.escapeHtml(content); }
  };
}

function richBlocks(parser: MarkdownIt) {
  for (const kind of ['fence', 'code_block']) {
    const render = parser.renderer.rules[kind]!;
    parser.renderer.rules[kind] = (...args) => `<div class="md-code">${render(...args)}</div>`;
  }
  parser.core.ruler.after('inline', 'task-list', state => {
    state.tokens.forEach((token, index) => {
      if (token.type !== 'inline' || state.tokens[index - 2]?.type !== 'list_item_open') return;
      const first = token.children?.[0];
      if (first?.type !== 'text' || !/^\[[ xX]\]\s/.test(first.content)) return;
      const box = new state.Token('task', 'input', 0);
      box.content = first.content[1];
      first.content = first.content.slice(3);
      token.children!.unshift(box);
      state.tokens[index - 2].attrSet('class', 'task');
    });
  });
  parser.renderer.rules.task = (tokens, index) => `<input type="checkbox" disabled${tokens[index].content === ' ' ? '' : ' checked'}>`;
}

const markdown = new MarkdownIt({ html: false, linkify: false, typographer: false }).use(math).use(richBlocks);
markdown.validateLink = value => {
  try { const url = new URL(value); return ['http:', 'https:'].includes(url.protocol) && !url.username && !url.password; }
  catch { return false; }
};
markdown.renderer.rules.link_open = (tokens, index, options, _env, renderer) => {
  tokens[index].attrSet('target', '_blank'); tokens[index].attrSet('rel', 'noopener noreferrer');
  return renderer.renderToken(tokens, index, options);
};
markdown.renderer.rules.image = (tokens, index) => markdown.utils.escapeHtml(`[Image: ${tokens[index].content}]`);

// Only live conversation replies opt into workspace links. Never render a raw
// relative URL as an app route or fetch an image as a side effect of parsing.
// Export receipts already contain filenames. Only Markdown targets are URL-encoded.
export function workspacePath(raw: string) {
  const path = raw.replace(/^(?:\.\/)+/, '');
  if (/[\\:?#\x00-\x1f\x7f]/.test(path) || path.split('/').some(part => !part || part === '..' || part === '.')) return;
  return path;
}
function workspaceTarget(value: string) {
  if (!value || /^[a-z][a-z\d+.-]*:/i.test(value) || /[?#]/.test(value)) return;
  try { return workspacePath(decodeURIComponent(value)); }
  catch { return; }
}
export const imagePath = /\.(?:png|jpe?g|gif|webp|avif|svg)$/i;
export const videoPath = /\.(?:mp4|webm)$/i;
const documentPath = /\.(?:pdf|html?|md|markdown|txt|log|json|xml|ya?ml|toml|ini|css|jsx?|tsx?|svelte|py|java|kts?|swift|c|h|cpp|hpp|rs|go|rb|sh|bash|sql|diff|patch)$/i;
function previewable(path: string) {
  return imagePath.test(path) || videoPath.test(path) || documentPath.test(path);
}
const videoPoster = '<span class="video-poster" aria-hidden="true"><svg viewBox="0 0 24 24" fill="currentColor"><path d="M6 3v18l15-9z"/></svg><span class="video-duration"></span></span><span class="sr-only">Play </span>';
function fileUrl(files: string, path: string) {
  return files + path.split('/').map(encodeURIComponent).join('/');
}
function previewOpen(path: string, files?: string) {
  const escaped = markdown.utils.escapeHtml(path);
  const tag = files ? `a target="_blank" rel="noopener noreferrer" href="${markdown.utils.escapeHtml(fileUrl(files, path))}"` : 'button type="button"';
  if (videoPath.test(path)) return `<${tag} data-workspace-preview="${escaped}" class="conversation-video" title="Play current workspace video: ${escaped}">${videoPoster}`;
  const thumbnail = imagePath.test(path) ? ' class="conversation-image"' : '';
  return `<${tag} data-workspace-preview="${escaped}"${thumbnail} title="View current workspace file: ${escaped}">`;
}
function conversationMarkdown(previewsOnly: boolean) {
  const parser = new MarkdownIt(markdown.options).use(math).use(richBlocks);
  parser.validateLink = value => {
    const path = workspaceTarget(value);
    return path ? !previewsOnly || previewable(path) : markdown.validateLink(value);
  };
  parser.renderer.rules.link_open = (tokens, index, options, env, renderer) => {
    const token = tokens[index];
    const path = workspaceTarget(token.attrGet('href') ?? '');
    env.linkClose = '</a>';
    if (path && env.shared?.has(path)) {
      env.linkClose = '';
      return '';
    }
    if (path && previewable(path)) {
      if (!env.files) env.linkClose = '</button>';
      const fallback = videoPath.test(path) && tokens[index + 1]?.type === 'link_close' ? markdown.utils.escapeHtml(path.split('/').at(-1)!) : '';
      return previewOpen(path, env.files) + fallback;
    }
    if (path) {
      token.attrSet('href', fileUrl(env.files, path));
      token.attrSet('title', `Open current workspace file: ${path}`);
    }
    return markdown.renderer.rules.link_open!(tokens, index, options, env, renderer);
  };
  parser.renderer.rules.link_close = (_tokens, _index, _options, env) => {
    const close = env.linkClose;
    env.linkClose = undefined;
    return close;
  };
  parser.renderer.rules.image = (tokens, index, options, env, renderer) => {
    const token = tokens[index];
    const path = workspaceTarget(token.attrGet('src') ?? '');
    // An image inside a Markdown link is its label, not a second interactive control.
    if (env.linkClose !== undefined || !path || !imagePath.test(path)) return markdown.renderer.rules.image!(tokens, index, options, env, renderer);
    const label = markdown.utils.escapeHtml(token.content || path.split('/').at(-1)!);
    return env.shared?.has(path) ? label : previewOpen(path, env.files) + label + (env.files ? '</a>' : '</button>');
  };
  return parser;
}
const conversation = conversationMarkdown(false);
const portal = conversationMarkdown(true);
export function renderMarkdown(text: string, workspace?: { files?: string }, shared?: ReadonlySet<string>): string {
  if (!workspace) return markdown.render(text);
  return (workspace.files ? conversation : portal).render(text, { files: workspace.files, shared });
}
export function plainMarkdown(text: string): string {
  return markdown.parse(text, {}).filter(token => ['inline', 'fence', 'code_block'].includes(token.type)).map(token =>
    token.children ? token.children.map(part => ['text', 'code_inline', 'image', 'math'].includes(part.type) ? part.content :
      ['softbreak', 'hardbreak'].includes(part.type) ? ' ' : '').join('') : token.content
  ).join(' ').replace(/\s+/g, ' ').trim();
}
export function textContent(record: Payload | null | undefined): string {
  return (record?.content ?? []).filter((part: Payload) => part.type === 'text').map((part: Payload) => part.text ?? '').join('\n\n');
}
