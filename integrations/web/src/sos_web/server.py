"""Loopback-only hosting for the fixture preview, not the live terminal app."""

import argparse
import asyncio
from pathlib import Path
import shlex
import sys

import aiohttp_jinja2
from textual_serve.server import Server
from sos_tui.config import BACKGROUND_COLOR, TEXT_COLOR, INPUT_BACKGROUND_COLOR, DEPTH_MD


HOST = "127.0.0.1"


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
        return app

    async def handle_websocket(self, request):
        task = asyncio.current_task()
        self.connections.add(task)
        try:
            return await super().handle_websocket(request)
        finally:
            self.connections.discard(task)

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
