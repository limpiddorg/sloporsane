import assert from 'node:assert/strict';
import { test } from 'node:test';

// Run the actual service worker with a private tab that serves four bytes per read.
// A seek must start there, not replay the file from byte zero.
const origin = 'https://app.test';
const url = `${origin}/sos-video/opaque`;
const reads = [];
const tab = {
  postMessage(message, [port]) {
    assert.equal(message.type, 'video.read');
    assert.equal(message.url, url);
    if (message.offset === null) port.postMessage({ size: 100, mime: 'video/webm' });
    else {
      reads.push(message.offset);
      port.postMessage(Uint8Array.from({ length: 4 }, (_, n) => message.offset + n));
    }
    port.close();
  },
};
let dispatch;
const scope = {
  location: { origin },
  clients: { get: async id => id === 'tab' ? tab : undefined },
  addEventListener(type, handler) { if (type === 'fetch') dispatch = handler; },
};
globalThis.self = scope;
await import('../frontend/sos-video.js');

function media(range, fields = {}, clientId = 'tab') {
  const headers = new Headers();
  if (range) headers.set('Range', range);
  let result;
  dispatch({ clientId, request: { url, destination: 'video', method: 'GET', headers, ...fields },
    respondWith(response) { result = response; } });
  return result;
}

test('range replies are private, seekable and stop at the requested byte', async () => {
  for (const fields of [{ destination: 'document' }, { destination: '' }, { method: 'POST' },
    { url: `${origin}/workspace-file/key/file.mp4` }, { url: 'https://elsewhere.test/sos-video/opaque' }])
    assert.equal(media('', fields), undefined);
  assert.equal((await media('', {}, 'gone')).type, 'error');
  for (const invalid of ['bytes=100-', 'bytes=8-5', 'bytes=0-5,10-12', 'bytes=-0']) {
    const response = await media(invalid);
    assert.equal(response.status, 416);
    assert.equal(response.headers.get('Content-Range'), 'bytes */100');
  }
  assert.deepEqual(reads, []);
  for (const [range, start, end] of [['bytes=73-78', 73, 78], ['bytes=99-', 99, 99], ['bytes=-2', 98, 99], ['bytes=97-150', 97, 99]]) {
    reads.length = 0;
    const response = await media(range);
    assert.equal(response.status, 206);
    assert.equal(response.headers.get('Content-Range'), `bytes ${start}-${end}/100`);
    assert.equal(response.headers.get('Content-Length'), String(end - start + 1));
    assert.equal(response.headers.get('Cache-Control'), 'no-store');
    assert.deepEqual([...new Uint8Array(await response.arrayBuffer())], Array.from({ length: end - start + 1 }, (_, n) => start + n));
    assert.deepEqual(reads, end - start >= 4 ? [start, start + 4] : [start]);
  }
  reads.length = 0;
  const response = await media();
  assert.equal(response.status, 200);
  const reader = response.body.getReader();
  assert.deepEqual([...(await reader.read()).value], [0, 1, 2, 3]);
  await reader.cancel();
  assert.ok(reads.length < 3);
});
