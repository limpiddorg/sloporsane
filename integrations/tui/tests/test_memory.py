"""Memory mode and shared management are separate, daemon-confirmed operations."""

import unittest
from unittest.mock import AsyncMock, patch

from textual.widgets import Static

from sos_tui.app import SosApp
from sos_tui.config import BOLD_MD, DEPTH_MD, SANE_COLOR, SLOP_COLOR, TITLE_MD
from sos_tui.history_detail import HistoryToolView
from sos_tui.history_viewport import HistoryActivity, HistoryViewport
from sos_tui.implementation_step_view import SubstepActivity
from sos_tui.memory_screen import MemoryScreen
from sos_tui.message_input import MessageInput
from sos_tui.tool_view import ToolView


ITEM = {"id": "m1", "scope": "global", "title": "Review summaries", "description": "Lead with the result.",
        "date": "2026-06-12T10:11:12.000Z", "sourceSession": "session-1"}
FULL = {**ITEM, "content": "[literal] text\nAnother line"}


class MemoryActivityTest(unittest.TestCase):
    def test_legacy_summary_only_adds_memory_for_known_rows(self):
        for name, expected in (("memory_read", True), ("crewmate_memory", True), ("dive_memory", True),
                               ("navigator_memory", True), ("voyage_memory", True), ("memory_list", False),
                               ("mcp_memory_save", False), ("crewmate_note", False), ("navigator_note", False)):
            drawer = HistoryActivity({"id": "group", "kinds": ["tools"],
                                      "activities": [{"kind": "tool", "toolName": name}]})
            self.assertEqual(drawer.toggle.has_memory, expected)
            self.assertEqual(drawer.toggle.has_tools, not expected)
            self.assertFalse(drawer.built)

    def test_substep_counts_calls_without_building_collapsed_rows(self):
        drawer = SubstepActivity([{"content": [
            {"type": "tool_call", "toolName": "memory_read"},
            {"type": "tool_call", "toolName": "memory_save"},
        ]}])
        self.assertTrue(drawer.toggle.has_memory)
        self.assertFalse(drawer.toggle.has_tools)
        self.assertEqual(drawer.toggle.step_count, 2)
        self.assertFalse(drawer.pending)


class MemoryTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.app = SosApp()
        self.enterContext(patch.object(self.app, "listen"))
        self.pilot = await self.enterAsyncContext(self.app.run_test(size=(100, 30)))
        self.app.connected = True
        self.app.update_agent_info({"memoryMode": "off"})
        self.send = self.app.client.send = AsyncMock()
        self.entry = self.app.query_one(MessageInput)
        self.entry.focus()
        await self.pilot.pause()

    def request(self, kind, **fields):
        payload = self.send.call_args.args[0]
        self.assertEqual(payload, {"type": "memory." + kind, "requestId": payload["requestId"], **fields})
        return payload["requestId"]

    async def reply(self, kind, **fields):
        request = self.send.call_args.args[0]
        self.app.handle_event({"type": kind, "requestId": request["requestId"], **fields})
        await self.pilot.pause()

    async def open(self):
        self.entry.text = "/memory"
        await self.pilot.press("enter")
        self.screen = self.app.screen
        self.assertIsInstance(self.screen, MemoryScreen)
        self.assertEqual(self.entry.text, "")
        self.request("list", scope="global")
        self.assertIn("Loading", self.screen.status.content)

    async def detail(self):
        await self.open()
        await self.reply("memory.listed", scope="global", memories=[ITEM])
        await self.pilot.press("enter")
        self.request("read", id="m1")
        await self.reply("memory.detail", memory=FULL)
        self.assertEqual(self.screen.query_one("#memory-text", Static).content, FULL["content"])
        self.assertIn("session-1", self.screen.query_one("#memory-meta", Static).content)

    async def test_old_daemon_never_receives_unknown_requests(self):
        self.app.runtime_info.pop("memoryMode")
        await self.pilot.press("ctrl+r")
        self.entry.text = "/memory"
        await self.pilot.press("enter")
        self.send.assert_not_awaited()

    async def test_memory_activity_square_and_tool_colors(self):
        names = ("memory_read", "memory_save", "memory_update", "memory_delete", "crewmate_memory", "dive_memory")
        self.app.display_message({"id": "calls", "role": "assistant", "content": [
            {"type": "tool_call", "toolName": name, "callId": name, "arguments": {}} for name in names]})
        self.app.display_message({"id": "results", "role": "tool", "content": [
            {"type": "tool_result", "callId": name, "isError": name == "memory_update", "output": ""}
            for name in names]})
        await self.pilot.pause()
        toggle = self.app.current_activity.toggle
        self.assertEqual(toggle.render().plain, "▸ Activity ▪ 6 steps")
        self.assertEqual([span.style for span in toggle.render().spans], [DEPTH_MD])
        toggle.action_toggle()
        await self.pilot.pause()
        views = list(self.app.query(ToolView))
        self.assertEqual(tuple(view.tool for view in views), names)
        for view in views:
            line = view.query_one("CollapsibleTitle").render_line(0)
            failed = view.tool == "memory_update"
            for label, color in [("▸", DEPTH_MD), (view.tool, DEPTH_MD),
                                 ("Failed", SLOP_COLOR) if failed else ("Completed", SANE_COLOR)]:
                segment = next(segment for segment in line if label in segment.text)
                self.assertEqual(segment.style.color.get_truecolor().hex.lower(), color.lower())
        self.app.display_message({"id": "more", "role": "assistant", "content": [
            {"type": "tool_call", "toolName": "bash", "callId": "b", "arguments": {}},
            {"type": "tool_call", "toolName": "read", "callId": "r", "arguments": {"filePath": "a"}}]})
        await self.pilot.pause()
        self.assertEqual([span.style for span in toggle.render().spans], [BOLD_MD, TITLE_MD, DEPTH_MD])

    async def test_memory_activity_uses_summary_then_lazy_rows(self):
        records = [{"id": name, "role": "activity", "kinds": [name], "count": 1}
                   for name in ("memory", "tools")]
        await self.app.query_one(HistoryViewport).replace({"session": {"id": "s"}, "page": {}, "messages": records})
        await self.pilot.pause()
        memory, ordinary = self.app.query(HistoryActivity)
        self.assertEqual([span.style for span in memory.toggle.render().spans], [DEPTH_MD])
        self.assertEqual([span.style for span in ordinary.toggle.render().spans], [BOLD_MD])
        self.assertFalse(memory.built)
        await memory.populate({"activities": [{"kind": "tool", "toolName": "memory_read", "activityIndex": 0}]})
        await self.pilot.pause()
        view = memory.query_one(HistoryToolView)
        self.assertFalse(view.details_loaded)
        self.assertEqual(view.query_one("CollapsibleTitle").styles.color.hex, DEPTH_MD.upper())
        self.assertEqual([span.style for span in memory.toggle.render().spans], [DEPTH_MD])
        await ordinary.populate({"activities": [{"kind": "tool", "toolName": "memory_update", "activityIndex": 0}]})
        self.assertTrue(ordinary.toggle.has_memory)
        self.assertFalse(ordinary.toggle.has_tools)

    async def test_shortcut_waits_for_confirmation_and_tracks_other_peers(self):
        label = self.app.query_one("#memory-info", Static)
        self.assertTrue(self.app.query_one("#memory-shortcut").display)
        self.entry.text = "draft"
        for mode, before, after in (("read_only", "Off", "Read only"), ("read_write", "Read only", "Read & Write"),
                                    ("off", "Read & Write", "Off")):
            count = self.send.await_count
            await self.pilot.press("ctrl+r", "ctrl+r")
            self.request("set", memoryMode=mode)
            self.assertEqual(self.send.await_count, count + 1)
            self.assertEqual(label.content, "Memory: " + before)
            await self.reply("memory.updated", info={"memoryMode": mode})
            self.assertEqual(label.content, "Memory: " + after)
            self.app.session_id = "s"
        self.app.handle_event({"type": "session.updated", "info": {"memoryMode": "read_write"}})
        await self.pilot.resize_terminal(40, 18)
        self.assertEqual(label.content, "Memory: Read & Write")
        self.assertTrue(label.display)
        self.assertLess(label.region.right, self.app.query_one("#mode-button").region.x)
        await self.pilot.press("ctrl+r")
        self.request("set", memoryMode="off")
        await self.reply("request.failed", error="Cannot change memory")
        self.assertEqual(label.content, "Memory: Read & Write")
        self.app.update_agent_info({"last_turn_used_context": 1400, "total_context": 10000})
        await self.pilot.resize_terminal(32, 16)
        self.assertEqual(label.content, "Mem: R/W")
        self.assertTrue(self.app.query_one("#context-percent").display)
        self.assertLess(label.region.right, self.app.query_one("#context-percent").region.x)
        self.app.handle_event({"type": "session.attached", "info": {}})
        self.assertEqual(self.app.runtime_info["memoryMode"], "off")
        self.assertEqual(self.entry.text, "draft")

    async def test_scope_empty_retry_and_stale_replies_while_off(self):
        await self.open()
        previous = self.request("list", scope="global")
        await self.pilot.press("ctrl+r", "right")
        self.request("list", scope="repository")
        self.assertEqual(self.send.await_count, 2)
        self.app.handle_event({"type": "memory.listed", "requestId": previous, "scope": "global", "memories": [ITEM]})
        self.assertEqual(self.screen.listing.option_count, 0)
        await self.reply("request.failed", error="No repository")
        self.assertIn("No repository", self.screen.status.content)
        await self.pilot.press("enter")
        self.request("list", scope="repository")
        await self.reply("memory.listed", scope="repository", memories=[])
        self.assertIn("No memories", self.screen.status.content)
        await self.pilot.press("left")
        self.request("list", scope="global")
        await self.reply("memory.listed", scope="global", memories=[ITEM, dict(ITEM, id="m2")])
        await self.pilot.press("down", "enter")
        self.request("read", id="m2")
        await self.reply("request.failed", error="Unavailable")
        await self.pilot.press("enter")
        self.request("read", id="m2")
        await self.pilot.press("escape", "escape")
        self.assertTrue(self.entry.has_focus)

    async def test_edit_cancel_save_and_retry_narrow(self):
        self.app.session_id = "s"
        await self.pilot.resize_terminal(32, 16)
        await self.detail()
        await self.pilot.press("enter")
        self.assertTrue(self.screen.title_input.has_focus)
        self.assertGreater(self.screen.summary.scrollable_content_region.height, 0)
        self.screen.title_input.value = "discard"
        await self.pilot.press("escape", "enter")
        self.assertEqual(self.screen.title_input.value, ITEM["title"])
        self.screen.title_input.value = "Title"
        await self.pilot.press("tab")
        self.assertTrue(self.screen.summary.has_focus)
        self.screen.summary.value = "Summary"
        await self.pilot.press("tab")
        self.assertTrue(self.screen.body.has_focus)
        self.assertGreater(self.screen.body.content_size.width, 0)
        self.screen.body.load_text("AB")
        await self.pilot.press("right", "shift+enter", "x", "enter")
        fields = {"title": "Title", "description": "Summary", "content": "A\nxB"}
        self.request("update", id="m1", **fields)
        await self.pilot.press("escape", "enter")
        self.assertEqual(self.screen.page, "edit")
        self.assertEqual(self.send.await_count, 3)
        await self.reply("request.failed", error="Invalid summary")
        self.assertEqual(self.screen.body.text, fields["content"])
        await self.pilot.press("enter")
        self.request("update", id="m1", **fields)
        await self.reply("memory.saved", memory={**FULL, **fields, "title": "Confirmed"})
        self.assertIn("Confirmed", self.screen.query_one("#memory-name", Static).content)
        await self.pilot.press("escape")
        self.request("list", scope="global")

    async def test_delete_requires_confirmation_and_refreshes_only_on_success(self):
        await self.detail()
        await self.pilot.press("right", "enter")
        self.assertEqual(self.screen.page, "delete")
        self.assertIn("cannot be undone", self.screen.query_one("#memory-text", Static).content)
        await self.pilot.press("escape")
        self.assertEqual(self.send.await_count, 2)
        await self.pilot.press("right", "enter", "enter", "enter")
        self.request("delete", id="m1")
        self.assertEqual(self.send.await_count, 3)
        await self.reply("request.failed", error="Busy")
        self.assertEqual(self.screen.page, "delete")
        await self.pilot.press("enter")
        self.request("delete", id="m1")
        await self.reply("memory.deleted", id="m1")
        self.request("list", scope="global")
        await self.reply("memory.listed", scope="global", memories=[])
        self.assertEqual(self.screen.page, "list")
        self.assertEqual(self.screen.listing.option_count, 0)
