"""Preview isolation and shared-UI behavior, without a daemon or browser server."""

import inspect
from pathlib import Path
import unittest
from unittest.mock import patch

from textual import events
from textual.widgets import Button, Static
from sos_tui.app import SosApp
from sos_tui.input_error_notice import InputErrorNotice
from sos_tui.manual_approval import ManualApprovalView
from sos_tui.paste_preview import PastePreview
from sos_tui.permission_card import PermissionCard
from sos_tui.history_viewport import HistoryViewport
from sos_tui.message_input import MessageInput
from sos_tui.implementation_workspace import ImplementationWorkspace
from sos_web.app import PreviewApp
from sos_web.client import PREVIEW_ONLY, PreviewClient


class PreviewClientTest(unittest.IsolatedAsyncioTestCase):
    async def test_rejects_every_operation_without_a_transport(self):
        client = PreviewClient()
        for operation in (client.connect(), client.receive(), client.send({"type": "unknown"}),
                          client.send({"type": "message.send", "text": "Do not execute"})):
            with self.assertRaisesRegex(ValueError, "Preview only"):
                await operation
        await client.close()


class SharedApplicationTest(unittest.TestCase):
    def test_uses_editable_tui_composition_and_styles(self):
        source = Path(__file__).resolve().parents[2] / "tui/src/sos_tui"
        self.assertEqual(Path(inspect.getfile(SosApp)).resolve(), source / "app.py")
        self.assertTrue(issubclass(PreviewApp, SosApp))
        self.assertIs(PreviewApp.get_css_variables, SosApp.get_css_variables)
        self.assertIs(PreviewApp.BINDINGS, SosApp.BINDINGS)

    def test_normal_terminal_initialization_and_services_are_unchanged(self):
        with patch("sos_tui.app.resolve_terminal_identity") as identity, \
                patch("sos_tui.app.DaemonClient") as client:
            app = SosApp("/unused-test.sock")
        identity.assert_called_once_with()
        client.assert_called_once_with("/unused-test.sock")
        self.assertIs(app.terminal_identity, identity.return_value)
        self.assertIs(app.client, client.return_value)
        with patch.object(app, "set_interval") as interval, \
                patch.object(app, "listen") as listen, \
                patch.object(app, "check_updates") as updates, \
                patch("sos_tui.app.VERSION", "v1.0.0"):
            app.start_services()
        interval.assert_called_once_with(1, app.check_auto_recap)
        listen.assert_called_once_with()
        updates.assert_called_once_with()


class PreviewAppTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.forbidden = []
        for target in (
            "sos_tui.app.DaemonClient", "sos_tui.app.resolve_terminal_identity",
            "sos_tui.app.SosApp.listen", "sos_tui.app.SosApp.check_updates",
            "sos_tui.app.SosApp.check_auto_recap", "sos_tui.app.SosApp.send_resume_request",
            "sos_tui.client.connect_or_start", "sos_tui.app.install_and_restart",
            "sos_tui.app.latest_update", "sos_tui.app.subprocess.run",
            "sos_tui.clipboard.copy_native", "sos_tui.message_input.clipboard_image",
            "sos_tui.message_input.pasted_paths",
        ):
            spy = self.enterContext(patch(target, side_effect=AssertionError(f"Forbidden preview call: {target}")))
            self.forbidden.append(spy)
        self.enterContext(patch("sos_tui.app.VERSION", "v1.0.0"))
        self.app = PreviewApp(sessions=[])
        self.pilot = await self.enterAsyncContext(self.app.run_test(size=(120, 35)))
        self.entry = self.app.query_one("#message", MessageInput)
        self.send = self.enterContext(patch.object(self.app.client, "send", side_effect=AssertionError("Unexpected backend request")))

    async def asyncTearDown(self):
        self.send.assert_not_called()
        for spy in self.forbidden:
            spy.assert_not_called()

    async def test_mounts_shared_workspace_without_live_services(self):
        await self.pilot.pause()
        self.assertIsInstance(self.app.client, PreviewClient)
        self.assertIsNone(self.app.terminal_identity)
        self.assertIsNone(self.app.session_id)
        self.assertFalse(self.app.connected)
        self.assertFalse(self.app.starting)
        self.assertFalse(self.entry.disabled)
        self.assertTrue(self.entry.has_focus)
        self.assertEqual(str(self.app.query_one("#preview-indicator", Static).render()), "Preview")
        self.assertIsInstance(self.app.query_one("#chat"), HistoryViewport)
        self.assertIsInstance(self.app.query_one(ImplementationWorkspace), ImplementationWorkspace)
        self.app.exit()
        await self.pilot.pause()
        for spy in self.forbidden:
            spy.assert_not_called()

    def assert_no_execution(self):
        self.assertFalse(self.app.busy)
        self.assertIsNone(self.app.pending_request)
        self.assertIsNone(self.app.new_request)
        self.assertIsNone(self.app.startup_message)
        self.assertIsNone(self.app.queued_message)
        self.assertEqual(self.app.request_number, 0)

    async def test_typing_and_submission_preserve_drafts(self):
        await self.pilot.press("h", "i", "shift+enter", "x")
        self.assertEqual(self.entry.text, "hi\nx")
        for text in (self.entry.text, "/connect", "/model", "/permissions", "/mcps",
                     "/resume", "/new", "/compact"):
            self.entry.text = text
            self.entry.move_cursor(self.entry.document.end)
            await self.pilot.press("enter")
            await self.pilot.pause()
            self.assertEqual(self.entry.text, text)
            self.assertEqual(len(self.app.screen_stack), 1)
            self.assertIn(PREVIEW_ONLY, str(self.app.screen.query_one(InputErrorNotice).render()))
            self.assert_no_execution()

    async def test_paste_is_text_even_when_it_looks_like_a_host_file(self):
        for text in (str(Path(__file__).resolve()), "/tmp/sample.png", "one\ntwo\nthree", "a" * 220):
            self.entry.text = ""
            await self.entry._on_paste(events.Paste(text))
            await self.pilot.pause()
            self.assertEqual(self.entry.expanded_text, text)
            self.assertEqual(self.entry.images, ())
            await self.pilot.press("enter")
            self.assertEqual(self.entry.expanded_text, text)
        self.assert_no_execution()

    async def test_text_clipboard_and_local_modal_still_work(self):
        self.app.copy_to_clipboard("Text for the preview")
        self.entry.action_paste()
        self.assertEqual(self.entry.text, "Text for the preview")
        await self.app.push_screen(PastePreview("Sample pasted text", lambda: None))
        await self.pilot.press("escape")
        self.assertEqual(len(self.app.screen_stack), 1)
        self.assertEqual(self.entry.text, "Text for the preview")

    async def test_native_shortcuts_and_settings_do_not_change_state(self):
        self.entry.text = "Keep this draft"
        await self.pilot.press("ctrl+g", "ctrl+t", "tab")
        await self.entry.action_paste_image()
        await self.app.copy_native_clipboard("Do not copy on the host")
        self.app.open_url("https://example.com")
        self.app.check_updates()
        self.app.update_decided(True, "v1.2.3")
        await self.app.open_settings_command("/connect", self.entry)
        await self.pilot.pause()
        self.assertEqual(self.entry.text, "Keep this draft")
        self.assertEqual(self.app.mode, "sane")
        self.assertIsNone(self.app.update_version)
        self.assertFalse(self.app.editing_external)
        self.assertEqual(len(self.app.screen_stack), 1)
        self.assert_no_execution()

    async def test_cancellation_does_not_change_displayed_task_state(self):
        self.entry.text = "Next draft"
        self.app.busy = True
        await self.app.request_execution_cancel(confirmed=True)
        await self.pilot.press("escape", "escape")
        await self.pilot.pause()
        self.assertTrue(self.app.busy)
        self.assertIsNone(self.app.cancel_deadline)
        self.assertIsNone(self.app.cancel_request_id)
        self.assertEqual(self.entry.text, "Next draft")
        self.app.busy = False

    async def test_construction_and_review_actions_stop_before_pending_state(self):
        workspace = self.app.query_one(ImplementationWorkspace)
        workspace.choose_mode()
        workspace.mode_chosen(0)
        workspace.confirm_rework()
        workspace.validate_step(0)
        workspace.confirm_construction_cancel()
        await workspace.command("implementation.start", pace="everything").wait()
        await self.app.implementation.request("implementation.open", generate=True)
        review = workspace.query_one("#implementation-review-input", MessageInput)
        review.text = "Keep the review draft"
        review.action_submit()
        await self.pilot.pause()
        self.assertEqual(review.text, "Keep the review draft")
        self.assertFalse(workspace.review_running)
        self.assertFalse(workspace.rework_preparing)
        self.assertEqual(workspace.pending, {})
        self.assertIsNone(workspace.validating_step)
        self.assertIsNone(self.app.implementation.request_id)
        self.assertEqual(len(self.app.screen_stack), 1)
        self.assert_no_execution()

    async def test_permissions_and_lazy_approval_buttons_do_not_mark_pending(self):
        card = PermissionCard({"permissionId": "sample", "permission": "tool", "tool": "write"})
        view = ManualApprovalView({"toolName": "bash", "arguments": {"command": "echo preview"},
                                   "result": {"metadata": {"refused_message_id": "sample-refusal"}}})
        chat = self.app.query_one("#chat")
        await chat.mount(card, view)
        view.collapsed = False
        await self.pilot.pause()
        card.query_one("#permission-yes", Button).press()
        view.button.press()
        await self.pilot.pause()
        self.assertFalse(card.waiting)
        self.assertFalse(view.pending)
        self.assertFalse(view.approved)
        self.assertFalse(view.button.disabled)
        self.assert_no_execution()
