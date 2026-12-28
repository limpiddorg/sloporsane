"""One next-turn slot, including compatibility with local-only queues."""

import asyncio
from contextlib import nullcontext
import os
from pathlib import Path
import subprocess
import threading
import unittest
from unittest.mock import AsyncMock, patch
from confirmation_fixture import confirmation_input

from sos_tui.app import SosApp
from sos_tui.config import MISC_MD
from sos_tui.history_viewport import HistoryViewport
from sos_tui.message_input import MessageInput
from sos_tui.confirmation_bar import ConfirmationBar
from sos_tui.queued_message import QueuedMessage
from sos_tui.tool_view import ToolView
from sos_tui.user_message import UserMessage


class MessageQueueTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.app = SosApp()
        self.enterContext(patch.object(self.app, "listen"))
        self.pilot = await self.enterAsyncContext(self.app.run_test(size=(90, 28)))
        self.app.connected = True
        self.app.session_id = "s"
        self.app.history_window.session_id = "s"
        self.app.client.send = AsyncMock()
        self.entry = self.app.query_one(MessageInput)
        self.entry.disabled = False
        self.entry.focus()
        self.viewport = self.app.query_one(HistoryViewport)
        self.app.busy = True
        self.app.display_live_messages([{"id": "current", "role": "user", "content": [{"type": "text", "text": "Current turn"}]}])
        await self.settle()

    async def settle(self):
        await self.app.workers.wait_for_complete()
        await self.pilot.pause()

    async def enqueue(self, text):
        self.entry.text = text
        await self.app.on_message_input_submitted(MessageInput.Submitted(text))
        await self.settle()

    def assistant(self, id, content):
        self.app.handle_event({"type": "provider.message_arrived", "messages": [
            {"id": id, "role": "assistant", "content": content}]})

    async def accept_retractable(self):
        self.app.busy = False
        self.app.set_mode("slop")
        await self.enqueue("Retract me")
        send = self.app.client.send.call_args.args[0]
        self.assertTrue(send["retractable"])
        self.app.handle_event({"type": "message.accepted", "requestId": send["requestId"],
                               "session": {"id": "s", "title": "Chat"}, "retractMs": 4600})
        self.app.handle_event({"type": "harness.message_arrived", "messages": [
            {"id": "u", "role": "user", "content": [{"type": "text", "text": send["text"]}]}]})
        await self.settle()

    async def test_retract_after_completion_removes_only_latest_turn(self):
        await self.accept_retractable()
        self.assistant("answer", [{"type": "text", "text": "Finished"}])
        self.app.handle_event({"type": "execution.completed"})
        await self.settle()
        self.assertIn("Undo ·", str(self.app.retractable.label))
        await self.pilot.press("f6", "f6")
        self.assertEqual(self.app.client.send.await_count, 2)
        undo = self.app.client.send.call_args.args[0]
        self.app.handle_event({"type": "message.retracted", "sessionId": "s", "messageId": "u", "requestId": undo["requestId"]})
        await self.settle()
        self.assertEqual(self.entry.text, "Retract me")
        self.assertEqual([w.text for w in self.app.query(UserMessage)], ["Current turn"])
        self.assertEqual([r["id"] for r, _ in self.viewport.rendered], ["current", "current/activity/0"])
        self.assertEqual(self.viewport.quote_source, "")
        self.assertEqual(self.app.history_window.page["last"], "current")

    async def test_retract_expires_and_peer_ack_never_restores_my_draft(self):
        await self.accept_retractable()
        with patch("sos_tui.app.monotonic", return_value=self.app.retractable.deadline):
            self.app.update_retraction()
        await self.pilot.press("f6")
        self.app.client.send.assert_awaited_once()
        self.assertFalse(self.app.query(".undo-send"))
        self.entry.text = "New draft"
        self.app.handle_event({"type": "message.retracted", "sessionId": "s", "messageId": "u"})
        await self.settle()
        self.assertFalse(self.app.busy)
        self.assertEqual(self.entry.text, "New draft")

    async def test_retraction_failure_preserves_turn_and_new_draft(self):
        await self.accept_retractable()
        self.entry.text = "New draft"
        await self.pilot.press("f6")
        self.app.handle_event({"type": "request.failed", "requestId": self.app.retractable.request_id, "error": "Expired"})
        await self.settle()
        self.assertEqual(self.entry.text, "New draft")
        self.assertTrue(self.app.busy)
        self.assertFalse(self.app.query(".undo-send"))
        self.assertEqual(len(self.app.query(UserMessage)), 2)

    async def test_implementation_chat_does_not_offer_retraction(self):
        self.app.busy = False
        self.app.runtime_info["implementation_view"] = True
        await self.enqueue("Revise plan")
        request = self.app.client.send.call_args.args[0]
        self.assertNotIn("retractable", request)
        self.app.handle_event({"type": "message.accepted", "requestId": request["requestId"],
                               "session": {"id": "s", "title": "Plan"}, "retractMs": 5000})
        self.assertIsNone(self.app.retractable)

    async def accept_turn(self, token, session="s", kind="message.accepted"):
        self.app.busy = False
        await self.enqueue("Start")
        request = self.app.pending_request
        self.app.handle_event({"type": kind, "requestId": request, "steeringToken": token,
                               "session": {"id": session, "title": "Chat"}})
        self.app.handle_event({"type": "harness.message_arrived", "messages": [
            {"id": request, "role": "user", "content": [{"type": "text", "text": "Start"}]}]})
        return request

    async def attach(self, session, turn, *, automatic=False):
        await self.app.send_resume_request("session.attach", session, automatic=automatic)
        sent = self.app.client.send.call_args.args[0]
        common = {"requestId": sent["requestId"], "sessionId": session, "messageCount": 0}
        self.app.handle_event(dict(common, type="session.attach_started", session={
            "id": session, "title": "Chat", "workspace": self.app.workspace}))
        self.app.handle_event(dict(common, type="session.attached", live={"executing": bool(turn), "turnRequestId": turn}))
        await self.settle()
        return sent.get("steeringToken")

    async def test_private_turn_tokens_survive_navigation_but_only_attach_to_their_own_daemon_and_session(self):
        first = await self.accept_turn("a" * 64, kind="session.created")
        await self.app.reset_session({"info": {}}).wait()
        second = await self.accept_turn("b" * 64, "other", "session.created")
        await self.app.send_resume_request("session.preview", "s")
        self.assertNotIn("steeringToken", self.app.client.send.call_args.args[0])
        with patch.object(self.app.client, "endpoint", "wss://another/sos"):
            self.assertIsNone(await self.attach("s", first))
        self.assertEqual(await self.attach("s", first), "a" * 64)
        self.assertEqual(await self.attach("other", second), "b" * 64)
        self.assertEqual(await self.attach("s", "different"), "a" * 64)
        self.assertIsNone(await self.attach("s", "different", automatic=True))
        self.assertEqual(await self.attach("other", ""), "b" * 64)
        self.assertIsNone(await self.attach("other", ""))

    async def test_sender_token_expires_on_terminal_events_and_never_comes_from_observer_events(self):
        for kind in ("execution.completed", "execution.cancelled", "execution.failed", "message.retracted"):
            with self.subTest(kind=kind):
                turn = await self.accept_turn("c" * 64)
                self.app.handle_event({"type": kind, "sessionId": "s", "messageId": turn})
                self.assertIsNone(await self.attach("s", ""))
        turn = await self.accept_turn("d" * 64)
        self.app.handle_event({"type": "message.accepted", "turnRequestId": turn, "steeringToken": "a" * 64,
                               "session": {"id": "s", "title": "Shared"}})
        self.assertIsNone(await self.attach("s", turn))
        turn = await self.accept_turn("not-a-token")
        self.assertIsNone(await self.attach("s", turn))

    async def test_only_a_private_continuation_replaces_the_turn_token(self):
        self.app.client.info["message_queue"] = True
        for kind in ("execution.completed", "message.queued", "message.queue_changed"):
            with self.subTest(kind=kind):
                turn = await self.accept_turn("e" * 64)
                self.assertEqual(await self.attach("s", turn, automatic=True), "e" * 64)
                await self.enqueue("Follow-up")
                queued = self.app.client.send.call_args.args[0]
                self.assertNotIn("steeringToken", queued)
                self.assertEqual(queued["afterRequestId"], turn)
                revision = queued["requestId"]
                if kind == "execution.completed":
                    self.app.handle_event({"type": "message.queued", "requestId": revision})
                else:
                    self.app.handle_event({"type": "execution.completed", "sessionId": "s"})
                event = {"type": kind, "continued": revision, "sessionId": "s", "steeringToken": "f" * 64}
                if kind == "message.queued":
                    event["requestId"] = revision
                self.app.handle_event(event)
                self.assertTrue(self.app.busy)
                self.assertIsNone(self.app.queued_message)
                self.assertEqual(self.entry.text, "")
                self.assertEqual(await self.attach("s", revision), "f" * 64)
                self.app.handle_event({"type": "execution.completed", "sessionId": "s", "continued": "peer"})
                self.assertIsNone(await self.attach("s", "peer"))

    async def test_steering_starts_separate_activity_without_another_turn(self):
        first = self.app.running_activity
        self.app.client.info["message_queue"] = True
        self.app.turn_request_id = "current"
        await self.enqueue("Steer")
        self.app.handle_event({"type": "message.queued", "requestId": self.app.queued_message.queue_id})
        self.app.handle_event({"type": "message.queue_changed", "sessionId": "s"})
        self.app.handle_event({"type": "harness.message_arrived", "messages": [
            {"id": "steer_1", "role": "user", "content": [{"type": "text", "text": "Steer"}]}]})
        self.assistant("tool", [{"type": "tool_call", "toolName": "read", "callId": "r", "arguments": {"filePath": "a"}}])
        await self.settle()
        self.assertIsNone(self.app.queued_message)
        self.assertEqual(self.app.running_activity.group_id, "steer_1/activity/0")
        self.assertEqual(self.app.running_activity.toggle.step_count, 1)
        self.assertIsNone(first.toggle.started_at)
        self.assertTrue(self.app.busy)
        self.assertEqual(self.app.turn_request_id, "current")
        self.assertEqual(self.entry.text, "")
        self.app.client.send.assert_awaited_once()

    async def test_background_bash_result_follows_response_to_pending_without_a_new_call_or_turn(self):
        self.app.client.info["message_queue"] = True
        self.app.turn_request_id = "current"
        arguments = {"command": "printf 'Début : '; date +%T; sleep 30; printf 'Fin : '; date +%T",
                     "mainCommand": "sleep", "timeout": 40000}
        self.assistant("call", [{"type": "tool_call", "toolName": "bash", "callId": "shell", "arguments": arguments}])
        self.app.handle_event({"type": "execution.command_slow", "callId": "shell"})
        await self.enqueue("Hello tu reçois ?")
        self.app.handle_event({"type": "message.queued", "requestId": self.app.queued_message.queue_id})
        self.app.handle_event({"type": "harness.message_arrived", "messages": [
            {"role": "tool", "content": [{"type": "tool_result", "callId": "shell", "isError": False,
                "output": "still running", "metadata": {"background_job": "123"}}]}]})
        self.app.handle_event({"type": "message.queue_changed", "sessionId": "s"})
        self.app.handle_event({"type": "harness.message_arrived", "messages": [
            {"id": "steer_1", "role": "user", "content": [{"type": "text", "text": "Hello tu reçois ?"}]}]})
        self.assistant("reply", [{"type": "text", "text": "Yes, the command is still running."}])
        await self.settle()
        previous = self.app.running_activity
        self.assertEqual(previous.toggle.waiting_processes, {"background_123"})
        output = "Début : 02:05:39\nFin : 02:06:09"
        self.app.handle_event({"type": "harness.message_arrived", "messages": [
            {"id": "background_123", "role": "system", "content": [{"type": "text", "text": output}],
             "background_result": {"toolName": "bash", "callId": "shell", "arguments": arguments,
                                   "metadata": {"background_result": True, "exit": 0}, "isError": False}}]})
        await self.settle()
        final = self.app.running_activity
        self.assertFalse(previous.toggle.wait_status.display)
        self.assertFalse(final.toggle.waiting_processes)
        self.assertEqual([r["id"] for r, _ in self.viewport.rendered], [
            "current", "current/activity/0", "steer_1", "steer_1/activity/0", "reply", "background_123/activity/0"])
        self.assertEqual([w.text for w in self.app.query(UserMessage)], ["Current turn", "Hello tu reçois ?"])
        original, result = self.app.query(ToolView)
        self.assertEqual(original.title_text().plain, "bash · Moved to background • sleep")
        self.assertIs(final.query_one(ToolView), result)
        self.assertTrue(result.collapsed)
        self.assertEqual(result.title_text().plain, "bash · Finished in background • sleep · Exit code 0")
        self.assertEqual(result.result["output"], output)
        self.assertEqual((final.toggle.step_count, final.toggle.model_call_count), (0, 0))
        self.assertFalse(self.app.pending_tools)
        self.assertTrue(self.app.busy)
        self.assertEqual(self.app.turn_request_id, "current")
        self.app.client.send.assert_awaited_once()

    async def test_shared_turn_blocks_queue_and_send_without_losing_draft(self):
        self.app.client.info["message_queue"] = True
        self.app.busy = False
        self.app.handle_event({"type": "message.accepted", "turnRequestId": "other-turn",
                               "session": {"id": "s", "title": "Shared"}, "info": {"send_wait_ms": 10000}})
        self.assertTrue(self.app.busy)
        self.assertEqual(self.app.turn_request_id, "other-turn")
        notice = self.app.active_info_bar().query_one(ConfirmationBar)
        self.assertTrue(notice.display)
        await self.enqueue("Keep typing")
        self.assertIsNone(self.app.queued_message)
        self.assertEqual(self.entry.text, "Keep typing")
        self.app.handle_event({"type": "execution.completed", "info": {"send_wait_ms": 4000}})
        await self.enqueue("Still editing")
        self.assertFalse(self.entry.disabled)
        self.assertEqual(self.entry.text, "Still editing")
        self.app.client.send.assert_not_awaited()
        with patch("sos_tui.app.monotonic", return_value=self.app.send_deadline):
            self.app.update_send_wait()
            self.assertFalse(notice.display)
            await self.app.on_message_input_submitted(MessageInput.Submitted(self.entry.text))
        self.app.client.send.assert_awaited_once()
        self.assertEqual(self.app.client.send.call_args.args[0]["text"], "Still editing")

    async def test_other_peer_queue_updates_are_not_local_submissions(self):
        self.entry.text = "My draft"
        self.app.handle_event({"type": "message.queue_changed", "sessionId": "s", "queued": {
            "requestId": "follow-up", "text": "Shared pending", "images": [], "interpretCommands": True}})
        await self.settle()
        self.assertEqual(self.app.queued_message.queue_id, "follow-up")
        self.app.handle_event({"type": "message.queue_changed", "sessionId": "s"})
        await self.settle()
        self.assertIsNone(self.app.queued_message)
        self.assertEqual(self.entry.text, "My draft")
        self.app.client.send.assert_not_awaited()

    async def test_concurrent_queue_edit_restores_only_my_unsent_part(self):
        self.app.client.info["message_queue"] = True
        def revision(identifier, text):
            self.app.handle_event({"type": "message.queue_changed", "sessionId": "s", "queued": {
                "requestId": identifier, "text": text, "images": [], "interpretCommands": True}})
        revision("first", "Pending")
        await self.enqueue("My addition")
        request = self.app.queued_message.queue_id
        revision("other", "Pending\nTheir addition")
        self.app.handle_event({"type": "request.failed", "code": "send_cooldown", "requestId": request,
                               "info": {"send_wait_ms": 9900}})
        self.assertEqual(self.entry.text, "My addition")
        self.assertEqual(self.app.queued_message.text, "Pending\nTheir addition")

    async def test_concurrent_send_with_the_same_id_preserves_draft_and_shared_turn(self):
        self.app.busy = False
        await self.enqueue("My message")
        request = self.app.pending_request
        self.assertIsNotNone(request)
        self.entry.text = "Next draft"
        self.app.handle_event({"type": "message.accepted", "turnRequestId": request,
                               "session": {"id": "s", "title": "Shared"}, "info": {"send_wait_ms": 10000}})
        self.app.handle_event({"type": "request.failed", "code": "send_cooldown", "requestId": request})
        self.assertTrue(self.app.busy)
        self.assertIsNone(self.app.pending_request)
        self.assertEqual(self.entry.text, "My message\n\nNext draft")

    async def test_daemon_handoff_never_publishes_idle_or_resends(self):
        self.app.client.info["message_queue"] = True
        self.app.turn_request_id = "current"
        self.app.observe_session("s")
        await self.enqueue("First")
        first = self.app.client.send.call_args.args[0]
        self.assertEqual((first["type"], first["sessionId"], first["afterRequestId"]), ("message.queue", "s", "current"))
        self.app.handle_event({"type": "message.queued", "requestId": first["requestId"]})
        await self.enqueue("Late append")
        self.assertEqual(self.app.client.send.call_args.args[0]["previousQueueId"], first["requestId"])
        self.entry.text = "Draft"
        with patch.object(self.app.session_events, "server", object()), patch.object(self.app.session_events, "publish") as publish:
            self.app.handle_event({"type": "execution.completed", "sessionId": "s", "continued": first["requestId"]})
            await self.settle()
            self.assertTrue(publish.called)
            self.assertTrue(all(call.args[0]["busy"] for call in publish.call_args_list))
        self.assertIsNone(self.app.queued_message)
        self.assertEqual(self.entry.text, "Late append\nDraft")
        self.assertEqual(self.app.client.send.await_count, 2)

    async def test_completion_clears_confirmed_pending_without_waiting_for_a_stale_append(self):
        self.app.client.info["message_queue"] = True
        self.app.turn_request_id = "current"
        await self.enqueue("First")
        self.app.handle_event({"type": "message.queued", "requestId": self.app.queued_message.queue_id})
        await self.enqueue("Late append")
        late = self.app.queued_message.queue_id
        self.app.handle_event({"type": "execution.completed", "sessionId": "s"})
        self.app.handle_event({"type": "request.failed", "requestId": late, "error": "The pending message has changed"})
        await self.settle()
        self.assertFalse(self.app.busy)
        self.assertFalse(self.app.query(QueuedMessage))
        self.assertEqual(self.entry.text, "Late append")
        self.assertEqual(self.app.client.send.await_count, 2)

    async def test_recall_waits_for_daemon_acknowledgement(self):
        self.app.client.info["message_queue"] = True
        await self.enqueue("Recall me")
        request_id = self.app.queued_message.queue_id
        await self.app.action_request_cancel()
        recall = self.app.client.send.call_args.args[0]
        self.assertEqual((recall["type"], recall["previousQueueId"]), ("message.unqueue", request_id))
        self.assertEqual(self.entry.text, "")
        self.app.handle_event({"type": "message.unqueued", "requestId": recall["requestId"]})
        self.assertEqual(self.entry.text, "Recall me")
        self.assertIsNone(self.app.queued_message)

    async def test_completion_crossing_queue_submission_waits_for_daemon(self):
        self.app.client.info["message_queue"] = True
        self.app.turn_request_id = "current"
        await self.enqueue("In flight")
        request_id = self.app.queued_message.queue_id
        self.app.handle_event({"type": "execution.completed"})
        self.assertTrue(self.app.busy)
        self.app.handle_event({"type": "message.queued", "requestId": request_id, "continued": request_id})
        await self.settle()
        self.assertIsNone(self.app.queued_message)
        self.assertTrue(self.app.busy)
        self.app.client.send.assert_awaited_once()

    async def test_submissions_merge_into_one_literal_blue_pending_block(self):
        await self.enqueue("First [bold] literal")
        queued = self.app.queued_message
        await self.enqueue("Second line")
        self.assertIs(self.app.queued_message, queued)
        self.assertEqual(queued.text, "First [bold] literal\nSecond line")
        self.assertEqual(queued.content.plain, "[Pending]\nFirst [bold] literal\nSecond line")
        self.assertEqual(queued.content.spans[0].style, MISC_MD)
        self.assertEqual(len(self.app.query(QueuedMessage)), 1)
        self.assertIs(self.viewport.children[-1], queued)
        self.assertEqual(self.entry.text, "")
        self.assertEqual(len(self.app.query(UserMessage)), 1)
        self.assertNotIn(queued, self.viewport.message_ids)
        self.app.client.send.assert_not_awaited()

    async def test_all_intermediate_content_stays_before_pending_until_terminal_event(self):
        await self.enqueue("Next turn")
        queued = self.app.queued_message
        for index in range(3):
            self.assistant(f"text-{index}", [{"type": "text", "text": f"Intermediate {index}"}])
            self.assistant(f"tool-{index}", [{"type": "tool_call", "toolName": "read", "callId": str(index),
                                             "arguments": {"filePath": "file.txt"}}])
            self.app.handle_event({"type": "harness.message_arrived", "messages": [{"role": "tool", "content": [
                {"type": "tool_result", "callId": str(index), "output": "Tool error", "isError": True}]}]})
            await self.settle()
            self.assertIs(self.viewport.children[-1], queued)
            self.app.client.send.assert_not_awaited()
        self.assistant("final", [{"type": "text", "text": "Final answer"}])
        await self.settle()
        self.app.client.send.assert_not_awaited()
        self.app.handle_event({"type": "execution.completed"})
        await self.settle()
        self.app.client.send.assert_awaited_once()
        self.assertEqual(self.app.client.send.call_args.args[0]["text"], "Next turn")
        self.assertEqual(len(self.app.query(QueuedMessage)), 0)

    async def test_send_uses_current_mode_preserves_new_draft_and_reuses_echo(self):
        await self.enqueue("One")
        await self.enqueue("Two")
        self.entry.text = "Unsent next draft"
        self.app.set_mode("slop")
        self.app.handle_event({"type": "execution.completed"})
        self.app.dispatch_queued_message()  # A second scheduling attempt cannot send it again.
        await self.settle()
        self.app.client.send.assert_awaited_once()
        request = self.app.client.send.call_args.args[0]
        self.assertEqual((request["type"], request["text"], request["mode"]), ("message.send", "One\nTwo", "slop"))
        self.assertNotIn("retractable", request)
        self.assertEqual(self.entry.text, "Unsent next draft")
        preview = self.app.pending_turn.user
        self.app.handle_event({"type": "message.accepted", "requestId": request["requestId"], "session": {"id": "s", "title": "Chat"}})
        self.app.handle_event({"type": "harness.message_arrived", "messages": [
            {"id": "next", "role": "user", "content": [{"type": "text", "text": "One\nTwo"}]}]})
        await self.settle()
        self.assertEqual(len(self.app.query(UserMessage)), 2)
        self.assertIs(list(self.app.query(UserMessage))[-1], preview)
        self.assertEqual(preview.mode, "slop")
        self.assertEqual(self.entry.text, "Unsent next draft")

    async def test_completion_before_pending_has_painted_still_sends_one_merged_message(self):
        await self.app.on_message_input_submitted(MessageInput.Submitted("One"))
        await self.app.on_message_input_submitted(MessageInput.Submitted("Two"))
        self.app.handle_event({"type": "execution.completed"})
        await self.settle()
        self.app.client.send.assert_awaited_once()
        self.assertEqual(self.app.client.send.call_args.args[0]["text"], "One\nTwo")
        self.assertEqual(len(self.app.query(QueuedMessage)), 0)
        self.assertEqual(len(self.app.query(UserMessage)), 2)

    async def test_submission_after_dispatch_is_queued_for_the_following_turn(self):
        await self.enqueue("Next turn")
        self.app.handle_event({"type": "execution.completed"})
        await self.app.on_message_input_submitted(MessageInput.Submitted("Following turn"))
        await self.settle()
        self.app.client.send.assert_awaited_once()
        self.assertEqual(self.app.client.send.call_args.args[0]["text"], "Next turn")
        self.assertEqual(self.app.queued_message.text, "Following turn")
        self.assertIs(self.viewport.children[-1], self.app.queued_message)

    @confirmation_input()
    async def test_escape_restores_pending_and_requires_two_fresh_escapes_to_cancel(self):
        await self.enqueue("Pending one")
        await self.enqueue("Pending two")
        self.entry.text = "Current draft"
        await self.app.request_execution_cancel()
        await self.pilot.press("escape")
        self.assertEqual(self.entry.text, "Pending one\nPending two\nCurrent draft")
        self.assertIsNone(self.app.queued_message)
        self.assertIsNone(self.app.cancel_deadline)
        self.assertIsNone(self.app.query_one(ConfirmationBar).kind)
        self.assertTrue(self.app.busy)
        self.app.client.send.assert_not_awaited()
        await self.pilot.press("escape")
        self.app.client.send.assert_not_awaited()
        self.assertEqual(self.app.query_one(ConfirmationBar).kind, "cancel")
        await self.pilot.press("escape")
        self.assertEqual(self.app.client.send.call_args.args[0]["type"], "execution.cancel")

    async def test_execution_error_or_cancellation_restores_queue_without_sending(self):
        for kind in ("execution.failed", "execution.cancelled"):
            with self.subTest(kind=kind):
                self.app.busy = True
                await self.enqueue("Queued")
                self.entry.text = "Draft"
                self.app.handle_event({"type": kind, "error": "Stopped"})
                await self.settle()
                self.assertEqual(self.entry.text, "Queued\nDraft")
                self.assertIsNone(self.app.queued_message)
                self.assertFalse(self.app.busy)
                self.app.client.send.assert_not_awaited()

    async def test_refused_initial_send_preserves_original_queue_and_draft_in_order(self):
        self.app.pending_text = "Original send"
        self.app.pending_request = "request"
        await self.enqueue("Queued")
        self.entry.text = "Draft"
        self.app.handle_event({"type": "request.failed", "requestId": "request", "error": "Rejected"})
        await self.settle()
        self.assertEqual(self.entry.text, "Original send\n\nQueued\nDraft")
        self.assertIsNone(self.app.queued_message)
        self.app.client.send.assert_not_awaited()

    async def test_failed_automatic_send_restores_text_and_preserves_new_draft(self):
        await self.enqueue("Queued")
        self.entry.text = "Draft"
        self.app.client.send.side_effect = OSError("Disconnected")
        self.app.handle_event({"type": "execution.completed"})
        await self.settle()
        self.assertEqual(self.entry.text, "Queued\n\nDraft")
        self.assertFalse(self.app.busy)
        self.assertIsNone(self.app.pending_turn)
        self.assertEqual(len(self.app.query(UserMessage)), 1)

    async def test_pending_survives_page_replacement_and_is_not_a_historical_message(self):
        await self.enqueue("Queued")
        queued = self.app.queued_message
        old = {"session": {"id": "s"}, "page": {"hasNewer": True}, "messages": [
            {"id": "old", "role": "user", "content": [{"type": "text", "text": "Old turn"}]}]}
        await self.viewport.replace(old, "before")
        await self.pilot.pause()
        self.assertTrue(queued.is_attached)
        self.assertFalse(queued.display)
        await self.viewport.replace({**old, "page": {"hasNewer": False}}, "after")
        await self.pilot.pause()
        self.assertTrue(queued.display)
        self.assertIs(self.viewport.children[-1], queued)
        self.assertNotIn(queued, self.viewport.message_ids)
        self.assertNotIn(queued, [widget for _, widget in self.viewport.rendered])

    async def test_completion_waits_for_navigation_and_escape_can_still_retract(self):
        await self.enqueue("Queued")
        self.app.history_rendering = True
        self.app.handle_event({"type": "execution.completed"})
        self.assertTrue(self.app.queued_ready)
        self.app.client.send.assert_not_awaited()
        await self.app.action_request_cancel()
        self.app.history_rendering = False
        self.app.dispatch_queued_message()
        await self.settle()
        self.assertEqual(self.entry.text, "Queued")
        self.assertIsNone(self.app.queued_message)
        self.app.client.send.assert_not_awaited()

    async def test_completion_during_navigation_dispatches_when_the_page_is_ready(self):
        await self.enqueue("Queued")
        entered, release = asyncio.Event(), asyncio.Event()
        async def navigate(*args, **kwargs):
            entered.set()
            await release.wait()
            return {"session": {"id": "s"}, "page": {"hasNewer": False}, "messages": [
                {"id": "current", "role": "user", "content": [{"type": "text", "text": "Current turn"}]}]}
        with patch.object(self.app.history_window, "navigate", navigate):
            navigating = asyncio.create_task(self.app.load_history_page("before"))
            try:
                await asyncio.wait_for(entered.wait(), 2)
                self.entry.text = "Unsent draft"
                self.app.handle_event({"type": "execution.completed"})
                self.app.client.send.assert_not_awaited()
            finally:
                release.set()
                self.assertTrue(await navigating)
        await self.settle()
        self.app.client.send.assert_awaited_once()
        self.assertEqual(self.app.client.send.call_args.args[0]["text"], "Queued")
        self.assertEqual(self.entry.text, "Unsent draft")

    async def test_queue_is_not_evicted_with_old_history_widgets(self):
        await self.enqueue("Queued")
        queued = self.app.queued_message
        self.viewport.WINDOW_SIZE = 2
        for index in range(4):
            self.assistant(str(index), [{"type": "text", "text": f"Intermediate {index}"}])
            await self.settle()
        self.assertTrue(queued.is_attached)
        self.assertIs(self.viewport.children[-1], queued)
        self.assertEqual(len(self.viewport.message_ids), 2)
        self.assertIs(self.app.queued_message, queued)

    async def test_slash_commands_are_not_queued(self):
        await self.enqueue("/new")
        self.assertEqual(self.entry.text, "/new")
        self.assertIsNone(self.app.queued_message)
        self.app.client.send.assert_awaited_once()
        self.assertEqual(self.app.client.send.call_args.args[0]["type"], "session.new")

    async def test_enter_while_a_permission_reply_is_pending_does_not_queue_the_draft(self):
        self.app.handle_event({"type": "permission.requested", "permissionId": "p", "callId": "c",
                               "permission": "edit", "tool": "write", "patterns": ["file.txt"]})
        self.app.permission_card.waiting = True
        await self.enqueue("Keep this draft")
        self.assertEqual(self.entry.text, "Keep this draft")
        self.assertIsNone(self.app.queued_message)
        self.app.client.send.assert_not_awaited()
        self.app.handle_event({"type": "permission.dismissed", "permissionId": "p"})
        await self.enqueue("Keep this draft")
        self.assertEqual(self.app.queued_message.text, "Keep this draft")

    async def test_completion_during_external_edit_sends_queue_without_overwriting_editor(self):
        await self.enqueue("Queued")
        self.entry.text = "New draft in editor"
        entered, release = threading.Event(), threading.Event()
        def editor(command, **kwargs):
            entered.set()
            release.wait(timeout=5)
            Path(command[-1]).write_text("Edited draft", encoding="utf-8")
            return subprocess.CompletedProcess(command, 0)
        with patch.dict(os.environ, {"EDITOR": "test-editor"}), patch.object(self.app, "suspend", side_effect=nullcontext), \
                patch("sos_tui.app.subprocess.run", side_effect=editor):
            editing = asyncio.create_task(self.app.action_edit_external())
            try:
                self.assertTrue(await asyncio.to_thread(entered.wait, 2))
                self.app.handle_event({"type": "execution.completed"})
                for _ in range(100):
                    if self.app.client.send.await_count:
                        break
                    await asyncio.sleep(0.01)
                self.app.client.send.assert_awaited_once()
                self.assertEqual(self.app.client.send.call_args.args[0]["text"], "Queued")
                self.assertFalse(editing.done())
            finally:
                release.set()
                await asyncio.wait_for(editing, 3)
        await self.settle()
        self.assertEqual(self.entry.text, "Edited draft")
