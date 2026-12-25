// Linear snapshot alignment and compact description checks; outputs stay in build-ai/.
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
const root = resolve(import.meta.dirname, '../../..');
const require = createRequire(resolve(root, 'build-ai/web-frontend/package.json'));
for (const name of ['split-diff', 'markdown', 'turnFiles']) require('esbuild').buildSync({
  entryPoints: [resolve(root, `integrations/web/frontend/src/lib/${name}.ts`)],
  outfile: resolve(root, `build-ai/web-unit/${name}.mjs`), platform: 'node', format: 'esm', bundle: true,
  nodePaths: [resolve(root, 'build-ai/web-frontend/node_modules')],
});
const { splitDiff, patchRows } = await import(pathToFileURL(resolve(root, 'build-ai/web-unit/split-diff.mjs')));
const { plainMarkdown, renderMarkdown } = await import(pathToFileURL(resolve(root, 'build-ai/web-unit/markdown.mjs')));
const { registerScreenshot, turnPreview } = await import(pathToFileURL(resolve(root, 'build-ai/web-unit/turnFiles.mjs')));
const textPairs = result => result.rows.map(row => [row.before?.text, row.after?.text]);

test('full snapshot context and replacement gaps retain original line numbers', () => {
  const result = splitDiff('head\nold1\nold2\ntail\n', 'head\nnew\ntail\n', '@@ -2,2 +2 @@\n-old1\n-old2\n+new\n');
  assert.equal(result.aligned, true);
  assert.deepEqual(textPairs(result), [['head', 'head'], ['old1', 'new'], ['old2', undefined], ['tail', 'tail']]);
  assert.equal(result.rows[3].before.number, 4);
  assert.equal(result.rows[3].after.number, 3);
  assert.equal(result.rows[1].before.changed, true);
  assert.equal(result.rows[1].after.changed, true);
  assert.equal(result.rows[3].after.changed, false);
});

test('new and deleted files preserve empty sides rather than inventing content', () => {
  const added = splitDiff('', 'one\ntwo\n', '@@ -0,0 +1,2 @@\n+one\n+two\n');
  const removed = splitDiff('one\ntwo\n', '', '@@ -1,2 +0,0 @@\n-one\n-two\n');
  assert.equal(added.aligned, true); assert.equal(removed.aligned, true);
  assert.deepEqual(textPairs(added), [[undefined, 'one'], [undefined, 'two']]);
  assert.deepEqual(textPairs(removed), [['one', undefined], ['two', undefined]]);
});

test('zero-length insertion anchors work at beginning and end', () => {
  assert.deepEqual(textPairs(splitDiff('a\n', 'a\nb\n', '@@ -1,0 +2 @@\n+b\n')), [['a', 'a'], [undefined, 'b']]);
  assert.deepEqual(textPairs(splitDiff('a\n', 'b\na\n', '@@ -0,0 +1 @@\n+b\n')), [[undefined, 'b'], ['a', 'a']]);
});

test('multiple hunks and missing final newline keep unchanged lines between edits', () => {
  const result = splitDiff('a\nb\nc\nd', 'a\nB\nc\nD',
    '--- a/file\n+++ b/file\n@@ -2 +2 @@\n-b\n+B\n@@ -4 +4 @@\n-d\n\\ No newline at end of file\n+D\n\\ No newline at end of file\n');
  assert.equal(result.aligned, true);
  assert.deepEqual(textPairs(result), [['a', 'a'], ['b', 'B'], ['c', 'c'], ['d', 'D']]);
});

test('unified rows keep old and new numbers and assign only changes to the file-local hunk', () => {
  const before = 'head\nold1\nold2\ngap\nold3\ntail\n';
  const after = 'head\nnew1\ngap\nnew2\nnew3\ntail\n';
  const patch = '@@ -1,3 +1,2 @@\n head\n-old1\n-old2\n+new1\n@@ -5 +4,2 @@\n-old3\n+new2\n+new3\n';
  const result = splitDiff(before, after, patch, false, true);
  assert.equal(result.aligned, true);
  assert.deepEqual(result.rows.map(row => [row.before?.number, row.after?.number, row.hunk]), [
    [1, 1, undefined], [2, undefined, 0], [3, undefined, 0], [undefined, 2, 0], [4, 3, undefined],
    [5, undefined, 1], [undefined, 4, 1], [undefined, 5, 1], [6, 6, undefined],
  ]);
  const split = splitDiff(before, after, patch);
  assert.deepEqual(split.rows.map(row => row.hunk), [undefined, 0, 0, undefined, 1, 1, undefined]);
});

test('patch-only histories retain headers and literal prefixes without marking context', () => {
  const patch = '--- a/file\n+++ b/file\n@@ -1,2 +1,2 @@\n context\n---a\n+++b\n@@ -10 +10 @@\n-old\n+new\n\\ No newline at end of file\n';
  const rows = patchRows(patch);
  assert.deepEqual(rows.map(row => row.hunk), [undefined, undefined, undefined, undefined, 0, 0, undefined, 1, 1, undefined]);
  assert.deepEqual(rows.map(row => row.before ? '-' + row.before.text : (row.after.changed ? '+' : '') + row.after.text), patch.trimEnd().split('\n'));
  assert.deepEqual(patchRows(''), []);
});

test('a large unified hunk retains all its changes and subsequent hunk indices', () => {
  const added = Array.from({ length: 2500 }, (_, i) => `new${i}`);
  const patch = `@@ -0,0 +1,2500 @@\n+${added.join('\n+')}\n@@ -2 +2502 @@\n-old\n+last\n`;
  const result = splitDiff('gap\nold\n', [...added, 'gap', 'last', ''].join('\n'), patch, true, true);
  assert.equal(result.aligned, true);
  assert.equal(result.rows[2499].after.text, 'new2499');
  assert.equal(result.rows[2499].hunk, 0);
  assert.equal(result.rows.at(-1).hunk, 1);
  assert.equal(result.rows.at(-1).after.text, 'last');
});

test('context, blank lines, CRLF and code resembling diff metadata stay literal', () => {
  const result = splitDiff('a\r\n\r\n--x\r\n', 'a\r\n\r\n++y\r\n', '@@ -1,3 +1,3 @@\n a\n \n---x\n+++y\n');
  assert.equal(result.aligned, true);
  assert.deepEqual(textPairs(result), [['a', 'a'], ['', ''], ['--x', '++y']]);
});

test('unavailable or inconsistent patches fall back without misleading change markers', () => {
  for (const patch of ['', '@@ -1 +1 @@\n-wrong\n+b\n', '@@ -9 +9 @@\n-a\n+b\n', '@@ -1,2 +1 @@\n-a\n+b\n']) {
    const result = splitDiff('a\n', 'b\n', patch);
    assert.equal(result.aligned, false);
    assert.deepEqual(textPairs(result), [['a', 'b']]);
    assert.equal(result.rows[0].before.changed, false);
    assert.equal(result.rows[0].after.changed, false);
  }
  assert.deepEqual(splitDiff('', '', ''), { rows: [], aligned: true });
  assert.equal(splitDiff('same\n', 'same\n', '').aligned, true);
});

test('long unchanged stretches remain linear and fully available', () => {
  const before = Array.from({ length: 20000 }, (_, index) => `line ${index}`);
  const after = [...before]; after[9999] = 'changed';
  const result = splitDiff(before.join('\n'), after.join('\n'), '@@ -10000 +10000 @@\n-line 9999\n+changed\n');
  assert.equal(result.aligned, true); assert.equal(result.rows.length, 20000);
  assert.equal(result.rows[9999].after.changed, true);
  assert.equal(result.rows[19999].after.number, 20000);
});

test('the one-line description retains Markdown text without rendering markup', () => {
  assert.equal(plainMarkdown('## Summary\n\nKeep **order** and `limits`.\n\n- [Details](https://example.com)\n- Second line'), 'Summary Keep order and limits. Details Second line');
  assert.equal(plainMarkdown('<script>alert(1)</script>\n\n```js\na < b\n```'), '<script>alert(1)</script> a < b');
});

test('all Markdown views typeset inline and display math without losing the source in summaries', () => {
  const text = String.raw`**Sum** $a_i+b_j$ and \(x^2\)
\[
\frac{1}{2}
\]
$$\sqrt{3}$$`;
  for (const workspace of [undefined, {}, { files: '/files/' }]) {
    const html = renderMarkdown(text, workspace);
    assert.equal(html.match(/class="katex"/g)?.length, 4);
    assert.equal(html.match(/class="katex-display"/g)?.length, 2);
    assert.match(html, /<mfrac>/);
    assert.match(html, /<strong>Sum<\/strong>/);
  }
  assert.equal(plainMarkdown('Value $a_i+b_j$'), 'Value $a_i+b_j$');
});

test('only live replies expose document previews and portal buttons never contain file URLs', () => {
  const source = '[PDF](a.PDF) [HTML](index.htm) [Code](file.kt) [Doc](README.md) [Bad](%2e%2e/a.pdf) [Bad](a%3Ab.html)';
  assert.doesNotMatch(renderMarkdown(source), /data-workspace-preview/);
  const portal = renderMarkdown(source, {});
  assert.equal(portal.match(/data-workspace-preview=/g)?.length, 4);
  assert.doesNotMatch(portal, /href=/);
  assert.match(renderMarkdown(source, { files: '/files/' }), /href="\/files\/a.PDF"/);
  assert.match(renderMarkdown('- [x] **done**\n  - [ ] later'), /disabled checked/);
});

test('live video links keep one native control, the label and a lazy poster slot', () => {
  const source = '[**Demo** & notes](./clips/first%20take.MP4) [![Coast](still.png)](coast.webm) [](empty.mp4)';
  assert.doesNotMatch(renderMarkdown(source), /data-workspace-preview|conversation-video/);
  for (const workspace of [{}, { files: '/files/' }]) {
    const html = renderMarkdown(source, workspace);
    assert.equal(html.match(/data-workspace-preview=/g)?.length, 3);
    assert.equal(html.match(/class="video-poster"/g)?.length, 3);
    assert.equal(html.match(/<span class="sr-only">Play /g)?.length, 3);
    assert.match(html, /data-workspace-preview="clips\/first take.MP4"/);
    assert.match(html, /<strong>Demo<\/strong> &amp; notes/);
    assert.match(html, /Coast/);
    assert.match(html, />empty.mp4<\//);
    assert.doesNotMatch(html, /<video|autoplay|src=|data-workspace-preview="still.png"/);
    if (workspace.files) assert.match(html, /href="\/files\/clips\/first%20take.MP4"/);
    else {
      assert.equal(html.match(/<button type="button"/g)?.length, 3);
      assert.doesNotMatch(html, /href=/);
    }
  }
});

test('external, invalid and literal video paths never become workspace previews', () => {
  const source = '[Public](https://example.com/demo.mp4) [Outside](%2e%2e/a.mp4) [Absolute](/a.webm) ' +
    '[Bad](a%3Ab.mp4) [Query](a.webm?x) [Fragment](a.mp4#t) [Other](a.mov) `[Code](a.mp4)`';
  for (const workspace of [{}, { files: '/files/' }]) {
    const html = renderMarkdown(source, workspace);
    assert.doesNotMatch(html, /data-workspace-preview|conversation-video/);
    assert.match(html, /href="https:\/\/example.com\/demo.mp4"/);
  }
});

test('mixed turn navigation matches controls, including repeated videos and shared screenshots', t => {
  globalThis.CSS = { escape: String };
  t.after(() => { delete globalThis.CSS; });
  const control = (workspacePreview, previewTurn = '2') => ({
    dataset: { workspacePreview },
    closest: selector => selector === '[data-preview-turn]' ? { dataset: { previewTurn } } : null,
  });
  const shot = control(undefined);
  const load = async () => 'saved PNG';
  const screenshot = registerScreenshot(shot, load);
  const last = control('movie.mp4');
  const conversation = { querySelectorAll: () => [control('movie.mp4'), shot, control('side.webm', ''), control('photo.png'), last, control('note.md')] };
  const preview = turnPreview(conversation, last);
  assert.equal(preview.index, 3);
  assert.deepEqual(preview.files.map(file => file.path), ['movie.mp4', 'Desktop screenshot.png', 'photo.png', 'movie.mp4', 'note.md']);
  assert.equal(preview.files[1].imageSource, load);
  assert.equal(preview.files[1].desktop, true);
  const button = { closest: selector => selector === '[data-desktop-preview]' ? shot : shot.closest(selector) };
  assert.equal(turnPreview(conversation, button).index, 1);
  screenshot.destroy();
});

test('only authorized image controls become conversation thumbnails', () => {
  const source = 'Before [**Photo**](<a b.jpeg>) ![Map](map.svg) after\n\n' +
    '- [GIF](c.gif) [WebP](d.webp) [AVIF](e.AVIF) [![Alt](f.png)](f.png) [PDF](file.pdf)\n\n' +
    'plain.png `[Code](code.png)` [Up](%2e%2e/file.png) ![URL](https://example.org/a.png)\n\n```\n![Example](example.png)\n```';
  assert.doesNotMatch(renderMarkdown(source), /conversation-image|<img/);
  for (const workspace of [{}, { files: '/files/' }]) {
    const html = renderMarkdown(source, workspace);
    assert.equal(html.match(/class="conversation-image"/g)?.length, 6);
    assert.equal(html.match(/data-workspace-preview=/g)?.length, 7);
    assert.match(html, /data-workspace-preview="a b.jpeg"/);
    assert.doesNotMatch(html, /<img|data-workspace-preview="(?:plain|code|example|https|\.\.)/);
  }
});

test('math respects code, currency, escapes and untrusted input', () => {
  const html = renderMarkdown('`$x$` \\$5 to $10 and $20\n\n```tex\n\\(x\\)\n```');
  assert.doesNotMatch(html, /katex/);
  assert.match(html, /<code>\$x\$<\/code>/);
  const unsafe = renderMarkdown(String.raw`$\frac{<script>}$ $\includegraphics{https://example.com/a.png}$ $\href{javascript:evil}{click}$`);
  assert.doesNotMatch(unsafe, /<(script|img|a)\b/);
  assert.match(unsafe, /&lt;script&gt;/);
});

test('50,000-line snapshots expose bounded hunk context without losing historical line numbers', () => {
  const before = Array.from({ length: 50000 }, (_, index) => `line ${index}`);
  const after = [...before]; after[24999] = 'changed';
  const result = splitDiff(before.join('\n'), after.join('\n'), '@@ -25000 +25000 @@\n-line 24999\n+changed\n', true);
  assert.equal(result.aligned, true);
  assert.equal(result.rows.length, 7);
  assert.equal(result.rows[0].before.number, 24997);
  assert.equal(result.rows[3].after.changed, true);
  assert.equal(result.rows.at(-1).after.number, 25003);
  assert.deepEqual(splitDiff(before.join('\n'), after.join('\n'), 'invalid', true), { aligned: false, rows: [] });
});
