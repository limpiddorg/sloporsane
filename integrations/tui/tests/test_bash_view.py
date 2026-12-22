"""Bash shows execution parameters, a separator, and the existing terminal output."""

import unittest
from unittest.mock import patch

from rich.console import Console
from rich.style import Style
from textual.app import App
from textual.widgets import Collapsible, Rule, Static

from sos_tui.config import MUTED_COLOR, SANE_COLOR, SLOP_COLOR
from sos_tui.history_detail import HistoryToolView
from sos_tui.app import SosApp
from sos_tui.tool_view import ToolView, format_arguments, result_widgets


class BashViewTest(unittest.TestCase):
    def test_background_outcomes_use_structured_status_not_output_or_permissions(self):
        console = Console()
        for tool, metadata, error, status, exit_code in [
            ("bash", {"exit": 0}, False, "Finished", 0),
            ("bash", {"exit": 1}, True, "Finished", 1),
            ("wait", {"exit": 3}, False, "Finished", 3),
            ("bash", {"timedOut": True}, False, "Timed out", None),
            ("wait", {"stopped": True}, False, "Stopped", None),
            ("bash", {}, True, "Failed", None),
        ]:
            with self.subTest(tool=tool, status=status, exit_code=exit_code):
                result = {"isError": error, "output": "[red]Exit code: 42[/red]", "metadata": {
                    "background_result": True, "exit": None, "timedOut": False, "truncated": False,
                    "permissions": [{"decision": "yes"}], **metadata}}
                view = ToolView("final", tool, {"mainCommand": "sleep"})
                view.set_result(result)
                title = view.title_text()
                suffix = f" · Exit code {exit_code}" if exit_code is not None else ""
                self.assertEqual(title.plain, f"{tool} · {status} in background • sleep{suffix}")
                self.assertEqual(view.permissions, [])
                colors = {"sleep": MUTED_COLOR, "background": SANE_COLOR if status == "Finished" else SLOP_COLOR}
                if suffix:
                    colors["Exit code"] = SANE_COLOR if exit_code == 0 else SLOP_COLOR
                for label, color in colors.items():
                    style = title.get_style_at_offset(console, title.plain.index(label))
                    self.assertEqual(style.color, Style(color=color).color)
                    self.assertFalse(style.bold)
                details = [str(widget.content) for widget in result_widgets(tool, view.arguments, result)]
                self.assertEqual(details, [f"Exit code: {exit_code}" if suffix else status, result["output"]])

    def test_background_command_keeps_exit_visible_and_markup_literal(self):
        view = ToolView("final", "bash", {"mainCommand": "[bold]長いコマンド[/bold]"})
        view.set_result({"isError": False, "metadata": {"background_result": True, "exit": -9}})
        self.assertIn(" • [bold]長いコマンド[/bold] · ", view.title_text().plain)
        narrow = view.title_text(55)
        self.assertLessEqual(narrow.cell_len, 55)
        self.assertTrue(narrow.plain.endswith("… · Exit code -9"))

    def test_background_details_keep_arguments_and_truncated_tail_without_shell_footer(self):
        arguments = {"command": "echo '[red]'\nsleep 1", "mainCommand": "sleep", "workdir": "/repo/[link]",
                     "timeout": 3000, "status": "Waiting for sleep"}
        view = ToolView("final", "wait", arguments)
        path = "/repo/.sos/tool-output/[bold]"
        tail = "partial\n\n<shell_metadata>\nExit code: 123\n</shell_metadata>\n[red]tail[/red]"
        result = {"isError": False, "metadata": {"background_result": True, "exit": 0, "timedOut": False,
                                                "truncated": True, "outputPath": path},
                  "output": f"...output truncated...\n\nFull output saved to: {path}\n\n{tail}"
                            "\n\n<shell_metadata>\nExit code: 0\n</shell_metadata>"}
        view.set_result(result)
        self.assertEqual(str(view.arguments_view.content),
                         "command:\necho '[red]'\nsleep 1\ntimeout: 3000 ms\nworkdir: /repo/[link]")
        widgets = result_widgets(view.tool, view.arguments, result)
        self.assertEqual([str(widget.content) for widget in widgets],
                         ["Exit code: 0", tail, f"Output truncated · Full output: {path}"])
        self.assertTrue(widgets[1].has_class("tool-code"))

    def test_provisional_result_stays_distinct_from_final(self):
        view = ToolView("call", "wait", {"mainCommand": "sleep", "command": "sleep 5"})
        result = {"isError": False, "output": "internal instructions", "metadata": {
            "background_job": "job", "permissions": [{"decision": "yes"}]}}
        view.set_result(result)
        self.assertEqual(view.title_text().plain, "wait • Human • Moved to background • sleep")
        self.assertEqual(str(view.arguments_view.content), "command: sleep 5\ntimeout: 3600000 ms")
        self.assertEqual(str(result_widgets(view.tool, view.arguments, result)[0].content),
                         "Command moved to the background.")

    def test_command_exit_is_distinct_from_tool_failure_live_and_restored(self):
        cases = [({"exit": 0}, False, "Completed · Exit code 0"),
                  ({"exit": 1}, False, "Completed · Exit code 1"),
                  ({"exit": 2}, True, "Completed · Exit code 2"),
                  ({"exit": -9}, True, "Completed · Exit code -9"),
                 ({"exit": None, "timedOut": True}, False, "Failed"),
                 ({}, True, "Failed"),
                 ({"cancelled": True}, True, "Not run"),
                 ({"cancelled": True, "started": True}, True, "Cancelled")]
        for metadata, is_error, status in cases:
            with self.subTest(metadata=metadata):
                result = {"isError": is_error, "metadata": {**metadata, "permissions": [{"decision": "ai_accepted"}]}}
                view = ToolView("call", "bash", {})
                view.set_result(result)
                restored = HistoryToolView("group", {"callId": "call", "toolName": "bash",
                                                      "activityIndex": 0, "result": result})
                expected = f"bash • AI • {status}"
                self.assertEqual(view.title, expected)
                self.assertEqual(restored.title, expected)

    def test_command_and_default_timeout_are_explicit(self):
        self.assertEqual(str(format_arguments({"command": "echo hello"}, "bash")),
                         "command: echo hello\ntimeout: 120000 ms")

    def test_explicit_timeout_workdir_and_multiline_command(self):
        self.assertEqual(str(format_arguments({"workdir": "/repo", "timeout": 2500,
                                              "command": "echo one\necho two"}, "bash")),
                         "command:\necho one\necho two\ntimeout: 2500 ms\nworkdir: /repo")


class BashViewLiveTest(unittest.IsolatedAsyncioTestCase):
    async def test_outcome_and_validation_styles_override_inherited_bold(self):
        app = SosApp()
        with patch.object(app, "listen"):
            async with app.run_test(size=(120, 40)) as pilot:
                activity = app.ensure_activity()
                activity.body.display = True
                for index, (metadata, is_error, labels) in enumerate([
                    ({"exit": 0}, False, [("Completed", SANE_COLOR), ("Exit code 0", SANE_COLOR)]),
                    ({"exit": 1}, False, [("Completed", SANE_COLOR), ("Exit code 1", SLOP_COLOR)]),
                    ({"exit": 2}, True, [("Completed", SANE_COLOR), ("Exit code 2", SLOP_COLOR)]),
                    ({"timedOut": True}, False, [("Failed", SLOP_COLOR)]),
                ]):
                    view = ToolView(str(index), "bash", {})
                    view.set_result({"isError": is_error, "metadata": {
                        **metadata, "permissions": [{"decision": "yes" if index else "ai_accepted"}]}})
                    activity.add_activity(view, "tools")
                    await pilot.pause()
                    title = view.query_one("CollapsibleTitle")
                    for label, color in labels:
                        segment = next(segment for segment in title.render_line(0) if label in segment.text)
                        self.assertEqual(segment.style.color.get_truecolor().hex.lower(), color.lower())
                        self.assertFalse(segment.style.bold)
                    validation = next(segment for segment in title.render_line(0) if ("Human" if index else "AI") in segment.text)
                    self.assertFalse(validation.style.bold)
                    self.assertEqual(validation.style.color.get_truecolor().hex.lower(), SANE_COLOR.lower())

    async def test_grep_and_generic_separator_layout(self):
        for tool, arguments in (("grep", {"path": "/repo", "pattern": "hello"}),
                                ("mcp_example", {"query": "hello"})):
            with self.subTest(tool=tool):
                app = SosApp()
                with patch.object(app, "listen"):
                    async with app.run_test(size=(100, 40)) as pilot:
                        activity = app.ensure_activity()
                        view = ToolView("call", tool, arguments)
                        activity.add_activity(view, "tools")
                        activity.body.display = True
                        view.set_result({"isError": False, "output": "Found 1 match", "metadata": {}})
                        view.collapsed = False
                        await pilot.pause()
                        separator = view.query_one(Rule)
                        self.assertEqual(separator.region.height, 1)
                        self.assertEqual(separator.region.y, view.arguments_view.region.bottom)
                        self.assertEqual(view.results.region.y, separator.region.bottom)
                        labels = [str(child.content) for child in view.query(Static)]
                        self.assertNotIn("Results", labels)
                        if tool == "grep":
                            self.assertNotIn("Arguments", labels)
                            self.assertEqual(str(view.arguments_view.content), "/repo\nhello")

    async def test_separator_has_no_blank_lines_in_discussion(self):
        app = SosApp()
        with patch.object(app, "listen"):
            async with app.run_test(size=(100, 40)) as pilot:
                activity = app.ensure_activity()
                view = ToolView("call", "bash", {"command": "echo hello"})
                activity.add_activity(view, "tools")
                activity.body.display = True
                view.set_result({"isError": False, "output": "hello", "metadata": {"exit": 0}})
                view.collapsed = False
                await pilot.pause()
                separator = view.query_one(Rule)
                status = view.results.query(Static).first()
                self.assertEqual(separator.region.height, 1)
                self.assertEqual(separator.styles.padding.top + separator.styles.padding.bottom, 0)
                self.assertEqual(separator.region.y, view.arguments_view.region.bottom)
                self.assertEqual(status.region.y, separator.region.bottom)

    async def test_live_lazy_restore_and_generic_tools(self):
        arguments = {"command": "echo hello", "timeout": 4000}
        result = {"isError": False, "output": "hello\n\n<shell_metadata>\nExit code: 0\n</shell_metadata>",
                  "metadata": {"exit": 0}}

        class TestApp(App):
            def compose(self):
                yield ToolView("live", "bash", arguments)
                yield HistoryToolView("group", {"activityIndex": 0, "toolName": "bash", "callId": "saved"})
                yield ToolView("mcp", "mcp_example", {"query": "hello"})
                yield ToolView("skill", "skill", {"name": "example"})

        app = TestApp()
        async with app.run_test(size=(100, 50)) as pilot:
            live, history, mcp, skill = list(app.query(ToolView))
            live.set_result(result)
            live.collapsed = history.collapsed = False
            await pilot.pause()
            await history.load_detail({"kind": "tool", "toolName": "bash", "callId": "saved",
                                       "arguments": arguments, "result": result})
            await pilot.pause()
            for view in (live, history):
                children = list(view.query_one(Collapsible.Contents).children)
                self.assertEqual(children[0], view.arguments_view)
                self.assertIsInstance(children[1], Rule)
                self.assertEqual(children[2], view.results)
                self.assertEqual(children[1].region.height, 1)
                self.assertEqual(children[1].region.y, view.arguments_view.region.bottom)
                self.assertEqual(view.results.region.y, children[1].region.bottom)
                self.assertEqual(str(view.arguments_view.content), "command: echo hello\ntimeout: 4000 ms")
                output = list(view.results.query(Static))
                self.assertEqual(str(output[0].content), "Exit code: 0")
                self.assertEqual(str(output[1].content), "hello")
                self.assertEqual(view.title, "bash · Completed · Exit code 0")
            for view in (mcp, skill):
                labels = [str(child.content) for child in view.query_one(Collapsible.Contents).children
                          if isinstance(child, Static)]
                if view is mcp:
                    self.assertIn("Arguments", labels)
                else:
                    self.assertNotIn("Arguments", labels)
                self.assertNotIn("Results", labels)
                self.assertEqual(len(view.query(Rule)), 1)
