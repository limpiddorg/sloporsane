"""Launcher checks independent of a browser installation."""

import argparse
import inspect
import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from textual.drivers.web_driver import WebDriver
from textual_serve.app_service import AppService
from sos_tui.app import SosApp
from sos_web.app import PreviewApp
from sos_web import preview
from sos_web.server import HOST, PreviewServer, main, port_number


class LauncherTest(unittest.TestCase):
    def test_loopback_and_same_python_preview_command(self):
        server = PreviewServer(8765)
        self.assertEqual(server.host, "127.0.0.1")
        self.assertEqual(server.public_url, "http://127.0.0.1:8765")
        self.assertEqual(shlex.split(server.command), ["exec", sys.executable, "-m", "sos_web.preview"])
        self.assertTrue((server.statics_path / "js/textual.js").is_file())
        self.assertTrue((server.templates_path / "app_index.html").is_file())

    def test_port_validation_and_no_transport_options(self):
        for value in ("0", "-1", "65536", "abc", "8000.5"):
            with self.assertRaises(argparse.ArgumentTypeError):
                port_number(value)
        self.assertEqual(port_number("65535"), 65535)
        with patch("sos_web.server.PreviewServer") as server:
            main(["--port", "8765"])
            server.assert_called_once_with(8765)
            server.return_value.serve.assert_called_once_with()
        for args in (["--host", "0.0.0.0"], ["--socket", "/tmp/sosd.sock"], ["--port", "0"]):
            with patch("sys.stderr"), self.assertRaises(SystemExit):
                main(args)

    def test_child_preserves_web_driver_and_launches_only_preview(self):
        service = AppService("unused", write_bytes=None, write_str=None, close=None, download_manager=None)
        self.assertEqual(service._build_environment()["TEXTUAL_DRIVER"], "textual.drivers.web_driver:WebDriver")
        with patch.object(preview, "PreviewApp") as app:
            preview.main()
            app.return_value.run.assert_called_once_with()

    def test_safe_links_use_browser_driver_only(self):
        app = PreviewApp()
        app._driver = SimpleNamespace(is_web=True)
        with patch.object(SosApp, "open_url") as opened, patch.object(app, "allow_backend_action") as blocked:
            app.open_url("https://example.com/docs", new_tab=False)
            opened.assert_called_once_with("https://example.com/docs", new_tab=True)
            for url in ("file:///etc/passwd", "javascript:alert(1)", "data:text/html,hi", "https://user:pass@example.com", "https://["):
                app.open_url(url)
            self.assertEqual(blocked.call_count, 5)
            self.assertEqual(opened.call_count, 1)

    def test_fresh_python_loads_editable_shared_source(self):
        code = """import inspect, json
from sos_web.app import PreviewApp
from sos_tui.app import SosApp
print(json.dumps({'source': inspect.getfile(SosApp), 'shared': issubclass(PreviewApp, SosApp),
                  'driver': PreviewApp().get_driver_class().__name__}))"""
        result = subprocess.run([sys.executable, "-c", code], check=True, capture_output=True, text=True,
                                timeout=15, env=dict(os.environ, TEXTUAL_DRIVER="textual.drivers.web_driver:WebDriver"))
        loaded = json.loads(result.stdout)
        source = Path(__file__).resolve().parents[2] / "tui/src/sos_tui/app.py"
        self.assertEqual(Path(loaded["source"]).resolve(), source)
        self.assertTrue(loaded["shared"])
        self.assertEqual(loaded["driver"], "PreviewWebDriver")


class BrowserLayoutTest(unittest.IsolatedAsyncioTestCase):
    async def test_feedback_and_busy_button_follow_local_view(self):
        from sos_tui.copied_notice import CopiedNotice
        from sos_tui.input_error_notice import InputErrorNotice
        from sos_tui.mode_button import ModeButton
        from sos_web.client import PREVIEW_ONLY

        app = PreviewApp()
        async with app.run_test(size=(180, 50)) as pilot:
            await pilot.pause()
            await app.show_input_error(PREVIEW_ONLY, warning=True)
            await app.show_copied_notice(app.screen)
            self.assertFalse(app.query_one(InputErrorNotice).display)
            self.assertTrue(app.query_one(CopiedNotice).display)
            await app.select_session("building")
            await app.implementation.select_tab("implement")
            await pilot.pause()
            self.assertFalse(app.query_one(CopiedNotice).display)
            self.assertFalse(app.query_one("#agent-info").display)
            await app.show_input_error(PREVIEW_ONLY, warning=True)
            await pilot.pause()
            self.assertGreater(app.query_one(InputErrorNotice).region.y, 3)
            await app.new_preview_session()
            await pilot.pause()
            self.assertTrue(app.query_one("#agent-info").display)
            self.assertTrue(all(not button.busy for button in app.query(ModeButton)))

    async def test_sidebar_renders_status_lines_not_just_titles(self):
        async with PreviewApp().run_test(size=(180, 50)) as pilot:
            await pilot.pause()
            listing = pilot.app.query_one("#preview-sessions")
            rendered = "\n".join(listing.render_line(y).text for y in range(listing.size.height))
            self.assertEqual(rendered.count("Running"), 3)
            self.assertIn("Idle", rendered)
            self.assertIn("Needs attention", rendered)

    async def test_sidebar_header_spans_width_and_titles_stay_on_one_line(self):
        from textual.color import Color
        from sos_tui.config import BACKGROUND_COLOR, TITLE_MD
        from sos_web.sessions import SessionSidebar

        async with PreviewApp().run_test(size=(180, 50)) as pilot:
            for size in ((180, 50), (70, 30), (180, 50)):
                await pilot.resize_terminal(*size)
                await pilot.pause()
                app = pilot.app
                sidebar = app.query_one(SessionSidebar)
                heading = app.query_one("#sessions-heading")
                self.assertEqual(heading.region.width, sidebar.region.width)
                self.assertEqual(heading.region.x, sidebar.region.x)
                self.assertEqual(heading.region.y, app.query_one("#top-bar").region.y)
                self.assertEqual(heading.region.height, 1)
                self.assertEqual(heading.styles.background, Color.parse(TITLE_MD))
                self.assertEqual(heading.styles.color, Color.parse(BACKGROUND_COLOR))
                listing = app.query_one("#preview-sessions")
                lines = [listing.render_line(y).text.strip() for y in range(4)]
                self.assertTrue(lines[0].startswith("▸ Plan"))
                self.assertTrue(lines[0].endswith("…"))
                self.assertEqual(lines[1], "Idle")
                self.assertTrue(lines[2].startswith("Improve search"))
                self.assertEqual(lines[3], "Running")


if __name__ == "__main__":
    unittest.main()
