import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';

const root = resolve(import.meta.dirname, '../../..');
const require = createRequire(resolve(root, 'build-ai/web-frontend/package.json'));
const output = resolve(root, 'build-ai/web-unit/userText.mjs');
require('esbuild').buildSync({ entryPoints: [resolve(root, 'integrations/web/frontend/src/lib/userText.ts')], outfile: output, platform: 'node', format: 'esm', bundle: true });
const { userMarkup } = await import(pathToFileURL(output));

function sand(text, draft = false) {
  const parts = userMarkup(text, draft).flatMap(block => block.parts);
  assert.equal(parts.map(part => part.text).join(''), text);
  return parts.filter(part => part.style === 'inline-quote').map(part => part.text);
}

test('straight quotes include their delimiters and leave surrounding words alone', () => {
  for (const draft of [true, false]) {
    assert.deepEqual(sand('Avant "bonjour" après', draft), ['"bonjour"']);
    assert.deepEqual(sand(`L'utilisateur dit "oui", 'c'est prêt' et "non".`, draft), ['"oui"', "'c'est prêt'", '"non"']);
    assert.deepEqual(sand(`é"word 2'word _"word 𐐀'word “other” ‘other’`, draft), []);
  }
});

test('only the draft colors unfinished quotes and never past a newline', () => {
  const source = `"first\nnot quoted\n'next' and "last`;
  assert.deepEqual(sand(source, true), ['"first', "'next'", '"last']);
  assert.deepEqual(sand(source), ["'next'"]);
  assert.deepEqual(sand("'", true), ["'"]);
  for (const newline of ['\r\n', '\u2028', '\u2029']) {
    assert.deepEqual(sand(`"draft${newline}> "ok"`, true), ['"draft', '"ok"']);
  }
});

test('escape pairs do not open or close quotes', () => {
  const quoted = String.raw`"say \"hi\""`;
  assert.deepEqual(sand(String.raw`\"ignored\" ${quoted} \'also\' \\"ok"`, true), [quoted, '"ok"']);
});

test('attachment labels cannot open or close a quote', () => {
  const text = String.raw`Attached document "test \"A\".txt":
[Image • 'file.png] then 'note' and "before [Image • "file.png] after"`;
  for (const draft of [true, false]) {
    assert.deepEqual(sand(text, draft), ["'note'", '"before [Image • "file.png] after"']);
  }
});

test('quoted rows preserve every character and compose with command colors', () => {
  const line = `> "${'words '.repeat(35)}end" after`;
  const text = `/check "ok"\n${line}\nplain`;
  const blocks = userMarkup(text, true, [{ start: 0, end: 6, skill: true }]);
  assert.deepEqual(blocks.map(block => block.quoted), [false, true, false]);
  assert.deepEqual(blocks[0].parts[0], { text: '/check', style: 'skill-name' });
  assert.equal(blocks[1].parts.map(part => part.text).join(''), line);
  assert.deepEqual(sand(text), ['"ok"', line.slice(2, -6)]);
});
