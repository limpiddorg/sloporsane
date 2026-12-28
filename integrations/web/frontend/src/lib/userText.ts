type Command = { start: number; end: number; skill: boolean };
type Token = { start: number; end: number; style: string };
type Block = { quoted: boolean; parts: { text: string; style?: string }[] };

// Consume escapes and attachment labels as units so their quotes cannot open or close a span.
const quoteTokens = /\\.|\[(?:Image|Path|Pasted text) • [^\]\r\n\u2028\u2029]*\]|^Attached document "(?:[^"\\\r\n\u2028\u2029]|\\.)*":$|["']|$/gmu;

function inlineQuotes(text: string, draft: boolean) {
  const quotes: Token[] = [];
  let start = -1;
  for (const { 0: char, index } of text.matchAll(quoteTokens)) {
    if (!char) { // End of a logical line, including the last one.
      if (draft && start >= 0) quotes.push({ start, end: index, style: 'inline-quote' });
      start = -1;
    } else if (char === '"' || char === "'") {
      const afterWord = /[\p{L}\p{N}_]$/u.test(text.slice(Math.max(0, index - 2), index));
      if (start < 0) {
        if (!afterWord) start = index;
      } else if (char === text[start]) {
        if (char === "'" && afterWord && /^[\p{L}\p{N}]/u.test(text.slice(index + 1, index + 3))) continue;
        quotes.push({ start, end: index + 1, style: 'inline-quote' });
        start = -1;
      }
    }
  }
  return quotes;
}

export function userMarkup(text: string, draft = false, commands: Command[] = []) {
  const tokens = inlineQuotes(text, draft);
  for (const { start, end, skill } of commands) {
    tokens.push({ start, end, style: skill ? 'skill-name' : 'command-name' });
  }
  tokens.sort((a, b) => a.start - b.start);

  // Keep the newlines in the text, outside each full-width quote background.
  const blocks: Block[] = [];
  let start = 0, i = 0;
  function block(end: number, quoted: boolean) {
    const parts = [];
    while (i < tokens.length && tokens[i].start < end) {
      const token = tokens[i++];
      if (token.start < start) continue; // A quoted command already has Sand ink.
      if (start < token.start) parts.push({ text: text.slice(start, token.start) });
      parts.push({ text: text.slice(token.start, token.end), style: token.style });
      start = token.end;
    }
    if (start < end) parts.push({ text: text.slice(start, end) });
    if (parts.length) blocks.push({ quoted, parts });
    start = end;
  }
  for (const match of text.matchAll(/^>(?: .*)?$/gm)) {
    block(match.index, false);
    block(match.index + match[0].length, true);
  }
  block(text.length, false);
  return blocks;
}
