import asyncio
import unittest
from unittest.mock import AsyncMock, patch

from rich.console import Console
from textual.app import App
from textual.widgets import Input, OptionList, Static

from sos_tui.app import SosApp
from sos_tui.config import MISC_MD
from sos_tui.resume_screen import ResumeScreen
from sos_tui.terminal_identity import TerminalIdentity
from sos_tui.worktree_delete_screen import WorktreeDeleteScreen


def session(identity, updated, opened=0):
    return {"id": identity, "title": identity, "updatedAt": updated,
            "terminalLastOpenedAt": opened}


class ResumeApp(App):
    def get_css_variables(self):
        return {**super().get_css_variables(), "muted": "#888888", "title-md": "#aaaaaa",
                "bold-md": "#eeeeee", "depth-md": "#333333", "misc-md": MISC_MD,
                "content-background": "#222222", "input-background": "#111111"}

    def __init__(self):
        super().__init__()
        self.previews = []
        self.resumed = []
        self.deleted = []

    def on_mount(self):
        self.push_screen(ResumeScreen())

    def on_resume_screen_preview_requested(self, event):
        self.previews.append(event.session_id)

    def on_resume_screen_resume_requested(self, event):
        self.resumed.append(event.session_id)

    def on_resume_screen_delete_requested(self, event):
        self.deleted.append(event.session_id)


class ResumeTerminalTest(unittest.IsolatedAsyncioTestCase):
    async def test_crewmate_conversations_never_appear_in_resume_or_preview(self):
        app = ResumeApp()
        async with app.run_test() as pilot:
            screen = app.screen
            hidden = [dict(session("direct", 300, 10), dive=True, voyage=True),
                      dict(session("dive", 200), dive=True), dict(session("legacy", 150), voyage=True)]
            screen.set_sessions([*hidden, dict(session("ordinary", 100), dive=False, voyage=False)])
            await pilot.pause()
            options = screen.query_one(OptionList)
            self.assertEqual(options.option_count, 1)
            self.assertEqual(screen.selected_id, "ordinary")
            screen.update_sessions(hidden, {"dive": {"working": True}})
            await pilot.pause()
            self.assertEqual(options.option_count, 0)
            self.assertIsNone(screen.selected_id)
            self.assertIn("No saved sessions", str(screen.query_one("#resume-status", Static).render()))
            self.assertEqual(app.previews, ["ordinary"])

    async def test_live_status_and_catalog_preserve_the_selected_preview(self):
        app = ResumeApp()
        async with app.run_test(size=(80, 36)) as pilot:
            screen = app.screen
            sessions = [session("first", 200), session("second", 100)]
            screen.set_sessions(sessions, {"first": {"working": True}})
            await pilot.press("down", "right")
            options = screen.query_one(OptionList)
            working = next(segment for segment in options.render_line(0) if "Working" in segment.text)
            self.assertEqual(working.style.color.triplet.hex.lower(), MISC_MD.lower())
            self.assertEqual(options.render_line(1).text.split(), ["second", *screen.timestamps["second"].split()])
            previews = app.previews.copy()
            for waiting, label in (("permission", "Approval needed"), ("question", "Reply needed"),
                                   ("bash_prompt", "Input needed")):
                screen.update_sessions(None, {"second": {"working": True, "waitingFor": waiting}})
                await pilot.pause()
                self.assertIn(label, options.render_line(1).text)
            screen.update_sessions([session("new", 300), *sessions], {"new": {"openedBy": "web"}})
            await pilot.pause()
            self.assertIn("Open in web", options.render_line(0).text)
            self.assertEqual(options.highlighted_option.id, "second")
            self.assertEqual(screen.selected_action, "rename")
            self.assertEqual(app.previews, previews)

    async def test_delete_requires_explicit_confirmation(self):
        app = ResumeApp()
        async with app.run_test() as pilot:
            screen = app.screen
            screen.set_sessions([session("first", 200), session("second", 100)])
            await pilot.press("down", "right", "right", "enter", "enter")
            self.assertIs(app.screen, screen)
            self.assertFalse(app.deleted)
            await pilot.press("enter", "right", "enter")
            self.assertEqual(app.deleted, ["second"])
            self.assertFalse(app.resumed)
            screen.set_sessions([session("first", 200)])
            await pilot.press("right", "left", "enter")
            self.assertEqual(app.resumed, ["first"])

    async def test_groups_order_selection_and_navigation(self):
        app = ResumeApp()
        async with app.run_test() as pilot:
            screen = app.screen
            screen.set_sessions([session("global-new", 500), session("local-old", 400, 10),
                                 session("local-new", 100, 20), session("global-old", 200)])
            await pilot.pause()
            options = screen.query_one(OptionList)
            self.assertEqual(options.option_count, 5)  # Separator is not an option.
            self.assertTrue(options.get_option_at_index(0).disabled)
            heading = options.get_option_at_index(0).prompt
            for width in (50, 80):
                rendered = "".join(segment.text for segment in Console(width=width).render(heading)).rstrip("\n")
                self.assertEqual(rendered.strip(), "Invoked from this terminal session")
                left = len(rendered) - len(rendered.lstrip())
                right = len(rendered) - len(rendered.rstrip())
                self.assertLessEqual(abs(left - right), 1)
                self.assertEqual(len(rendered), width)
            for component in ("option-list--option-disabled", "option-list--separator"):
                self.assertEqual(options.get_component_rich_style(component).color.triplet.hex.lower(),
                                 MISC_MD.lower())
            self.assertEqual([options.get_option_at_index(i).id for i in range(1, 5)],
                             ["local-new", "local-old", "global-new", "global-old"])
            self.assertEqual(screen.selected_id, "local-new")
            await pilot.press("down", "down")
            self.assertEqual(screen.selected_id, "global-new")
            await pilot.press("up", "up", "up")
            self.assertNotIn(None, app.previews)
            self.assertNotEqual(options.highlighted, 0)
            await pilot.press("home", "enter")
            self.assertEqual(app.resumed, ["local-new"])

    async def test_returning_to_first_session_reveals_terminal_heading(self):
        app = ResumeApp()
        async with app.run_test(size=(80, 24)) as pilot:
            screen = app.screen
            screen.set_sessions([session(f"local-{index}", index, 100 - index) for index in range(30)]
                                + [session("global", 200)])
            await pilot.pause()
            options = screen.query_one(OptionList)
            await pilot.press("end")
            self.assertGreater(options.scroll_y, 0)
            await pilot.press(*(["up"] * 30))
            self.assertEqual(options.highlighted, 1)
            self.assertEqual(options.scroll_y, 0)
            self.assertIn("Invoked from this terminal session", options.render_line(0).text)
            await pilot.press("end", "home")
            self.assertEqual(options.scroll_y, 0)
            self.assertEqual(screen.selected_id, "local-0")
            self.assertNotIn(None, app.previews)

    async def test_no_history_has_no_heading(self):
        app = ResumeApp()
        async with app.run_test() as pilot:
            app.screen.set_sessions([session("old", 100), session("new", 200)])
            await pilot.pause()
            options = app.screen.query_one(OptionList)
            self.assertEqual(options.option_count, 2)
            self.assertEqual(options.highlighted, 0)
            self.assertEqual(app.screen.selected_id, "new")
            app.screen.set_sessions([])
            await pilot.pause()
            self.assertEqual(options.option_count, 0)
            self.assertIsNone(options.highlighted)

    def test_identity_resolved_once_per_app(self):
        identity = TerminalIdentity("terminal-v1:key", "system")
        with patch("sos_tui.app.resolve_terminal_identity", return_value=identity) as resolver:
            app = SosApp()
        resolver.assert_called_once_with()
        self.assertEqual(app.terminal_identity, identity)

    async def test_app_transmits_identity_or_omits_it(self):
        for identity in (TerminalIdentity("terminal-v1:key", "system"), None):
            with self.subTest(identity=identity), patch("sos_tui.app.resolve_terminal_identity", return_value=identity):
                app = SosApp()
            with patch.object(app.client, "connect", new=AsyncMock()), \
                 patch.object(app.client, "send", new=AsyncMock()) as send, \
                 patch.object(app.client, "receive", new=AsyncMock(side_effect=[
                     {"type": "integration.configured"}, asyncio.CancelledError
                 ])):
                async with app.run_test() as pilot:
                    await pilot.pause()
                    configure = next(call.args[0] for call in send.call_args_list
                                     if call.args[0]["type"] == "integration.configure")
                    if identity:
                        self.assertEqual(configure["terminalSessionId"], identity.key)
                    else:
                        self.assertNotIn("terminalSessionId", configure)

    async def test_rename_current_session_without_switching(self):
        app = SosApp()
        with patch.object(app, "listen"):
            async with app.run_test() as pilot:
                app.connected = True
                app.client.send = AsyncMock()
                app.session_id = "current"
                screen = app.resume_screen = ResumeScreen("current")
                await app.push_screen(screen)
                screen.set_sessions([session("current", 100)])
                await pilot.press("right", "enter")
                field = app.screen.query_one(Input)
                self.assertEqual(field.value, "current")
                field.value = "  "
                await pilot.press("enter", "escape")
                self.assertIs(app.screen, screen)
                self.assertEqual(app.client.send.call_args.args[0]["type"], "session.preview")
                await pilot.press("enter", "n", "e", "w", "enter")
                request = app.client.send.call_args.args[0]
                self.assertEqual((request["type"], request["sessionId"], request["title"]), ("session.rename", "current", "new"))
                app.handle_event(dict(type="session.renamed", requestId=request["requestId"], sessionId="current", title="new"))
                self.assertEqual(screen.titles["current"], "new")
                self.assertEqual(str(app.query_one("#session-title", Static).render()), "new")
                self.assertFalse(screen.attaching)

    async def test_delete_current_session_detaches_before_deleting_and_refreshes(self):
        app = SosApp()
        with patch.object(app, "listen"):
            async with app.run_test() as pilot:
                app.connected = True
                app.client.send = AsyncMock()
                app.session_id = "current"
                app.resume_screen = ResumeScreen()
                await app.push_screen(app.resume_screen)
                app.resume_screen.set_sessions([session("current", 100)])
                await pilot.press("right", "right", "enter", "right", "enter")
                request = app.client.send.call_args.args[0]
                self.assertEqual(request["type"], "session.new")
                app.handle_event(dict(type="session.reset", requestId=request["requestId"], info={}))
                await pilot.pause()
                self.assertIsNone(app.session_id)
                request = app.client.send.call_args.args[0]
                self.assertEqual((request["type"], request["sessionId"]), ("session.delete", "current"))
                app.handle_event(dict(type="session.deleted", requestId=request["requestId"], sessionId="current"))
                await pilot.pause()
                self.assertEqual(app.client.send.call_args.args[0]["type"], "session.list")

    async def delete_session(self, identity):
        app = SosApp()
        self.enterContext(patch.object(app, "listen"))
        pilot = await self.enterAsyncContext(app.run_test(size=(110, 40)))
        app.connected = True
        app.client.send = AsyncMock()
        app.session_id = "current"
        app.set_mode("slop")
        picker = app.resume_screen = ResumeScreen("current")
        await app.push_screen(picker)
        picker.set_sessions([session(identity, 100)])
        await pilot.press("right", "right", "enter", "right", "enter")

        def sent():
            return app.client.send.call_args.args[0]

        async def reply(kind, **fields):
            app.handle_event(dict(type=kind, requestId=sent()["requestId"], **fields))
            await pilot.pause()

        if identity == "current":
            self.assertEqual(sent()["type"], "session.new")
            await reply("session.reset", info={})
            self.assertEqual(app.mode, "sane")
        self.assertEqual((sent()["type"], sent()["sessionId"]), ("session.delete", identity))
        return app, pilot, sent, reply

    async def test_current_session_cleanup_requires_explicit_mode_change_and_ack(self):
        app, pilot, sent, reply = await self.delete_session("current")
        group = dict(paths=["/repo/a"], cleanup="one")
        await reply("session.deleted", sessionId="current", requiresSlop=True, createdWorktrees=[group])
        self.assertEqual(app.screen.lines[0], "Switch to Slop to review worktrees created by the deleted session?")
        self.assertEqual(app.screen.selected_action, "cancel")
        self.assertEqual(sent()["type"], "session.delete")
        await pilot.press("right", "enter")
        self.assertEqual((sent()["type"], sent()["mode"]), ("mode.set", "slop"))
        self.assertEqual(app.mode, "sane")
        await reply("mode.updated", mode="slop")
        self.assertEqual(app.mode, "slop")
        self.assertEqual(sent(), dict(group, type="worktree.preview", requestId=sent()["requestId"]))
        await pilot.press("escape")
        self.assertIs(app.screen, app.resume_screen)
        self.assertEqual(sent()["type"], "session.list")

    async def test_cancel_mode_change_keeps_worktrees(self):
        app, pilot, sent, reply = await self.delete_session("current")
        await reply("session.deleted", sessionId="current", requiresSlop=True,
                    createdWorktrees=[dict(paths=["/repo/a"], cleanup="one")])
        await pilot.press("enter")
        self.assertEqual(app.mode, "sane")
        self.assertIs(app.screen, app.resume_screen)
        self.assertEqual(sent()["type"], "session.list")
        self.assertFalse(any(c.args[0]["type"].startswith(("mode.", "worktree.")) for c in app.client.send.call_args_list))

    async def test_failed_mode_change_does_not_preview(self):
        app, pilot, sent, reply = await self.delete_session("current")
        await reply("session.deleted", sessionId="current", requiresSlop=True,
                    createdWorktrees=[dict(paths=["/repo/a"], cleanup="one")])
        await pilot.press("right", "enter")
        self.assertEqual(sent()["type"], "mode.set")
        await reply("request.failed", error="Mode unavailable")
        self.assertEqual(app.mode, "sane")
        self.assertIs(app.screen, app.resume_screen)
        self.assertEqual(sent()["type"], "session.list")
        self.assertFalse(any(c.args[0]["type"].startswith("worktree.") for c in app.client.send.call_args_list))

    async def test_deleted_session_offers_each_repository_with_separate_consent(self):
        app, pilot, sent, reply = await self.delete_session("other")
        picker = app.resume_screen
        first = dict(paths=["/repo/a"], cleanup="one")
        second = dict(paths=["/other/b"], cleanup="two")
        await reply("session.deleted", sessionId="other", createdWorktrees=[first, second])
        self.assertEqual(sent(), dict(first, type="worktree.preview", requestId=sent()["requestId"]))
        await reply("worktree.previewed", targets=[dict(path="/repo/a", dirty=False)],
                    conversations=[], requiresLoss=False, confirmation="first")
        self.assertIsInstance(app.screen, WorktreeDeleteScreen)
        self.assertIn("Session deleted. Cancel keeps", app.screen.lines[0])
        self.assertEqual((sent()["type"], sent()["cleanup"]), ("worktree.sizes", "one"))
        old_sizes = sent()["requestId"]
        await pilot.press("enter")  # Default Cancel keeps the first repository.
        self.assertEqual(sent(), dict(second, type="worktree.preview", requestId=sent()["requestId"]))
        await reply("worktree.previewed", targets=[dict(path="/other/b", dirty=True)],
                    conversations=[], requiresLoss=True, confirmation="second")
        self.assertEqual((sent()["type"], sent()["cleanup"]), ("worktree.sizes", "two"))
        app.handle_event(dict(type="worktree.sizes", requestId=old_sizes, sizes={}, scan="old"))
        await reply("worktree.sizes", sizes={"/other/b": 1234567}, scan="next")
        self.assertEqual((sent()["scan"], sent()["cleanup"]), ("next", "two"))
        self.assertIn("2 MB", str(app.screen.size_lines[0][0].content))
        await pilot.press("right", "enter")
        self.assertEqual(app.screen.heading, "Confirm permanent deletion")
        self.assertEqual(sent()["type"], "worktree.sizes")
        await pilot.press("right", "enter")
        self.assertEqual(sent(), dict(second, type="worktree.remove", requestId=sent()["requestId"],
                                      confirmation="second", acceptLoss=True, deleteSessions=False))
        await reply("worktree.deleted", deleted=1)
        self.assertEqual(sent()["type"], "session.list")
        await reply("session.listed", sessions=[])
        self.assertIs(app.screen, picker)
        self.assertFalse(picker.attaching)
        self.assertEqual(app.session_id, "current")
        self.assertEqual([call.args[0]["type"] for call in app.client.send.call_args_list
                          if call.args[0]["type"].startswith("worktree.")],
                         ["worktree.preview", "worktree.sizes", "worktree.preview", "worktree.sizes",
                          "worktree.sizes", "worktree.remove"])

    async def test_parent_resume_opens_persisted_implementation_validation(self):
        from sos_tui.implementation_workspace import ImplementationWorkspace
        app = SosApp()
        with patch.object(app, "listen"):
            async with app.run_test() as pilot:
                app.connected = True
                app.client.send = AsyncMock()
                app.resume_screen = ResumeScreen()
                await app.push_screen(app.resume_screen)
                await app.send_resume_request("session.attach", "discussion")
                request = app.client.send.call_args.args[0]
                info = {"discussion_id": "discussion", "active_implementation_id": "branch",
                        "implementation_view": True, "implementation_execution": True}
                common = {"sessionId": "branch", "requestId": request["requestId"], "messageCount": 0, "info": info}
                app.handle_event(dict(common, type="session.attach_started", page={}, session={
                    "id": "branch", "discussion_id": "discussion", "title": "Implementation", "workspace": app.workspace, "mode": "sane"}))
                await pilot.pause()
                self.assertFalse(any(call.args[0]["type"] == "implementation.state"
                                     for call in app.client.send.call_args_list))
                app.handle_event(dict(common, type="session.attached"))
                await pilot.pause()
                self.assertEqual(app.session_id, "branch")
                self.assertIsNone(app.resume_screen)
                self.assertEqual(app.query_one("#tabs").active, "implement")
                self.assertTrue(app.query_one(ImplementationWorkspace).display)
                self.assertTrue(any(call.args[0]["type"] == "implementation.state" and call.args[0]["sessionId"] == "branch"
                                     for call in app.client.send.call_args_list))

    async def test_live_approval_resolution_waits_for_history_render(self):
        app = SosApp()
        with patch.object(app, "listen"):
            async with app.run_test() as pilot:
                app.connected = True
                app.client.send = AsyncMock()
                await app.send_resume_request("session.attach", "live")
                request_id = app.client.send.call_args.args[0]["requestId"]
                common = {"sessionId": "live", "requestId": request_id, "messageCount": 0}
                approval = {"type": "permission.requested", "permissionId": "p", "callId": "c",
                            "tool": "write", "permission": "write", "details": {}, "sessionId": "live"}
                app.handle_event(dict(common, type="session.attach_started", session={
                    "id": "live", "title": "Live", "workspace": app.workspace, "mode": "slop"}))
                app.handle_event(dict(common, type="session.attached", live={"executing": True, "permission": approval}))
                app.handle_event(dict(approval, type="permission.dismissed"))
                self.assertIsNotNone(app.live_restore_events)
                await app.workers.wait_for_complete()
                await pilot.pause()
                self.assertEqual(app.session_id, "live")
                self.assertTrue(app.busy)
                self.assertIsNone(app.permission_card)
                self.assertIsNone(app.live_restore_events)
                self.assertFalse(any(call.args[0]["type"] == "permission.reply" for call in app.client.send.call_args_list))

    async def test_question_arriving_during_resume_stays_unanswered_in_the_previous_session(self):
        app = SosApp()
        with patch.object(app, "listen"):
            async with app.run_test() as pilot:
                app.connected = True
                app.busy = True
                app.session_id = "old"
                app.client.send = AsyncMock()
                app.resume_screen = ResumeScreen()
                await app.push_screen(app.resume_screen)
                await app.send_resume_request("session.attach", "other")
                request_id = app.switch_request
                app.handle_event({"type": "question.requested", "sessionId": "old", "questionId": "q",
                                  "question": "Pick one", "options": ["One", "Two"]})
                await pilot.pause()
                self.assertIs(app.screen, app.question_screen)

                common = {"sessionId": "other", "requestId": request_id, "messageCount": 0}
                app.handle_event(dict(common, type="session.attach_started", session={
                    "id": "other", "title": "Other", "workspace": app.workspace}))
                app.handle_event(dict(common, type="session.attached"))
                await app.workers.wait_for_complete()
                await pilot.pause()
                self.assertEqual(app.session_id, "other")
                self.assertIsNone(app.question_screen)
                self.assertIsNone(app.resume_screen)
                self.assertFalse(any(call.args[0]["type"].startswith("question.")
                                     for call in app.client.send.call_args_list))

    async def test_disconnect_during_restore_does_not_crash_worker(self):
        app = SosApp()
        with patch.object(app, "listen"):
            async with app.run_test() as pilot:
                app.connected = True
                app.client.send = AsyncMock(side_effect=ConnectionError("Not connected to the daemon"))
                app.restore_session({"session": {"id": "restored", "title": "Restored", "workspace": app.workspace},
                                           "messages": [], "messageCount": 0, "page": {}})
                await app.workers.wait_for_complete()
                await pilot.pause()
                self.assertEqual(app.session_id, "restored")
                self.assertFalse(app.history_loads)
                self.assertIn("Not connected to the daemon", app.query_one("#message").placeholder)
                app.client.send.assert_awaited_once()

    async def test_implementation_metadata_never_requests_missing_or_previous_session(self):
        from sos_tui.implementation_workspace import ImplementationWorkspace
        app = SosApp()
        with patch.object(app, "listen"):
            async with app.run_test() as pilot:
                app.connected = True
                app.client.send = AsyncMock()
                app.runtime_info.update({"discussion_id": "discussion", "active_implementation_id": "branch",
                                         "implementation_view": True, "implementation_execution": True})
                await app.implementation.sync()
                await pilot.pause()
                app.client.send.assert_not_awaited()
                app.session_id = "previous-discussion"
                app.switch_request = "attach-branch"
                await app.implementation.sync()
                await pilot.pause()
                app.client.send.assert_not_awaited()
                app.session_id = "branch"
                app.switch_request = None
                await app.implementation.sync()
                await pilot.pause()
                requests = [call.args[0] for call in app.client.send.call_args_list]
                self.assertEqual(len(requests), 1)
                self.assertEqual(requests[0]["sessionId"], "branch")
                self.assertEqual(requests[0]["type"], "implementation.state")
                self.assertEqual(app.query_one(ImplementationWorkspace).session_id, "branch")
