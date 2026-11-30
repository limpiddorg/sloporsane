"""Fixture-backed session navigation without transport or workspace file access."""

from pathlib import Path
import unittest
from unittest.mock import patch

from textual.widgets import Button, OptionList, Tabs
from sos_tui.history_viewport import HistoryActivity, HistoryViewport
from sos_tui.implementation_changes_tree import ImplementationChangesTree
from sos_tui.implementation_code import change_zones
from sos_tui.implementation_workspace import ImplementationWorkspace
from sos_tui.message_input import MessageInput
from sos_tui.objective_workspace import ImplementationPlanWorkspace
from sos_tui.implementation_review_chat import ImplementationReviewChat
from sos_tui.user_message import UserMessage
from sos_tui.manual_approval import ManualApprovalView
from sos_tui.objective_drawer import ObjectivePlanDrawer
from sos_tui.response_markdown import ResponseMarkdown
from sos_tui.tool_view import ToolView
from sos_web.app import PreviewApp
from sos_web.client import PreviewClient
from sos_web.fixtures import sample_sessions


class FixtureTest(unittest.TestCase):
    def test_samples_contain_complete_historical_content_and_independent_statuses(self):
        samples = sample_sessions()
        self.assertEqual([session.status for session in samples[:4]], ["Idle", "Running", "Running", "Needs attention"])
        implementation = samples[1].implementation
        zones = change_zones(implementation["steps"][0]["whole"]["diffs"])
        self.assertEqual(len(zones), 3)
        self.assertTrue(all(zone.explanation for zone in zones))
        self.assertTrue(any("def matches" in text for _, text, _ in zones[0].rows))
        history = samples[0].history()
        history["messages"].clear()
        self.assertTrue(samples[0].messages)

    def test_long_slop_history_and_sane_stages_are_independent_samples(self):
        samples = {session.id: session for session in sample_sessions()}
        slop = samples["slop-long"]
        self.assertEqual(slop.mode, "slop")
        self.assertEqual(sum(record["role"] == "user" for record in slop.messages), 40)
        self.assertEqual(sum(record["role"] == "activity" for record in slop.messages), 40)
        self.assertEqual(len({record["id"] for record in slop.messages}), len(slop.messages))
        self.assertTrue(any("compaction" in record for record in slop.messages))
        self.assertIsNotNone(samples["sane-planning"].implementation_plan)
        self.assertIsNone(samples["sane-planning"].implementation)
        validation = samples["sane-validation"].implementation["steps"][0]
        self.assertFalse(validation["whole"]["complete"])
        self.assertFalse(validation["validation"]["complete"])
        self.assertTrue(all(part["finalized"] for part in validation["substeps"]))
        self.assertTrue(samples["sane-review"].review)
        self.assertTrue(samples["sane-review"].implementation["proposed_rework"])
        corrections = samples["sane-corrections"]
        self.assertEqual(corrections.implementation["version_count"], len(corrections.versions) + 1)
        self.assertIn("max(0, limit)", corrections.implementation["steps"][0]["substeps"][0]["diffs"][0]["after"])
        self.assertNotIn("max(0, limit)", corrections.versions[0]["steps"][0]["substeps"][0]["diffs"][0]["after"])
        zones = change_zones(corrections.implementation["steps"][0]["substeps"][0]["diffs"])
        self.assertEqual(len(zones), 2)
        self.assertIn("Clamp negative limits", zones[1].explanation)
        self.assertEqual(samples["sane-interrupted"].implementation["status"], "interrupted")
        self.assertTrue(all(step["whole"]["reviewed"] for step in samples["sane-completed"].implementation["steps"]))
        final_test = samples["sane-completed"].implementation["steps"][1]["substeps"][0]["diffs"][0]["after"]
        self.assertIn("def test_limit", final_test)
        self.assertIn("def test_negative_limit", final_test)


class SessionNavigationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.send = self.enterContext(patch.object(PreviewClient, "send", side_effect=AssertionError("No daemon requests")))
        self.connect = self.enterContext(patch.object(PreviewClient, "connect", side_effect=AssertionError("No daemon connection")))
        self.app = PreviewApp()
        self.pilot = await self.enterAsyncContext(self.app.run_test(size=(150, 42)))
        # Pygments discovers installed plugins by reading Python distribution metadata.
        # Use its bundled lexers so the file spies guard fixture inspection, not packaging.
        self.enterContext(patch("pygments.plugin.iter_entry_points", return_value=()))
        # Imports and mounting are complete; inspection must not read source files or directories.
        self.reads = [self.enterContext(patch.object(Path, name, side_effect=AssertionError("No host file reads")))
                      for name in ("read_text", "read_bytes", "iterdir")]

    async def asyncTearDown(self):
        self.send.assert_not_called()
        self.connect.assert_not_called()
        for read in self.reads:
            read.assert_not_called()

    async def test_activity_details_and_snapshot_directories_come_from_fixtures(self):
        overview, building, *_ = sample_sessions()
        await self.app.load_fixture(overview)
        drawer = self.app.query_one("#chat").query_one(HistoryActivity)
        drawer.toggle.expanded = True
        drawer.post_message(HistoryActivity.Requested(drawer))
        await self.pilot.pause()
        self.assertTrue(drawer.built)
        tool = drawer.query_one(ToolView)
        tool.collapsed = False
        await self.pilot.pause()
        self.assertEqual(tool.tool, "grep")
        await self.app.load_fixture(building)
        workspace = self.app.query_one(ImplementationWorkspace)
        workspace.selection = (0, 0)
        workspace.expanded.add(0)
        workspace.show_selection()
        await self.pilot.pause()
        tree = workspace.query_one(ImplementationChangesTree)
        self.assertIn("", tree.loaded)
        self.assertIn("src", tree.loaded)
        self.assertIn("src/application.py", tree.listed_files)
        self.assertFalse(tree.pending_directories)
        self.assertEqual(len(workspace.zones), 2)

    async def test_session_switching_keeps_drafts_and_running_statuses(self):
        await self.app.select_session("overview")
        entry = self.app.query_one("#message", MessageInput)
        entry.paste_text("First line\nSecond line\nThird line")
        statuses = {id: fixture.status for id, fixture in self.app.sessions.items()}
        await self.app.select_session("building")
        entry.text = "Implementation conversation draft"
        await self.app.select_session("checks")
        entry.text = "Keyboard draft"
        await self.app.select_session("attention")
        await self.app.select_session("overview")
        self.assertEqual(entry.expanded_text, "First line\nSecond line\nThird line")
        await self.app.select_session("checks")
        self.assertEqual(entry.text, "Keyboard draft")
        await self.app.select_session("building")
        self.assertEqual(entry.text, "Implementation conversation draft")
        self.assertEqual({id: fixture.status for id, fixture in self.app.sessions.items()}, statuses)
        self.assertEqual(len(self.app.query(ImplementationWorkspace)), 1)
        self.assertIsNone(self.app.cancel_deadline)
        self.assertEqual(self.app.request_number, 0)

    async def test_new_session_is_empty_local_and_does_not_replace_samples(self):
        await self.app.select_session("checks")
        self.app.query_one("#message", MessageInput).text = "Keep running draft"
        before = len(self.app.sessions)
        await self.pilot.click("#preview-new-session")
        await self.pilot.pause()
        self.assertEqual(len(self.app.sessions), before + 1)
        self.assertEqual(self.app.preview_session.status, "Idle")
        self.assertEqual(self.app.preview_session.messages, [])
        self.assertEqual(self.app.query_one("#message", MessageInput).text, "")
        self.assertEqual(self.app.query_one("#chat", HistoryViewport).rendered, [])
        self.assertFalse(self.app.connected)
        await self.app.select_session("checks")
        self.assertEqual(self.app.query_one("#message", MessageInput).text, "Keep running draft")
        self.assertEqual(self.app.preview_session.status, "Running")

    async def test_objective_drawer_and_existing_implementation_link(self):
        await self.app.select_session("overview")
        drawer = self.app.query_one("#chat").query_one(ObjectivePlanDrawer)
        drawer.collapsed = False
        await self.pilot.pause()
        self.assertIn("Normalize input", drawer.query_one(ResponseMarkdown)._markdown)
        self.assertTrue(all(button.disabled for button in drawer.query(".objective-actions Button")))
        await self.app.select_session("building")
        drawer = self.app.query_one("#chat").query_one(ObjectivePlanDrawer)
        link = drawer.query_one(".objective-link", Button)
        self.assertFalse(link.disabled)
        link.scroll_visible(animate=False, immediate=True)
        await self.pilot.pause()
        await self.pilot.click(link)
        await self.pilot.pause()
        workspace = self.app.query_one(ImplementationWorkspace)
        self.assertTrue(workspace.display)
        self.assertEqual(self.app.query_one("#tabs", Tabs).active, "implement")
        self.assertEqual(workspace.pending, {})

    async def test_tabs_diff_controls_and_session_round_trip_retain_selection(self):
        await self.app.select_session("building")
        await self.pilot.click("#implement")
        workspace = self.app.query_one(ImplementationWorkspace)
        self.assertEqual(workspace.selection, (0, -1))
        workspace.focus()
        await self.pilot.press("enter")
        self.assertEqual(workspace.selection, (0, 0))
        await self.pilot.pause()
        self.assertEqual(workspace.diff_index, 1)
        await self.pilot.click("#preview-diff-next")
        self.assertEqual(workspace.diff_index, 2)
        self.assertEqual(workspace.zones[1].hunk, 1)
        await self.pilot.click("#preview-diff-explanation")
        self.assertFalse(workspace.explanations_visible)
        await self.pilot.click("#discussion")
        self.assertFalse(workspace.display)
        await self.pilot.click("#implement")
        self.assertEqual(workspace.diff_index, 2)
        await self.app.select_session("attention")
        await self.app.select_session("building")
        self.assertEqual(self.app.preview_tab, "implement")
        self.assertTrue(workspace.display)
        self.assertEqual(workspace.selection, (0, 0))
        self.assertEqual(workspace.diff_index, 2)
        self.assertFalse(workspace.explanations_visible)
        await self.pilot.pause()
        self.assertTrue(await self.pilot.click("#implementation-show-plan"))
        self.assertTrue(workspace.plan_visible)
        self.assertIn("Bound search results", workspace.query_one("#implementation-accepted-plan").query_one(ResponseMarkdown)._markdown)
        await self.pilot.press("down", "down", "down")
        self.assertEqual(workspace.selection, (0, 1))
        self.assertEqual(workspace.zones[0].path, "tests/test_search.py")
        self.assertEqual(len(self.app.query(ImplementationWorkspace)), 1)

    async def test_sidebar_keys_do_not_move_implementation_selection(self):
        await self.app.select_session("building")
        await self.app.implementation.select_tab("implement")
        workspace = self.app.query_one(ImplementationWorkspace)
        selected = workspace.selection
        listing = self.app.query_one("#preview-sessions", OptionList)
        listing.focus()
        await self.pilot.pause()
        self.assertTrue(listing.has_focus)
        await self.pilot.press("down")
        self.assertEqual(listing.highlighted, 2)
        self.assertEqual(workspace.selection, selected)
        await self.pilot.press("enter")
        await self.pilot.pause()
        self.assertEqual(self.app.preview_session.id, "checks")
        self.assertTrue(listing.has_focus)
        self.assertEqual(self.app.sessions["building"].status, "Running")
        await self.pilot.press("up", "enter")
        self.assertEqual(self.app.preview_session.id, "building")
        self.assertEqual(self.app.preview_tab, "implement")

    async def test_lazy_refusal_control_never_approves_or_starts_work(self):
        await self.app.select_session("attention")
        drawer = self.app.query_one("#chat").query_one(HistoryActivity)
        drawer.toggle.expanded = True
        drawer.post_message(HistoryActivity.Requested(drawer))
        await self.pilot.pause()
        refusal = drawer.query_one(ManualApprovalView)
        refusal.collapsed = False
        await self.pilot.pause()
        refusal.button.press()
        await self.pilot.pause()
        self.assertFalse(refusal.pending)
        self.assertFalse(refusal.approved)
        self.assertEqual(self.app.preview_session.status, "Needs attention")
        self.assertEqual(self.app.request_number, 0)

    async def test_lazy_construction_controls_preserve_running_state(self):
        await self.app.select_session("building")
        await self.app.implementation.select_tab("implement")
        workspace = self.app.query_one(ImplementationWorkspace)
        listing = workspace.query_one("#implementation-steps", OptionList)
        listing.highlighted = workspace.rows.index((1, -1))
        await self.pilot.pause()
        self.assertEqual(workspace.selection, (1, -1))
        cancel = workspace.query_one(".implementation-cancel", Button)
        cancel.press()
        await self.pilot.pause()
        self.assertEqual(len(self.app.screen_stack), 1)
        self.assertEqual(workspace.state["status"], "running")
        self.assertEqual(workspace.pending, {})
        self.assertEqual(self.app.sessions["building"].status, "Running")
        self.assertIsNone(self.app.cancel_request_id)

    async def test_long_slop_conversation_scrolls_and_restores_sane_mode(self):
        await self.app.select_session("slop-long")
        await self.pilot.pause()
        chat = self.app.query_one("#chat", HistoryViewport)
        self.assertEqual(self.app.mode, "slop")
        self.assertEqual(len(chat.query(UserMessage)), 40)
        self.assertEqual(len(chat.query(HistoryActivity)), 40)
        self.assertTrue(all(not drawer.built for drawer in chat.query(HistoryActivity)))
        self.assertGreater(chat.max_scroll_y, chat.size.height * 10)
        chat.scroll_home(animate=False, immediate=True)
        await self.pilot.pause()
        self.assertEqual(chat.scroll_y, 0)
        drawer = chat.query(HistoryActivity).first()
        drawer.toggle.expanded = True
        drawer.post_message(HistoryActivity.Requested(drawer))
        await self.pilot.pause()
        self.assertTrue(drawer.built)
        self.assertEqual(len(drawer.query(ToolView)), 2)
        self.app.query_one("#message", MessageInput).text = "Keep the long-session draft"
        await self.app.select_session("sane-discussion")
        self.assertEqual(self.app.mode, "sane")
        self.assertEqual(self.app.session_views["slop-long"].draft, "Keep the long-session draft")

    async def test_sane_snapshots_open_their_real_shared_views_without_requests(self):
        workspace = self.app.query_one(ImplementationWorkspace)
        await self.app.select_session("sane-planning")
        await self.pilot.pause()
        panel = self.app.query_one(ImplementationPlanWorkspace)
        self.assertTrue(panel.display)
        self.assertFalse(workspace.display)
        self.assertIn("negative limits", panel.query_one(ResponseMarkdown)._markdown)
        self.assertTrue(panel.query_one(Button).disabled)
        await self.app.select_session("sane-validation")
        await self.pilot.pause()
        self.assertTrue(workspace.display)
        self.assertFalse(panel.display)
        self.assertEqual(workspace.selection, (0, -1))
        self.assertTrue(workspace.query_one("StepProgress").validating)
        await self.app.select_session("sane-review")
        await self.pilot.pause()
        self.assertTrue(workspace.chat_open)
        review = workspace.query_one("#implementation-review-history", ImplementationReviewChat)
        self.assertIn("clamping the limit to zero", review.query_one(ResponseMarkdown)._markdown)
        self.assertIsNotNone(workspace.proposal_card)
        self.assertTrue(workspace.proposal_card.display)
        workspace.proposal_card.query_one("#permission-yes", Button).press()
        await self.pilot.pause()
        self.assertFalse(workspace.proposal_card.waiting)
        await self.app.select_session("sane-corrections")
        await self.pilot.pause()
        self.assertEqual(workspace.version_count, 2)
        self.assertEqual(workspace.version_index, 1)
        self.assertEqual(workspace.diff_index, 2)
        self.assertIn("Clamp negative limits", workspace.zones[1].explanation)
        workspace.select_version(0)
        await self.pilot.pause()
        self.assertEqual(workspace.version_index, 0)
        self.assertIsNone(workspace.requested_version)
        workspace.select_version(1)
        await self.app.select_session("sane-interrupted")
        await self.pilot.pause()
        self.assertEqual(workspace.selection, (1, -1))
        self.assertTrue(workspace.query(".implementation-continue"))
        await self.app.select_session("sane-completed")
        await self.pilot.pause()
        self.assertTrue(workspace.conclusion_visible)
        self.assertIn("# Conclusion", workspace.query_one("#implementation-accepted-plan").query_one(ResponseMarkdown)._markdown)
        await self.app.select_session("overview")
        self.assertFalse(workspace.display)
        self.assertEqual(self.app.query_one("#message", MessageInput).text, "")
