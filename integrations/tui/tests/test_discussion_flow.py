import unittest
from unittest.mock import AsyncMock, patch

from sos_tui.app import SosApp
from sos_tui.discussion_flow import FlowDrawer, graph_lines
from sos_tui.history_viewport import HistoryViewport
from sos_tui.message_input import MessageInput
from sos_tui.subsessions import SubsessionDrawer, SubsessionReader
from sos_tui.turn_activity import TurnActivity


def message(key, text, role='assistant'):
    return dict(id=key, role=role, content=[dict(type='text', text=text)])


def csv_summary(status='paused', after='u/activity/0'):
    nodes = []
    for key, parents in [('contract', []), ('web', ['contract']), ('mobile', ['contract']),
                         ('integration', ['web', 'mobile']), ('review', ['integration'])]:
        state = 'success' if status == 'success' or key in ('contract', 'web') else 'waiting'
        if key == 'mobile' and status != 'success':
            state = 'blocked' if status == 'paused' else 'running'
        node = dict(id=key, name=key.title(), dependsOn=parents, status=state,
                    preview='Need delimiter' if state == 'blocked' else '')
        if state != 'waiting':
            node['job'] = dict(id='sub_' + key, name=node['name'], running=state == 'running',
                               messages=1, duration_ms=5000, revision={'paused': 1, 'running': 2, 'success': 3}[status])
        nodes.append(node)
    flow = dict(id='csv', name='CSV export', after=after, nodes=nodes, duration_ms=84000,
                running=status != 'success', status=status, completed=5 if status == 'success' else 2)
    return dict(turn='u', items=[], drawers=[], flows=[flow])


class FlowGraphTest(unittest.TestCase):
    def test_graph_uses_edges_not_input_order(self):
        nodes = csv_summary()['flows'][0]['nodes']
        lines = list(graph_lines(reversed(nodes)))
        self.assertEqual([key for key, _ in lines if key], ['contract', 'mobile', 'web', 'integration', 'review'])
        self.assertIn((None, '├─┐'), lines)
        self.assertIn(('mobile', '* │'), lines)
        self.assertIn(('web', '│ *'), lines)
        self.assertIn((None, '├─┘'), lines)


class DiscussionFlowTest(unittest.IsolatedAsyncioTestCase):
    async def test_terminal_report_and_stop_result_split_activity_without_showing_private_text(self):
        app = SosApp()
        with patch.object(app, 'listen'):
            async with app.run_test(size=(90, 30)) as pilot:
                app.session_id = app.history_window.session_id = 'main'
                chat = app.query_one(HistoryViewport)

                def tool(name):
                    app.display_message(dict(id=name, role='assistant', content=[dict(
                        type='tool_call', toolName=name, callId=name, arguments={})]))

                def report(key):
                    app.handle_event(dict(type='harness.message_arrived', sessionId='main',
                                          messages=[message(key, 'Private report', 'system')]))

                app.display_message(message('u', 'CSV export', 'user'))
                tool('run_flow')
                report('subsession_reply_blocked')
                tool('resume_flow')
                chat.update_subsessions(csv_summary('success'))
                report('subsession_reply_flow_end_csv')
                tool('verify')
                tool('stop_flow')
                app.display_message(dict(role='tool', content=[dict(type='tool_result', callId='stop_flow',
                    output='Stopped', isError=False, metadata={'flow_stopped': True})]))
                tool('check')
                await pilot.pause()
                groups = list(chat.query(TurnActivity))
                self.assertEqual([group.toggle.step_count for group in groups], [2, 2, 1])
                self.assertEqual(list(chat.children)[1:], [groups[0], chat.query_one(FlowDrawer), *groups[1:]])
                self.assertNotIn('Private report', '\n'.join(strip.text for strip in app.screen._compositor.render_strips()))

    async def test_steering_preserves_turn_and_frozen_activity_anchor_across_pages(self):
        app = SosApp()
        with patch.object(app, 'listen'):
            async with app.run_test(size=(90, 30)) as pilot:
                app.session_id = app.history_window.session_id = 'main'
                chat = app.query_one(HistoryViewport)
                user = message('u', 'CSV export', 'user')
                steer = message('steer_1', 'Use commas', 'user')
                anchor = 'steer_1/activity/0'
                summary = csv_summary('success', after=anchor)
                app.display_message(user)
                chat.update_subsessions(csv_summary())
                app.display_message(steer)
                chat.update_subsessions(summary)
                await pilot.pause()
                self.assertIs(chat.children[-1], chat.query_one(FlowDrawer))
                group = dict(id=anchor, role='activity', kinds=['tools'], count=1)
                records = [dict(user, subsessions=summary), dict(steer, subsessions=summary), group,
                           dict(group, id='verify/activity/0')]
                for start in (0, 1):
                    await chat.replace(dict(session={'id': 'main'}, messages=records[start:], page={}))
                    drawer = chat.query_one(FlowDrawer)
                    self.assertEqual(drawer.summary['turn'], 'u')
                    self.assertIs(chat.children[-2], drawer)

    async def test_graph_selection_blocker_and_live_read(self):
        app = SosApp()
        prompt = message('p', 'Implement export', 'user')
        activity = dict(id='a', role='assistant', content=[dict(type='tool_call', toolName='glob',
                                                                 callId='g', arguments={'pattern': '*.kt'})])
        resume = message('follow', 'Use commas', 'user')
        reply = message('r', 'Ready')
        history = AsyncMock(side_effect=[dict(purpose='subsession', groupId='sub_mobile', messages=records)
                                         for records in ([prompt, activity], [resume], [reply], [])])
        with patch.object(app, 'listen'), patch.object(app.history_window, 'request', history):
            async with app.run_test(size=(48, 30)) as pilot:
                app.session_id = app.history_window.session_id = 'main'
                app.connected = True
                app.display_message(message('u', 'CSV export', 'user'))
                chat = app.query_one(HistoryViewport)
                entry = app.query_one(MessageInput)
                entry.text = 'draft'

                def update(summary):
                    app.handle_event(dict(type='subsessions.updated', sessionId='main', subsessions=summary))

                update(csv_summary())
                await pilot.pause()
                self.assertFalse(chat.query(SubsessionDrawer))
                drawer = chat.query_one(FlowDrawer)
                self.assertIn('Paused at Mobile', drawer.toggle.render().plain)
                self.assertIn('2/5', drawer.toggle.render().plain)
                self.assertFalse(drawer.body.display)
                await pilot.press('shift+tab')
                self.assertIs(app.focused, drawer.toggle)
                await pilot.press('enter', 'down', 'down')
                graph = drawer.body
                self.assertIs(app.focused, graph)
                self.assertEqual(graph.selected, 'mobile')
                screen = '\n'.join(strip.text for strip in app.screen._compositor.render_strips())
                for label in ('├─┐', '├─┘', 'Mobile  Blocked', 'Need delimiter', 'Integration  Waiting'):
                    self.assertIn(label, screen)
                await pilot.press('down', 'enter')
                history.assert_not_awaited()
                await pilot.press('up')
                await pilot.press('enter')
                await pilot.pause()
                reader = app.screen
                self.assertIsInstance(reader, SubsessionReader)
                self.assertEqual(history.call_args.kwargs, dict(type='session.subsession', anchor='u',
                                                                groupId='sub_mobile', offset=0))
                self.assertFalse(reader.query(MessageInput))
                self.assertFalse(reader.spinner.display)
                tool_group = reader.chat.query_one(TurnActivity)
                self.assertEqual(tool_group.toggle.step_count, 1)
                await pilot.click(tool_group.toggle)
                self.assertTrue(tool_group.body.display)
                update(csv_summary('running'))
                await pilot.pause()
                self.assertEqual(history.call_args.kwargs['offset'], 2)
                self.assertEqual(graph.selected, 'mobile')
                self.assertTrue(reader.spinner.display)
                update(csv_summary('success', after='u'))
                app.handle_event(dict(type='execution.completed', sessionId='main'))
                await pilot.pause()
                self.assertEqual(history.call_args.kwargs['offset'], 3)
                self.assertEqual(reader.chat.rendered_records, [prompt, activity, resume, reply])
                self.assertFalse(reader.spinner.display)
                await pilot.press('escape')
                self.assertIs(app.focused, graph)
                self.assertEqual(graph.selected, 'mobile')
                self.assertEqual(entry.text, 'draft')
                self.assertEqual(drawer.toggle.render().plain, '▾ Flow • CSV export • 5/5 jobs • 1m 24s')
                await pilot.press('escape')
                self.assertFalse(graph.display)
                await pilot.click(drawer.toggle)
                await pilot.click(graph, offset=(7, 0))
                self.assertEqual(graph.selected, 'contract')
                row = next(i for i, (key, _) in enumerate(graph.lines) if key == 'mobile')
                await pilot.click(graph, offset=(7, row))
                self.assertEqual(graph.selected, 'mobile')
                await pilot.click(graph, offset=(7, row))
                self.assertIsInstance(app.screen, SubsessionReader)

    async def test_live_and_historical_anchors(self):
        app = SosApp()
        with patch.object(app, 'listen'):
            async with app.run_test(size=(90, 30)) as pilot:
                app.session_id = app.history_window.session_id = 'main'
                chat = app.query_one(HistoryViewport)
                user = message('u', 'CSV export', 'user')
                progress = message('progress', 'Resuming Mobile')
                answer = message('answer', 'Done')
                app.display_message(user)
                chat.update_subsessions(csv_summary())
                await pilot.pause()
                drawer = chat.query_one(FlowDrawer)
                await pilot.click(drawer.toggle)
                app.display_message(progress)
                await pilot.pause()
                self.assertIs(chat.children[-1], drawer)
                summary = csv_summary('success', after='progress')
                chat.update_subsessions(summary)
                app.display_message(answer)
                await pilot.pause()
                self.assertIs(chat.children[-2], drawer)
                self.assertTrue(drawer.body.display)
                await chat.replace(dict(session={'id': 'main'}, messages=[dict(answer, subsessions=summary)], page={}))
                self.assertFalse(chat.query(FlowDrawer))
                records = [dict(user, subsessions=summary), progress, answer]
                await chat.replace(dict(session={'id': 'main'}, messages=records, page={}))
                frozen = chat.query_one(FlowDrawer)
                self.assertIs(chat.children[-2], frozen)
                self.assertFalse(frozen.body.display)
                self.assertEqual(frozen.toggle.render().plain, '▸ Flow • CSV export • 5/5 jobs • 1m 24s')

    async def test_flows_and_ordinary_subsessions_share_an_anchor_without_merging(self):
        app = SosApp()
        history = AsyncMock(return_value=dict(purpose='subsession', groupId='job_2', messages=[]))
        with patch.object(app, 'listen'), patch.object(app.history_window, 'request', history):
            async with app.run_test(size=(80, 28)) as pilot:
                app.session_id = app.history_window.session_id = 'main'
                chat = app.query_one(HistoryViewport)
                app.display_message(message('u', 'CSV export', 'user'))
                summary = csv_summary()
                metrics = dict(messages=1, duration_ms=7000, running=True)
                summary['items'].append(dict(metrics, id='sub_1', name='Documentation'))
                summary['drawers'].append(dict(metrics, ids=['sub_1'], after='u/activity/0'))
                job = dict(metrics, id='job_2', parentId='sub_1', name='Contract', revision=1)
                node = dict(id='contract', name='Contract', dependsOn=[], status='running', job=job)
                summary['flows'].append(dict(summary['flows'][0], id='docs', name='Documentation',
                                             status='running', nodes=[node], completed=0))
                chat.update_subsessions(summary)
                await pilot.pause()
                ordinary = chat.query_one(SubsessionDrawer)
                csv, docs = chat.query(FlowDrawer)
                self.assertEqual(list(ordinary.rows), ['sub_1'])
                self.assertEqual([csv.summary['id'], docs.summary['id']], ['csv', 'docs'])
                app.display_message(message('progress', 'Reviewing tasks'))
                await pilot.pause()
                self.assertEqual(list(chat.children)[-3:], [ordinary, csv, docs])
                chat.update_subsessions(summary)
                await pilot.pause()
                self.assertEqual(list(chat.children)[-3:], [ordinary, csv, docs])
                await pilot.click(docs.toggle)
                await pilot.press('enter')
                self.assertIsInstance(app.screen, SubsessionReader)
                self.assertEqual(history.call_args.kwargs, dict(type='session.subsession', anchor='u',
                                                                groupId='job_2', offset=0))
