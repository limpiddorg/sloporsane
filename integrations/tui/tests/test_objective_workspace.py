"""Implementation planning and read-only Discussion previews."""
import tempfile
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch

from textual.color import Color
from textual.widgets import Button

from async_fixture import wait_until
from sos_tui.app import SosApp
from sos_tui.config import SANE_COLOR
from sos_tui.history_viewport import HistoryViewport
from sos_tui.implementation_plan import ImplementationPlan
from sos_tui.message_input import MessageInput
from sos_tui.mode_button import ModeButton
from sos_tui.objective_workspace import ImplementationPlanDrawer, ObjectiveWorkspace
from sos_tui.response_markdown import ResponseMarkdown


def version(number, text):
    return {"id": f"objective-{number}", "role": "assistant", "objective_plan": True,
            "objective_stack": "- Existing stack", "content": [{"type": "text", "text": text}]}


def implementation_plan(id, text):
    return {"id": id, "role": "assistant", "implementation_plan": {"steps": []},
            "content": [{"type": "text", "text": text}]}


class ObjectiveWorkspaceTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.app = SosApp()
        self.enterContext(patch.object(self.app, "listen"))
        self.pilot = await self.enterAsyncContext(self.app.run_test(size=(120, 35)))
        self.app.connected = True
        self.app.session_id = "discussion"
        self.app.client.send = AsyncMock()
        self.panel = self.app.query_one(ObjectiveWorkspace)
        self.chat = self.app.query_one(HistoryViewport)
        self.app.update_agent_info({"discussion_id": "discussion", "objective_plans": []})
        await self.pilot.pause()

    async def show_plan(self, plan):
        self.app.session_id = "branch"
        self.app.update_agent_info({"implementation_view": True, "active_implementation_id": "branch",
                                    "implementation_plan": plan, "implementation_plan_ready": True})
        await self.pilot.pause()
        return self.chat.query_one(ImplementationPlanDrawer)

    async def test_current_plan_is_collapsed_below_the_reply_at_full_width(self):
        plan = implementation_plan("first", "## Step 1: Tested foundation")
        reply = {"id": "reply", "role": "assistant", "content": [{"type": "text", "text": "Ready for review."}]}
        drawer = await self.show_plan(plan)
        follow_up = {"id": "later", "role": "user", "content": [{"type": "text", "text": "What about tests?"}]}
        await self.chat.replace({"session": {"id": "branch", "mode": "sane"}, "page": {},
                                 "messages": [reply, plan, follow_up]})
        self.chat.scroll_home(animate=False, immediate=True)
        await self.pilot.pause()
        self.assertFalse(self.app.query("#implementation-plan-panel"))
        self.assertGreater(self.chat.size.width, 110)
        self.assertEqual(list(self.app.query(ImplementationPlanDrawer)), [drawer])
        self.assertTrue(drawer.display)
        self.assertTrue(drawer.collapsed)
        self.assertFalse(drawer.query_one("Contents").display)
        self.assertEqual(str(drawer.title), "Implementation plan")
        self.assertEqual(drawer.query_one("CollapsibleTitle").styles.color, Color.parse(SANE_COLOR))
        self.assertGreaterEqual(drawer.region.y, self.chat.rendered[0][1].region.bottom)
        self.assertLessEqual(drawer.region.bottom, self.chat.rendered[-1][1].region.y)
        self.assertAlmostEqual(drawer.size.width, self.chat.content_size.width, delta=3)
        await self.pilot.click(drawer.query_one("CollapsibleTitle"))
        self.assertEqual(drawer.query_one(".objective-document").styles.border_left, ("outer", Color.parse(SANE_COLOR)))
        markdown = drawer.query_one(ResponseMarkdown)
        self.assertIn("Tested foundation", markdown._markdown)
        start = drawer.query_one("#implementation-plan-start", Button)
        self.assertEqual(str(start.label), "Implement")
        self.assertGreaterEqual(start.region.y, markdown.region.bottom)
        self.assertAlmostEqual(start.region.center[0], markdown.region.center[0], delta=1)
        self.app.client.send.assert_not_awaited()

    async def test_plan_revisions_replace_and_recollapse_one_drawer_even_after_restore(self):
        first = implementation_plan("first", "Original plan")
        revised = implementation_plan("second", "Revised plan")
        drawer = await self.show_plan(first)
        await self.pilot.click(drawer.query_one("CollapsibleTitle"))
        self.app.update_agent_info({"implementation_plan_ready": False})
        await self.pilot.pause()
        self.assertFalse(drawer.collapsed)
        self.assertIn("Original plan", drawer.query_one(ResponseMarkdown)._markdown)
        self.assertTrue(drawer.query_one("#implementation-plan-start", Button).disabled)
        self.app.update_agent_info({"implementation_plan": revised, "implementation_plan_ready": True})
        await self.pilot.pause()
        self.assertTrue(drawer.collapsed)
        await self.chat.replace({"session": {"id": "branch", "mode": "sane"}, "page": {}, "messages": [first, revised]})
        await self.pilot.pause()
        self.assertEqual(list(self.app.query(ImplementationPlanDrawer)), [drawer])
        self.assertFalse(any(card.display for card in self.chat.query(ImplementationPlan)))
        await self.pilot.click(drawer.query_one("CollapsibleTitle"))
        text = drawer.query_one(ResponseMarkdown)._markdown
        self.assertIn("Revised plan", text)
        self.assertNotIn("Original plan", text)
        self.assertFalse(drawer.query_one("#implementation-plan-start", Button).disabled)
        self.app.client.send.assert_not_awaited()

    async def test_paging_never_attaches_the_current_plan_to_an_older_version(self):
        current = implementation_plan("second", "Current plan")
        await self.show_plan(current)
        session = {"id": "branch", "mode": "sane"}
        old = implementation_plan("first", "Old plan")
        await self.chat.replace({"session": session, "page": {"hasNewer": True}, "messages": [old]})
        await self.pilot.pause()
        self.assertFalse(self.chat.query(ImplementationPlanDrawer))
        await self.chat.replace({"session": session, "page": {"hasNewer": True}, "messages": [old, current]})
        await self.pilot.pause()
        drawer, = self.chat.query(ImplementationPlanDrawer)
        self.assertIs(self.chat.children[-1], drawer)
        self.assertTrue(drawer.collapsed)
        await self.pilot.click(drawer.query_one("CollapsibleTitle"))
        self.assertEqual(drawer.query_one(ResponseMarkdown)._markdown, "Current plan")
        self.app.client.send.assert_not_awaited()

    async def test_drawer_interactions_keep_chat_input_focus_and_draft(self):
        entry = self.app.query_one(MessageInput)
        entry.text = "Draft"
        await self.pilot.press("end")
        drawer = await self.show_plan(implementation_plan("plan", "Build foundation"))
        title = drawer.query_one("CollapsibleTitle")
        self.assertFalse(title.FOCUS_ON_CLICK)
        await self.pilot.click(title)
        self.assertFalse(drawer.collapsed)
        self.assertTrue(entry.has_focus)
        await self.pilot.click(drawer.query_one(ResponseMarkdown))
        await self.pilot.pause()
        self.assertTrue(entry.has_focus)
        await self.pilot.click(title)
        self.assertTrue(drawer.collapsed)
        await self.pilot.click(self.app.query_one(ModeButton))
        await self.pilot.pause()
        self.assertTrue(entry.has_focus)
        self.assertEqual(entry.text, "Draft")
        self.app.client.send.assert_not_awaited()

    async def test_plan_title_toggles_by_keyboard_without_accepting(self):
        drawer = await self.show_plan(implementation_plan("plan", "Build foundation"))
        entry = self.app.query_one(MessageInput)
        entry.text = "Unsent draft"
        await self.pilot.press("tab")
        self.assertTrue(drawer.query_one("CollapsibleTitle").has_focus)
        await self.pilot.press("enter")
        self.assertFalse(drawer.collapsed)
        await self.pilot.press("tab")
        self.assertTrue(drawer.query_one("#implementation-plan-start").has_focus)
        await self.pilot.press("shift+tab", "enter")
        self.assertTrue(drawer.collapsed)
        await self.pilot.press("tab")
        self.assertTrue(entry.has_focus)
        self.assertEqual(entry.text, "Unsent draft")
        self.app.client.send.assert_not_awaited()

    async def test_long_plan_scrolls_with_chat_and_only_explicit_acceptance_uses_saved_pace(self):
        await self.pilot.resize_terminal(54, 20)
        settings = Path(self.enterContext(tempfile.TemporaryDirectory())) / "preferences.json"
        settings.write_text('{"planning":"review","pace":"step_by_step"}', encoding="utf-8")
        self.enterContext(patch("sos_tui.implementation_settings.preferences", return_value=settings))
        plan = implementation_plan("long", "\n\n".join(f"## Step {n}: Build" for n in range(1, 41)))
        drawer = await self.show_plan(plan)
        await self.pilot.click(drawer.query_one("CollapsibleTitle"))
        start = drawer.query_one("#implementation-plan-start", Button)
        await wait_until(self.pilot, lambda: self.chat.max_scroll_y > 0, "long plan to extend the chat")
        self.chat.scroll_home(animate=False, immediate=True)
        await self.pilot.pause()
        self.assertFalse(self.app.screen.can_view_entire(start))
        self.chat.scroll_end(animate=False, immediate=True)
        await wait_until(self.pilot, lambda: self.app.screen.can_view_entire(start)
                         and self.app.screen.get_widget_at(*start.region.offset)[0] is start,
                         "plan action to scroll into view")
        entry = self.app.query_one(MessageInput)
        self.assertTrue(self.app.screen.can_view_entire(entry))
        self.assertTrue(entry.has_focus)
        self.assertLessEqual(start.region.bottom, entry.region.y)
        self.app.client.send.assert_not_awaited()
        self.assertTrue(await self.pilot.click(start))
        await wait_until(self.pilot, lambda: self.app.client.send.called, "explicit implementation start")
        self.app.client.send.assert_awaited_once()
        sent = self.app.client.send.call_args.args[0]
        self.assertEqual((sent["type"], sent["sessionId"], sent["pace"]),
                         ("implementation.start", "branch", "step_by_step"))

    async def test_busy_disconnected_and_archived_plans_remain_read_only(self):
        plan = implementation_plan("plan", "Review this plan")
        drawer = await self.show_plan(plan)
        await self.pilot.click(drawer.query_one("CollapsibleTitle"))
        start = drawer.query_one("#implementation-plan-start", Button)
        self.app.busy = True
        self.assertTrue(start.disabled)
        self.app.busy = False
        self.assertFalse(start.disabled)
        self.app.connected = False
        self.assertTrue(start.disabled)
        await self.pilot.click(start)
        self.app.connected = True
        self.assertFalse(start.disabled)
        self.app.update_agent_info({"implementation_archive": True, "active_implementation_id": ""})
        await self.chat.replace({"session": {"id": "branch", "mode": "sane"}, "page": {}, "messages": [plan]})
        await self.pilot.pause()
        self.assertEqual(list(self.app.query(ImplementationPlanDrawer)), [drawer])
        self.assertTrue(drawer.display)
        self.assertFalse(self.chat.query_one(ImplementationPlan).display)
        if drawer.collapsed:
            await self.pilot.click(drawer.query_one("CollapsibleTitle"))
        self.assertIn("Review this plan", drawer.query_one(ResponseMarkdown)._markdown)
        self.assertTrue(drawer.query_one("#implementation-plan-start", Button).disabled)
        await self.pilot.click("#implementation-plan-start")
        self.app.client.send.assert_not_awaited()

    async def test_restored_history_hides_unaccepted_versions_and_shows_accepted_plan_in_sane_green(self):
        from sos_tui.objective_plan import ObjectivePlan
        viewport = self.app.query_one(HistoryViewport)
        first, second = version(1, "First"), version(2, "Second")
        self.app.update_agent_info({"implementation_branches": [{"id": "branch", "objective_id": first["id"], "frozen": False}]})
        await viewport.replace({"session": {"id": "discussion", "mode": "sane"}, "page": {}, "messages": [first, second]})
        await self.pilot.pause()
        cards = list(viewport.query(ObjectivePlan))
        self.assertTrue(cards[0].display)
        self.assertEqual(str(cards[0].query_one(Button).label), "Implementation")
        self.assertFalse(cards[1].display)
        self.assertEqual(cards[0].styles.border_left[1], Color.parse(SANE_COLOR))
        old = implementation_plan("old-plan", "Old implementation")
        accepted = implementation_plan("accepted", "Accepted implementation")
        self.app.session_id = "branch"
        self.app.update_agent_info({"implementation_view": True, "implementation_execution": True,
                                   "implementation_plan": accepted, "active_implementation_id": "branch"})
        await viewport.replace({"session": {"id": "branch", "mode": "sane"}, "page": {}, "messages": [old, accepted]})
        await self.pilot.pause()
        cards = list(viewport.query(ImplementationPlan))
        self.assertFalse(cards[0].display)
        self.assertTrue(cards[1].display)
        self.assertEqual(cards[1].styles.border_left[1], Color.parse(SANE_COLOR))
        self.assertEqual(str(cards[1].query_one(Button).label), "Implementation")
        self.assertFalse(self.chat.query_one(ImplementationPlanDrawer).display)

    async def test_busy_implementation_can_read_discussion_without_switching_or_cancelling(self):
        from sos_tui.discussion_preview import DiscussionPreview
        self.app.session_id = "branch"
        self.app.update_agent_info({"implementation_view": True, "active_implementation_id": "branch"})
        await self.pilot.pause()
        self.app.busy = True
        self.app.query_one(MessageInput).text = "Implementation draft"
        await self.pilot.click("#discussion")
        await self.pilot.pause()
        request = self.app.client.send.call_args.args[0]
        self.assertEqual(request["type"], "session.history")
        self.assertEqual(request["sessionId"], "discussion")
        self.assertTrue(request["requestId"].startswith("preview:"))
        self.assertEqual(self.app.session_id, "branch")
        self.assertTrue(self.app.busy)
        preview = self.app.query_one(DiscussionPreview)
        self.assertTrue(preview.display)
        self.assertFalse(self.app.query_one("#composer").display)
        common = {"requestId": request["requestId"], "sessionId": "discussion"}
        self.app.handle_event(dict(common, type="session.attach_started", session={"id": "discussion", "mode": "sane"},
                                   messageCount=1, page={}))
        import json
        message = {"id": "discussion-message", "role": "assistant", "content": [{"type": "text", "text": "Parent discussion"}]}
        self.app.handle_event(dict(common, type="session.history_chunk", messageIndex=0, partIndex=0,
                                   last=True, data=json.dumps(message)))
        self.app.handle_event(dict(common, type="session.attached", messageCount=1))
        await self.pilot.pause()
        self.assertEqual(preview.window.session_id, "discussion")
        self.assertIn("Parent discussion", preview.query_one(ResponseMarkdown)._markdown)
        self.app.display_live_messages([{"id": "branch-message", "role": "assistant",
                                        "content": [{"type": "text", "text": "Implementation response"}]}])
        self.assertNotIn("Implementation response", preview.query_one(ResponseMarkdown)._markdown)
        self.app.client.send.assert_awaited_once()
        await self.pilot.click("#implement")
        await self.pilot.pause()
        self.assertFalse(preview.display)
        self.assertTrue(self.app.query_one("#composer").display)
        self.assertEqual(self.app.query_one(MessageInput).text, "Implementation draft")
        self.app.client.send.assert_awaited_once()
        self.app.busy = False

    async def test_construction_start_opens_steps_in_existing_implement_tab(self):
        self.app.session_id = "branch"
        self.app.update_agent_info({"implementation_view": True, "active_implementation_id": "branch"})
        await self.pilot.pause()
        self.assertTrue(self.app.query_one("#composer").display)
        self.app.update_agent_info({"implementation_execution": True})
        await self.pilot.pause()
        self.assertEqual(self.app.query_one("#tabs").active, "implement")
        self.assertTrue(self.app.query_one("ImplementationWorkspace").display)
        self.assertFalse(self.app.query_one("#composer").display)
        self.assertFalse(self.app.query("#plan"))

    async def test_idle_planning_keeps_branch_attached_and_shows_accepted_objective_in_discussion(self):
        from sos_tui.discussion_preview import DiscussionPreview
        from textual.widgets import Tabs
        first, second = version(1, "Accepted objective"), version(2, "Unaccepted objective")
        self.app.session_id = "branch"
        self.app.update_agent_info({"implementation_view": True, "active_implementation_id": "branch",
                                   "objective_plans": [first, second],
                                   "implementation_branches": [{"id": "branch", "objective_id": first["id"]}]})
        await self.pilot.pause()
        self.assertFalse(self.app.busy)
        await self.pilot.click("#discussion")
        await self.pilot.pause()
        preview = self.app.query_one(DiscussionPreview)
        self.assertEqual(self.app.session_id, "branch")
        self.assertTrue(preview.display)
        self.assertFalse(preview.query_one("#discussion-preview-open").display)
        self.assertFalse(self.panel.display)
        self.assertGreater(preview.size.width, 100)
        self.assertEqual(self.app.client.send.call_args.args[0]["type"], "session.history")
        self.app.busy = True
        self.app.update_agent_info({"implementation_plan": implementation_plan("plan", "Build foundation"),
                                    "implementation_plan_ready": True})
        await self.pilot.pause()
        self.assertEqual(self.app.query_one(Tabs).active, "discussion")
        self.assertTrue(preview.display)
        self.assertFalse(preview.query(ImplementationPlanDrawer))
        self.assertFalse(self.chat.query_one(ImplementationPlanDrawer).display)
        await self.pilot.click("#implement")
        await self.pilot.pause()
        self.assertEqual(self.app.session_id, "branch")
        self.assertFalse(preview.display)
        self.assertFalse(self.panel.display)
        self.assertTrue(self.chat.query_one(ImplementationPlanDrawer).display)
        self.app.client.send.assert_awaited_once()
        self.app.busy = False

    async def test_accept_implementation_plan_starts_first_step_and_keeps_plan_in_diff_area(self):
        from sos_tui.implementation_workspace import ImplementationWorkspace
        from test_implementation_workspace import state
        drawer = await self.show_plan(implementation_plan("accepted", "Accepted implementation"))
        await self.pilot.click(drawer.query_one("CollapsibleTitle"))
        self.app.client.send.assert_not_awaited()
        await self.pilot.click("#implementation-plan-start")
        await self.pilot.pause()
        request = self.app.client.send.call_args.args[0]
        self.assertEqual(request["type"], "implementation.start")
        self.assertEqual(request["pace"], "everything")
        value = state()
        value.update(status="running", work_step=0, work_substep=0)
        value["steps"][0]["whole"]["complete"] = False
        value["steps"][0]["substeps"][0].update(complete=False, diffs=[])
        value["steps"][0]["preparing"] = True
        self.app.handle_event({"type": "implementation.updated", "requestId": request["requestId"],
                               "sessionId": "branch", "implementation": value,
                               "info": {"implementation_execution": True}})
        await self.pilot.pause()
        workspace = self.app.query_one(ImplementationWorkspace)
        self.assertTrue(workspace.display)
        self.assertEqual(workspace.selection, (0, -1))
        self.assertFalse(drawer.display)
        from sos_tui.implementation_step_view import ImplementationStepView
        step_view = workspace.query_one(ImplementationStepView)
        self.assertTrue(step_view.preparation.display)
        self.assertIn("Preparing implementation", str(workspace.step_prompt(0)))
        self.assertIsNone(step_view.active)
        value["steps"][0]["preparing"] = False
        self.app.handle_event({"type": "implementation.updated", "sessionId": "branch", "implementation": value})
        await self.pilot.pause()
        self.assertFalse(step_view.preparation.display)
        self.assertIsNotNone(step_view.active)
        self.assertEqual(workspace.selection, (0, -1))
        await self.pilot.click("#implementation-show-plan")
        await self.pilot.pause()
        self.assertTrue(workspace.display)
        self.assertTrue(workspace.query_one("#implementation-accepted-plan").display)
        self.assertEqual(workspace.selection, (0, -1))

    async def test_live_plan_messages_are_hidden_until_acceptance(self):
        from sos_tui.objective_plan import ObjectivePlan
        objective = version(1, "Objective")
        self.app.display_message(objective)
        await self.pilot.pause()
        card = self.app.query_one(HistoryViewport).query_one(ObjectivePlan)
        self.assertFalse(card.display)
        self.app.update_agent_info({"implementation_branches": [{"id": "branch", "objective_id": objective["id"]}]})
        self.assertTrue(card.display)
        plan = implementation_plan("accepted", "Implementation")
        self.app.session_id = "branch"
        self.app.update_agent_info({"implementation_view": True, "implementation_plan": plan,
                                   "active_implementation_id": "branch"})
        self.app.display_message(plan)
        await self.pilot.pause()
        card = self.app.query_one(HistoryViewport).query_one(ImplementationPlan)
        self.assertFalse(card.display)
        self.app.update_agent_info({"implementation_execution": True})
        self.assertTrue(card.display)
        await self.pilot.pause()
