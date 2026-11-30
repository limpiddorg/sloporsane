"""Browser view metadata and deep links remain local, bounded and read-only."""

import json
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch

from aiohttp import web
from textual.widgets import Tabs
from sos_tui.implementation_workspace import ImplementationWorkspace
from sos_tui.message_input import MessageInput
from sos_web.app import PreviewApp
from sos_web.browser import BrowserNavigate, BrowserView, PreviewWebDriver, parse_view
from sos_web.client import PreviewClient
from sos_web.server import PreviewServer, PreviewService, browser_navigation


class BrowserProtocolTest(unittest.TestCase):
    def test_fragment_is_a_small_view_description_not_a_command(self):
        self.assertEqual(parse_view(""), {})
        self.assertEqual(parse_view("#session=building&tab=implement&step=1&diff=2")["diff"], 2)
        for fragment in ("#command=echo", "#session=a&session=b", "#tab=unknown", "#version=0",
                         "#step=-1", "#diff=999999", "#panel=run", "#review=true", "x" * 2049):
            with self.subTest(fragment=fragment[:50]), self.assertRaises(ValueError):
                parse_view(fragment)

    def test_bridge_accepts_only_bounded_navigation(self):
        self.assertEqual(browser_navigation({"fragment": "#session=overview", "number": 1}),
                         {"type": "sos-navigate", "fragment": "#session=overview", "number": 1})
        for data in (None, [], {}, {"fragment": [], "number": 1}, {"fragment": "", "number": True},
                     {"fragment": "x" * 2049, "number": 1}, {"fragment": "", "number": -1},
                     {"fragment": "", "number": 1, "file": "private data"}):
            with self.subTest(data=str(data)[:50]), self.assertRaises(ValueError):
                browser_navigation(data)

    def test_driver_posts_navigation_as_a_textual_message(self):
        driver = object.__new__(PreviewWebDriver)
        driver._app = Mock()
        driver.on_meta("sos-navigate", {"fragment": "#session=overview", "number": 2})
        event = driver._app.post_message.call_args.args[0]
        self.assertIsInstance(event, BrowserNavigate)
        self.assertEqual((event.fragment, event.number), ("#session=overview", 2))

    def test_pending_switch_republishes_even_when_it_returns_to_the_same_view(self):
        app = Mock(selecting_session=False, _driver=Mock(spec=PreviewWebDriver))
        browser = BrowserView(app)
        with patch.object(browser, "snapshot", return_value={"fragment": "#session=overview"}):
            browser.publish()
            browser.publish()
            self.assertEqual(app._driver.write_meta.call_count, 1)
            browser.pause()
            browser.publish()
        self.assertEqual([call.args[0]["type"] for call in app._driver.write_meta.call_args_list],
                         ["sos-view", "sos-pending", "sos-view"])


class BrowserServiceTest(unittest.IsolatedAsyncioTestCase):
    async def test_foreign_origins_and_invalid_dimensions_cannot_start_a_child(self):
        server = PreviewServer(8765)
        with patch("sos_web.server.PreviewService") as service:
            for origin in (None, "null", "https://example.com", "http://127.0.0.1:9999"):
                request = SimpleNamespace(headers={"Origin": origin}, query={})
                with self.assertRaises(web.HTTPForbidden):
                    await server.handle_websocket(request)
            request = SimpleNamespace(headers={"Origin": server.public_url}, query={"width": "bad"})
            with self.assertRaises(web.HTTPBadRequest):
                await server.handle_websocket(request)
            service.assert_not_called()
        self.assertFalse(server.connections)

    async def test_only_our_metadata_is_forwarded_without_terminal_changes(self):
        write = AsyncMock()
        service = PreviewService("unused", write_bytes=AsyncMock(), write_str=write,
                                 close=AsyncMock(), download_manager=None)
        for kind in ("sos-view", "sos-pending"):
            data = {"type": kind, "number": 4}
            await service.on_meta(json.dumps(data).encode())
            self.assertEqual(json.loads(write.call_args.args[0]), [kind, data])
        await service.on_data(b"terminal frame")
        service.remote_write_bytes.assert_awaited_once_with(b"terminal frame")


class BrowserNavigationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.send = self.enterContext(patch.object(PreviewClient, "send", side_effect=AssertionError("No live requests")))
        self.app = PreviewApp()
        self.pilot = await self.enterAsyncContext(self.app.run_test(size=(180, 50)))
        await self.pilot.pause()
        self.workspace = self.app.query_one(ImplementationWorkspace)

    async def asyncTearDown(self):
        self.send.assert_not_called()

    async def test_round_trip_diff_archive_plan_and_conclusion(self):
        browser = self.app.browser
        await browser.navigate("#session=sane-corrections&tab=implement&version=2&step=1&substep=1&diff=2", 1)
        await self.pilot.pause()
        self.assertEqual(self.workspace.selection, (0, 0))
        self.assertEqual(self.workspace.diff_index, 2)
        fragment = browser.snapshot()["fragment"]
        await browser.navigate("#session=overview", 2)
        await browser.navigate(fragment, 3)
        self.assertEqual(browser.snapshot()["fragment"], fragment)
        await browser.navigate(fragment.replace("version=2", "version=1"), 4)
        self.assertTrue(self.workspace.archive)
        self.assertIsNone(self.workspace.requested_version)
        self.assertNotIn("max(0, limit)", self.workspace.state["steps"][0]["substeps"][0]["diffs"][0]["after"])
        await browser.navigate("#session=building&tab=implement&panel=plan", 5)
        self.assertTrue(self.workspace.plan_visible)
        await browser.navigate("#session=sane-completed&tab=implement&panel=conclusion", 6)
        self.assertTrue(self.workspace.conclusion_visible)
        self.assertIsNone(browser.snapshot()["draft"])

    async def test_draft_keys_isolate_review_and_discussion_without_exporting_text(self):
        await self.app.browser.navigate("#session=sane-review&tab=implement&step=1&substep=1&review=1", 1)
        snapshot = self.app.browser.snapshot()
        self.assertEqual(snapshot["draft"], "sane-review/review")
        review = self.workspace.query_one("#implementation-review-input", MessageInput)
        review.text = "A private draft"
        await self.app.browser.navigate("#session=sane-review&tab=discussion", 2)
        self.assertEqual(self.app.browser.snapshot()["draft"], "sane-review/discussion")
        await self.app.browser.navigate(snapshot["fragment"], 3)
        self.assertEqual(review.text, "A private draft")
        self.assertNotIn("A private draft", str(self.app.browser.snapshot()))
        self.assertEqual(self.app.sessions["sane-review"].status, "Needs attention")

    async def test_invalid_links_do_not_change_session_or_execute(self):
        before = self.app.browser.snapshot()["fragment"]
        for fragment in ("#session=missing", "#session=overview&tab=implement",
                         "#session=building&tab=implement&version=99", "#session=building&tab=implement&step=99",
                         "#session=building&tab=implement&step=2&substep=1", "#session=building&tab=implement&panel=conclusion",
                         "#session=building&tab=implement&diff=99", "#command=run"):
            await self.app.browser.navigate(fragment, 1)
            self.assertEqual(self.app.browser.snapshot()["fragment"], before)
        self.assertFalse(self.app.connected)

    async def test_fresh_link_recreates_only_an_empty_preview(self):
        await self.app.browser.navigate("#session=preview-new-7&tab=discussion", 1)
        self.assertEqual(self.app.preview_session.title, "New session 7")
        self.assertEqual(self.app.preview_session.messages, [])
        self.assertEqual(self.app.query_one("#message", MessageInput).text, "")
        self.assertEqual(self.app.query_one(Tabs).active, "discussion")
        await self.app.new_preview_session()
        self.assertEqual(self.app.preview_session.id, "preview-new-8")

    async def test_stale_tab_message_cannot_override_a_restored_link(self):
        await self.app.browser.navigate("#session=building&tab=implement&step=1&substep=1&diff=2", 1)
        tabs = self.app.query_one(Tabs)
        self.app.post_message(Tabs.TabActivated(tabs, tabs.query_one("#discussion")))
        await self.pilot.pause()
        self.assertEqual(self.app.preview_tab, "implement")
        self.assertTrue(self.workspace.display)
        self.assertEqual(self.workspace.diff_index, 2)
