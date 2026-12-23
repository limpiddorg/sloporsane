import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createRequire } from 'node:module';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
const root = resolve(import.meta.dirname, '../../..');
const require = createRequire(resolve(root, 'build-ai/web-frontend/package.json'));
require('esbuild').buildSync({ entryPoints: [resolve(root, 'integrations/web/frontend/src/lib/attachments.ts')],
  outfile: resolve(root, 'build-ai/web-unit/attachments.mjs'), platform: 'node', format: 'esm', bundle: true });
const { annotatedDraft, readAttachments, messageWithAttachments, restoredDraft } = await import(pathToFileURL(resolve(root, 'build-ai/web-unit/attachments.mjs')));

test('text documents stay local until explicitly composed into a message', async () => {
  const original = [];
  const items = await readAttachments([new File(['A local document\n'], 'notes.md', { type: 'text/markdown' })], original);
  assert.deepEqual(original, []);
  assert.equal(items[0].kind, 'text');
  assert.deepEqual(messageWithAttachments('Please read this.', items),
    { text: 'Please read this.\n\nAttached document "notes.md":\nA local document\n' });
});

test('image bytes use the existing multimodal protocol, never prompt text', async () => {
  const items = await readAttachments([new File([new Uint8Array([0, 1, 2])], 'image.png', { type: 'image/png' })], []);
  assert.deepEqual(messageWithAttachments('', items), { text: '', images: [{ name: 'image.png', mime: 'image/png', data: 'AAEC', origin: 'file' }] });
});

test('image picker rejects other formats atomically while files, drop and paste accept mixed files', async () => {
  const image = new File(['pixels'], 'photo.jpg', { type: 'image/jpeg' });
  const document = new File(['Café\n'], 'notes.txt');
  const unsupported = new File(['pixels'], 'photo.heic', { type: 'image/heic' });
  const draft = await readAttachments([document], [], 'file');
  await assert.rejects(readAttachments([image, unsupported], draft, 'image'), /PNG, JPEG or WebP/);
  await assert.rejects(readAttachments([document], draft, 'image'), /PNG, JPEG or WebP/);
  assert.equal(draft.length, 1);
  const retry = await readAttachments([image], draft, 'image');
  const mixed = await readAttachments([document, image], []);
  assert.deepEqual(messageWithAttachments('Draft', retry), messageWithAttachments('Draft', mixed));
  assert.deepEqual(messageWithAttachments('Draft', retry), {
    text: 'Draft\n\nAttached document "notes.txt":\nCafé\n',
    images: [{ name: 'photo.jpg', mime: 'image/jpeg', data: btoa('pixels'), origin: 'file' }],
  });
  const pasted = await readAttachments([document, image], [], 'clipboard');
  assert.equal(messageWithAttachments('Draft', pasted).images[0].origin, 'clipboard');
});

test('a read failure identifies the file and keeps earlier attachments', async () => {
  const draft = await readAttachments([new File(['saved'], 'saved.txt')], []);
  const missing = new File(['notes'], 'notes.txt');
  missing.arrayBuffer = async () => { throw new Error('Unavailable'); };
  await assert.rejects(readAttachments([missing], draft), /Could not read notes.txt/);
  assert.equal(draft.length, 1);
  assert.equal(draft[0].text, 'saved');
});

test('unsupported, binary and oversized documents fail without altering the draft', async () => {
  const current = await readAttachments([new File(['saved'], 'saved.txt')], []);
  for (const file of [new File(['%PDF'], 'file.pdf', { type: 'application/pdf' }),
    new File([new Uint8Array([0xff])], 'invalid.txt'), new File(['nul\0bytes'], 'binary.txt'),
    new File(['x'.repeat(80001)], 'large.md')]) {
    await assert.rejects(readAttachments([file], current));
    assert.equal(current.length, 1);
    assert.equal(current[0].text, 'saved');
  }
  await assert.rejects(readAttachments(Array.from({ length: 8 }, () => new File(['x'], 'extra.txt')), current));
  await assert.rejects(readAttachments([new File(['x'.repeat(40000)], 'one.txt'), new File(['x'.repeat(40001)], 'two.txt')], []));
});

test('the final message cap counts UTF-8 bytes and document wrappers without truncation', async () => {
  const items = await readAttachments([new File(['é'.repeat(40000)], 'document.txt')], []);
  assert.throws(() => messageWithAttachments('x'.repeat(20000), items), /100 kB/);
  assert.equal(items[0].text.length, 40000);
});

test('undo restores captured image bytes and origin without opening original paths', () => {
  const image = { name: '/deleted/original.png', mime: 'image/png', data: 'AAEC', origin: 'clipboard' };
  const result = restoredDraft({ role: 'user', content: [{ type: 'text', text: 'Original request' }], images: [image] });
  assert.deepEqual(messageWithAttachments(result.text, result.attachments), { text: 'Original request', images: [image] });
  assert.equal(result.attachments[0].size, 3);
  for (const invalid of [{ ...image, data: 'invalid!' }, { ...image, data: '' }, { ...image, data: 'AAE' },
    { ...image, mime: 'text/html' }, { ...image, data: btoa('x'.repeat(5 * 1024 * 1024 + 1)) }]) {
    assert.throws(() => restoredDraft({ role: 'user', content: [], images: [invalid] }));
  }
  assert.throws(() => restoredDraft({ role: 'assistant', content: [] }));
});

test('annotation replaces just its target at the file and image limits, keeping editable data local', () => {
  const image = { kind: 'image', id: 'one', name: 'one.png', mime: 'image/png', data: 'AAEC', origin: 'clipboard', size: 5 * 1024 * 1024 };
  const other = { ...image, id: 'two' };
  const draft = [image, other, ...Array.from({ length: 6 }, (_, id) => ({ kind: 'text', id, name: 'notes', size: 1, text: '.' }))];
  const encoded = { ...image, id: 'encoded', name: 'one-annotated.png', data: 'AwQF', origin: 'file' };
  const original = { source: 'original pixels', filename: image.name };
  const replace = (current, result, target) => annotatedDraft('draft', current, result, original, [], target);
  const next = replace(draft, encoded, image);
  assert.equal(next[0].id, image.id);
  assert.equal(next[0].annotation.source, original.source);
  assert.deepEqual(next.slice(1), draft.slice(1));
  assert.deepEqual(messageWithAttachments('', next).images[0],
    { name: encoded.name, mime: 'image/png', data: encoded.data, origin: 'clipboard' });
  assert.throws(() => replace(draft, encoded), /eight files/);
  assert.throws(() => replace([image, other], { ...encoded, size: 1 }), /10 MiB/);
  assert.throws(() => replace([image], { ...encoded, size: image.size + 1 }, image), /5 MiB/);
  assert.throws(() => replace([other], encoded, image), /no longer available/);
  assert.throws(() => replace(draft, { ...encoded, size: 0 }, image), /export/);
  assert.equal(draft[0].data, 'AAEC');
  assert.equal(draft[0].annotation, undefined);
});
