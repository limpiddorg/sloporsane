"""A multifile patch has independent drawers and width-aware file titles."""
import unittest
from unittest.mock import patch

from textual.app import App
from textual.widgets import Collapsible, Static
from rich.console import Console
from rich.style import Style

from async_fixture import wait_until
from sos_tui.config import DEPTH_MD, MODE_COLORS, MUTED_COLOR, TITLE_MD
from sos_tui.history_detail import ActivityDetailRequested, HistoryToolView
from sos_tui.history_viewport import HistoryActivity
from sos_tui.manual_approval import ManualApprovalView
from sos_tui.permission_card import PermissionCard
from sos_tui.tool_file_paths import ToolPathTitle, tool_files
from sos_tui.tool_view import ReadView, ToolView, result_widgets
from sos_tui.workspace_path import WorkspacePath
from sos_tui.turn_activity import TurnActivity


PATCH = """*** Begin Patch
*** Update File: src/first.py
@@
-old
+first
*** Add File: src/second.py
+second
*** End Patch"""
FILES = [{"filePath": "/repo/src/first.py", "relativePath": "src/first.py", "type": "update",
          "patch": "--- first.py\n+++ first.py\n@@ -1 +1 @@\n-old\n+first\n"},
         {"filePath": "/repo/src/second.py", "relativePath": "src/second.py", "type": "add",
          "patch": "--- second.py\n+++ second.py\n@@ -0,0 +1 @@\n+second\n"}]
RESULT = {"isError": False, "output": "Success", "metadata": {"files": FILES}}
EDIT_TARGETS = {"filePaths": ["src/first.py", "src/new.py"], "files": [
    {"filePath": "src/first.py", "type": "update"},
    {"filePath": "old.py", "type": "move", "movePath": "src/new.py"}]}
EDIT = {**EDIT_TARGETS, "edits": "private model instructions"}
EDIT_RESULT = {"isError": False, "output": "Model-only versions", "metadata": {"files": [
    FILES[0], {"filePath": "/repo/old.py", "type": "move", "movePath": "/repo/src/new.py",
               "relativePath": "src/new.py", "patch": ""}]}}


class FilePathLogicTest(unittest.TestCase):
    def test_edit_uses_daemon_targets_not_model_input(self):
        self.assertEqual(tool_files("edit", EDIT), EDIT_TARGETS["files"])
        self.assertEqual(tool_files("edit", {"filePaths": ["src/a.py"]}), [{"filePath": "src/a.py"}])
        self.assertEqual(tool_files("edit", {"edits": "[secret]\nADD"}), [])
        self.assertEqual(tool_files("edit", EDIT, EDIT_RESULT), EDIT_RESULT["metadata"]["files"])

    def test_empty_file_operations_keep_their_type_without_a_hunk(self):
        for operation, description in (("add", "File added"), ("delete", "File deleted")):
            file = {"filePath": "empty", "type": operation}
            result = {"output": "hidden", "isError": False, "metadata": {"files": [file]}}
            self.assertEqual([str(w.content) for w in result_widgets("edit", {}, result)], ["empty", description])

    def test_disjoint_read_numbers_sections_independently_and_keeps_blank_lines(self):
        first = {"lineStart": 4, "lineEnd": 5, "text": "hello\n"}
        display = {"type": "file", "path": "test.txt", "totalLines": 90, **first}
        result = {"output": "private model header", "isError": False, "metadata": {"display": display}}
        self.assertEqual([str(w.content) for w in result_widgets("read", {}, result)],
                         ["test.txt", "4  hello\n5  ", "Lines 4–5 · 90 total"])
        display["sections"] = [first, {"lineStart": 87, "lineEnd": 87, "text": "world"}]
        self.assertEqual([str(w.content) for w in result_widgets("read", {}, result)],
                         ["test.txt", "4  hello\n5  ", "Lines 4–5 · 90 total", "87  world", "Lines 87–87 · 90 total"])

    def test_grep_keeps_daemon_display_paths_and_version_like_match_text(self):
        header = "[/repo/a#b.py#0123456789ABCDEF0123456789ABCDEF]"
        result = {"output": f"Found 1 matches\n\n/repo/a#b.py:\n  Line 5: {header}", "isError": False}
        text = result_widgets("grep", {}, result)[0].content
        self.assertEqual(text.plain, f"1 Matches\n/repo/a#b.py:\n  Line 5: {header}")
        self.assertEqual(text.split("\n")[1].spans[0].style, DEPTH_MD)

    def test_invalid_tool_arguments_do_not_break_failure_display(self):
        self.assertEqual(tool_files("apply_patch", {"patchText": 42}), [])
        self.assertEqual(tool_files("write", {"filePath": []}), [])

    def test_patch_headers_and_move_destination_are_displayed_without_diff_content(self):
        args = {"patchText": "*** Begin Patch\n*** Update File: old.py\n*** Move to: moved/new.py\n"
                "@@\n-a\n+b\n*** Delete File: deleted.py\n*** End Patch"}
        self.assertEqual(tool_files("apply_patch", args),
                         [{"filePath": "old.py", "movePath": "moved/new.py"}, {"filePath": "deleted.py"}])

    def test_mutation_title_path_is_muted_and_middle_compacted(self):
        path = "/fixtures/sample/very/long/deep/project/src/source.py"
        for tool in ("edit", "write"):
            view = ToolView("call", tool, {"filePath": path})
            for failed, status in ((False, "Completed"), (True, "Failed")):
                view.set_result({"isError": failed})
                text = view.title_text(52)
                self.assertTrue(text.plain.startswith(tool + " · " + status + " • "))
                self.assertIn("…", text.plain)
                self.assertTrue(text.plain.endswith("/src/source.py"))
                self.assertLessEqual(text.cell_len, 52)
                self.assertTrue(any(MUTED_COLOR.lower() in str(span.style).lower() for span in text.spans))

    def test_file_titles_never_exceed_even_tiny_widths(self):
        view = ToolView("call", "write", {"filePath": "/根/source/long_file.py"})
        for width in range(60):
            self.assertLessEqual(view.title_text(width).cell_len, width)


class FileToolViewsTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        class FileToolsApp(App):
            # Include the conversation rule which overrides default drawer padding.
            CSS = ".conversation-history Collapsible > Contents { padding: 0 0 0 4; }"

            def get_css_variables(self):
                return {**super().get_css_variables(), **MODE_COLORS, "muted": MUTED_COLOR, "title-md": TITLE_MD,
                        "input-background": MUTED_COLOR, "depth-md": DEPTH_MD}
        self.app = FileToolsApp()
        self.pilot = await self.enterAsyncContext(self.app.run_test(size=(100, 40)))
        self.app.screen.add_class("conversation-history")

    async def wait_for_files(self, root):
        await wait_until(self.pilot, lambda: len(root.file_views) == 2 and not root.file_sync_running,
                         "both file rows to finish updating", timeout=10)

    async def test_read_path_is_muted_before_and_after_permission_and_result(self):
        path = "/repo/src/first.py"
        view = ReadView("read", {"filePath": path})
        await self.app.mount(view)

        def check_path():
            text = view.content
            self.assertTrue(text.plain.endswith(path))
            style = text.get_style_at_offset(Console(), text.plain.index(path))
            self.assertEqual(style.color, Style.parse(MUTED_COLOR).color)
            self.assertFalse(style.bold)

        check_path()
        view.record_permission({"permissionId": "p", "decision": "ai_accepted", "confidence": .95})
        check_path()
        view.set_result({"isError": True})
        check_path()

    async def test_read_stays_on_one_line_with_both_path_ends_on_resize(self):
        path = "/fixtures/sample/nested/projects/repository/src/long_source_name.py"
        view = ReadView("read", {"filePath": path})
        await self.app.mount(view)
        view.record_permission({"permissionId": "p", "decision": "ai_accepted", "confidence": .95})
        for width in (65, 45, 30):
            await self.pilot.resize_terminal(width, 40)
            await self.pilot.pause()
            text = view.render().plain
            self.assertEqual(view.region.height, 1)
            self.assertLessEqual(view.render().cell_len, view.content_size.width)
            self.assertIn("…", text)
            self.assertIn("/", text)
            self.assertTrue(text.endswith(".py"))
            self.assertIn(".py", view.render_line(0).text)
        await self.pilot.resize_terminal(150, 40)
        await self.pilot.pause()
        self.assertIn(path, view.render_line(0).text)
        self.assertEqual(view.region.height, 1)

    async def test_opened_file_path_headers_compact_without_losing_depth_color(self):
        path = "/fixtures/sample/nested/projects/a_very_long_repository_name/src/long_source_name.py"
        cases = [("write", {"filePath": path, "content": "text"}, {}),
                 ("edit", {"filePath": path}, {"filepath": path, "diff": "@@ -1 +1 @@\n-a\n+b"}),
                 ("apply_patch", {}, {"files": [{"filePath": path, "patch": "@@ -1 +1 @@\n-a\n+b"}]}),
                 ("read", {}, {"display": {"path": path, "type": "file", "text": "text"}})]
        headers = []
        for tool, arguments, metadata in cases:
            header = result_widgets(tool, arguments, {"isError": False, "output": "ok", "metadata": metadata})[0]
            self.assertIsInstance(header, WorkspacePath)
            headers.append(header)
            await self.app.mount(header)
        await self.pilot.resize_terminal(55, 40)
        await self.pilot.pause()
        for header in headers:
            self.assertEqual(header.region.height, 1)
            line = header.render_line(0)
            self.assertIn("…", line.text)
            self.assertTrue(line.text.rstrip().endswith("/src/long_source_name.py"))
            self.assertTrue(line.text.startswith("/"))
            segment = next(segment for segment in line if "long_source_name.py" in segment.text)
            self.assertEqual(segment.style.color.get_truecolor().hex.lower(), DEPTH_MD.lower())
        await self.pilot.resize_terminal(150, 40)
        await self.pilot.pause()
        for header in headers:
            self.assertIn(path, header.render_line(0).text)

    async def test_multifile_patch_is_one_call_with_one_independent_drawer_per_file(self):
        activity = TurnActivity()
        await self.app.mount(activity)
        activity.body.display = True
        view = ToolView("call", "apply_patch", {"patchText": PATCH})
        activity.add_activity(view, "tools")
        await self.wait_for_files(view)
        self.assertEqual(len(view.file_views), 2)
        self.assertFalse(view._title.display)
        self.assertTrue(all(child.collapsed for child in view.file_views))
        self.assertEqual(activity.toggle.step_count, 1)
        view.set_result(RESULT)
        await self.wait_for_files(view)
        await self.pilot.pause()
        first, second = view.file_views
        self.assertIs(view.file_rows.parent, view)
        self.assertTrue(first._title.visible)
        self.assertTrue(second._title.visible)
        self.assertGreater(first._title.region.height, 0)
        self.assertGreater(second._title.region.height, 0)
        self.assertEqual(first._title.region.x, activity.toggle.region.x + 2)
        self.assertEqual(second._title.region.x, first._title.region.x)
        self.assertEqual(first.title_text().plain, "apply_patch · Completed • src/first.py")
        self.assertEqual(second.title_text().plain, "apply_patch · Completed • src/second.py")
        first.collapsed = False
        await wait_until(self.pilot, lambda: first.rendered, "first patch diff")
        await self.pilot.pause()
        self.assertTrue(first.rendered)
        self.assertFalse(second.rendered)
        self.assertTrue(second.collapsed)
        self.assertEqual(first._title.region.x, second._title.region.x)
        self.assertEqual(first._title.region.x, view.region.x)
        self.assertEqual(first.results.region.x, first._title.region.x + 4)
        labels = [str(child.content) for child in first.results.query("Static")]
        self.assertIn("src/first.py", labels)
        self.assertNotIn("src/second.py", labels)
        path_text = first.results.query_one("Static").content
        self.assertEqual(path_text.get_style_at_offset(Console(), 0).color, Style.parse(DEPTH_MD).color)
        self.assertEqual(view.result, RESULT)
        # Historical viewport restoration collapses all Collapsibles recursively.
        # The hidden logical call must never gate either file's visibility.
        for drawer in activity.query(Collapsible):
            drawer.collapsed = True
        await self.pilot.pause()
        self.assertGreater(first._title.region.height, 0)
        self.assertGreater(second._title.region.height, 0)
        await self.pilot.click(second._title)
        await self.pilot.pause()
        self.assertTrue(first.collapsed)
        self.assertFalse(second.collapsed)
        self.assertTrue(second.rendered)

    async def test_edit_rows_share_one_call_and_permission_but_only_show_their_diff(self):
        activity = TurnActivity()
        await self.app.mount(activity)
        activity.body.display = True
        root = ToolView("call", "edit", EDIT)
        activity.add_activity(root, "tools")
        await self.wait_for_files(root)
        first, move = root.file_views
        self.assertEqual(activity.toggle.step_count, 1)
        self.assertEqual(move.title_text().plain, "edit · Pending • src/new.py")
        self.assertFalse(root._title.display)
        first.collapsed = False
        root.record_permission({"permissionId": "p", "decision": "yes"})
        root.set_result(EDIT_RESULT)
        await wait_until(self.pilot, lambda: first.rendered, "first edit diff", timeout=10)
        self.assertEqual(first.title_text().plain, "edit • Human • Completed • src/first.py")
        self.assertEqual(move.title_text().plain, "edit • Human • Completed • src/new.py")
        self.assertEqual(len(first.query(".tool-patch-diff")), 1)
        self.assertTrue(move.collapsed)
        self.assertFalse(root.query(".tool-arguments"))
        move.collapsed = False
        await wait_until(self.pilot, lambda: move.rendered, "move without diff", timeout=10)
        self.assertEqual([str(w.content) for w in move.results.query(Static)],
                         ["Move /repo/old.py → src/new.py", "No textual changes"])
        self.assertEqual(activity.toggle.step_count, 1)

    async def test_permission_card_lists_every_operation_and_only_preview_diffs(self):
        card = PermissionCard({"permission": "edit", "tool": "edit", "permissionId": "p",
                               "details": {"arguments": EDIT, **EDIT_RESULT["metadata"]}})
        await self.app.mount(card)
        preview = card.query_one(".permission-preview Static").content.plain
        self.assertEqual(preview, "Update src/first.py\nMove /repo/old.py → src/new.py\n\n" + FILES[0]["patch"])

    async def test_restored_pending_edit_uses_live_result_without_requesting_details(self):
        root = HistoryToolView("group", {"callId": "call", "toolName": "edit", "activityIndex": 0,
                                         "arguments": EDIT_TARGETS})
        await self.app.mount(root)
        await self.wait_for_files(root)
        first, move = root.file_views
        root.record_permission({"permissionId": "p", "decision": "yes"})
        root.set_result(EDIT_RESULT)
        await self.wait_for_files(root)
        first.collapsed = False
        await wait_until(self.pilot, lambda: first.rendered, "reattached diff", timeout=10)
        self.assertTrue(first.rendered)
        self.assertFalse(first.detail_loading)
        self.assertEqual(len(first.query(".tool-patch-diff")), 1)
        self.assertEqual(move.title_text().plain, "edit • Human • Completed • src/new.py")

    async def test_only_ranged_history_reads_request_section_details(self):
        root = HistoryActivity({"id": "group", "kinds": ["read"], "count": 2})
        await self.app.mount(root)
        ordinary = {"kind": "tool", "toolName": "read", "callId": "r", "activityIndex": 0,
                    "arguments": {"filePath": "notes.txt"}, "result": {"isError": False}}
        ranged = {**ordinary, "activityIndex": 1, "callId": "r2",
                  "arguments": {"filePath": "notes.txt", "ranges": []}}
        await root.populate({"activities": [ordinary, ranged]})
        self.assertIsInstance(root.body.children[0], ReadView)
        view = root.body.children[1]
        self.assertIsInstance(view, HistoryToolView)
        self.assertEqual(view.activity_kind, "read")
        self.assertEqual(view.display_path(), "notes.txt")
        view.collapsed = False
        await self.pilot.pause()
        self.assertTrue(view.detail_loading)
        await view.load_detail({**ranged, "result": {"isError": False, "output": "model only", "metadata": {
            "display": {"type": "file", "path": "notes.txt", "totalLines": 10, "sections": [
                {"lineStart": 1, "lineEnd": 1, "text": "first"}, {"lineStart": 10, "lineEnd": 10, "text": "last"}]}}}})
        await self.pilot.pause()
        self.assertEqual([str(w.content) for w in view.results.query(".tool-code")], ["1  first", "10  last"])

    async def test_lazy_edit_details_retry_by_file_and_never_show_raw_arguments(self):
        item = {"callId": "c", "kind": "tool", "toolName": "edit", "activityIndex": 3,
                "arguments": EDIT_TARGETS, "result": {"isError": False}}
        root = HistoryToolView("group", item)
        await self.app.mount(root)
        await self.wait_for_files(root)
        first, move = root.file_views
        self.assertEqual((move.activity_index, move.call_id), (3, "c"))
        move.collapsed = False
        await self.pilot.pause()
        self.assertTrue(move.detail_loading)
        self.assertFalse(first.detail_loading)
        await move.fail_detail("Disconnected")
        self.assertIn("Disconnected", str(move.results.query_one(Static).content))
        await move.load_detail({**item, "arguments": EDIT, "result": EDIT_RESULT})
        await wait_until(self.pilot, lambda: move.rendered, "loaded move", timeout=10)
        self.assertFalse(first.details_loaded)
        self.assertTrue(move.rendered)
        self.assertEqual(str(move.results.query_one(WorkspacePath).content), "Move /repo/old.py → src/new.py")
        self.assertFalse(move.query(".tool-patch-diff"))

    async def test_edit_error_refusal_approval_and_replay_use_the_same_targets(self):
        root = ToolView("call", "edit", EDIT)
        await self.app.mount(root)
        refusal = {"isError": True, "output": "internal refusal", "metadata": {
            "proposedFiles": EDIT_RESULT["metadata"]["files"],
            "permissions": [{"decision": "ai_refused", "confidence": .17}], "refused_message_id": "refused"}}
        root.set_result(refusal)
        await self.wait_for_files(root)
        self.assertEqual([v.title_text().plain for v in root.file_views],
                         [f"edit • AI 17% • Failed • {path}" for path in EDIT_TARGETS["filePaths"]])
        item = {"toolName": "edit", "callId": "call", "arguments": EDIT, "result": refusal}
        lazy = ManualApprovalView({**item, "arguments": EDIT_TARGETS}, lazy=True)
        live = ManualApprovalView(item)
        await self.app.mount(live, lazy)
        self.assertFalse(lazy.query(".tool-patch-diff"))
        await lazy.load_detail(item)
        for approval in (live, lazy):
            self.assertEqual(str(approval.arguments_view.content), "Update src/first.py\nMove old.py → src/new.py")
            self.assertEqual(len(approval.query(".tool-patch-diff")), 1)
            self.assertEqual([str(w.content) for w in approval.query(WorkspacePath)],
                             ["src/first.py", "Move /repo/old.py → src/new.py"])
        root.file_views[0].collapsed = False
        await wait_until(self.pilot, lambda: root.file_views[0].rendered, "recorded refusal", timeout=10)
        self.assertFalse(root.query(".tool-patch-diff"))
        replay = ToolView("replay", "rerun_approved_action", {"id": "refused"})
        await self.app.mount(replay)
        replay.record_permission({"decision": "manually_approved", "permissionId": "p", "tool": "edit",
                                  "details": {"arguments": EDIT}})
        await self.wait_for_files(replay)
        self.assertTrue(all(not header.display for header in replay.call_headers))
        self.assertEqual(replay.file_views[1].title_text().plain, "edit • Human • Pending • src/new.py")
        replay.set_result({**EDIT_RESULT, "metadata": {**EDIT_RESULT["metadata"], "approved_action": {
            "tool": "edit", "arguments": EDIT}}})
        await self.wait_for_files(replay)
        self.assertEqual(replay.file_views[0].title_text().plain, "edit • Human • Completed • src/first.py")
        self.assertNotIn(EDIT["edits"], str(replay.arguments_view.content))

    async def test_failed_patch_rows_keep_paths_and_share_the_call_verdict(self):
        view = ToolView("call", "apply_patch", {"patchText": PATCH})
        await self.app.mount(view)
        view.record_permission({"permissionId": "p", "decision": "ai_refused", "confidence": .17})
        view.set_result({"isError": True, "output": "Internal instructions", "metadata": {
            "permissions": [{"decision": "ai_refused", "confidence": .17}]}})
        await self.wait_for_files(view)
        self.assertEqual([child.title_text().plain for child in view.file_views],
                         [f"apply_patch • AI 17% • Failed • src/{name}.py" for name in ("first", "second")])

    async def test_history_file_drawers_load_only_requested_detail_and_filter_its_diff(self):
        brief = {"callId": "call", "toolName": "apply_patch", "activityIndex": 0,
                 "arguments": {"filePaths": ["src/first.py", "src/second.py"]},
                 "result": {"isError": False, "metadata": {"files": [
                     {key: value for key, value in file.items() if key != "patch"} for file in FILES]}}}
        root = HistoryToolView("group", brief)
        await self.app.mount(root)
        await self.pilot.pause()
        self.assertEqual(len(root.file_views), 2)
        self.assertFalse(root.details_loaded)
        first, second = root.file_views
        self.assertIs(root.file_rows.parent, root)
        root.collapsed = True
        await self.pilot.pause()
        self.assertGreater(first._title.region.height, 0)
        self.assertGreater(second._title.region.height, 0)
        self.assertFalse(first.details_loaded)
        self.assertFalse(second.details_loaded)
        with patch.object(first, "post_message", wraps=first.post_message) as posted:
            first.collapsed = False
            await self.pilot.pause()
            self.assertTrue(first.detail_loading)
            self.assertFalse(second.detail_loading)
            self.assertTrue(any(isinstance(call.args[0], ActivityDetailRequested) for call in posted.call_args_list))
            await first.load_detail({**brief, "kind": "tool", "arguments": {"patchText": PATCH}, "result": RESULT})
            await self.pilot.pause()
            self.assertTrue(first.rendered)
            self.assertFalse(second.rendered)
            labels = [str(child.content) for child in first.results.query("Static")]
            self.assertIn("src/first.py", labels)
            self.assertNotIn("src/second.py", labels)

    async def test_title_preserves_leaf_on_resize(self):
        path = "/fixtures/sample/nested/projects/repository/src/long_source_name.py"
        view = ToolView("call", "write", {"filePath": path, "content": "text"})
        view.set_result({"isError": False})
        await self.app.mount(view)
        await self.pilot.pause()
        title = view.query_one(ToolPathTitle)
        await self.pilot.resize_terminal(65, 40)
        await self.pilot.pause()
        line = title.render_line(0)
        self.assertIn("/src/long_source_name.py", line.text)
        self.assertIn("…", line.text)
        path_segment = next(segment for segment in line if "long_source_name.py" in segment.text)
        self.assertEqual(path_segment.style.color.get_truecolor().hex.lower(), MUTED_COLOR.lower())
        self.assertFalse(path_segment.style.bold)
        await self.pilot.resize_terminal(150, 40)
        await self.pilot.pause()
        self.assertIn(path, title.render_line(0).text)

    async def test_legacy_history_splits_after_first_detail_without_requesting_it_again(self):
        brief = {"callId": "call", "toolName": "apply_patch", "activityIndex": 0,
                 "arguments": {}, "result": {"isError": False, "metadata": {}}}
        root = HistoryToolView("group", brief)
        await self.app.mount(root)
        root.collapsed = False
        await self.pilot.pause()
        await root.load_detail({**brief, "kind": "tool", "arguments": {"patchText": PATCH}, "result": RESULT})
        await self.wait_for_files(root)
        self.assertEqual(len(root.file_views), 2)
        self.assertTrue(all(child.details_loaded for child in root.file_views))
        root.file_views[1].collapsed = False
        await self.pilot.pause()
        self.assertTrue(root.file_views[1].rendered)
        self.assertFalse(root.file_views[1].detail_loading)

    async def test_replayed_patch_keeps_one_permission_target_and_hides_wrapper_arguments(self):
        root = ToolView("replay", "rerun_approved_action", {"id": "approval"})
        await self.app.mount(root)
        root.record_permission({"permissionId": "p", "decision": "manually_approved", "confidence": .17,
                                "tool": "apply_patch", "details": {"arguments": {"patchText": PATCH}}})
        await wait_until(self.pilot, lambda: not root.file_sync_running, "replayed patch file rows")
        self.assertEqual(len(root.file_views), 2)
        self.assertTrue(all(not header.display for header in root.call_headers))
        self.assertEqual(root.file_views[0].title_text().plain,
                         "apply_patch • Human (AI 17%) • Pending • src/first.py")
        self.assertTrue(all(child.call_id == "replay" for child in root.file_views))
