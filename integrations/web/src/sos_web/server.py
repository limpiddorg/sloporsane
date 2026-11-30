"""Loopback-only hosting for the fixture preview, not the live terminal app."""

import argparse
import asyncio
import json
from pathlib import Path
import shlex
import sys

import aiohttp_jinja2
from aiohttp import web, WSMsgType
from textual_serve.app_service import AppService
from textual_serve.server import Server
from sos_tui.config import BACKGROUND_COLOR, TEXT_COLOR, INPUT_BACKGROUND_COLOR, DEPTH_MD


HOST = "127.0.0.1"


class PreviewService(AppService):
    async def on_meta(self, data):
        meta = json.loads(data)
        if meta.get("type") in ("sos-view", "sos-pending"):
            await self.remote_write_str(json.dumps([meta["type"], meta]))
        else:
            await super().on_meta(data)


def browser_navigation(data):
    """Only the view URL crosses this boundary; no upload or arbitrary meta channel."""
    if (not isinstance(data, dict) or data.keys() != {"fragment", "number"}
            or not isinstance(data["fragment"], str) or len(data["fragment"]) > 2048
            or type(data["number"]) is not int or not 0 <= data["number"] < 2**31):
        raise ValueError("Invalid browser navigation")
    return {"type": "sos-navigate", **data}


def port_number(value):
    try:
        port = int(value)
    except ValueError:
        raise argparse.ArgumentTypeError("Port must be an integer from 1 to 65535.") from None
    if not 1 <= port <= 65535:
        raise argparse.ArgumentTypeError("Port must be an integer from 1 to 65535.")
    return port


class PreviewServer(Server):
    def __init__(self, port=8000):
        self.connections = set()
        # textual-serve launches via a shell. exec makes the tracked PID the app itself.
        command = "exec " + shlex.join([sys.executable, "-m", "sos_web.preview"])
        super().__init__(command, host=HOST, port=port_number(str(port)), title="SOS visual preview",
                         templates_path=Path(__file__).parent / "templates")

    async def _make_app(self):
        app = await super()._make_app()
        aiohttp_jinja2.get_env(app).globals.update(
            background=BACKGROUND_COLOR, foreground=TEXT_COLOR,
            surface=INPUT_BACKGROUND_COLOR, accent=DEPTH_MD)
        app.router.add_static("/browser/", Path(__file__).parent / "static", show_index=False)
        from .native import install_native_routes
        install_native_routes(app, self.public_url, Path(__file__).resolve().parents[4] / "build-ai/web-dist")
        return app

    async def handle_websocket(self, request):
        if request.headers.get("Origin") != self.public_url:
            raise web.HTTPForbidden(text="The preview requires a same-origin browser connection.")
        try:
            width = max(1, min(1000, int(request.query.get("width", "80"))))
            height = max(1, min(1000, int(request.query.get("height", "24"))))
        except ValueError:
            raise web.HTTPBadRequest(text="Invalid terminal dimensions.") from None
        websocket = web.WebSocketResponse(heartbeat=15, max_msg_size=1024 * 1024)
        task = asyncio.current_task()
        self.connections.add(task)
        service = None
        try:
            await websocket.prepare(request)
            service = PreviewService(self.command, write_bytes=websocket.send_bytes,
                write_str=websocket.send_str, close=websocket.close,
                download_manager=self.download_manager, debug=self.debug)
            await service.start(width, height)
            await self._process_messages(websocket, service)
        except (ValueError, TypeError, KeyError, OverflowError):
            await websocket.close(code=1008, message=b"Invalid preview message")
        finally:
            if service is not None:
                await service.stop()
            await websocket.close()
            self.connections.discard(task)
        return websocket

    async def _process_messages(self, websocket, service):
        # Extend the pinned textual-serve envelope without changing terminal frames.
        async for message in websocket:
            if message.type != WSMsgType.TEXT:
                continue
            envelope = message.json()
            if not isinstance(envelope, list) or not envelope:
                raise ValueError("Invalid envelope")
            kind, data = envelope[0], envelope[1] if len(envelope) > 1 else None
            if kind == "sos-navigate":
                await service.send_meta(browser_navigation(data))
            elif kind == "stdin" and isinstance(data, str):
                await service.send_bytes(data.encode("utf-8"))
            elif kind == "resize":
                await service.set_terminal_size(max(1, min(1000, int(data["width"]))),
                                                max(1, min(1000, int(data["height"]))))
            elif kind == "ping":
                await websocket.send_json(["pong", data])
            elif kind == "blur":
                await service.blur()
            elif kind == "focus":
                await service.focus()

    async def on_shutdown(self, app):
        # textual-serve stops the child in its handler's finally block. Its default
        # on_shutdown is empty, so close active handlers instead of waiting for clients.
        tasks = tuple(self.connections)
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)

    @aiohttp_jinja2.template("app_index.html")
    async def handle_index(self, request):
        return {"application": {"name": self.title}, "font_size": 14,
                "app_websocket_url": f"ws://{HOST}:{self.port}/ws",
                "config": {"static": {"url": "/static/"}}}


def main(argv=None):
    parser = argparse.ArgumentParser(description="Serve the SOS visual preview on 127.0.0.1 only.")
    parser.add_argument("--port", type=port_number, default=8000, help="Local port (default: 8000)")
    args = parser.parse_args(argv)
    PreviewServer(args.port).serve()
