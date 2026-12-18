import unittest
from unittest.mock import AsyncMock, patch

from sos_tui.app import SosApp
from sos_tui.history_viewport import HistoryViewport
from sos_tui.message_input import MessageInput
from sos_tui.subsessions import SubsessionDrawer, SubsessionReader, SubsessionSettings


class SubsessionTest(unittest.IsolatedAsyncioTestCase):
    async def test_toggle_hides_depth_without_discarding_it(self):
        app = SosApp()
        with patch.object(app, 'listen'), patch.object(app.client, 'send', AsyncMock()) as send:
            async with app.run_test(size=(90, 30)) as pilot:
                app.connected = True
                app.runtime_info.update(subsessions_enabled=True, max_subsession_depth=1)
                await app.open_settings_command('/subsessions', app.query_one(MessageInput))
                await pilot.pause()
                screen = app.screen
                self.assertIsInstance(screen, SubsessionSettings)
                screen.depth.value = '0'
                await pilot.click('SubsessionSettings Button')
                send.assert_not_awaited()
                screen.depth.value = '42'
                await pilot.click(screen.toggle)
                self.assertFalse(screen.query_one('#depth-row').display)
                await pilot.click(screen.toggle)
                self.assertTrue(screen.query_one('#depth-row').display)
                screen.depth.focus()
                await pilot.press('enter')
                self.assertEqual(send.call_args.args[0], {'type': 'subsessions.configure', 'requestId': screen.request_id,
                                                         'enabled': True, 'max_depth': 42})
                app.handle_event({'type': 'subsessions.configured', 'requestId': screen.request_id,
                                  'info': {'subsessions_enabled': True, 'max_subsession_depth': 42}})
                await pilot.pause()
                self.assertIsNot(app.screen, screen)
                self.assertEqual(app.runtime_info['max_subsession_depth'], 42)

    async def test_open_drawer_splits_and_only_running_children_move(self):
        app = SosApp()
        with patch.object(app, 'listen'):
            async with app.run_test(size=(110, 40)) as pilot:
                chat = app.query_one(HistoryViewport)
                app.session_id = app.history_window.session_id = 'main'
                app.display_message(dict(id='u', role='user', content=[dict(type='text', text='Investigate')]))
                app.display_message(dict(id='calls', role='assistant', content=[dict(type='tool_call',
                    toolName='create_subsession', callId='a', arguments={'name': 'Cache'})]))
                done = dict(id='a', name='Cache', parentId='b', messages=2, duration_ms=4000, running=False)
                live = dict(id='b', name='Rendering', messages=1, duration_ms=6000, running=True)
                first = dict(after='u/activity/0', ids=['a'], messages=2, duration_ms=4000, running=False)
                last = dict(after='progress', ids=['b'], messages=1, duration_ms=6000, running=True)
                summary = dict(turn='u', items=[done, live], drawers=[dict(last, after=first['after'], ids=['a', 'b'], messages=3)])
                chat.update_subsessions(summary)
                await pilot.pause()
                await pilot.click(chat.query_one(SubsessionDrawer).toggle)
                app.display_message(dict(id='progress', role='assistant', content=[dict(type='text', text='Checking')]))
                chat.update_subsessions(dict(summary, drawers=[last, first]))
                await pilot.pause()
                frozen, moving = chat.query(SubsessionDrawer)
                self.assertEqual(list(frozen.rows), ['a'])
                self.assertEqual(list(moving.rows), ['b'])
                self.assertTrue(frozen.body.display and moving.body.display)
                self.assertEqual(frozen.query_one('.sub-name').render().plain, 'Rendering › Cache')
                self.assertIn('1 subsession • 4s • 2 messages', frozen.toggle.render().plain)
                app.display_message(dict(id='more', role='assistant', content=[dict(type='text', text='Checking again')]))
                await pilot.pause()
                self.assertIs(chat.children[-1], moving)
                live.update(running=False, messages=2)
                chat.update_subsessions(dict(summary, drawers=[first, dict(last, after='more', running=False, messages=2)]))
                app.display_message(dict(id='answer', role='assistant', content=[dict(type='text', text='Finished')]))
                await pilot.pause()
                self.assertIs(chat.children[-2], moving)
                self.assertEqual(list(chat.query(SubsessionDrawer)), [frozen, moving])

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
                self.assertIn('Subsessions ', drawer.toggle.render().plain)
                self.assertIn(drawer.rows['sub_1'].render().plain[0], drawer.toggle.SPINNER_FRAMES)
                await pilot.click('SubsessionDrawer Button')
                await pilot.pause()
                reader = app.screen
                self.assertIsInstance(reader, SubsessionReader)
                self.assertFalse(reader.query(MessageInput))
                self.assertTrue(reader.spinner.display)
                self.assertIsNotNone(reader.chat.running)
                self.assertEqual(reader.chat.rendered_records, [prompt])
                update(False, 2)
                await pilot.pause()
                self.assertEqual(reader.chat.rendered_records, [prompt, reply])
                self.assertFalse(reader.spinner.display)
                self.assertIsNone(reader.chat.running)
                self.assertEqual(history.call_args.kwargs['offset'], 1)
                await pilot.press('escape')
                self.assertIs(app.query_one(HistoryViewport), chat)
                self.assertTrue(drawer.body.display)
                self.assertIn('1 subsession • 10s • 2 messages', drawer.toggle.render().plain)
                self.assertEqual(drawer.rows['sub_1'].render().plain, '• 10s • 2 messages')
