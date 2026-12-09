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
export function renderMarkdown(text: string): string { return markdown.render(text); }
export function plainMarkdown(text: string): string {
  return markdown.parse(text, {}).filter(token => ['inline', 'fence', 'code_block'].includes(token.type)).map(token =>
    token.children ? token.children.map(part => ['text', 'code_inline', 'image'].includes(part.type) ? part.content :
      ['softbreak', 'hardbreak'].includes(part.type) ? ' ' : '').join('') : token.content
  ).join(' ').replace(/\s+/g, ' ').trim();
}
export function textContent(record: Payload | null | undefined): string {
  return (record?.content ?? []).filter((part: Payload) => part.type === 'text').map((part: Payload) => part.text ?? '').join('\n\n');
}
