import MarkdownIt from 'markdown-it';
import type { Payload } from './daemon';

const markdown = new MarkdownIt({ html: false, linkify: false, typographer: false });
markdown.validateLink = value => {
  try { const url = new URL(value); return ['http:', 'https:'].includes(url.protocol) && !url.username && !url.password; }
  catch { return false; }
};
markdown.renderer.rules.link_open = (tokens, index, options, env, renderer) => {
  if (env.offline) return '<span class="offline-link">';
  tokens[index].attrSet('target', '_blank'); tokens[index].attrSet('rel', 'noopener noreferrer');
  return renderer.renderToken(tokens, index, options);
};
markdown.renderer.rules.link_close = (tokens, index, options, env, renderer) =>
  env.offline ? '</span>' : renderer.renderToken(tokens, index, options);
markdown.renderer.rules.image = (tokens, index) => markdown.utils.escapeHtml(`[Image: ${tokens[index].content}]`);

// Only live conversation replies opt into workspace links. Never render a raw
// relative URL as an app route or fetch an image as a side effect of parsing.
function workspacePath(value: string) {
  if (!value || /^[a-z][a-z\d+.-]*:/i.test(value) || /[?#]/.test(value)) return;
  try {
    const path = decodeURIComponent(value).replace(/^(?:\.\/)+/, '');
    if (/[\\\x00-\x1f\x7f]/.test(path) || path.split('/').some(part => !part || part === '..' || part === '.')) return;
    return path;
  } catch { return; }
}
const imagePath = /\.(?:png|jpe?g|gif|webp|avif|svg)$/i;
const imageIcon = '<svg aria-hidden="true" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-linejoin="round"><rect x="3" y="3" width="18" height="18" rx="2"/><circle cx="9" cy="9" r="2"/><path d="m21 15-5-5L5 21"/></svg>';
function fileUrl(files: string, path: string) {
  return files + path.split('/').map(encodeURIComponent).join('/');
}
function imageOpen(path: string, files?: string) {
  const escaped = markdown.utils.escapeHtml(path);
  const tag = files ? `a target="_blank" rel="noopener noreferrer" href="${markdown.utils.escapeHtml(fileUrl(files, path))}"` : 'button type="button"';
  return `<${tag} data-workspace-image="${escaped}" title="View current workspace image: ${escaped}">${imageIcon}`;
}
function conversationMarkdown(imagesOnly: boolean) {
  const parser = new MarkdownIt(markdown.options);
  parser.validateLink = value => {
    const path = workspacePath(value);
    return path ? !imagesOnly || imagePath.test(path) : markdown.validateLink(value);
  };
  parser.renderer.rules.link_open = (tokens, index, options, env, renderer) => {
    const token = tokens[index];
    const path = workspacePath(token.attrGet('href') ?? '');
    env.inLink = true;
    if (path && imagePath.test(path)) {
      env.imageButton = !env.files;
      return imageOpen(path, env.files);
    }
    if (path) {
      token.attrSet('href', fileUrl(env.files, path));
      token.attrSet('title', `Open current workspace file: ${path}`);
    }
    return markdown.renderer.rules.link_open!(tokens, index, options, env, renderer);
  };
  parser.renderer.rules.link_close = (_tokens, _index, _options, env) => {
    const close = env.imageButton ? '</button>' : '</a>';
    env.inLink = env.imageButton = false;
    return close;
  };
  parser.renderer.rules.image = (tokens, index, options, env, renderer) => {
    const token = tokens[index];
    const path = workspacePath(token.attrGet('src') ?? '');
    // An image inside a Markdown link is its label, not a second interactive control.
    if (env.inLink || !path || !imagePath.test(path)) return markdown.renderer.rules.image!(tokens, index, options, env, renderer);
    return imageOpen(path, env.files) + markdown.utils.escapeHtml(token.content || path.split('/').at(-1)!) + (env.files ? '</a>' : '</button>');
  };
  return parser;
}
const conversation = conversationMarkdown(false);
const portal = conversationMarkdown(true);
export function renderMarkdown(text: string, workspace?: { files?: string }): string {
  if (!workspace) return markdown.render(text);
  return (workspace.files ? conversation : portal).render(text, { files: workspace.files });
}
export function renderOfflineMarkdown(text: string): string { return markdown.render(text, { offline: true }); }
export function plainMarkdown(text: string): string {
  return markdown.parse(text, {}).filter(token => ['inline', 'fence', 'code_block'].includes(token.type)).map(token =>
    token.children ? token.children.map(part => ['text', 'code_inline', 'image'].includes(part.type) ? part.content :
      ['softbreak', 'hardbreak'].includes(part.type) ? ' ' : '').join('') : token.content
  ).join(' ').replace(/\s+/g, ' ').trim();
}
export function textContent(record: Payload | null | undefined): string {
  return (record?.content ?? []).filter((part: Payload) => part.type === 'text').map((part: Payload) => part.text ?? '').join('\n\n');
}
