"""Test-only host for legacy projection regression tests, never a product route."""

import json
import asyncio
from pathlib import Path
from urllib.parse import urlsplit

from aiohttp import web, WSMsgType

from .controller import PreviewController
from .syntax import syntax_lines
from .protocol import (VERSION, MAX_REQUEST_BYTES, MAX_RESPONSE_BYTES, ServerEnvelope,
                       decode_request, parse_request, request_id, state_envelope)

MAX_CONNECTIONS = 32
NATIVE_HOST = web.AppKey("sos_native_host", object)


class NativePreviewHost:
    def __init__(self, origin, assets=None):
        self.origin = origin
        self.assets = assets
        self.connections = {}

    async def send(self, websocket, envelope: ServerEnvelope):
        text = json.dumps(envelope, ensure_ascii=False, allow_nan=False)
        if len(text.encode("utf-8")) > MAX_RESPONSE_BYTES:
            await websocket.close(code=1009, message=b"Preview response is too large")
        else:
            await websocket.send_str(text)

    async def websocket(self, request):
        if request.headers.get("Origin") != self.origin or request.host != urlsplit(self.origin).netloc:
            raise web.HTTPForbidden(text="The native preview requires a same-origin browser connection.")
        if request.query:
            raise web.HTTPBadRequest(text="Native navigation belongs in a validated message.")
        if len(self.connections) >= MAX_CONNECTIONS:
            raise web.HTTPServiceUnavailable(text="Too many native preview connections.")
        websocket = web.WebSocketResponse(heartbeat=15, max_msg_size=MAX_REQUEST_BYTES, compress=False)
        controller = PreviewController()
        self.connections[websocket] = controller
        revision, last_id = 0, -1
        try:
            await websocket.prepare(request)
            await self.send(websocket, state_envelope(controller.snapshot()))
            async for message in websocket:
                if message.type == WSMsgType.BINARY:
                    await websocket.close(code=1003, message=b"Only JSON text is accepted")
                    break
                if message.type != WSMsgType.TEXT:
                    continue
                number = None
                try:
                    value = decode_request(message.data)
                    number = request_id(value)
                    parsed = parse_request(value)
                    if parsed.id <= last_id:
                        raise ValueError("Request IDs must increase within a connection.")
                    last_id = parsed.id
                    if parsed.type == "action":
                        state, feedback = controller.dispatch(parsed.action, parsed.data)
                        if parsed.action != "unavailable":
                            revision += 1
                        response = state_envelope(state, parsed.id, revision, feedback)
                    elif parsed.type == "detail":
                        response = {"v": VERSION, "type": "detail", "id": parsed.id, "revision": revision,
                                     "detail": parsed.data["detail"], "records": controller.detail(parsed.data["detail"])}
                    elif parsed.type == 'syntax':
                        source = controller.syntax_source(parsed.data['syntax'])
                        lines = await asyncio.to_thread(syntax_lines, *source)
                        response = {'v': VERSION, 'type': 'syntax', 'id': parsed.id, 'revision': revision,
                                    'syntax': parsed.data['syntax'], 'lines': lines}
                    else:
                        response = {"v": VERSION, "type": "directory", "id": parsed.id, "revision": revision,
                                    "directory": controller.directory(**parsed.data)}
                except (ValueError, RecursionError):
                    # Messages are preview input, not an exception/traceback disclosure channel.
                    response = {"v": VERSION, "type": "error", "id": number, "revision": revision,
                                "error": "Invalid or unavailable preview request. The view is unchanged."}
                await self.send(websocket, response)
        finally:
            controller.close()
            self.connections.pop(websocket, None)
            await websocket.close()
        return websocket

    async def index(self, request):
        entry = self.assets / ("gallery.html" if request.path == '/gallery/' else "index.html") if self.assets else None
        if entry is None or not entry.is_file():
            raise web.HTTPServiceUnavailable(text="Native assets are unavailable. Install a built sos-web wheel, or build frontend/tasks.mjs build and set SOS_WEB_ASSETS to build-ai/web-dist.")
        return web.FileResponse(entry, headers={"Cache-Control": "no-store",
            "Referrer-Policy": "no-referrer", "X-Content-Type-Options": "nosniff",
            "Content-Security-Policy": "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; font-src 'self'; img-src 'self' data: blob:; connect-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'"})

    async def redirect(self, request):
        raise web.HTTPFound('/gallery/' if request.path == '/gallery' else '/')

    async def shutdown(self, app):
        for websocket in tuple(self.connections):
            await websocket.close(code=1001, message=b"Native preview stopped")


def install_native_routes(app, origin, assets: Path | None = None):
    host = NativePreviewHost(origin, assets)
    app[NATIVE_HOST] = host
    app.router.add_get("/native/ws", host.websocket)
    app.router.add_get("/", host.index)
    app.router.add_get("/gallery/", host.index)
    app.router.add_get("/gallery", host.redirect)
    app.router.add_get("/native/", host.redirect)
    if assets is not None and (assets / "assets").is_dir():
        app.router.add_static("/assets/", assets / "assets", show_index=False, follow_symlinks=False)
    app.on_shutdown.append(host.shutdown)
    return host
