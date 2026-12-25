import unittest
from unittest.mock import AsyncMock, patch

from rich.style import Style

from sos_tui.app import SosApp
from sos_tui.config import SANE_COLOR, SLOP_COLOR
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


def child_summary(*flows, revision=1, running=True):
    child = dict(id='sub_4', name='Nested flow test', duration_ms=7000, running=running, messages=1, revision=revision)
    drawer = dict(after='u', ids=['sub_4'], duration_ms=7000, running=running, messages=1)
    return dict(turn='u', items=[child], drawers=[drawer], flows=list(flows))


def nested_flow(status='paused'):
    flow = csv_summary(status)['flows'][0]
    for node in flow['nodes']:
        if 'job' in node:
            node['job'].update(parentId='sub_4', id='job_' + node['id'])
    del flow['after']
    return dict(flow, id='once_9', name='Nested export', parentId='sub_4', afterOffset=3)


def tool(key):
    return dict(id=key, role='assistant', content=[dict(type='tool_call', toolName=key, callId=key, arguments={})])


def transcript(key, *records):
    return dict(purpose='subsession', groupId=key, messages=list(records))


def screen_text(app):
    return '\n'.join(strip.text for strip in app.screen._compositor.render_strips())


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

    async def test_terminal_colors_in_graph_and_compact_summary(self):
        app = SosApp()
        with patch.object(app, 'listen'):
            async with app.run_test(size=(48, 30)) as pilot:
                app.display_message(message('u', 'CSV export', 'user'))
                summary = csv_summary('success', after='u')
                flow = summary['flows'][0]
                flow.update(status='error', completed=4)
                flow['nodes'][0]['name'] = 'Long contract name ' * 6
                flow['nodes'][-1]['status'] = 'error'
                chat = app.query_one(HistoryViewport)
                chat.update_subsessions(summary)
                await pilot.pause()
                drawer = chat.query_one(FlowDrawer)
                await pilot.click(drawer.toggle)
                for mode, width in [('sane', 48), ('slop', 90)]:
                    app.set_mode(mode)
                    await pilot.resize_terminal(width, 30)
                    graph = drawer.body.diagram.content
                    for text, label, color in [(drawer.toggle.render(), 'Error', SLOP_COLOR),
                                               (drawer.body.details.content, 'Success', SANE_COLOR),
                                               (graph, '×', SLOP_COLOR), (graph, 'Error', SLOP_COLOR),
                                               (graph, '✓', SANE_COLOR), (graph, 'Success', SANE_COLOR)]:
                        style = text.get_style_at_offset(app.console, text.plain.index(label))
                        self.assertEqual(style.color, Style(color=color).color)
                self.assertEqual(drawer.body.selected, 'contract')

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
                job = dict(metrics, id='job_2', name='Contract', revision=1)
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

    async def test_nested_flow_follows_caller_updates_and_job_returns_to_graph(self):
        app = SosApp()
        main = dict(csv_summary()['flows'][0], id='once_5', name='Main flow test')
        waiting = nested_flow('running')
        for node in waiting['nodes']:
            node.pop('job', None)
            node.update(status='waiting')
        waiting.update(completed=0)
        result = dict(role='tool', content=[dict(type='tool_result', callId='run_flow', output='Started', isError=False)])
        history = AsyncMock(side_effect=[
            transcript('sub_4', message('p', 'Run nested export', 'user'), tool('run_flow'), result),
            transcript('sub_4', tool('verify'), message('reply', 'Verified')),
            transcript('job_mobile', message('job', 'Check delimiter', 'user')),
            transcript('job_mobile', message('resume', 'Use commas', 'user')),
            transcript('job_mobile', message('done', 'Ready')),
            transcript('sub_4'),
            transcript('sub_4', message('p', 'Run nested export', 'user'), tool('run_flow'), result,
                       tool('verify'), message('reply', 'Verified')),
        ])
        with patch.object(app, 'listen'), patch.object(app.history_window, 'request', history):
            async with app.run_test(size=(90, 34)) as pilot:
                app.session_id = app.history_window.session_id = 'main'
                app.display_message(message('u', 'Coordinate', 'user'))
                chat = app.query_one(HistoryViewport)
                entry = app.query_one(MessageInput)
                entry.text = 'draft'

                def update(flow, **kwargs):
                    app.handle_event(dict(type='subsessions.updated', sessionId='main',
                                          subsessions=child_summary(main, flow, **kwargs)))

                app.handle_event(dict(type='subsessions.updated', sessionId='main', subsessions=child_summary(main)))
                await pilot.pause()
                principal = chat.query_one(FlowDrawer)
                self.assertEqual(principal.summary['id'], 'once_5')
                self.assertIn('Main flow test', screen_text(app))
                self.assertNotIn('Nested export', screen_text(app))
                ordinary = chat.query_one(SubsessionDrawer)
                await pilot.click(ordinary.toggle)
                await pilot.click(ordinary.rows['sub_4'].read)
                await pilot.pause()
                caller = app.screen
                self.assertFalse(caller.chat.query(FlowDrawer))
                update(waiting)
                await pilot.pause()
                self.assertEqual(list(chat.query(FlowDrawer)), [principal])
                nested = caller.chat.query_one(FlowDrawer)
                self.assertIs(caller.chat.children[-1], nested)
                self.assertEqual(nested.summary['id'], 'once_9')
                self.assertFalse(nested.body.display)
                self.assertIn('Nested export', screen_text(app))
                self.assertNotIn('Main flow test', screen_text(app))
                await pilot.press('shift+tab')
                self.assertIs(app.focused, nested.toggle)
                await pilot.press('enter')
                await pilot.press('down', 'down', 'enter')
                self.assertIs(app.screen, caller)
                update(nested_flow())
                await pilot.pause()
                self.assertEqual(history.await_count, 1)
                self.assertIn('Paused at Mobile', screen_text(app))
                self.assertIn('Need delimiter', screen_text(app))
                # The transcript can arrive first. A paused flow follows the tail
                # until its completion offset splits the two tool calls.
                update(nested_flow(), revision=2)
                await pilot.pause()
                self.assertEqual(history.call_args.kwargs['offset'], 3)
                self.assertIs(caller.chat.children[-1], nested)
                await pilot.press('enter')
                await pilot.pause()
                self.assertEqual(app.screen.item['id'], 'job_mobile')
                self.assertFalse(app.screen.query(FlowDrawer))
                update(nested_flow('running'), revision=2)
                await pilot.pause()
                self.assertTrue(app.screen.spinner.display)
                done = nested_flow('success')
                update(done, revision=2)
                await pilot.pause()
                self.assertEqual(history.call_args.kwargs['offset'], 2)
                self.assertFalse(app.screen.spinner.display)
                update(done, revision=3, running=False)
                await pilot.pause()
                self.assertEqual(history.call_args.kwargs, dict(type='session.subsession', anchor='u', groupId='sub_4', offset=5))
                await pilot.press('escape')
                self.assertIs(app.screen, caller)
                self.assertIs(app.focused, nested.body)
                self.assertEqual(nested.body.selected, 'mobile')
                self.assertIn('5/5 jobs', screen_text(app))
                self.assertIn('Verified', screen_text(app))
                before, after = caller.chat.query(TurnActivity)
                self.assertEqual([before.toggle.step_count, after.toggle.step_count], [1, 1])
                self.assertEqual(list(caller.chat.children)[1:4], [before, nested, after])
                await pilot.press('escape', 'escape')
                self.assertNotIsInstance(app.screen, SubsessionReader)
                self.assertTrue(ordinary.body.display)
                self.assertIs(chat.query_one(FlowDrawer), principal)
                self.assertEqual(entry.text, 'draft')
                await pilot.click(ordinary.rows['sub_4'].read)
                await pilot.pause()
                reopened = app.screen.chat
                self.assertEqual([d.summary['id'] for d in reopened.query(FlowDrawer)], ['once_9'])
                before, after = reopened.query(TurnActivity)
                self.assertEqual(list(reopened.children)[1:4], [before, reopened.query_one(FlowDrawer), after])
                self.assertEqual(history.call_args.kwargs['offset'], 0)

    async def test_nested_only_history_siblings_and_earlier_turn_job(self):
        app = SosApp()
        old = dict(nested_flow('success'), name='Previous', afterOffset=2)
        prompt = dict(message('p', 'First request', 'user'), subsessions=dict(turn='earlier', flows=[old]))
        history = AsyncMock(side_effect=[
            transcript('sub_4', prompt, tool('run_flow'), tool('verify'), message('p2', 'Follow up', 'user')),
            transcript('job_contract', message('job', 'Older job', 'user')),
            transcript('sibling', message('s', 'Sibling request', 'user')),
            transcript('leaf', message('l', 'Leaf request', 'user')),
        ])
        with patch.object(app, 'listen'), patch.object(app.history_window, 'request', history):
            async with app.run_test(size=(90, 35)) as pilot:
                app.session_id = app.history_window.session_id = 'main'
                chat = app.query_one(HistoryViewport)
                legacy = dict(nested_flow('success'), status='error', after='u')
                del legacy['parentId']
                del legacy['afterOffset']
                deeper = dict(nested_flow('success'), parentId='leaf', id='once_10', name='Deep',
                              status='cancelled', afterOffset=1)
                summary = child_summary(legacy, deeper, running=False)
                root = summary['items'][0]
                summary['items'].extend([dict(root, id='sibling', name='Sibling'),
                                         dict(root, id='leaf', name='Leaf', parentId='sub_4')])
                summary['drawers'][0].update(ids=['sub_4', 'sibling', 'leaf'])
                user = dict(message('u', 'Coordinate', 'user'), subsessions=summary)
                await chat.replace(dict(session={'id': 'main'}, messages=[user], page={}))
                self.assertFalse(chat.query(FlowDrawer))
                drawer = chat.query_one(SubsessionDrawer)
                await pilot.click(drawer.toggle)
                await pilot.click(drawer.rows['sub_4'].label)
                await pilot.click(drawer.rows['sub_4'].read)
                await pilot.pause()
                caller = app.screen
                previous, current = caller.chat.query(FlowDrawer)
                self.assertEqual([previous.summary['turn'], current.summary['turn']], ['earlier', 'u'])
                self.assertIs(caller.chat.children[2], previous)
                self.assertIs(caller.chat.children[-1], current)
                self.assertIn('Error', current.toggle.render().plain)
                await pilot.click(previous.toggle)
                await pilot.press('enter')
                await pilot.pause()
                self.assertEqual(history.call_args.kwargs['anchor'], 'earlier')
                self.assertIn('Older job', screen_text(app))
                await pilot.click(app.screen.back)
                self.assertIs(app.screen, caller)
                self.assertTrue(previous.body.display)
                await pilot.click(caller.back)
                self.assertTrue(drawer.rows['leaf'].display)
                await pilot.click(drawer.rows['sibling'].read)
                await pilot.pause()
                self.assertFalse(app.screen.query(FlowDrawer))
                await pilot.press('escape')
                await pilot.click(drawer.rows['leaf'].read)
                await pilot.pause()
                self.assertIn('Deep • Cancelled', app.screen.query_one(FlowDrawer).toggle.render().plain)
