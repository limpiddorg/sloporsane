// Adapt the requesting tab's private WebSocket reads to native media ranges.
// No paths, session keys, shared cache or network endpoint live here. A URL is
// meaningful only to the client that created it, for the lifetime of its player.
self.addEventListener('install', event => event.waitUntil(self.skipWaiting()));
self.addEventListener('activate', event => event.waitUntil(self.clients.claim()));
self.addEventListener('fetch', event => {
  const { request, clientId } = event;
  if (!clientId || request.method !== 'GET' || request.destination !== 'video' ||
      !request.url.startsWith(self.location.origin + '/sos-video/')) return;
  event.respondWith(videoResponse(clientId, request));
});

async function read(client, url, offset) {
  const { port1, port2 } = new MessageChannel();
  try {
    return await new Promise((resolve, reject) => {
      const timer = setTimeout(reject, 20000);
      port1.onmessage = ({ data }) => {
        clearTimeout(timer);
        if (data) resolve(data); else reject();
      };
      client.postMessage({ type: 'video.read', url, offset }, [port2]);
    });
  } finally { port1.close(); }
}

async function videoResponse(id, request) {
  const client = await self.clients.get(id);
  if (!client) return Response.error();
  const { size, mime } = await read(client, request.url, null);
  const range = request.headers.get('Range');
  const match = range?.match(/^bytes=(\d*)-(\d*)$/i);
  let start = 0, end = size - 1;
  if (range) {
    if (match?.[1]) {
      start = Number(match[1]);
      if (match[2]) end = Math.min(end, Number(match[2]));
    } else start = Math.max(0, size - Number(match?.[2] || 0));
    if (start > end) return new Response(null, { status: 416, headers: { 'Content-Range': `bytes */${size}` } });
  }
  const headers = new Headers({
    'Content-Type': mime, 'Accept-Ranges': 'bytes', 'Cache-Control': 'no-store',
    'Content-Length': String(end - start + 1),
  });
  if (range) headers.set('Content-Range', `bytes ${start}-${end}/${size}`);
  let offset = start;
  const body = new ReadableStream({
    async pull(controller) {
      const bytes = await read(client, request.url, offset);
      controller.enqueue(bytes.subarray(0, end - offset + 1));
      offset += bytes.length;
      if (offset > end) controller.close();
    },
  });
  return new Response(body, { status: range ? 206 : 200, headers });
}
