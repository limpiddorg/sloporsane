import unittest
from unittest.mock import AsyncMock, patch

from sos_tui.app import SosApp
from sos_tui.history_viewport import HistoryViewport
from sos_tui.message_input import MessageInput
from sos_tui.subsessions import SubsessionDrawer, SubsessionReader


class SubsessionTest(unittest.IsolatedAsyncioTestCase):
    async def test_live_read_and_back_do_not_change_parent(self):
        app = SosApp()
        prompt = {'role': 'user', 'id': 'sub_1_0_parent', 'content': [{'type': 'text', 'text': 'Find it'}]}
        reply = {'role': 'assistant', 'id': 'reply', 'content': [{'type': 'text', 'text': 'Found it'}]}
        history = AsyncMock(side_effect=[{'purpose': 'subsession', 'groupId': 'sub_1', 'messages': records}
                                         for records in ([prompt], [reply])])
        with patch.object(app, 'listen'), patch.object(app.history_window, 'request', history):
            async with app.run_test(size=(100, 38)) as pilot:
                app.session_id = 'main'
                app.history_window.session_id = 'main'
                app.display_message(dict(prompt, id='parent'))
                app.display_message({'id': 'tools', 'role': 'assistant', 'content': [{'type': 'tool_call',
                    'toolName': 'create_subsession', 'callId': 'a', 'arguments': {'name': 'Inspection'}}]})
                await pilot.pause()
                chat = app.query_one(HistoryViewport)
                self.assertFalse(chat.query(SubsessionDrawer))

                def update(running, count):
                    metrics = {'duration_ms': 10000, 'messages': count, 'running': running}
                    app.handle_event({'type': 'subsessions.updated', 'sessionId': 'main', 'subsessions': dict(metrics,
                        turn='parent', items=[dict(metrics, id='sub_1', name='Inspection', revision=count)])})

                update(True, 1)
                await pilot.pause()
                drawer = chat.query_one(SubsessionDrawer)
                await pilot.click(drawer.toggle)
                await pilot.pause()
                self.assertTrue(drawer.body.display)
                await pilot.click('SubsessionDrawer Button')
                await pilot.pause()
                reader = app.screen
                self.assertIsInstance(reader, SubsessionReader)
                self.assertFalse(reader.query(MessageInput))
                self.assertEqual(reader.chat.rendered_records, [prompt])
                update(False, 2)
                await pilot.pause()
                self.assertEqual(reader.chat.rendered_records, [prompt, reply])
                self.assertEqual(history.call_args.kwargs['offset'], 1)
                await pilot.press('escape')
                self.assertIs(app.query_one(HistoryViewport), chat)
                self.assertTrue(drawer.body.display)
                self.assertIn('1 subsession • 10s • 2 messages', drawer.toggle.render().plain)
