import MarkdownIt from 'markdown-it';
import type { Payload } from './daemon';

const markdown = new MarkdownIt({ html: false, linkify: false, typographer: false });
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
function workspacePath(value: string) {
  if (!value || /^[a-z][a-z\d+.-]*:/i.test(value) || /[?#]/.test(value)) return;
  try {
    const path = decodeURIComponent(value).replace(/^(?:\.\/)+/, '');
    if (/[\\\x00-\x1f\x7f]/.test(path) || path.split('/').some(part => !part || part === '..' || part === '.')) return;
    return path;
  } catch { return; }
}
const conversation = new MarkdownIt(markdown.options);
conversation.validateLink = value => markdown.validateLink(value) || !!workspacePath(value);
conversation.renderer.rules.image = markdown.renderer.rules.image;
conversation.renderer.rules.link_open = (tokens, index, options, env, renderer) => {
  const token = tokens[index];
  const path = workspacePath(token.attrGet('href') ?? '');
  if (path) {
    token.attrSet('href', env.files + path.split('/').map(encodeURIComponent).join('/'));
    token.attrSet('title', `Open current workspace file: ${path}`);
  }
  return markdown.renderer.rules.link_open!(tokens, index, options, env, renderer);
};
export function renderMarkdown(text: string, files?: string): string {
  return files ? conversation.render(text, { files }) : markdown.render(text);
}
export function plainMarkdown(text: string): string {
  return markdown.parse(text, {}).filter(token => ['inline', 'fence', 'code_block'].includes(token.type)).map(token =>
    token.children ? token.children.map(part => ['text', 'code_inline', 'image'].includes(part.type) ? part.content :
      ['softbreak', 'hardbreak'].includes(part.type) ? ' ' : '').join('') : token.content
  ).join(' ').replace(/\s+/g, ' ').trim();
}
export function textContent(record: Payload | null | undefined): string {
  return (record?.content ?? []).filter((part: Payload) => part.type === 'text').map((part: Payload) => part.text ?? '').join('\n\n');
}
