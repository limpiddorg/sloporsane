"""Process waiting has its own status line below the Activity contents."""

import unittest
from time import monotonic
from unittest.mock import patch

from rich.color import Color
from sos_tui.app import SosApp
from sos_tui.history_viewport import HistoryViewport
from sos_tui.implementation_step_view import SubstepActivity
from sos_tui.tool_view import ToolView, format_arguments
from sos_tui.turn_activity import TurnActivity


class ProcessWaitTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.app = SosApp()
        self.enterContext(patch.object(self.app, "listen"))
        self.pilot = await self.enterAsyncContext(self.app.run_test(size=(140, 30)))
        self.activity = TurnActivity()
        await self.app.query_one(HistoryViewport).mount(self.activity)
        self.toggle = self.activity.toggle
        self.toggle.start_generation({}, monotonic())

    async def add_tool(self, tool="wait", call_id="w", status="Monitoring deployment progress"):
        view = ToolView(call_id, tool, {"command": "monitor", "mainCommand": "gh", "status": status})
        self.activity.add_activity(view, "tools")
        await self.pilot.pause()
        return view

    async def test_wait_keeps_spinner_and_shows_status_below_activity(self):
        view = await self.add_tool()
        self.assertIn(f" {self.toggle.spinner} ", self.toggle.render().plain)
        self.assertNotIn("Monitoring", self.toggle.render().plain)
        self.assertTrue(self.toggle.wait_status.display)
        self.assertIn("Monitoring deployment progress", self.toggle.wait_status.render().plain)
        self.assertEqual(self.toggle.wait_status.region.x, self.toggle.region.x + 2)
        self.assertEqual(self.toggle.wait_status.region.y, self.toggle.region.bottom)
        self.assertTrue(self.toggle.wait_timer._active.is_set())
        self.assertIn("gh", view.title_text().plain)
        self.activity.on_activity_toggle_toggled(self.toggle.Toggled())
        await self.pilot.pause()
        self.assertGreater(self.toggle.wait_status.region.y, self.toggle.region.bottom)
        self.assertEqual(self.toggle.wait_status.region.y, self.activity.body.region.bottom)
        self.assertEqual(self.toggle.wait_status.region.x, self.toggle.region.x + 2)
        view.set_result({"output": "done", "isError": False, "metadata": {"exit": 0}})
        await self.pilot.pause()
        self.assertFalse(self.toggle.wait_status.display)
        self.assertIn(f" {self.toggle.spinner} ", self.toggle.render().plain)
        self.assertFalse(self.toggle.wait_timer._active.is_set())
        self.assertIn("Exit code 0", view.title_text().plain)

    async def test_dots_cycle_in_fixed_width_and_shimmer_is_white_text_only(self):
        # A fractional real start can round a simulated half-second boundary down.
        start = 10.0
        phrase = "Waiting for CI completion"
        labels = []
        with patch("sos_tui.turn_activity.monotonic", return_value=start) as clock:
            await self.add_tool(status=phrase)
            self.toggle.wait_timer.pause()
            for elapsed, dots in ((0, ".  "), (.5, ".. "), (1, "..."), (1.5, ".  ")):
                clock.return_value = start + elapsed
                label = self.toggle.waiting_label()
                self.assertEqual(label.plain, phrase + dots)
                labels.append(label)
        self.assertEqual(len({label.cell_len for label in labels}), 1)
        self.assertNotEqual(labels[0].spans, labels[2].spans)
        highlights = [span for span in labels[2].spans if span.start < len(phrase)]
        self.assertTrue(highlights)
        self.assertTrue(all(span.end <= len(phrase) for span in highlights))
        self.assertTrue(any(min(Color.parse(str(span.style)).get_truecolor()) > 220 for span in highlights))
        for label in labels:
            for span in label.spans:
                self.assertNotIn(" on ", str(span.style))

    async def test_bash_keeps_normal_spinner_without_status(self):
        view = await self.add_tool("bash")
        self.assertFalse(self.toggle.waiting_processes)
        self.assertFalse(self.toggle.wait_status.display)
        self.assertIsNone(self.toggle.wait_timer)
        self.app.pending_tools[view.call_id] = view
        self.app.handle_event({"type": "execution.command_slow", "callId": view.call_id})
        await self.pilot.pause()
        self.assertIn("Running gh.", self.toggle.wait_status.render().plain)
        view.set_result({"output": "done", "isError": False, "metadata": {"exit": 0}})
        self.app.handle_event({"type": "execution.command_slow", "callId": view.call_id})
        await self.pilot.pause()
        self.assertFalse(self.toggle.wait_status.display)

    async def test_background_wait_finishes_once_in_current_activity_after_steering(self):
        self.app.busy = True
        arguments = {"command": "gh run watch 123", "mainCommand": "gh", "status": "Monitoring deployment progress"}
        self.app.display_live_messages([
            {"id": "u", "role": "user", "content": [{"type": "text", "text": "Run"}]},
            {"id": "a", "role": "assistant", "content": [{"type": "tool_call", "toolName": "wait", "callId": "c",
                "arguments": arguments}]}])
        await self.pilot.pause()
        first = self.app.running_activity.toggle
        self.app.handle_event({"type": "harness.message_arrived", "messages": [
            {"role": "tool", "content": [{"type": "tool_result", "callId": "c", "isError": False,
                "output": "still running", "metadata": {"background_job": "job-123"}}]},
            {"id": "steer_1", "role": "user", "content": [{"type": "text", "text": "Look elsewhere"}]}]})
        await self.pilot.pause()
        toggle = self.app.running_activity.toggle
        self.assertFalse(first.wait_status.display)
        self.assertTrue(toggle.wait_status.display)
        self.assertTrue(toggle.wait_timer._active.is_set())
        self.assertIn("Monitoring deployment progress.", toggle.wait_status.render().plain)
        drawer = self.app.running_activity
        self.app.display_message({"id": "b", "role": "assistant", "content": [{"type": "reasoning", "text": "Checking"}]})
        completion = {"id": "background_job-123", "role": "system", "background_result": {
            "callId": "c", "toolName": "wait", "arguments": arguments, "isError": False,
            "metadata": {"background_result": True, "exit": 0, "timedOut": False}},
            "content": [{"type": "text", "text": "[bold]done[/bold]\n\n<shell_metadata>\nExit code: 0\n</shell_metadata>"}]}
        self.app.handle_event({"type": "harness.message_arrived", "messages": [completion, completion]})
        await self.pilot.pause()
        self.assertFalse(toggle.wait_status.display)
        self.assertFalse(toggle.wait_timer._active.is_set())
        self.assertFalse(self.app.background_jobs)
        self.assertFalse(self.app.pending_tools)
        self.assertFalse(self.app.query(".background-completion"))
        self.assertIs(drawer, self.app.running_activity)
        self.assertEqual((first.step_count, toggle.step_count, toggle.model_call_count), (1, 1, 1))
        original, final = self.app.query(ToolView)
        self.assertEqual(original.title_text().plain, "wait · Moved to background • gh")
        self.assertIs(drawer.body.children[-1], final)
        self.assertTrue(final.collapsed)
        self.assertEqual(final.title_text().plain, "wait · Finished in background • gh · Exit code 0")
        toggle.action_toggle()
        final.collapsed = False
        await self.pilot.pause()
        self.assertEqual(str(final.arguments_view.content), "command: gh run watch 123\ntimeout: 3600000 ms")
        self.assertEqual([str(widget.content) for widget in final.results.children], ["Exit code: 0", "[bold]done[/bold]"])

    async def test_legacy_completion_stops_only_its_job_and_never_renders_system_text(self):
        self.app.busy = True
        self.app.background_jobs.update(background_old="Running sleep", background_other="Running npm")
        drawer = self.app.ensure_activity()
        self.app.display_message({"id": "background_old", "role": "system", "content": [{"type": "text", "text": "UNTRUSTED OUTPUT"}]})
        await self.pilot.pause()
        self.assertEqual(drawer.toggle.waiting_processes, {"background_other"})
        self.assertFalse(self.app.query(ToolView))
        self.assertFalse(self.app.query(".background-completion"))

    async def test_completion_without_original_view_and_overlapping_snapshot(self):
        result = {"toolName": "bash", "callId": "c", "arguments": {"mainCommand": "cmake", "command": "cmake --build ."},
                  "metadata": {"background_result": True, "exit": None, "timedOut": True}, "isError": False}
        message = {"id": "background_build", "role": "system", "background_result": result,
                   "content": [{"type": "text", "text": "partial"}]}
        self.app.display_message(message)
        await self.pilot.pause()
        drawer = self.app.current_activity
        self.assertEqual(drawer.group_id, "background_build/activity/0")
        title = "bash · Timed out in background • cmake"
        self.assertEqual(drawer.query_one(ToolView).title_text().plain, title)
        saved = {"id": drawer.group_id, "role": "activity", "kinds": ["tools"], "count": 1,
                 "backgroundResults": [message["id"]], "activities": [{
                     "kind": "tool", "activityIndex": 0, "callId": "c", "toolName": "bash", "arguments": {"mainCommand": "cmake"},
                     "result": {"isError": False, "metadata": result["metadata"]}}]}
        await self.app.render_restored_session({"session": {"id": "saved", "title": "Saved", "workspace": self.app.workspace},
                                                "page": {}, "messages": [saved], "live": {"executing": True}})
        self.app.display_live_messages([message])
        await self.pilot.pause()
        self.assertEqual(len(self.app.query(ToolView)), 1)
        self.assertEqual(self.app.query_one(ToolView).title_text().plain, title)
        self.assertFalse(self.app.pending_tools)
        self.assertEqual(self.app.running_activity.toggle.step_count, 0)
        self.assertFalse(self.app.running_activity.toggle.waiting_processes)

    async def test_bash_does_not_count_permission_wait_or_replay(self):
        view = await self.add_tool("bash", "c")
        self.app.pending_tools["c"] = view
        self.app.handle_event({"type": "permission.requested", "permissionId": "p", "callId": "c",
                               "permission": "bash", "tool": "bash", "patterns": ["gh"]})
        await self.pilot.pause()
        self.assertFalse(self.toggle.wait_status.display)
        self.app.handle_event({"type": "permission.resolved", "permissionId": "p", "callId": "c", "decision": "yes"})
        self.assertFalse(self.toggle.wait_status.display)
        view.set_result({"output": "done", "isError": False, "metadata": {"exit": 0}})
        historical = ToolView("h", "bash", {"mainCommand": "gh"})
        historical.set_result({"output": "job", "isError": False, "metadata": {"background_job": "old"}})
        self.activity.add_activity(historical, "tools")
        await self.pilot.pause()
        self.assertFalse(self.toggle.wait_status.display)

    async def test_finish_stops_animation_even_without_tool_result(self):
        await self.add_tool()
        self.toggle.finish_generation()
        self.assertFalse(self.toggle.waiting_processes)
        self.assertFalse(self.toggle.wait_timer._active.is_set())
        self.assertFalse(self.toggle.wait_status.display)

    async def test_multiple_waits_finish_independently_and_update_label(self):
        first = await self.add_tool(call_id="first", status="Waiting for CI completion")
        second = await self.add_tool(call_id="second")
        first.set_result({"output": "timeout", "isError": False, "metadata": {"timedOut": True}})
        await self.pilot.pause()
        self.assertEqual(self.toggle.waiting_processes, {"second"})
        self.assertIn("Monitoring deployment progress", self.toggle.wait_status.render().plain)
        self.assertIn("Failed", first.title_text().plain)
        second.set_result({"output": "cancelled", "isError": True,
                           "metadata": {"cancelled": True, "started": True}})
        await self.pilot.pause()
        self.assertFalse(self.toggle.waiting_processes)
        self.assertFalse(self.toggle.wait_status.display)
        self.assertIn("Cancelled", second.title_text().plain)

    async def test_completed_history_never_animates(self):
        view = ToolView("old", "wait", {"mainCommand": "gh", "status": "Waiting for CI completion"})
        view.set_result({"output": "done", "isError": False, "metadata": {"exit": 1}})
        self.toggle.finish_generation()
        self.activity.add_activity(view, "tools")
        await self.pilot.pause()
        self.assertFalse(self.toggle.wait_status.display)
        self.assertIsNone(self.toggle.wait_timer)
        self.assertIn("Exit code 1", view.title_text().plain)

    async def test_collapsed_implementation_waits_without_building_tool_widgets(self):
        activity = SubstepActivity([])
        await self.app.query_one(HistoryViewport).mount(activity)
        activity.toggle.start_generation({}, monotonic())
        messages = [{"content": [{"type": "tool_call", "toolName": "wait", "callId": "ci",
                                 "arguments": {"command": "monitor", "mainCommand": "gh",
                                               "status": "Waiting for CI completion"}}]}]
        activity.append_messages(messages)
        await self.pilot.pause()
        self.assertFalse(activity.tools)
        self.assertTrue(activity.toggle.wait_status.display)
        self.assertIn("Waiting for CI completion", activity.toggle.wait_status.render().plain)
        messages.append({"content": [{"type": "tool_result", "callId": "ci", "output": "done", "isError": False}]})
        activity.append_messages(messages)
        self.assertFalse(activity.toggle.waiting_processes)
        self.assertFalse(activity.toggle.wait_status.display)
        self.assertFalse(activity.toggle.wait_timer._active.is_set())

    async def test_legacy_wait_without_status_has_a_fallback(self):
        view = ToolView("legacy", "wait", {"command": "monitor", "mainCommand": "gh"})
        self.activity.add_activity(view, "tools")
        await self.pilot.pause()
        self.assertIn("Waiting for process completion", self.toggle.wait_status.render().plain)

    def test_arguments_show_wait_default_without_changing_bash(self):
        self.assertIn("3600000 ms", format_arguments({}, "wait").plain)
        self.assertIn("120000 ms", format_arguments({}, "bash").plain)
