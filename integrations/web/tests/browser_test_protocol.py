"""Opt-in Playwright tests of production input, approvals, review and reconnection."""

import asyncio
import base64
import json
from pathlib import Path
import re
import tempfile
import unittest

from playwright.async_api import async_playwright, expect
from native_transport import NativeWebServer, ROOT

FLOW_SUCCESS = 'rgb(5, 176, 125)'
FLOW_FAILURE = 'rgb(245, 29, 83)'
FLOW_INFO = 'rgb(129, 216, 208)'
DEPTH = 'rgb(39, 123, 227)'


async def expect_validation_colors(approve, reject):
    await expect(approve).to_have_css('background-color', FLOW_SUCCESS)
    await expect(approve).to_have_css('color', 'rgb(16, 18, 21)')
    await expect(reject).to_have_css('color', FLOW_FAILURE)
    await expect(reject).to_have_css('background-color', 'rgb(16, 18, 21)')


class BashPromptBrowserTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        (ROOT / 'build-ai/tmp').mkdir(parents=True, exist_ok=True)
        self.directory = Path(self.enterContext(tempfile.TemporaryDirectory(dir=ROOT / 'build-ai/tmp')))
        path = str(self.directory.relative_to(Path.cwd()) / 's.sock')
        self.requests = []
        self.events = asyncio.Queue()
        self.writers = []
        self.tasks = set()
        self.reject_reply = False
        self.hold_reply = False
        self.implementation = None
        self.diff_details = {}
        self.held_diffs = set()
        self.history_error = ''
        self.version_details = {}
        self.history_records = []
        self.worktrees = []
        self.histories = {}
        self.logbook_pages = {}
        self.held_attaches = set()
        self.attach_info = {}
        self.history_ready = asyncio.Event()
        self.history_ready.set()
        self.session = {'id': 'a' * 32, 'title': 'Bash prompt test', 'mode': 'sane'}
        self.daemon = await asyncio.start_unix_server(self.accept, path=path)
        self.addAsyncCleanup(self.stop_daemon)
        self.addCleanup(self.history_ready.set)
        self.native = NativeWebServer(self.directory / 'native', path, self.directory)
        self.addAsyncCleanup(self.native.cleanup)
        await self.native.start()
        self.playwright = await async_playwright().start()
        self.addAsyncCleanup(self.playwright.stop)
        self.browser = await self.playwright.chromium.launch()
        self.addAsyncCleanup(self.browser.close)
        self.page = await self.browser.new_page()
        self.errors = []
        self.page.on('pageerror', lambda error: self.errors.append(str(error)))
        self.page.on('dialog', lambda dialog: dialog.accept())
        await self.page.goto(self.native.public_url)
        await expect(self.page.get_by_label('Discussion draft', exact=True)).to_be_enabled()
        await self.emit({'type': 'session.created', 'session': self.session})
        await expect(self.page).to_have_title('[Running] Bash prompt test · SOS')

    async def asyncTearDown(self):
        self.assertEqual(self.errors, [])

    async def stop_daemon(self):
        self.daemon.close()
        await self.daemon.wait_closed()
        for writer in self.writers:
            writer.close()
        await asyncio.gather(*self.tasks, return_exceptions=True)

    async def emit(self, event, writer=None):
        writer = writer or self.writers[0]
        writer.write((json.dumps(event) + '\n').encode())
        await writer.drain()

    async def accept(self, reader, writer):
        self.tasks.add(asyncio.current_task())
        self.writers.append(writer)
        try:
            ready_info = getattr(self, 'ready_info', {})
            await self.emit({'type': 'daemon.ready', 'protocolVersion': 7, 'info': ready_info}, writer)
            while line := await reader.readline():
                request = json.loads(line)
                self.requests.append(request)
                await self.events.put(request)
                kind, request_id = request['type'], request.get('requestId')
                if kind == 'integration.close':
                    break
                if kind == 'integration.configure':
                    await self.emit({'type': 'integration.configured', 'requestId': request_id, 'info': ready_info}, writer)
                elif kind == 'session.list':
                    await self.emit({'type': 'session.listed', 'requestId': request_id, 'sessions': [self.session]}, writer)
                elif kind == 'crewmate.list' and hasattr(self, 'crewmate_state'):
                    reply = dict(type='crewmate.state', requestId=request_id, state=self.crewmate_state)
                    if 'before' in request:
                        owner, before = request['crewmateId'], request['before']
                        entries = self.logbook_pages.get((owner, before), [])
                        crews = [dict(crew, logbook=entries) if crew['id'] == owner else crew
                                 for crew in self.crewmate_state['crewmates']]
                        reply.update(crewmateId=owner, before=before, state=dict(self.crewmate_state, crewmates=crews))
                    await self.emit(reply, writer)
                elif kind == 'navigator.list' and hasattr(self, 'legacy_state'):
                    await self.emit(dict(type='navigator.state', requestId=request_id, state=self.legacy_state), writer)
                elif kind == 'btw.list':
                    await self.emit({'type': 'btw.listed', 'requestId': request_id, 'branches': []}, writer)
                elif kind == 'mode.set' and not getattr(self, 'hold_mode', False):
                    await self.emit({'type': 'mode.updated', 'requestId': request_id, 'mode': request['mode']}, writer)
                elif kind == 'worktree.list':
                    await self.emit({'type': 'worktree.listed', 'requestId': request_id, 'worktrees': self.worktrees}, writer)
                elif kind == 'workspace.file' and hasattr(self, 'preview_png'):
                    await self.emit(dict(type='workspace.file_chunk', requestId=request_id, data=self.preview_png,
                                         size=len(base64.b64decode(self.preview_png)), device=1, inode=2, mtime=123), writer)
                elif kind == 'workspace.info':
                    await self.emit({'type': kind, 'requestId': request_id, 'workspace': '/projects/main', 'repository': 'main', 'branch': 'main'}, writer)
                elif kind == 'workspace.browse':
                    await self.emit({'type': 'workspace.entries', 'requestId': request_id, 'path': request['path'],
                                     'parent': '/projects', 'folders': ['docs'], 'files': ['README.md']}, writer)
                elif kind == 'worktree.sizes':
                    await self.emit({'type': kind, 'requestId': request_id, 'sizes': {}}, writer)
                elif kind == 'worktree.switch':
                    await self.emit({'type': 'worktree.switched', 'requestId': request_id,
                                     'info': {'workspace': request['path']}}, writer)
                elif kind == 'implementation.history':
                    await self.emit({'type': 'implementation.history', 'requestId': request_id,
                        'implementations': [{'revision': revision, 'lazy': True} for revision in self.version_details]}, writer)
                elif kind == 'implementation.diff':
                    if request['path'] in self.held_diffs:
                        continue
                    await self.emit({'type': kind, 'requestId': request_id, 'diff': self.diff_details[request['path']]}, writer)
                elif kind == 'implementation.version':
                    await self.emit({'type': kind, 'requestId': request_id, 'implementation': self.version_details[request['revision']]}, writer)
                elif kind in ('implementation.state', 'implementation.review.cancel'):
                    await self.emit({'type': 'implementation.updated', 'requestId': request_id, 'implementation': self.implementation}, writer)
                elif kind == 'implementation.review':
                    await self.emit({'type': 'implementation.review.accepted', 'requestId': request_id, 'sessionId': self.session['id']}, writer)
                elif kind in ('session.history', 'session.attach'):
                    if kind == 'session.attach' and request['sessionId'] in self.held_attaches:
                        continue
                    if self.history_error:
                        await self.emit({'type': 'request.failed', 'requestId': request_id, 'error': self.history_error}, writer)
                        continue
                    session, records = self.histories.get(request.get('sessionId'), (self.session, self.history_records))
                    info = dict(self.attach_info, discussion_id=session['id']) if kind == 'session.attach' else None
                    await self.send_history(request_id, session, records, info=info, writer=writer)
                elif kind == 'permission.reply':
                    await self.emit({'type': 'permission.resolved', 'requestId': request_id,
                                      'permissionId': request['permissionId']}, writer)
                elif kind in ('question.reply', 'question.reject'):
                    await self.emit({'type': 'question.answered', 'requestId': request_id,
                                     'questionId': request['questionId']}, writer)
                elif kind in ('bash_prompt.reply', 'bash_prompt.reject'):
                    if self.hold_reply:
                        continue
                    if self.reject_reply:
                        await self.emit({'type': 'request.failed', 'requestId': request_id, 'error': 'Invalid Bash prompt reply'}, writer)
                    else:
                        await self.emit({'type': 'bash_prompt.answered', 'requestId': request_id}, writer)
        finally:
            writer.close()
            await writer.wait_closed()
            self.tasks.discard(asyncio.current_task())

    async def next_request(self, kind):
        async with asyncio.timeout(5):
            while True:
                request = await self.events.get()
                if request['type'] == kind:
                    return request

    async def send_history(self, request_id, session, records, *, info=None, writer=None, purpose='page'):
        header = {'requestId': request_id, 'sessionId': session['id'], 'messageCount': len(records)}
        if info is not None:
            header['info'] = info
        await self.emit(dict(header, type='session.attach_started', session=session, purpose=purpose,
                             page={'first': '', 'last': '', 'hasOlder': False, 'hasNewer': False}), writer)
        await self.history_ready.wait()
        for index, record in enumerate(records):
            await self.emit(dict(header, type='session.history_chunk', messageIndex=index, partIndex=0,
                                 last=True, data=json.dumps(record)), writer)
        await self.emit(dict(header, type='session.attached'), writer)

    async def prompt(self, identity='prompt-1'):
        command = 'grep -F -e "$FIRST" -- "$SECOND"'
        await self.emit({'type': 'bash_prompt.requested', 'sessionId': self.session['id'], 'questionId': identity,
                         'command': command, 'workdir': str(self.directory), 'fields': {'FIRST': True, 'SECOND': False}})
        dialog = self.page.locator('.composer-input-region').get_by_role('form', name='Bash prompt', exact=True)
        await expect(dialog).to_be_visible()
        await expect(self.page.get_by_role('dialog', name='Bash prompt')).to_have_count(0)
        await expect(self.page.get_by_label('Discussion draft', exact=True)).to_have_count(0)
        await expect(dialog.get_by_label('Command template')).to_have_text(command)
        await expect(dialog.get_by_label('Working directory')).to_have_text(str(self.directory))
        return dialog

    def replies(self):
        return [item for item in self.requests if item['type'] in ('bash_prompt.reply', 'bash_prompt.reject')]

    async def test_pull_refreshes_sessions_only_from_the_top(self):
        page = self.page
        await page.set_viewport_size({'width': 390, 'height': 780})
        await page.get_by_role('button', name='Saved sessions').click()
        nav = page.get_by_role('navigation', name='Sessions', exact=True)
        await expect(nav.locator('.recent-session-title')).to_have_text([self.session['title']])
        rows = [{'id': f'{i:032x}', 'title': f'Older session {i}'} for i in range(50)]
        activity = {row['id']: {'working': True} for row in rows}
        await self.emit({'type': 'sessions.changed', 'sessions': rows, 'catalogVersion': 'cached', 'activity': activity})
        await expect(nav.locator('.recent-session')).to_have_count(50)
        cdp = await page.context.new_cdp_session(page)
        await cdp.send('Emulation.setTouchEmulationEnabled', {'enabled': True})
        box = await nav.bounding_box()

        async def pull(distance, end='touchEnd'):
            for kind, dy in [('touchStart', 0), ('touchMove', distance)]:
                await cdp.send('Input.dispatchTouchEvent', {'type': kind, 'touchPoints': [
                    {'x': box['x'] + 60, 'y': box['y'] + 30 + dy}]})
            await cdp.send('Input.dispatchTouchEvent', {'type': end, 'touchPoints': []})

        before = len(self.requests)
        await pull(30)
        await pull(100, 'touchCancel')
        await nav.evaluate('node => node.scrollTop = 300')
        await pull(100)
        await nav.evaluate('node => node.scrollTop = 0')
        await pull(100)
        await expect(nav.locator('.recent-session-title')).to_have_text([self.session['title']])
        requests = self.requests[before:]
        self.assertEqual([request['type'] for request in requests], ['session.list'])
        self.assertEqual(requests[0]['catalogVersion'], 'cached')

    async def open_sessions(self):
        await self.page.locator('button.sessions-more').click()
        picker = self.page.locator('dialog.sessions-dialog')
        await expect(picker).to_be_visible()
        await expect(picker.get_by_role('heading')).to_have_text(['All sessions'])
        search = picker.get_by_role('searchbox', name='Search sessions')
        await expect(search).to_be_focused()
        await expect(search).to_have_value('')
        return picker

    async def test_new_session_actions_follow_sessions_heading_and_survive_sidebar_collapse(self):
        page = self.page
        sidebar = page.locator('#session-sidebar')
        actions = sidebar.locator('.new-chat-actions')
        normal = actions.get_by_role('button', name='New session', exact=True)
        temporary = actions.get_by_role('button', name='New temporary chat')
        info = dict(agent_flows=True, session_pins=True, temporary_chats=True)
        pins = [dict(id=f'{i:032x}', title=f'Pinned {i}', pinned=True) for i in range(20)]
        await self.emit(dict(type='session.listed', sessions=[self.session, *pins], info=info))
        pinned_heading = sidebar.get_by_role('heading', name='Pinned sessions', exact=True)
        pinned = sidebar.get_by_role('navigation', name='Pinned sessions', exact=True)
        inbox = sidebar.get_by_role('button', name='Flow Inbox')
        sessions = sidebar.locator('#recents-heading')
        for width in (1280, 320):
            await page.set_viewport_size(dict(width=width, height=600))
            if width == 320:
                await page.get_by_role('button', name='Saved sessions').click()
            await expect(actions).to_have_count(1)
            await expect(sidebar.locator('.flow-heading:has(#recents-heading) + .new-chat-actions')).to_be_visible()
            await pinned.evaluate('node => node.scrollTop = node.scrollHeight')
            self.assertGreater(await pinned.evaluate('node => node.scrollTop'), 0)
            bottom = 0
            for item in (sidebar.locator('#flows-heading'), inbox, pinned_heading, pinned, sessions, actions,
                         sidebar.locator('.recent-sessions'), sidebar.locator('.sessions-more')):
                await expect(item).to_be_in_viewport(ratio=1)
                box = await item.bounding_box()
                self.assertGreaterEqual(box['y'], bottom)
                bottom = box['y'] + box['height']
            left, right = await normal.bounding_box(), await temporary.bounding_box()
            self.assertEqual(left['y'] + left['height'] / 2, right['y'] + right['height'] / 2)
            self.assertLessEqual(left['x'] + left['width'], right['x'])
            if width == 1280:
                await page.get_by_role('button', name='Collapse sidebar').click()
                await expect(sidebar).to_have_css('width', '48px')
                await expect(sessions).to_be_hidden()
                await expect(actions).to_have_count(1)
                for button in (normal, temporary):
                    await expect(button).to_be_in_viewport(ratio=1)
                    await button.click(trial=True)

    async def test_compact_session_fades_before_more_moves_and_stays_searchable(self):
        page = self.page
        nav = page.locator('.sidebar-sessions .recent-sessions')
        titles = nav.locator('.recent-session-title')
        more = page.locator('button.sessions-more')
        await expect(titles).to_have_text([self.session['title']])
        self.session['title'] = 'A'
        await self.emit({'type': 'execution.completed'})
        await expect(titles).to_have_text(['A'])
        rows = [{'id': title.lower() * 32, 'title': title, 'lastUserMessageAt': 6 - i}
                for i, title in enumerate('FABCDE')]
        await self.emit({'type': 'session.listed', 'sessions': rows[1:]})
        await expect(titles).to_have_text(list('ABCDE'))
        height = (await nav.locator('.recent-session-row').last.bounding_box())['height']
        final_y = (await more.bounding_box())['y']
        snapshot = {'type': 'sessions.changed', 'sessions': rows, 'activity': {}}
        await self.emit(snapshot)
        await expect(titles).to_have_text(list('FABCDE'))
        leaving = nav.locator(':scope > [inert]')
        await expect(leaving).to_have_text('E')
        animation = await leaving.evaluate_handle('node => node.getAnimations()[0]')
        await animation.evaluate('a => a.pause()')
        self.assertEqual(await animation.evaluate('a => a.effect.getTiming().duration'), 2500)
        await expect(nav.get_by_role('button', name='F', exact=True)).to_be_visible()
        for ms, opacity, space in [(0, 1, 1), (625, .5, 1), (1250, 0, 1), (1875, 0, .5), (2499, 0, 0)]:
            await animation.evaluate('(a, ms) => a.currentTime = ms', ms)
            self.assertAlmostEqual(await leaving.evaluate('n => +getComputedStyle(n).opacity'), opacity, delta=.01)
            self.assertAlmostEqual((await more.bounding_box())['y'], final_y + space * height, delta=.1)
            self.assertAlmostEqual((await leaving.bounding_box())['height'], space * height, delta=.1)
            if ms == 625:
                await self.emit(snapshot)
                picker = await self.open_sessions()
                await picker.get_by_role('searchbox').fill('E')
                await expect(picker.locator('.recent-session-title')).to_have_text(['E'])
                await page.keyboard.press('Escape')
                await expect(picker).to_be_hidden()
                self.assertEqual(await animation.evaluate('a => a.playState'), 'paused')
        await animation.evaluate('a => a.finish()')
        await expect(titles).to_have_text(list('FABCD'))
        self.assertEqual((await more.bounding_box())['y'], final_y)
        picker = await self.open_sessions()
        await expect(picker.locator('.recent-session-title')).to_have_text(list('FABCDE'))

    async def test_compact_opening_expires_without_a_snapshot_and_reopening_cancels_exit(self):
        page = self.page
        nav = page.locator('.sidebar-sessions .recent-sessions')
        titles = nav.locator('.recent-session-title')
        await expect(titles).to_have_text([self.session['title']])
        await page.clock.install()
        await page.clock.pause_at(await page.evaluate('new Date(Date.now() + 1000).toISOString()'))
        now = await page.evaluate('Date.now()')
        rows = [{'id': title.lower() * 32, 'title': title, 'lastUserMessageAt': 6 - i}
                for i, title in enumerate('FABCDE')]
        rows[-1]['lastOpenedAt'] = now - 599_000
        snapshot = {'type': 'sessions.changed', 'sessions': rows, 'activity': {}}
        await self.emit(snapshot)
        await expect(titles).to_have_text(list('FABCDE'))
        await page.clock.run_for(999)
        leaving = nav.locator(':scope > [inert]')
        await expect(leaving).to_have_count(0)
        await page.clock.run_for(1)
        await expect(leaving).to_have_text('E')
        full_height = (await leaving.bounding_box())['height']
        await leaving.evaluate('node => node.getAnimations()[0].currentTime = 1800')
        rows[-1].update(lastOpenedAt=now + 1000, lastActiveEndedAt=now - 600_000)
        await self.emit(snapshot)
        await expect(leaving).to_have_count(0)
        await expect(titles).to_have_text(list('FABCDE'))
        restored = nav.locator(':scope > div').last
        await expect(restored).to_have_css('opacity', '1')
        self.assertEqual((await restored.bounding_box())['height'], full_height)
        await page.clock.fast_forward(600_000)
        await expect(leaving).to_have_text('E')
        await leaving.evaluate('node => node.getAnimations()[0].finish()')
        await expect(titles).to_have_text(list('FABCD'))

    async def test_sidebar_shows_up_to_five_idle_sessions_and_more_lists_all(self):
        await self.page.emulate_media(reduced_motion='reduce')
        nav = self.page.get_by_role('navigation', name='Sessions', exact=True)
        rows = [dict(id=f'{i:032x}', title=f'Chat {i}', lastUserMessageAt=i) for i in range(1, 7)]
        for count in range(7):
            await self.emit({'type': 'session.listed', 'sessions': rows[:count], 'activity': {}})
            newest = [row['title'] for row in reversed(rows[:count])]
            await expect(nav.locator('.recent-session-title')).to_have_text(newest[:5])
        picker = await self.open_sessions()
        await expect(picker.locator('.recent-session-title')).to_have_text(newest)
        await picker.get_by_role('searchbox').fill('Chat 1')
        await expect(picker.locator('.recent-session-title')).to_have_text(['Chat 1'])

    async def test_sidebar_shows_five_latest_plus_working_unseen_and_recently_finished(self):
        page = self.page
        await page.emulate_media(reduced_motion='reduce')
        nav = page.get_by_role('navigation', name='Sessions', exact=True)
        titles = nav.locator('.recent-session-title')
        await expect(titles).to_have_text([self.session['title']])
        await expect(page.locator('.session-sidebar').get_by_role('searchbox')).to_have_count(0)
        await page.clock.install()
        await page.clock.pause_at(await page.evaluate('new Date(Date.now() + 1000).toISOString()'))
        now = await page.evaluate('Date.now()')
        rows = [{'id': f'{i:032x}', 'title': f'Chat {i}', 'lastUserMessageAt': 100 - i} for i in range(9)]
        rows[0]['pinned'] = True
        rows[4].update(updatedAt=now, lastOpenedAt=now - 600_000)
        rows[6]['unseenCompletion'] = True
        rows[7].update(lastActiveEndedAt=now - 599_000, lastOpenedAt=now - 600_000)
        rows[8]['lastActiveEndedAt'] = now - 10 * 60_000
        activity = {rows[i]['id']: {'working': True} for i in (0, 1, 5)}
        activity[rows[4]['id']] = {'openedBy': 'mobile'}
        sessions = [*reversed(rows), dict(self.session, lastUserMessageAt=103), rows[1], rows[5],
                    dict(id='b' * 32, title='Recent B', lastUserMessageAt=102),
                    dict(id='c' * 32, title='Recent C', lastUserMessageAt=101)]
        await self.emit({'type': 'session.listed', 'sessions': sessions, 'activity': activity,
                         'info': {'session_pins': True}})
        await expect(page.get_by_role('navigation', name='Pinned sessions', exact=True).locator('.recent-session-title')).to_have_text(['Chat 0'])
        latest = [self.session['title'], 'Recent B', 'Recent C', 'Chat 1', 'Chat 2']
        await expect(titles).to_have_text([*latest, 'Chat 5', 'Chat 6', 'Chat 7'])
        await expect(nav.locator('[data-activity="unseen"]')).to_contain_text('Chat 6')
        activity[rows[3]['id']] = {'working': True}
        await self.emit({'type': 'sessions.changed', 'activity': activity})
        await expect(titles).to_have_text([*latest, 'Chat 3', 'Chat 5', 'Chat 6', 'Chat 7'])
        rows[6].update(unseenCompletion=False, lastActiveEndedAt=now)
        rows[3]['lastActiveEndedAt'] = now
        del activity[rows[3]['id']]
        await self.emit({'type': 'sessions.changed', 'sessions': sessions, 'activity': activity})
        await expect(nav.locator('[data-activity="unseen"]')).to_have_count(0)
        await expect(titles).to_have_text([*latest, 'Chat 3', 'Chat 5', 'Chat 6', 'Chat 7'])
        await page.clock.run_for(999)
        await expect(titles).to_have_text([*latest, 'Chat 3', 'Chat 5', 'Chat 6', 'Chat 7'])
        await page.clock.run_for(1)
        await expect(titles).to_have_text([*latest, 'Chat 3', 'Chat 5', 'Chat 6'])
        activity[rows[3]['id']] = {'working': True, 'waitingFor': 'question'}
        await self.emit({'type': 'sessions.changed', 'sessions': sessions, 'activity': activity})
        await expect(nav.locator('[data-activity="waiting"]')).to_contain_text('Chat 3')
        await page.clock.fast_forward(599_000)
        await expect(titles).to_have_text([*latest, 'Chat 3', 'Chat 5'])
        del activity[rows[3]['id']]
        rows[3]['unseenCompletion'] = True
        await self.emit({'type': 'sessions.changed', 'sessions': sessions, 'activity': activity})
        await expect(nav.locator('[data-activity="unseen"]')).to_contain_text('Chat 3')
        await page.clock.fast_forward(601_000)
        await expect(titles).to_have_text([*latest, 'Chat 3', 'Chat 5'])
        rows[3].update(unseenCompletion=False, lastActiveEndedAt=await page.evaluate('Date.now()'))
        await self.emit({'type': 'sessions.changed', 'sessions': sessions, 'activity': activity})
        await expect(nav.locator('[data-activity="unseen"]')).to_have_count(0)
        await page.clock.fast_forward(599_999)
        rows[3]['title'] = 'Renamed'
        await self.emit({'type': 'session.listed', 'sessions': sessions, 'activity': activity})
        await expect(titles).to_have_text([*latest, 'Renamed', 'Chat 5'])
        await page.clock.run_for(1)
        await expect(titles).to_have_text([*latest, 'Chat 5'])
        await self.emit({'type': 'session.deleted', 'sessionId': rows[5]['id']})
        await expect(titles).to_have_text(latest)
        await self.emit({'type': 'sessions.changed', 'activity': activity})
        await page.clock.fast_forward(600_000)
        await expect(titles).to_have_text(latest)

    async def test_sessions_dialog_empty_and_backdrop_dismissal(self):
        await self.emit({'type': 'session.listed', 'sessions': []})
        await expect(self.page.locator('.session-sidebar .session-search-empty')).to_have_text('No saved sessions')
        await expect(self.page.locator('#pinned-heading, #flows-heading')).to_have_count(0)
        await expect(self.page.locator('.flow-heading:has(#recents-heading) + .new-chat-actions')).to_be_visible()
        await expect(self.page.get_by_role('button', name='New session', exact=True)).to_be_enabled()
        picker = await self.open_sessions()
        await expect(picker.locator('.session-search-empty')).to_have_text('No saved sessions')
        await self.page.mouse.click(10, 10)
        await expect(picker).to_be_hidden()
        await expect(self.page.locator('button.sessions-more')).to_be_focused()

    async def test_sessions_dialog_scrolls_a_bounded_window_and_opens_an_older_chat(self):
        page = self.page
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this draft')
        rows = [{'id': f'{i:032x}', 'title': f'Archive {i}', 'lastUserMessageAt': 500 - i} for i in range(500)]
        rows[-1]['workspace'] = '/projects/café'
        self.histories[rows[-1]['id']] = (rows[-1], [])
        rows[249]['pinned'] = True
        await self.emit({'type': 'session.listed', 'sessions': [*reversed(rows), dict(self.session, lastUserMessageAt=501)],
                         'info': {'session_pins': True}})
        await expect(page.locator('.recent-session-title')).to_have_text(
            ['Archive 249', self.session['title'], 'Archive 0', 'Archive 1', 'Archive 2', 'Archive 3'])
        picker = await self.open_sessions()
        scroll = picker.locator('.sessions-scroll')
        titles = scroll.locator('.recent-session-title')
        first = scroll.get_by_text(self.session['title'], exact=True)
        last = scroll.get_by_text('Archive 499', exact=True)
        await expect(first).to_be_in_viewport()
        await expect(titles.nth(5)).to_have_text('Archive 4')
        await expect(scroll.get_by_text('Archive 249', exact=True)).to_have_count(0)
        await expect(last).to_have_count(0)
        self.assertLess(await titles.count(), 100)
        full_height = await scroll.evaluate('node => node.scrollHeight')
        await scroll.evaluate('node => node.scrollTop = (node.scrollHeight - node.clientHeight) / 2')
        await expect(scroll.get_by_text('Archive 249', exact=True)).to_be_in_viewport()
        middle = scroll.get_by_role('button', name='Pin session: Archive 249')
        # A click retried during the dialog's entrance can scroll the pin to the viewport edge.
        await expect(picker).to_have_css('transform', 'none')
        position = await scroll.evaluate('node => node.scrollTop')
        await middle.click()
        await self.confirm_pin(rows[249], False)
        await expect(middle).to_have_attribute('aria-pressed', 'false')
        await expect(middle).to_be_focused()
        self.assertEqual(position, await scroll.evaluate('node => node.scrollTop'))
        await scroll.evaluate('node => node.scrollTop = node.scrollHeight')
        await expect(last).to_be_in_viewport()
        await expect(first).to_have_count(0)
        self.assertLess(await titles.count(), 100)
        self.assertEqual(full_height, await scroll.evaluate('node => node.scrollHeight'))
        await scroll.evaluate('node => node.scrollTop = 0')
        await expect(first).to_be_in_viewport()
        await expect(last).to_have_count(0)
        search = picker.locator('.session-search')
        await search.fill('missing')
        await expect(titles).to_have_count(0)
        await expect(picker.locator('.session-search-empty')).to_have_text('No matching sessions')
        await search.clear()
        await expect(first).to_be_in_viewport()
        self.assertEqual(full_height, await scroll.evaluate('node => node.scrollHeight'))
        await search.fill('Archive')
        await page.keyboard.press('Escape')
        await expect(picker).to_be_hidden()
        await expect(page.locator('button.sessions-more')).to_be_focused()
        await expect(draft).to_have_value('Keep this draft')
        await expect(page.locator('.session-sidebar .recent-session[aria-current="page"]')).to_have_text(self.session['title'])
        self.assertFalse(any(r['type'] in ('session.attach', 'session.new') for r in self.requests))
        await draft.clear()
        await self.open_sessions()
        await expect(first).to_be_in_viewport()
        await search.fill('arch cafe')
        await expect(titles).to_have_text(['Archive 499'])
        await last.click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], rows[-1]['id'])
        await expect(picker).to_be_hidden()
        await expect(page.locator('.session-title')).to_have_text('Archive 499')

    async def prepare_more_sessions(self):
        self.history_records = [dict(id='original', role='user', content=[dict(type='text', text='Original message')])]
        await self.emit(dict(type='execution.completed'))
        await expect(self.page.get_by_text('Original message', exact=True)).to_be_visible()
        sessions = [dict(self.session, lastUserMessageAt=40),
                    dict(id='c' * 32, title='Recent chat', lastUserMessageAt=30),
                    dict(id='d' * 32, title='Third chat', lastUserMessageAt=20),
                    dict(id='e' * 32, title='Fourth chat', lastUserMessageAt=18),
                    dict(id='f' * 32, title='Fifth chat', lastUserMessageAt=15),
                    dict(id='b' * 32, title='Archived chat', lastUserMessageAt=10)]
        self.held_attaches.add(sessions[-1]['id'])
        await self.emit(dict(type='session.listed', sessions=sessions))
        await expect(self.page.locator('.session-sidebar .recent-session-title')).to_have_text(
            [row['title'] for row in sessions[:5]])
        return sessions

    async def expect_selected_session(self, session):
        await expect(self.page.locator('.session-title')).to_have_text(session['title'])
        current = self.page.locator('.session-sidebar .recent-session[aria-current="page"]')
        await expect(current).to_have_text([session['title']])
        await expect(current).to_be_in_viewport()

    async def pending_more_attach(self, picker, session):
        request = await self.next_request('session.attach')
        self.assertEqual(request['sessionId'], session['id'])
        await expect(picker).to_be_hidden()
        await self.expect_selected_session(session)
        await expect(self.page.locator('.workspace-body .loading-buoy')).to_be_visible()
        return request

    async def finish_more_attach(self, request, session, text):
        message = dict(id='message', role='user', content=[dict(type='text', text=text)])
        await self.send_history(request['requestId'], session, [message], info=dict(discussion_id=session['id']))

    async def test_more_keeps_an_old_chat_selected_during_attach_and_catalog_refresh(self):
        page = self.page
        sessions = await self.prepare_more_sessions()
        old = sessions[-1]
        titles = page.locator('.session-sidebar .recent-session-title')
        # The extra row must be visible even when the sidebar list is scrollable.
        await page.locator('.session-sidebar .recent-sessions').evaluate("nav => nav.style.maxHeight = '96px'")
        picker = await self.open_sessions()
        await picker.get_by_text(old['title'], exact=True).click()
        pending = await self.pending_more_attach(picker, old)
        await expect(titles).to_have_text([row['title'] for row in sessions])
        await expect(page.get_by_text('Original message', exact=True)).to_have_count(0)
        await expect(page.get_by_label('Discussion draft', exact=True)).to_have_count(0)
        chat = page.locator('.workspace-body')
        await expect(chat).to_have_text('')
        await expect(page.get_by_role('dialog')).to_have_count(0)
        await self.check_buoy(chat, dialog=True)
        for size in (dict(width=390, height=800), page.viewport_size):
            await page.set_viewport_size(size)
            panel = await chat.bounding_box()
            buoy = await chat.locator('.loading-buoy').bounding_box()
            for axis, length in [('x', 'width'), ('y', 'height')]:
                self.assertAlmostEqual(buoy[axis] + buoy[length] / 2, panel[axis] + panel[length] / 2, delta=1)

        await self.finish_more_attach(pending, old, 'Archived message')
        await expect(page.get_by_text('Archived message', exact=True)).to_be_visible()
        await expect(page.locator('.workspace-body .loading-buoy')).to_have_count(0)
        await self.expect_selected_session(old)
        # A changed neighbor makes the assertion wait for the refreshed catalog.
        sessions[2]['title'] = 'Renamed third chat'
        old['lastOpenedAt'] = 100
        await self.emit(dict(type='sessions.changed', sessions=sessions))
        await expect(titles).to_have_text([row['title'] for row in sessions])
        await self.expect_selected_session(old)
        await self.emit(dict(type='sessions.changed', activity={old['id']: {'working': True}}))
        await expect(page.locator('.session-sidebar [data-activity="working"]')).to_contain_text(old['title'])
        await expect(titles).to_have_text([row['title'] for row in sessions])
        await self.emit(dict(type='sessions.changed', activity={}))
        await page.locator('.session-sidebar').get_by_text(self.session['title'], exact=True).click()
        await expect(page.get_by_text('Original message', exact=True)).to_be_visible()
        await expect(titles).to_have_text([row['title'] for row in sessions[:5]])

    async def test_more_cancel_and_failed_attach_preserve_the_original_chat_and_draft(self):
        page = self.page
        sessions = await self.prepare_more_sessions()
        old = sessions[-1]
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this draft')
        picker = await self.open_sessions()
        target = picker.get_by_text(old['title'], exact=True)
        await target.click()
        confirm = page.get_by_role('dialog', name='Confirm action')
        await expect(confirm).to_contain_text('unsent draft')
        await confirm.get_by_role('button', name='Cancel').click()
        await self.expect_selected_session(self.session)
        await expect(draft).to_have_value('Keep this draft')
        self.assertFalse(any(r['type'] == 'session.attach' for r in self.requests))

        await expect(picker).to_be_visible()
        await target.click()
        await confirm.get_by_role('button', name='Continue').click()
        pending = await self.pending_more_attach(picker, old)
        await self.emit(dict(type='request.failed', requestId=pending['requestId'], error='Cannot reopen chat'))
        await expect(page.get_by_role('alert')).to_contain_text('Cannot reopen chat')
        await self.expect_selected_session(self.session)
        await expect(page.get_by_text('Original message', exact=True)).to_be_visible()
        await expect(page.locator('.workspace-body .loading-buoy')).to_have_count(0)
        await expect(page.locator('.session-sidebar .recent-session-title')).to_have_text(
            [row['title'] for row in sessions[:5]])
        await expect(draft).to_have_value('Keep this draft')

    async def test_more_late_attach_cannot_replace_a_newer_visible_choice(self):
        page = self.page
        sessions = await self.prepare_more_sessions()
        old, recent = sessions[-1], sessions[1]
        self.held_attaches.add(recent['id'])
        picker = await self.open_sessions()
        await picker.get_by_text(old['title'], exact=True).click()
        pending = await self.pending_more_attach(picker, old)
        await self.open_sessions()
        await picker.get_by_text(recent['title'], exact=True).click()
        await expect(picker).to_be_hidden()
        await self.expect_selected_session(recent)
        titles = page.locator('.session-sidebar .recent-session-title')
        await expect(titles).to_have_text([row['title'] for row in sessions[:5]])

        await self.finish_more_attach(pending, old, 'Late message')
        latest = await self.pending_more_attach(picker, recent)
        await expect(page.get_by_text('Late message', exact=True)).to_have_count(0)
        await self.finish_more_attach(latest, recent, 'Recent message')
        await expect(page.get_by_text('Recent message', exact=True)).to_be_visible()
        await self.expect_selected_session(recent)
        await expect(titles).to_have_text([row['title'] for row in sessions[:5]])

    async def confirm_pin(self, session, pinned):
        request = await self.next_request('session.set_pinned')
        self.assertEqual((request['sessionId'], request['pinned']), (session['id'], pinned))
        self.assertFalse(request.get('ifUnset'))
        session['pinned'] = pinned
        await self.emit({**request, 'type': 'session.pinned'})

    async def test_sessions_dialog_keeps_one_order_when_searching_pinning_and_opening(self):
        hour = 3_600_000
        a = dict(id='b' * 32, title='Projet A', lastUserMessageAt=12 * hour)
        b = dict(id='c' * 32, title='Projet B', lastUserMessageAt=11 * hour, pinned=True)
        c = dict(id='d' * 32, title='Projet C', lastUserMessageAt=10 * hour, updatedAt=13 * hour)
        await expect(self.page.locator('.recent-session-title')).to_have_text([self.session['title']])
        await self.emit({'type': 'session.listed', 'sessions': [c, b, a], 'info': {'session_pins': True}})
        await expect(self.page.locator('.recents-heading')).to_have_text(['Pinned sessions', 'Sessions'])
        await expect(self.page.locator('.recent-session-title')).to_have_text(['Projet B', 'Projet A', 'Projet C'])
        picker = await self.open_sessions()
        titles = picker.locator('.recent-session-title')
        expected = ['Projet A', 'Projet B', 'Projet C']
        await expect(titles).to_have_text(expected)
        await picker.get_by_role('searchbox').fill('Projet')
        await expect(titles).to_have_text(expected)
        await expect(picker.get_by_role('button', name='Pin session: Projet B')).to_have_attribute('aria-pressed', 'true')
        for session, pinned in ((c, True), (a, True), (a, False)):
            row = picker.locator('.recent-session-row').filter(has_text=session['title'])
            await row.hover()
            pin = row.get_by_role('button', name='Pin session: ' + session['title'])
            await pin.click()
            await self.confirm_pin(session, pinned)
            await expect(pin).to_have_attribute('aria-pressed', 'true' if pinned else 'false')
            await expect(pin).to_be_focused()
            await expect(titles).to_have_text(expected)
            await expect(picker.get_by_role('heading')).to_have_text(['All sessions'])
        self.assertFalse(any(r['type'] in ('session.attach', 'session.new') for r in self.requests))

        async def open_chat(session):
            self.histories[session['id']] = (session, [])
            await expect(picker.get_by_role('checkbox')).to_have_count(0)
            await picker.get_by_text(session['title'], exact=True).click()
            self.assertEqual((await self.next_request('session.attach'))['sessionId'], session['id'])
            await expect(picker).to_be_hidden()
            await expect(self.page.locator('.session-title')).to_have_text(session['title'])

        await open_chat(b)
        await self.open_sessions()
        await open_chat(a)

    async def test_sessions_dialog_edits_a_hidden_chat_without_switching(self):
        page = self.page
        rows = [{'id': f'{i:032x}', 'title': f'Chat {i}'} for i in range(1, 7)]
        await self.emit({'type': 'session.listed', 'sessions': [self.session, *rows], 'info': {'session_pins': True},
                         'activity': {rows[4]['id']: {'openedBy': 'mobile'}}})
        await expect(page.locator('.recent-session-title')).to_have_text(
            [self.session['title'], 'Chat 1', 'Chat 2', 'Chat 3', 'Chat 4'])
        picker = await self.open_sessions()
        locked = picker.locator('.recent-session-row').filter(has_text='Chat 5')
        await expect(locked.locator('.recent-session')).to_be_disabled()
        await expect(locked.locator('.pin-session')).to_be_disabled()
        row = picker.locator('.recent-session-row').filter(has_text='Chat 6')
        await row.hover()
        await row.get_by_role('button', name='More actions: Chat 6').click()
        await row.get_by_role('menuitem', name='Rename').click()
        field = page.get_by_role('dialog', name='Rename session').get_by_label('Session title')
        await field.fill('Renamed')
        await field.press('Enter')
        request = await self.next_request('session.rename')
        self.assertEqual((request['sessionId'], request['title']), (rows[-1]['id'], 'Renamed'))
        await self.emit({**request, 'type': 'session.renamed'})
        row = picker.locator('.recent-session-row').filter(has_text='Renamed')
        await row.hover()
        await row.get_by_role('button', name='Pin session: Renamed').click()
        await self.confirm_pin(rows[-1], True)
        await expect(row.locator('.pin-session')).to_have_attribute('aria-pressed', 'true')
        await expect(picker.locator('.recent-session-title').last).to_have_text('Renamed')
        await page.keyboard.press('Escape')
        await expect(picker).to_be_hidden()
        await expect(page.get_by_role('navigation', name='Pinned sessions', exact=True).locator('.recent-session-title')).to_have_text(['Renamed'])
        self.assertFalse(any(r['type'] in ('session.attach', 'session.new') for r in self.requests))

    async def create_crewmate(self):
        page = self.page
        info = self.attach_info = self.ready_info = dict(crewmates=True, crewmate_permanent_delete=True)
        start = page.get_by_role('button', name='New crewmate', exact=True)
        await expect(start).to_have_count(0)
        self.crewmate_state = dict(crewmates=[], flows=[])
        await self.emit(dict(type='crewmate.state', info=info, state=self.crewmate_state))
        await start.click()
        await page.get_by_label('Name', exact=True).fill('Marketing')
        await page.get_by_label('Description', exact=True).fill('Prepare campaigns.')
        await expect(page.get_by_role('region', name='Crewmate', exact=True).get_by_role('textbox')).to_have_count(2)
        await page.get_by_role('button', name='Create Crewmate').click()
        save = await self.next_request('crewmate.save')
        self.assertNotIn('crewmateId', save)
        self.assertNotIn('revision', save)
        self.assertEqual((save['name'], save['prompt']), ('Marketing', 'Prepare campaigns.'))
        crewmate = dict(id='nav_07', name=save['name'], prompt=save['prompt'], revision=1, listeners=[],
                         memories=[], dives=[], sessions=[], logbook=[], revisions=[], flowIds=[], cocrewmateIds=[])
        crewmate['revisions'].append(dict(revision=1, at=10, summary='Created', prompt=save['prompt'], name=save['name'],
                                           cocrewmateIds=[], listeners=[], flows=[]))
        self.crewmate_state['crewmates'].append(crewmate)
        await self.emit(dict(type='crewmate.state', requestId=save['requestId'], crewmateId=crewmate['id'],
                             state=self.crewmate_state))
        return crewmate

    async def test_crewmate_row_edit_preserves_links_and_cancel_discards_changes(self):
        page = self.page
        crewmate = await self.create_crewmate()
        self.crewmate_state['crewmates'].append(dict(crewmate, id='peer', name='Design'))
        self.crewmate_state['flows'] = [dict(id='launch', name='Launch')]
        crewmate.update(revision=2, flowIds=['launch'], cocrewmateIds=['peer'])
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        sidebar = page.get_by_role('navigation', name='Crewmates', exact=True)
        await expect(sidebar.get_by_role('button', name='More actions: Design')).to_be_visible()
        more = sidebar.get_by_role('button', name='More actions: Marketing')
        await more.click()
        await expect(page.get_by_role('menuitem')).to_have_text(['Edit', ''])
        edit = page.get_by_role('menuitem', name='Edit')
        await edit.click()
        dialog = page.get_by_role('dialog', name='Edit Crewmate')
        await expect(dialog.get_by_role('textbox')).to_have_count(2)
        await expect(dialog.get_by_role('checkbox')).to_have_count(0)
        name = dialog.get_by_label('Name', exact=True)
        mission = dialog.get_by_label('Main mission', exact=True)
        await expect(name).to_have_value('Marketing')
        await expect(mission).to_have_value('Prepare campaigns.')
        await name.fill('Discard')
        await dialog.get_by_role('button', name='Cancel').click()
        await expect(dialog).to_have_count(0)
        self.assertFalse(any(r['type'] == 'crewmate.save' and 'crewmateId' in r for r in self.requests))

        await more.click()
        await edit.click()
        await expect(name).to_have_value('Marketing')
        await name.fill('Outreach')
        await mission.fill('Plan the summer launch.')
        await dialog.get_by_role('button', name='Save changes').click()
        save = await self.next_request('crewmate.save')
        self.assertEqual(save, dict(type='crewmate.save', requestId=save['requestId'], crewmateId=crewmate['id'],
                                    revision=2, name='Outreach', prompt='Plan the summer launch.',
                                    flowIds=['launch'], cocrewmateIds=['peer']))
        crewmate.update(name=save['name'], prompt=save['prompt'], revision=3)
        await self.emit(dict(type='crewmate.state', requestId=save['requestId'], crewmateId=crewmate['id'],
                             state=self.crewmate_state))
        await expect(dialog).to_have_count(0)
        await expect(sidebar.get_by_role('button', name='Outreach', exact=True)).to_be_visible()

    async def test_crewmate_delete_requires_explicit_capability_and_ignores_legacy_deleted_profiles(self):
        page = self.page
        crewmate = await self.create_crewmate()
        more = page.get_by_role('button', name='More actions: Marketing')
        await more.click()
        await page.get_by_role('menuitem', name='Delete Crewmate: Marketing').click()
        dialog = page.get_by_role('dialog', name='Delete Marketing permanently?')
        await expect(dialog).to_be_visible()
        self.crewmate_state['crewmates'].append(dict(crewmate, id='legacy', name='Retired', deleted=True))
        for capability in ({}, {'crewmate_permanent_delete': 'true'}, {'crewmate_permanent_delete': False}):
            await self.emit(dict(type='crewmate.state', info=dict(crewmates=True, **capability), state=self.crewmate_state))
            await expect(dialog).to_have_count(0)
            await expect(page.get_by_text('Retired', exact=True)).to_have_count(0)
            await more.click()
            await expect(page.get_by_role('menuitem')).to_have_text(['Edit'])
            await page.keyboard.press('Escape')
        await more.click()
        await page.get_by_role('menuitem', name='Edit').click()
        await expect(page.get_by_role('dialog', name='Edit Crewmate')).to_be_visible()
        self.assertFalse(any(r['type'] == 'crewmate.delete' for r in self.requests))

    async def test_crewmate_row_permanent_delete_requires_current_confirmation(self):
        page = self.page
        crewmate = await self.create_crewmate()
        more = page.get_by_role('button', name='More actions: Marketing')
        await more.click()
        delete = page.get_by_role('menuitem', name='Delete Crewmate: Marketing')
        await expect(delete).to_have_text('')
        await expect(delete.locator('svg')).to_be_visible()
        await expect(delete).to_have_css('color', FLOW_FAILURE)
        await delete.click()
        dialog = page.get_by_role('dialog', name='Delete Marketing permanently?')
        await expect(dialog.locator('p')).to_have_text([
            'This will permanently delete this Crewmate, its dives, sessions, memories, logbook, triggers, and the flows and jobs it owns.',
            'Linked user flows and project files will be kept.', 'This cannot be undone.'])
        cancel = dialog.get_by_role('button', name='Cancel')
        await expect(cancel).to_be_focused()
        crewmate.update(revision=2, prompt='Prepare campaigns and review results.')
        crewmate['revisions'].append(dict(crewmate['revisions'][0], revision=2, prompt=crewmate['prompt'], summary='Updated'))
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        trash = dialog.get_by_role('button', name='Delete Marketing permanently')
        await expect(trash).to_be_disabled()
        await expect(dialog.get_by_role('alert')).to_contain_text('revision changed')
        await cancel.click()
        await expect(dialog).to_have_count(0)
        self.assertFalse(any(r['type'] == 'crewmate.delete' for r in self.requests))

        await more.click()
        await delete.click()
        await expect(trash).to_have_text('')
        await expect(trash.locator('svg')).to_be_visible()
        await trash.click()
        request = await self.next_request('crewmate.delete')
        self.assertEqual(request, dict(type='crewmate.delete', requestId=request['requestId'],
                                       crewmateId=crewmate['id'], revision=crewmate['revision'], permanent=True))
        await expect(trash).to_be_disabled()
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Crewmate is busy'))
        await expect(dialog.get_by_role('alert')).to_have_text('Crewmate is busy')
        self.assertEqual([r for r in self.requests if r['type'] == 'crewmate.delete'], [request])
        await trash.click()
        retry = await self.next_request('crewmate.delete')
        self.assertIs(retry['permanent'], True)
        self.crewmate_state['crewmates'].clear()
        await self.emit(dict(type='crewmate.state', requestId=retry['requestId'], state=self.crewmate_state))
        await expect(dialog).to_have_count(0)
        await expect(page.get_by_role('navigation', name='Crewmates', exact=True)).to_have_count(0)
        await expect(page.get_by_role('button', name='Deleted', exact=True)).to_have_count(0)
        await expect(page.get_by_role('region', name='Crewmate', exact=True)).to_have_count(0)
        await expect(page.get_by_role('button', name='New dive')).to_have_count(0)
        await expect(page.get_by_text('Bash prompt test', exact=True).first).to_be_visible()

    async def test_crewmate_cleanup_pending_closes_confirmation_and_keeps_warning_after_refresh(self):
        page = self.page
        await self.create_crewmate()
        await page.get_by_role('button', name='More actions: Marketing').click()
        await page.get_by_role('menuitem', name='Delete Crewmate: Marketing').click()
        await page.get_by_role('button', name='Delete Marketing permanently').click()
        request = await self.next_request('crewmate.delete')
        self.crewmate_state['crewmates'].clear()
        warning = 'Crewmate deleted. Cleanup is pending and will resume when the daemon restarts.'
        await self.emit(dict(type='request.failed', requestId=request['requestId'], code='crewmate_cleanup_pending', error=warning))
        await self.next_request('crewmate.list')
        await expect(page.get_by_role('dialog')).to_have_count(0)
        await expect(page.get_by_role('button', name='More actions: Marketing')).to_have_count(0)
        await expect(page.get_by_text(warning, exact=True)).to_be_visible()
        self.assertEqual([r for r in self.requests if r['type'] == 'crewmate.delete'], [request])

    async def test_crewmate_remote_delete_closes_attached_dive_and_edit(self):
        page = self.page
        _, dive = await self.open_saved_dive()
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Private draft')
        await page.get_by_role('button', name='More actions: Marketing').click()
        await page.get_by_role('menuitem', name='Edit').click()
        await expect(page.get_by_role('dialog', name='Edit Crewmate')).to_be_visible()
        self.crewmate_state['crewmates'].clear()
        await self.emit(dict(type='sessions.changed', sessions=[self.session], activity={}))
        await expect(page.get_by_role('dialog', name='Edit Crewmate')).to_have_count(0)
        await expect(page.get_by_text('Private plan')).to_have_count(0)
        await self.emit(dict(type='session.reset', info=self.ready_info))
        await expect(draft).to_have_value('')
        await expect(draft).to_have_attribute('placeholder', 'What would you like to build?')
        self.assertFalse(await page.evaluate('id => Object.values(sessionStorage).includes(id)', dive['sessionId']))
        self.assertFalse(any(r['type'] in ('crewmate.delete', 'session.new', 'message.send') for r in self.requests))

    async def visit_inbox_from_dive(self):
        page = self.page
        _, dive = await self.open_saved_dive()
        state, info = await self.validation_inbox()
        self.ready_info.update(info)
        await self.emit(dict(type='crewmate.state', info=self.ready_info, state=self.crewmate_state))
        await page.get_by_role('button', name='Flow Inbox', exact=True).click()
        await page.locator('.result').first.click()
        await self.confirm_validation_visit(state)
        return dive['sessionId']

    async def test_crewmate_remote_delete_invalidates_inbox_return_to_dive(self):
        page = self.page
        dive_id = await self.visit_inbox_from_dive()
        self.crewmate_state['crewmates'].clear()
        await self.emit(dict(type='sessions.changed', sessions=[self.session], activity={}))
        await expect(page.get_by_role('button', name='More actions: Marketing')).to_have_count(0)
        await page.get_by_role('button', name='Back to Inbox').first.click()
        await page.get_by_role('button', name='Back to chat').click()
        await self.confirm_dive_detach()
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_enabled()
        self.assertEqual(sum(r['type'] == 'session.attach' and r['sessionId'] == dive_id for r in self.requests), 1)

    async def test_crewmate_missing_inbox_destination_does_not_loop_before_catalog_refresh(self):
        page = self.page
        dive_id = await self.visit_inbox_from_dive()
        await page.get_by_role('button', name='Back to Inbox').first.click()
        back = page.get_by_role('button', name='Back to chat')
        self.history_error = 'Session not found'
        await back.click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], dive_id)
        await expect(back).to_be_enabled()
        await back.click()
        await self.confirm_dive_detach()
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_enabled()
        self.assertEqual(sum(r['type'] == 'session.attach' and r['sessionId'] == dive_id for r in self.requests), 2)

    async def test_crewmate_remote_delete_clears_unstarted_session(self):
        page = self.page
        await self.create_crewmate()
        await page.get_by_role('navigation', name='Crewmates').get_by_role('button', name='Sessions', exact=True).click()
        await page.get_by_role('dialog').get_by_role('button', name='New', exact=True).click()
        await self.confirm_dive_detach()
        draft = page.get_by_label('Discussion draft', exact=True)
        await expect(draft).to_have_attribute('placeholder', 'Message Marketing')
        await draft.fill('Private draft')
        self.crewmate_state['crewmates'].clear()
        await self.emit(dict(type='sessions.changed', sessions=[self.session], activity={}))
        await expect(draft).to_have_attribute('placeholder', 'What would you like to build?')
        await expect(draft).to_have_value('')
        self.assertFalse(any(r['type'] == 'message.send' for r in self.requests))

    async def test_crewmate_peer_deletion_keeps_shared_messages_without_navigation_or_sharing(self):
        page = self.page
        owner, dive = await self.open_saved_dive()
        peer = dict(owner, id='peer', name='Design', dives=[dict(dive, sessionId='d' * 32, exchanges=[])])
        self.crewmate_state['crewmates'].append(peer)
        owner['cocrewmateIds'] = ['peer']
        exchange = dict(crewmateId='peer', sessionId='d' * 32, messages=[dict(crewmateId='peer', text='Shared reply')])
        dive['exchanges'].append(exchange)
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await page.get_by_role('tab', name='Co-Crewmates').click()
        link = page.get_by_role('button', name='Open Design’s dive')
        await expect(link).to_be_enabled()
        owner.update(cocrewmateIds=[], revision=2)
        self.crewmate_state['crewmates'].remove(peer)
        exchange['peerName'] = peer['name']
        await self.emit(dict(type='sessions.changed', sessions=[self.session], activity={}))
        await expect(link).to_have_count(0)
        shared = page.get_by_role('region', name='Shared messages')
        await expect(shared.get_by_text('Design', exact=True)).to_be_visible()
        await expect(shared.get_by_text('Shared reply')).to_be_visible()
        await page.get_by_role('button', name='Manage Co-Crewmates').click()
        await self.confirm_dive_detach()
        await page.get_by_role('button', name=re.compile('Design.*Summer launch')).click()
        await expect(page.get_by_text('Shared reply')).to_be_visible()
        await expect(page.get_by_role('button', name='Share message')).to_have_count(0)
        await expect(page.get_by_text('Dive unavailable')).to_be_visible()
        await expect(page.get_by_role('button', name=re.compile('Design'))).to_have_count(0)
        self.assertEqual(sum(r['type'] == 'session.attach' for r in self.requests), 1)

    async def test_dive_flows_separate_ownership_from_links_and_open_the_owned_editor(self):
        page = self.page
        crewmate, dive = await self.open_saved_dive()
        self.ready_info['agent_flows'] = True
        manage = page.get_by_role('navigation', name='Crewmates').get_by_role('button', name='Flows', exact=True)
        await manage.click()
        await self.confirm_dive_detach()
        panel = page.get_by_role('region', name='Crewmate', exact=True)
        await expect(panel.get_by_text('This Crewmate doesn’t own any flows yet.')).to_be_visible()

        personal = dict(id='flow-1', name='Feature shipping')
        owned = dict(id='flow-2', name='Feature delivery', crewmateId=crewmate['id'])
        other = dict(id='flow-3', name='Another flow', crewmateId='nav_08')
        node = dict(id='build', name='Build', mode='slop', rules=[], instructions='Code', criterion='Done',
                    onSuccess='Ready', onFailure='Blocked')
        state = dict(flows=[dict(flow, stages=[[node]]) for flow in (personal, owned, other)], runs=[], tasks=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=self.ready_info))
        self.crewmate_state['flows'] = [personal, dict(owned, humanValidationCount=2), dict(other, humanValidationCount=1)]
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(panel.get_by_text('Feature delivery', exact=True)).to_be_visible()
        await expect(panel.get_by_role('heading', name='Owned by this Crewmate')).to_be_visible()
        await expect(panel.get_by_text('2 human validations')).to_be_visible()
        await expect(panel.get_by_text('Another flow')).to_have_count(0)
        await expect(panel.get_by_role('checkbox')).to_have_count(1)
        await panel.get_by_role('checkbox', name='Feature shipping').check()
        await panel.get_by_role('button', name='Save changes').click()
        request = await self.next_request('crewmate.save')
        self.assertEqual(request['flowIds'], [personal['id']])
        crewmate.update(flowIds=request['flowIds'], revision=2)
        await self.emit(dict(type='crewmate.state', requestId=request['requestId'], crewmateId=crewmate['id'],
                             state=self.crewmate_state))
        await page.get_by_text(dive['title'], exact=True).click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], dive['sessionId'])
        await expect(page.get_by_text('Private plan')).to_be_visible()
        await manage.click()
        await self.confirm_dive_detach()
        await expect(panel.get_by_role('checkbox')).to_be_checked()
        await panel.get_by_role('button', name='Back to dive').click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], dive['sessionId'])
        await expect(page.get_by_text('Private plan')).to_be_visible()
        await manage.click()
        await self.confirm_dive_detach()
        await panel.get_by_role('button', name='Open flow').click()
        name = page.get_by_label('Flow name', exact=True)
        await expect(name).to_have_value(owned['name'])
        await name.fill('Unsaved edit')
        await page.get_by_role('button', name='Flow Inbox', exact=True).click()
        await page.get_by_role('button', name='Back to flow').click()
        await expect(name).to_have_value('Unsaved edit')
        listing = page.get_by_role('navigation', name='Flows', exact=True)
        await expect(listing.get_by_role('button', name='Feature delivery Crewmate: Marketing')).to_be_visible()
        await expect(listing.get_by_role('button', name='Another flow Crewmate: nav_08')).to_be_visible()
        await listing.get_by_role('button', name='Feature shipping', exact=True).click()
        await expect(page.get_by_role('button', name='Edit flow')).to_be_visible()
        self.assertFalse(any(r['type'] in ('flow.submit', 'flow.save') for r in self.requests))

    async def open_profile(self, *, managed=None):
        crew = await self.create_crewmate()
        crew['disabledMcps'] = ['Docs']
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        if managed:
            await self.page.route(f'**/webapp/crewmates/{crew["id"]}/hooks', managed)
            await self.page.evaluate('''document.head.insertAdjacentHTML('beforeend',
                '<meta name="sos-managed" content="profile-test">')''')
        await self.page.get_by_role('navigation', name='Crewmates').get_by_role('button', name='Profile', exact=True).click()
        listing = await self.next_request('mcp.list')
        self.assertEqual(listing, dict(type='mcp.list', requestId=listing['requestId'], crewmateId=crew['id']))
        await self.emit(dict(type='mcp.listed', requestId=listing['requestId'], servers=[
            dict(name='GitHub', state='connected', config=dict(enabled=True)),
            dict(name='Docs', state='connected', config=dict(enabled=True)),
            dict(name='Off', state='connected', config=dict(enabled=False)),
            dict(name='Offline', state='disconnected', config=dict(enabled=True)),
        ]))
        return crew

    async def test_crewmate_profile_mcp_toggles_require_global_access_and_daemon_acknowledgement(self):
        page = self.page
        crew = await self.open_profile()
        switch = lambda name: page.get_by_role('switch', name=name, exact=True)
        await expect(switch('GitHub')).to_be_checked()
        # A reply for ordinary MCP management can describe a different attached workspace.
        await self.emit(dict(type='mcp.listed', requestId='attached', servers=[]))
        await expect(switch('Off')).to_be_disabled()
        await expect(switch('Offline')).to_be_disabled()
        await expect(switch('Docs')).not_to_be_checked()
        await switch('Docs').click()
        enable = await self.next_request('crewmate.mcps')
        self.assertEqual(enable, dict(type='crewmate.mcps', requestId=enable['requestId'],
                                      crewmateId=crew['id'], server='Docs', enabled=True))
        await expect(switch('Docs')).not_to_be_checked()
        crew['disabledMcps'] = []
        await self.emit(dict(type='crewmate.state', requestId=enable['requestId'], state=self.crewmate_state))
        await expect(switch('Docs')).to_be_checked()
        await switch('GitHub').click()
        disable = await self.next_request('crewmate.mcps')
        self.assertEqual((disable['server'], disable['enabled']), ('GitHub', False))
        await self.emit(dict(type='request.failed', requestId=disable['requestId'], error='Cannot change this server.'))
        await expect(page.get_by_text('Cannot change this server.').first).to_be_visible()
        await expect(switch('GitHub')).to_be_checked()
        self.assertFalse(any(r['type'] in ('mcp.enable', 'mcp.connect', 'mcp.disconnect') for r in self.requests))

    async def test_crewmate_profile_custom_sources_share_url_and_show_secret_once(self):
        page = self.page
        url = 'https://portal.example.test/hooks/demo'
        replies = dict(url=url, custom=[], slack=dict(available=False))
        actions = []
        origins = []

        async def portal(route):
            origins.append((route.request.headers.get('origin'), route.request.headers.get('referer')))
            body = route.request.post_data_json
            actions.append((route.request.method, route.request.headers.get('x-sos-managed'), body))
            if body['action'] == 'add':
                replies['custom'].append({k: body[k] for k in ('name', 'sender', 'conversation')})
                await route.fulfill(json=dict(replies, secret='fictional-once'))
                return
            if body['action'] == 'remove':
                replies['custom'].clear()
            await route.fulfill(json=replies)

        # Match the managed portal's Referrer-Policy, not the native server's default.
        await page.evaluate('''document.head.insertAdjacentHTML('beforeend',
            '<meta name="referrer" content="no-referrer">')''')
        await self.open_profile(managed=portal)
        await expect(page.get_by_text('Slack isn’t configured on this portal.')).to_be_visible()
        await expect(page.get_by_role('button', name='Connect', exact=True)).to_be_disabled()
        await expect(page.get_by_label('Webhook URL')).to_have_value(url)
        await page.context.grant_permissions(['clipboard-read', 'clipboard-write'], origin=self.native.public_url)
        await page.get_by_role('button', name='Copy', exact=True).click()
        await expect(page.get_by_role('button', name='Copied')).to_be_visible()
        self.assertEqual(await page.evaluate('navigator.clipboard.readText()'), url)
        await page.get_by_role('button', name='Add source').click()
        dialog = page.get_by_role('dialog')
        await dialog.get_by_label('Source name').fill('builds')
        await dialog.get_by_label('Allowed sender').fill('ci')
        await dialog.get_by_label('Allowed conversation').fill('release')
        await dialog.get_by_role('button', name='Add source').click()
        await expect(dialog.get_by_label('Signing secret')).to_have_value('fictional-once')
        await dialog.get_by_role('button', name='Copy').click()
        await expect(dialog.get_by_role('button', name='Copied')).to_be_visible()
        self.assertEqual(await page.evaluate('navigator.clipboard.readText()'), 'fictional-once')
        await dialog.get_by_role('button', name='Done').click()
        await expect(page.get_by_label('Signing secret')).to_have_count(0)
        await expect(page.get_by_text('Signed JSON from ci · release · Inbound only')).to_be_visible()
        await expect(page.get_by_label('Webhook URL')).to_have_value(url)
        self.assertNotIn('fictional-once', await page.evaluate('JSON.stringify([localStorage, sessionStorage])'))
        self.assertNotIn('fictional-once', str(self.requests))
        await page.get_by_role('button', name='Remove source: builds').click()
        await dialog.get_by_role('button', name='Remove source: builds').click()
        await expect(page.get_by_text('Signed JSON from ci · release · Inbound only')).to_have_count(0)
        self.assertEqual(actions, [('POST', 'profile-test', payload) for payload in [dict(action='get'),
            dict(action='add', name='builds', sender='ci', conversation='release'), dict(action='remove', name='builds')]])
        # Chromium can send Origin even under no-referrer. Check the origin-only referrer too.
        self.assertEqual(origins, [(self.native.public_url, self.native.public_url + '/')] * len(actions))

    async def test_crewmate_profile_rejects_non_slack_authorization_and_hides_portal_errors(self):
        page = self.page
        calls = []

        async def portal(route):
            calls.append(route.request.post_data_json['action'])
            if len(calls) == 1:
                await route.fulfill(status=503, body='private portal diagnostic')
            else:
                await route.fulfill(json=dict(url='https://portal.example.test/hooks/demo', custom=[],
                                              slack=dict(available=True),
                                              authorize='https://slack.com.example.test/oauth/v2/authorize'))

        await page.context.route('https://slack.com.example.test/**', lambda route: route.abort())
        await self.open_profile(managed=portal)
        await expect(page.get_by_text('Could not load webhooks. Refresh to try again.')).to_be_visible()
        await expect(page.get_by_role('button', name='Connect', exact=True)).to_be_disabled()
        await expect(page.get_by_text('private portal diagnostic')).to_have_count(0)
        await page.get_by_role('button', name='Refresh Crewmates').click()
        await page.get_by_role('button', name='Connect', exact=True).click()
        await expect(page.get_by_text('Could not start Slack authorization. Refresh and try again.')).to_be_visible()
        self.assertEqual(calls, ['get', 'get', 'connect'])

    async def test_crewmate_profile_slack_denial_allows_retry(self):
        page = self.page
        failed = f'{self.native.public_url}/slack/failed'

        async def portal(route):
            result = dict(url='https://portal.example.test/hooks/demo', custom=[], slack=dict(available=True))
            if route.request.post_data_json['action'] == 'connect':
                result.update(authorize='https://slack.com/oauth/v2/authorize?state=fictional')
            await route.fulfill(json=result)

        await page.context.route('https://slack.com/**', lambda route: route.fulfill(body='Offline consent fixture'))
        await page.context.route(failed, lambda route: route.fulfill(body='Slack connection failed.'))
        await self.open_profile(managed=portal)
        connect = page.get_by_role('button', name='Connect', exact=True)
        async with page.expect_popup() as popup:
            await connect.click()
        oauth = await popup.value
        await oauth.wait_for_url('https://slack.com/**')
        await oauth.evaluate('(url) => location.replace(url)', failed)
        await oauth.wait_for_url(failed)
        await page.evaluate('window.dispatchEvent(new Event("focus"))')
        await expect(page.get_by_text('Slack authorization failed or was cancelled. Choose Connect to try again.')).to_be_visible()
        await expect(connect).to_be_enabled()
        await expect(page.get_by_text('Slack mentions')).to_have_count(0)
        await oauth.close()

    async def test_crewmate_profile_slack_consent_channel_members_and_thread_replies(self):
        page = self.page
        slack = dict(available=True)
        channels = [dict(id='C1', name='releases'), dict(id='C2', name='triage')]
        people = [dict(id='U1', name='Ava Chen'), dict(id='U2', name='Kai Soto')]
        changes = []
        actions = []
        authorize = 'https://slack.com/oauth/v2/authorize?state=fictional'

        async def portal(route):
            body = route.request.post_data_json
            action = body['action']
            actions.append(action)
            result = dict(url='https://portal.example.test/hooks/demo', custom=[], slack=slack)
            if action == 'connect':
                result.update(authorize=authorize)
            elif action == 'options':
                result.update(channels=channels)
                if 'channel' in body:
                    result.update(people=people if body['channel'] == 'C1' else [people[1]])
            elif action == 'save':
                if body['channel'] == 'C2':
                    await route.fulfill(status=409, json=dict(detail='Slack channel already configured.'))
                    return
                changes.append(body)
                slack.update(channel=channels[0], people=[people[0]], replies=body['replies'])
            elif action == 'disconnect':
                result.update(slack=dict(available=True))
            await route.fulfill(json=result)

        await page.context.route('https://slack.com/**', lambda route: route.fulfill(body='Offline consent fixture'))
        await self.open_profile(managed=portal)
        connect = page.get_by_role('button', name='Connect', exact=True)
        async with page.expect_popup() as popup:
            await connect.click()
        oauth = await popup.value
        await oauth.wait_for_url(authorize)
        self.assertTrue(await oauth.evaluate('window.opener === null'))
        slack.update(workspace='Harbor Demo')
        await oauth.close()
        await page.evaluate('window.dispatchEvent(new Event("focus"))')
        dialog = page.get_by_role('dialog', name='Slack · Harbor Demo')
        save = dialog.get_by_role('button', name='Enable mentions')
        await expect(save).to_be_disabled()
        await expect(dialog.get_by_role('switch')).not_to_be_checked()
        for channel in ['#releases', '#triage', '#releases']:
            await dialog.get_by_role('button', name='Channel').click()
            await page.get_by_role('option', name=channel).click()
            await expect(dialog.get_by_label('Kai Soto')).to_be_visible()
            await expect(save).to_be_disabled()
            if channel == '#releases':
                await dialog.get_by_label('Ava Chen').check()
            else:
                await expect(dialog.get_by_label('Ava Chen')).to_have_count(0)
                await dialog.get_by_label('Kai Soto').check()
                await save.click()
                await expect(dialog.get_by_role('alert')).to_contain_text('choose a different channel')
        await save.click()
        await expect(page.get_by_text('@SOS in #releases · Ava Chen · Inbound only')).to_be_visible()
        replies = page.get_by_role('switch', name='Thread replies')
        await replies.click()
        await expect(dialog.get_by_role('switch')).to_be_checked()
        await expect(dialog.get_by_text(re.compile('without your review'))).to_be_visible()
        await dialog.get_by_role('button', name='Cancel').click()
        await expect(replies).not_to_be_checked()
        await replies.click()
        await dialog.get_by_role('button', name='Save changes').click()
        await expect(replies).to_be_checked()
        actions.clear()
        await replies.click()
        await expect(replies).not_to_be_checked()
        self.assertEqual(actions, ['save'])  # Revoking replies does not require fresh Slack options.
        self.assertEqual(changes, [dict(action='save', channel='C1', senders=['U1'], replies=allow)
                                   for allow in (False, True, False)])
        await page.get_by_role('button', name='Disconnect').click()
        await page.get_by_role('dialog').get_by_role('button', name='Disconnect').click()
        await expect(connect).to_be_enabled()
        await expect(page.get_by_text('Slack mentions')).to_have_count(0)

    async def test_crewmate_profile_and_empty_triggers_preserve_removed_listeners_in_history(self):
        page = self.page
        crewmate = await self.create_crewmate()
        menu = page.get_by_role('navigation', name='Crewmates')
        await expect(menu.get_by_role('button').filter(has_text=re.compile(r'\S'))).to_have_text([
            'Marketing', 'Dives', 'Sessions', 'Triggers', 'Profile', 'Memory', 'Co-Crewmates', 'Flows', 'Logbook'])
        listener = dict(kind='interval', minutes=15, name='Campaign check', text='Review pending campaigns.',
                        id='timer', addedBy='You')
        crewmate['revision'] = 3
        original = crewmate['revisions'][0]
        crewmate['revisions'].extend([
            dict(original, revision=2, summary='Added listener: Campaign check', listeners=[listener]),
            dict(original, revision=3, summary='Removed listener: Campaign check'),
        ])
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await menu.get_by_role('button', name='Triggers').click()
        await expect(page.get_by_text('No triggers yet.')).to_be_visible()
        await expect(page.get_by_role('button', name='Add listener')).to_have_count(0)
        await menu.get_by_role('button', name='Profile').click()
        await expect(page.get_by_text('Update the daemon to manage MCPs for this Crewmate.')).to_be_visible()
        await expect(page.get_by_role('button', name='Connect', exact=True)).to_be_disabled()
        await expect(page.get_by_label('Webhook URL')).to_have_count(0)
        await page.get_by_role('button', name='Edit profile').click()
        await expect(page.get_by_label('Name', exact=True)).to_have_value('Marketing')
        await expect(page.get_by_label('Main mission', exact=True)).to_have_value('Prepare campaigns.')
        await page.get_by_role('dialog').get_by_role('button', name='Cancel').click()
        await page.get_by_role('button', name='Review revision history').click()
        await expect(page.get_by_text('Changed: Listeners', exact=True)).to_be_visible()
        await page.get_by_role('button', name='View revision 2').click()
        await expect(page.get_by_text(listener['text'], exact=True)).to_be_visible()
        await page.get_by_role('button', name='Back to history').click()
        await page.get_by_role('button', name='View revision 3').click()
        await expect(page.get_by_role('heading', name='Revision 3')).to_be_visible()
        await expect(page.get_by_text(listener['text'], exact=True)).to_have_count(0)
        self.assertFalse(any(r['type'] in ('crewmate.listen', 'crewmate.unlisten', 'crewmate.trigger')
                             for r in self.requests))

    async def start_crewmate_session(self, menu, text):
        page = self.page
        await menu.get_by_role('button', name='Sessions', exact=True).click()
        dialog = page.get_by_role('dialog', name='Sessions / Marketing')
        await dialog.get_by_role('button', name='New', exact=True).click()
        await self.confirm_dive_detach()
        await expect(dialog).to_have_count(0)
        draft = page.get_by_label('Discussion draft', exact=True)
        await expect(draft).to_have_attribute('placeholder', 'Message Marketing')
        await draft.fill(text)
        await draft.press('Enter')
        return await self.next_request('message.send')

    async def test_crewmate_session_uses_legacy_fields_with_an_older_daemon(self):
        self.ready_info = dict(navigators=True)
        owner = dict(id='nav_07', name='Marketing', prompt='Prepare campaigns.', revision=1, listeners=[],
                     memories=[], voyages=[], sessions=[], logbook=[], revisions=[], flowIds=[], conavigatorIds=[])
        self.legacy_state = dict(navigators=[owner], flows=[])
        await self.emit(dict(type='navigator.state', info=self.ready_info, state=self.legacy_state))
        menu = self.page.get_by_role('navigation', name='Crewmates')
        await menu.get_by_role('button', name='More actions: Marketing').click()
        await expect(self.page.get_by_role('menuitem')).to_have_text(['Edit'])
        await self.page.keyboard.press('Escape')
        await menu.get_by_role('button', name='Marketing', exact=True).click()
        await self.next_request('navigator.list')
        text = 'Review the Navigator voyage.'
        send = await self.start_crewmate_session(menu, text)
        self.assertEqual(send['text'], text)
        self.assertEqual(send['navigatorId'], owner['id'])
        self.assertIs(send['navigatorSession'], True)
        self.assertNotIn('crewmateId', send)
        self.assertNotIn('crewmateSession', send)

    async def test_crewmate_session_only_binds_the_first_message_and_restores_as_a_chat(self):
        page = self.page
        crewmate = await self.create_crewmate()
        menu = page.get_by_role('navigation', name='Crewmates')
        send = await self.start_crewmate_session(menu, 'What is our release policy?')
        self.assertNotIn('navigatorId', send)
        self.assertNotIn('navigatorSession', send)
        self.assertEqual(send['crewmateId'], crewmate['id'])
        self.assertIs(send['crewmateSession'], True)
        self.assertNotIn('expectedSessionId', send)
        self.assertEqual(send['text'], 'What is our release policy?')
        chat = dict(id='b' * 32, title='Release policy', mode='sane')
        self.histories[chat['id']] = chat, [dict(id='u', role='user', content=[dict(type='text', text=send['text'])])]
        crewmate['sessions'].append(dict(sessionId=chat['id'], title=chat['title'], source='You', updatedAt=10,
                                          running=False, turns=[dict(anchor='u', revision=1)], memories=[], exchanges=[]))
        await self.emit(dict(type='session.created', requestId=send['requestId'], session=chat, info=self.ready_info))
        await self.emit(dict(type='execution.completed', sessionId=chat['id']))
        await expect(menu.get_by_role('button', name='Sessions')).to_have_attribute('aria-current', 'page')
        await page.reload()
        await expect(page.get_by_text(send['text'], exact=True)).to_be_visible()
        await expect(page.get_by_role('button', name='View in Logbook')).to_be_visible()
        await expect(page.get_by_role('button', name='Memory: Off')).to_be_enabled()
        await expect(page.get_by_role('button', name='View memory')).to_have_count(0)
        await expect(page.get_by_role('button', name='New dive')).to_have_count(0)
        await expect(page.get_by_role('tablist', name='Dive views')).to_have_count(0)
        draft = page.get_by_label('Discussion draft', exact=True)
        await expect(draft).to_have_attribute('placeholder', 'Message Marketing')
        await draft.fill('Any exceptions?')
        await draft.press('Enter')
        followup = await self.next_request('message.send')
        self.assertNotIn('crewmateId', followup)
        self.assertNotIn('crewmateSession', followup)
        self.assertEqual(followup['expectedSessionId'], chat['id'])
        await expect(page.locator('.conversation .activity-label + .buoy-slot .loading-buoy')).to_be_visible()

    async def test_crewmate_session_picker_is_private_and_only_latest_shortcut_expires(self):
        page = self.page
        crewmate = await self.create_crewmate()
        await page.clock.install()
        await page.clock.pause_at(await page.evaluate('new Date(Date.now() + 1000).toISOString()'))
        now = await page.evaluate('Date.now()')
        older = dict(id='b' * 32, title='Design review', dive=True, pinned=True, unseenCompletion=True)
        recent = dict(id='c' * 32, title='Launch review')
        other = dict(id='d' * 32, title='Other workspace session', dive=True)
        for chat, age in [(recent, 60_000), (older, 180_000)]:
            crewmate['sessions'].append(dict(sessionId=chat['id'], title=chat['title'], source='You', updatedAt=now - age,
                                              running=False, turns=[], memories=[], exchanges=[]))
            self.histories[chat['id']] = chat, []
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await self.emit(dict(type='sessions.changed', sessions=[self.session, older, recent, other], activity={}))
        menu = page.get_by_role('navigation', name='Crewmates')
        shortcut = menu.get_by_text(recent['title'], exact=True)
        await expect(shortcut).to_be_visible()
        await expect(menu.get_by_text(older['title'], exact=True)).to_have_count(0)
        await expect(page.locator('.recent-session-row .recent-session-title')).to_have_text([self.session['title']])
        await page.locator('button.sessions-more').click()
        await expect(page.get_by_role('dialog').locator('.recent-session-title')).to_have_text([self.session['title']])
        await page.keyboard.press('Escape')
        await page.clock.fast_forward(540_000)
        await expect(shortcut).to_be_visible()
        await page.clock.run_for(1)
        await expect(shortcut).to_have_count(0)
        await page.clock.resume()
        sessions = menu.get_by_role('button', name='Sessions')
        await expect(sessions.locator('.anchor')).to_have_count(1)
        await sessions.click()
        dialog = page.get_by_role('dialog', name='Sessions / Marketing')
        await expect(dialog.get_by_text(recent['title'])).to_be_visible()
        await dialog.get_by_label('Search sessions').fill('DESIGN')
        await expect(dialog.get_by_text(recent['title'])).to_have_count(0)
        await expect(dialog.locator('.anchor')).to_have_count(1)
        self.assertFalse(any(r['type'] == 'session.attach' for r in self.requests))
        await dialog.get_by_text(older['title']).click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], older['id'])
        await expect(dialog).to_have_count(0)
        await expect(page.get_by_label('Discussion draft', exact=True)).to_have_attribute('placeholder', 'Message Marketing')
        del older['unseenCompletion']
        await self.emit(dict(type='sessions.changed', sessions=[self.session, older, recent, other], activity={}))
        await expect(menu.locator('.anchor')).to_have_count(0)

    async def test_crewmate_session_keeps_linked_work_in_dives_in_launch_order(self):
        page = self.page
        crewmate = await self.create_crewmate()
        now = await page.evaluate('Date.now()')
        chat = dict(id='b' * 32, title='Release planning', dive=True)
        latest = dict(id='c' * 32, title='Winter launch', dive=True)
        older = dict(id='d' * 32, title='Summer launch', dive=True)
        crewmate['sessions'].append(dict(sessionId=chat['id'], title=chat['title'], source='You', updatedAt=now,
                                          running=False, turns=[], memories=[], exchanges=[]))
        self.histories[chat['id']] = chat, [dict(id='u', role='user', content=[dict(type='text', text='Plan releases.')])]
        for session, year in [(latest, 2023), (older, 2022)]:
            launch = await page.evaluate('year => Date.UTC(year, 5, 1)', year)
            crewmate['dives'].append(dict(sessionId=session['id'], title=session['title'], source='Session',
                                              sessionIds=[chat['id']], launchedAt=launch, updatedAt=launch,
                                              running=False, status='completed', turns=[], memories=[], exchanges=[]))
            self.histories[session['id']] = session, []
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await self.emit(dict(type='sessions.changed', sessions=[self.session, chat, latest, older], activity={}))
        menu = page.get_by_role('navigation', name='Crewmates')
        await menu.get_by_text(chat['title'], exact=True).click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], chat['id'])
        await expect(page.get_by_text('Plan releases.', exact=True)).to_be_visible()
        await expect(page.locator('.recent-session-row .recent-session-title')).to_have_text([self.session['title']])
        for session in (latest, older):
            await expect(page.get_by_text(session['title'])).to_have_count(0)

        await menu.get_by_role('button', name='Dives', exact=True).click()
        await self.confirm_dive_detach()
        panel = page.get_by_role('region', name='Crewmate', exact=True)
        await expect(panel.get_by_text('Origin', exact=True)).to_be_visible()
        await expect(panel.get_by_text('Launched', exact=True)).to_be_visible()
        rows = panel.locator('.activity-row')
        await expect(rows).to_contain_text([latest['title'], older['title']])
        await expect(rows.locator('.line.sub')).to_have_text([chat['title'], chat['title']])
        crewmate['dives'][1].update(running=True, status='running', updatedAt=now)
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(panel.get_by_role('button', name=re.compile(latest['title']))).to_contain_text('Completed')
        running = panel.get_by_role('button', name=re.compile(older['title']))
        await expect(running).to_contain_text('Running')
        await expect(running).to_contain_text('2022')
        await expect(rows).to_contain_text([latest['title'], older['title']])
        for session in (latest, older):
            await panel.get_by_text(session['title'], exact=True).click()
            self.assertEqual((await self.next_request('session.attach'))['sessionId'], session['id'])
            await expect(page.get_by_role('heading', name=session['title'])).to_be_visible()
            await expect(page.get_by_role('button', name=f"Session: {chat['title']}", exact=True)).to_be_visible()
            await page.get_by_role('button', name='Back to dives').click()
            await self.confirm_dive_detach()

        await menu.get_by_text(chat['title'], exact=True).click()
        await expect(page.get_by_text('Plan releases.', exact=True)).to_be_visible()
        await page.reload()
        await expect(page.get_by_text('Plan releases.', exact=True)).to_be_visible()
        await expect(page.get_by_label('Discussion draft', exact=True)).to_have_attribute('placeholder', 'Message Marketing')
        await expect(page.get_by_role('button', name='View memory')).to_have_count(0)
        await expect(page.locator('.recent-session-row .recent-session-title')).to_have_text([self.session['title']])
        for session in (latest, older):
            await expect(page.get_by_text(session['title'])).to_have_count(0)

    async def test_crewmate_logbook_links_sessions_and_dives_without_replaying_work(self):
        page = self.page
        crewmate = await self.create_crewmate()
        now = await page.evaluate('Date.now()')
        chat = dict(id='c' * 32, title='Launch planning', mode='sane')
        session = dict(id='b' * 32, title='Summer launch', mode='sane', dive=True)
        brief = 'Draft the summer plan.'
        dive = dict(sessionId=session['id'], title=session['title'], source='Session', objective=brief,
                    sessionIds=[chat['id']], launchedAt=now - 1000, updatedAt=now, running=False,
                    turns=[dict(anchor='assignment', revision=1)], memories=[], exchanges=[])
        crewmate['dives'].append(dive)
        self.histories[session['id']] = session, [
            dict(id='assignment', role='user', content=[dict(type='text', text=brief)]),
            dict(id='summary', role='activity', content=[], count=2, kinds=['read']),
            dict(id='answer', role='assistant', content=[dict(type='text', text='Campaign drafted.')]),
            dict(id='followup', role='user', content=[dict(type='text', text='Include pricing.')]),
        ]
        self.histories[chat['id']] = chat, [dict(id='u', role='user', content=[dict(type='text', text='Plan a campaign.')])]
        crewmate['sessions'].append(dict(sessionId=chat['id'], title=chat['title'], source='You', updatedAt=now,
                                          running=False, turns=[], memories=[], exchanges=[]))
        # A newer message in the dive must not replace the Session request on the preceding page.
        crewmate['logbook'] = [
            dict(id='later', at=now, source='You', action='Received message', text='Include pricing.', diveId=session['id']),
            *(dict(id=f'other-{i}', at=now - i, source='Routing', action='No action', text='Already scheduled.',
                   routingId=f'route-{i}') for i in range(1, 49)),
            dict(id='start', at=now - 1000, source='Session', action='Created dive', text=brief,
                 sessionId=chat['id'], diveId=dive['sessionId'], parentId='request'),
        ]
        self.logbook_pages[crewmate['id'], 'start'] = [
            dict(id='request', at=now - 2000, source='You', action='Received message', text='Plan a campaign.',
                 sessionId=chat['id']),
        ]
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await page.get_by_text(session['title'], exact=True).click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], session['id'])
        history = page.get_by_role('region', name='Conversation history')
        await expect(history.locator('.user-message .plain-message')).to_have_text(['Plan a campaign.', 'Include pricing.'])
        await expect(history.locator('.user-message strong')).to_have_text(['You', 'You'])
        await expect(history).to_contain_text(re.compile(r'Plan a campaign\..*Campaign drafted\..*Include pricing\.', re.S))
        await expect(history.get_by_role('button', name='Activity · 2 steps')).to_be_visible()
        await expect(history).not_to_contain_text(re.compile(r'Origin|Objective|Draft the summer plan'))
        await page.get_by_role('button', name='Session: Launch planning').click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], chat['id'])
        await expect(history.locator('[data-message-id="u"] .plain-message')).to_have_text('Plan a campaign.')
        await expect(page.get_by_text(dive['title'])).to_have_count(0)
        await page.get_by_role('button', name='View in Logbook').click()
        await self.confirm_dive_detach()
        await page.get_by_role('button', name=f"Dive: {dive['title']}").click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], dive['sessionId'])
        await expect(history.get_by_text('Campaign drafted.', exact=True)).to_be_visible()
        await expect(history.get_by_text('Plan a campaign.', exact=True)).to_be_visible()
        await expect(history.get_by_text(brief)).to_have_count(0)
        await page.get_by_role('button', name='View in Logbook').click()
        await self.confirm_dive_detach()
        panel = page.get_by_role('region', name='Crewmate', exact=True)
        await expect(panel.get_by_role('heading', name='Logbook')).to_be_visible()
        await expect(panel.get_by_text('Draft the summer plan.', exact=True)).to_be_visible()
        await panel.get_by_role('button', name=re.compile(chat['title'])).click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], chat['id'])
        self.assertFalse(any(r['type'] in ('message.send', 'crewmate.share', 'crewmate.trigger') for r in self.requests))

    async def test_crewmate_routing_details_only_show_related_public_events(self):
        page = self.page
        crewmate = await self.create_crewmate()
        now = await page.evaluate('Date.now()')
        crewmate['logbook'] = [
            dict(id='skip', at=now, source='Routing', action='No action', text='Already scheduled.',
                 routingId='route-a', parentId='event'),
            dict(id='other', at=now - 1000, source='Routing', action='No action', text='Unrelated decision.',
                 routingId='route-b'),
            dict(id='event', at=now - 2000, source='Campaign check', action='Received trigger',
                 text='Check open campaigns.', routingId='route-a', triggerId='timer'),
        ]
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await page.get_by_role('navigation', name='Crewmates').get_by_role('button', name='Logbook').click()
        panel = page.get_by_role('region', name='Crewmate', exact=True)
        await expect(panel.get_by_role('heading', name='Logbook')).to_have_text('Logbook 3')
        await panel.get_by_role('button', name='Source', exact=True).click()
        await page.get_by_role('option', name='Campaign check', exact=True).click()
        await expect(panel.get_by_role('article')).to_have_count(1)
        await expect(panel.get_by_role('heading', name='Logbook')).to_have_text('Logbook 1')
        event = page.get_by_role('article').filter(has_text='Check open campaigns.')
        await event.get_by_role('button', name='Routing session').click()
        dialog = page.get_by_role('dialog', name='Routing session')
        await expect(dialog).to_contain_text('Check open campaigns.')
        await expect(dialog).to_contain_text('Already scheduled.')
        await expect(dialog).not_to_contain_text('Unrelated decision.')
        await expect(dialog).to_contain_text('Read-only')
        await dialog.get_by_role('button', name='Back to Logbook').click()
        await expect(dialog).to_have_count(0)
        self.assertFalse(any(r['type'] in ('session.attach', 'message.send', 'crewmate.trigger') for r in self.requests))

    async def test_dives_use_one_chat_and_only_bind_the_first_send(self):
        page = self.page
        crewmate = await self.create_crewmate()
        info = self.ready_info
        await expect(page.get_by_text('No dives yet.', exact=True)).to_be_visible()
        await expect(page.get_by_role('button', name='View memory')).to_have_count(0)
        await page.get_by_role('button', name='New dive', exact=True).click()
        reset = await self.next_request('session.new')
        self.assertNotIn('crewmateId', reset)
        await self.emit(dict(type='session.reset', requestId=reset['requestId'], info=info))
        draft = page.get_by_label('Discussion draft', exact=True)
        await expect(draft).to_have_attribute('placeholder', 'Message Marketing')
        await draft.fill('Plan the launch.')
        await draft.press('Enter')
        send = await self.next_request('message.send')
        self.assertEqual(send['crewmateId'], crewmate['id'])
        self.assertNotIn('crewmateSession', send)
        self.assertNotIn('expectedSessionId', send)
        await expect(page.get_by_label('Generating title')).to_have_count(0)
        session = dict(id='b' * 32, title='Summer launch', mode='sane')
        record = dict(id='u', role='user', content=[dict(type='text', text=send['text'])])
        self.histories[session['id']] = session, [record]
        crewmate['dives'].append(dict(sessionId=session['id'], title=session['title'], source='You', updatedAt=10,
                                         objective=send['text'], launchedAt=10,
                                         running=False, turns=[dict(anchor='u', revision=1)], memories=[], exchanges=[]))
        crewmate['logbook'].append(dict(id='request', at=10, source='You', action='Received message',
                                         text=send['text'], diveId=session['id']))
        await self.emit(dict(type='session.created', requestId=send['requestId'], session=session, info=info))
        await self.emit(dict(type='harness.message_arrived', sessionId=session['id'], messages=[record]))
        await self.emit(dict(type='execution.completed', sessionId=session['id']))
        await expect(page.get_by_text(send['text'], exact=True)).to_be_visible()
        await expect(page.get_by_role('tablist', name='Dive views')).to_have_count(0)
        await expect(page.get_by_role('button', name='Dive memory')).to_be_visible()
        await page.get_by_role('button', name='Back to dives').click()
        await self.confirm_dive_detach()
        await expect(page.get_by_text(crewmate['prompt'], exact=True)).to_be_visible()
        await expect(page.get_by_text(session['title'], exact=True)).to_be_visible()
        await expect(page.get_by_role('button', name='View memory')).to_have_count(0)
        menu = page.get_by_role('navigation', name='Crewmates')
        await menu.get_by_role('button', name='Profile', exact=True).click()
        await menu.get_by_role('button', name='Memory', exact=True).click()
        await page.get_by_role('button', name='Memory scope').click()
        await page.get_by_role('option', name=session['title']).click()
        await page.get_by_role('button', name='Add note').click()
        await page.get_by_label('Note', exact=True).fill('Opted-in contacts only.')
        await page.get_by_role('button', name='Save note').click()
        note = await self.next_request('crewmate.note')
        self.assertEqual((note['crewmateId'], note['sessionId']), (crewmate['id'], session['id']))
        crewmate['dives'][0]['memories'].append(dict(id='memo', text=note['text']))
        await self.emit(dict(type='crewmate.state', requestId=note['requestId'], state=self.crewmate_state))
        await expect(page.get_by_text(note['text'])).to_be_visible()
        await page.get_by_role('button', name='New session', exact=True).click()
        reset = await self.next_request('session.new')
        await self.emit(dict(type='session.reset', requestId=reset['requestId'], info=info))
        await expect(draft).to_have_attribute('placeholder', 'What would you like to build?')
        await page.get_by_role('navigation', name='Crewmates').get_by_role('button', name='Marketing', exact=True).click()
        await page.get_by_text('Summer launch', exact=True).click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], session['id'])
        await expect(page.get_by_text('Plan the launch.', exact=True)).to_be_visible()
        await page.reload()
        await expect(page.get_by_text('Plan the launch.', exact=True)).to_be_visible()
        history = page.get_by_role('region', name='Conversation history')
        await expect(history.locator('[data-message-id="u"] .user-message .plain-message')).to_have_text(send['text'])
        await expect(history).not_to_contain_text(re.compile(r'Origin|Objective'))
        await expect(page.get_by_text(note['text'])).to_have_count(0)
        await expect(draft).to_have_attribute('placeholder', 'Message Marketing')
        await draft.fill('Continue.')
        await draft.press('Enter')
        followup = await self.next_request('message.send')
        self.assertNotIn('crewmateId', followup)
        self.assertNotIn('crewmateSession', followup)
        self.assertEqual(followup['expectedSessionId'], session['id'])

    async def confirm_dive_detach(self):
        reset = await self.next_request('session.new')
        await self.emit(dict(type='session.reset', requestId=reset['requestId'], info=self.ready_info))

    async def open_saved_dive(self, *records):
        crewmate = await self.create_crewmate()
        session = dict(id='b' * 32, title='Summer launch', mode='slop')
        dive = dict(sessionId=session['id'], title=session['title'], source='You', updatedAt=10,
                    objective='Private plan', launchedAt=10, running=False, turns=[dict(anchor='u', revision=1)],
                    memories=[], exchanges=[])
        crewmate['dives'].append(dive)
        crewmate['logbook'].append(dict(id='request', at=10, source='You', action='Received message',
                                         text=dive['objective'], diveId=session['id']))
        request = dict(id='u', role='user', content=[dict(type='text', text=dive['objective'])])
        self.histories[session['id']] = session, [request, *records]
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await self.page.get_by_text(session['title'], exact=True).click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], session['id'])
        await expect(self.page.get_by_text('Private plan')).to_be_visible()
        return crewmate, dive

    async def test_automatic_dive_hides_the_assignment_but_keeps_human_followups(self):
        page = self.page
        crewmate = await self.create_crewmate()
        session = dict(id='b' * 32, title='Campaign review', mode='sane', dive=True)
        brief = 'Inspect the launch calendar.'
        trigger = 'You'  # Listener names are not evidence of human authorship.
        crewmate['dives'].append(dict(sessionId=session['id'], title=session['title'], source=trigger,
                                      objective=brief, launchedAt=10, updatedAt=20, running=False, turns=[dict(anchor='assignment', revision=1)],
                                      memories=[], exchanges=[]))
        crewmate['logbook'] = [
            dict(id='later', at=20, source='You', action='Received message', text='What changed?', diveId=session['id']),
            dict(id='start', at=10, source=trigger, action='Created dive', text=brief,
                 diveId=session['id'], routingId='route', parentId='event'),
            dict(id='event', at=9, source=trigger, action='Received trigger', text='Check open campaigns.',
                 routingId='route', triggerId='timer'),
        ]
        assignment = 'Automated dive event, not a human request.\n' + json.dumps(dict(source=trigger, text=brief))
        self.histories[session['id']] = session, [
            dict(id='assignment', role='user', content=[dict(type='text', text=assignment)]),
            dict(id='answer', role='assistant', content=[dict(type='text', text='Calendar reviewed.')]),
            dict(id='followup', role='user', content=[dict(type='text', text='What changed?')]),
        ]
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await page.get_by_text(session['title'], exact=True).click()
        history = page.get_by_role('region', name='Conversation history')
        await expect(history.get_by_text('Calendar reviewed.', exact=True)).to_be_visible()
        await expect(history.locator('.user-message .plain-message')).to_have_text(['What changed?'])
        await expect(history.locator('.user-message strong')).to_have_text(['You'])
        await expect(history).not_to_contain_text(re.compile(r'Origin|Objective|Automated dive event|Inspect the launch|Check open campaigns'))
        # A partial catalog with just the follow-up must not turn the assignment into a human opener.
        crewmate['logbook'] = crewmate['logbook'][:1]
        crewmate['dives'][0]['title'] = 'Reviewed campaign'
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(page.get_by_role('heading', name='Reviewed campaign')).to_be_visible()
        await expect(history.locator('.user-message .plain-message')).to_have_text(['What changed?'])

    async def test_dive_flow_events_are_not_attributed_to_the_user(self):
        page = self.page
        check = dict(id='flow_event_check-j', role='user', crewmateFlowEvent='check',
                     content=[dict(type='text', text='Feature shipping / #4 / Startup review')])
        _, dive = await self.open_saved_dive(check)
        event = page.locator('[data-message-id="flow_event_check-j"]')
        await expect(event.locator('strong')).to_have_text('Crewmate Check')
        await expect(event.locator('.secondary')).to_have_text('Feature shipping / #4 / Startup review')
        update = dict(id='flow_event_task-t', role='user', crewmateFlowEvent='update',
                      content=[dict(type='text', text='Feature shipping / #4')])
        await self.emit(dict(type='harness.message_arrived', sessionId=dive['sessionId'], messages=[update]))
        event = page.locator('[data-message-id="flow_event_task-t"]')
        await expect(event.locator('strong')).to_have_text('Flow update')
        await expect(event.locator('.secondary')).to_have_text('Feature shipping / #4')
        await expect(page.locator('.conversation .user-message strong')).to_have_text(['You'])
        await expect(page.get_by_role('group', name='Human validation')).to_have_count(0)

    async def test_dive_validation_resumes_in_place_and_completion_keeps_chat_available(self):
        page = self.page
        summary = dict(id='summary', role='activity', content=[], count=2, kinds=['read'])
        _, dive = await self.open_saved_dive(summary)
        status = page.locator('.dive-actions').get_by_role('status')
        draft = page.get_by_label('Discussion draft', exact=True)
        cancel = page.get_by_role('button', name='Cancel execution')
        validation = page.get_by_role('group', name='Human validation')
        dive.update(status='paused', validationId='check-1')
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(status).to_have_text('Paused')
        await expect(page.get_by_text('Awaiting validation')).to_have_count(0)
        await expect(validation.get_by_text('Human validation')).to_be_visible()
        await expect(validation.get_by_role('button')).to_have_text(['Refuse', 'Accept'])
        await expect_validation_colors(validation.get_by_role('button', name='Accept'), validation.get_by_role('button', name='Refuse'))
        await expect(draft).to_have_attribute('placeholder', 'Reply to Marketing')
        await expect(cancel).to_have_count(0)
        for key, text in [('Enter', 'Looks good.'), ('arrow', 'What will happen next?')]:
            await draft.fill(text)
            await expect(validation.get_by_role('button')).to_have_text(['Send and Refuse', 'Send and Accept'])
            if key == 'Enter':
                await draft.press('Enter')
            else:
                await page.get_by_role('button', name='Send without a decision').click()
            reply = await self.next_request('message.send')
            self.assertEqual(reply['text'], text)
            self.assertEqual(reply['expectedSessionId'], dive['sessionId'])
            self.assertFalse({'crewmateId', 'validationId', 'verdict'} & reply.keys())
            dive.update(status='running', running=True)
            await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
            await self.emit(dict(type='message.accepted', requestId=reply['requestId'], sessionId=dive['sessionId']))
            await expect(status).to_have_text('Running')
            await expect(cancel).to_be_visible()
            await expect(validation).to_have_count(0)
            if key == 'arrow':
                await cancel.click()
                await page.get_by_role('dialog', name='Confirm action').get_by_role('button', name='Continue').click()
                stop = await self.next_request('execution.cancel')
                await self.emit(dict(type='execution.cancelled', requestId=stop['requestId'], sessionId=dive['sessionId']))
            else:
                await self.emit(dict(type='execution.completed', sessionId=dive['sessionId']))
            dive.update(status='paused', running=False)
            await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
            await expect(validation.get_by_role('button')).to_have_text(['Refuse', 'Accept'])
        self.assertFalse(any(r['type'] in ('session.new', 'dive.decide') for r in self.requests))
        await draft.fill('  ')
        await validation.get_by_role('button', name='Accept', exact=True).click()
        decision = await self.next_request('dive.decide')
        self.assertEqual(decision, dict(type='dive.decide', requestId=decision['requestId'], mode='slop',
                                        sessionId=dive['sessionId'], validationId='check-1', verdict='accepted'))
        del dive['validationId']
        dive.update(status='running', running=True)
        await self.emit(dict(type='message.accepted', requestId=decision['requestId'], sessionId=dive['sessionId']))
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(status).to_have_text('Running')
        await expect(draft).to_have_value('')
        record = dict(id='approved', role='user', diveDecision='accepted', content=[])
        self.histories[dive['sessionId']][1].append(record)
        await self.emit(dict(type='harness.message_arrived', sessionId=dive['sessionId'], messages=[record]))
        event = page.locator('.dive-decision')
        await expect(event).to_have_text('Accepted by you Human validation')
        await expect(event.locator('p')).to_have_count(0)
        await self.emit(dict(type='execution.completed', sessionId=dive['sessionId']))
        dive.update(status='completed', running=False)
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(status).to_have_text('Completed')
        await expect(event).to_have_text('Accepted by you Human validation')
        await expect(validation).to_have_count(0)
        await expect(page.get_by_text('This dive is read-only.', exact=False)).to_have_count(0)
        await expect(page.get_by_text('Private plan')).to_be_visible()
        await expect(draft).to_be_enabled()
        await expect(cancel).to_have_count(0)
        await expect(page.get_by_role('tab', name='Activity')).to_have_count(0)
        history = page.get_by_role('region', name='Conversation history')
        await expect(history.get_by_role('button', name='Activity · 2 steps')).to_be_visible()

    async def test_completed_dive_stays_completed_during_follow_up_and_after_reload(self):
        page = self.page
        crewmate, dive = await self.open_saved_dive()
        session_id = dive['sessionId']
        dive.update(status='completed', running=False)
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state, info=dict(self.ready_info, can_redo=True)))
        status = page.locator('.dive-actions').get_by_role('status')
        draft = page.get_by_label('Discussion draft', exact=True)
        cancel = page.get_by_role('button', name='Cancel execution')
        await expect(status).to_have_text('Completed')
        await expect(page.get_by_role('button', name=re.compile(r'^(Undo this turn|Fork from this turn|Redo last turn|Memory:)'))).to_have_count(0)
        await expect(draft).to_have_attribute('placeholder', 'Message Marketing')
        await draft.fill('Which audience did you use?')
        await draft.press('Enter')
        send = await self.next_request('message.send')
        self.assertEqual(send['text'], 'Which audience did you use?')
        self.assertEqual(send['expectedSessionId'], session_id)
        self.assertFalse({'crewmateId', 'crewmateSession', 'validationId', 'verdict'} & send.keys())
        self.assertTrue(send['retractable'])
        await self.emit(dict(type='message.accepted', requestId=send['requestId'], sessionId=session_id, retractMs=5000))
        dive['running'] = True
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(cancel).to_be_visible()
        await expect(status).to_have_text('Completed')
        await expect(page).to_have_title('Summer launch · SOS')
        question = dict(id='followup', role='user', content=[dict(type='text', text=send['text'])])
        answer = dict(id='answer', role='assistant', content=[dict(type='text', text='Opted-in customers only.')])
        self.histories[session_id][1].extend([question, answer])
        crewmate['logbook'].insert(0, dict(id='later', at=20, source='You', action='Received message',
                                           text=send['text'], diveId=session_id))
        await self.emit(dict(type='harness.message_arrived', sessionId=session_id, messages=[question]))
        await expect(page.get_by_title('Withdraw this message')).to_be_enabled()
        await self.emit(dict(type='execution.completed', sessionId=session_id, messages=[answer]))
        dive['running'] = False
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(cancel).to_have_count(0)
        await expect(page.get_by_text('Opted-in customers only.')).to_be_visible()
        await expect(status).to_have_text('Completed')
        await page.reload()
        await expect(page.get_by_text('Opted-in customers only.')).to_be_visible()
        await expect(page.locator('.conversation .user-message .plain-message')).to_have_text(['Private plan', send['text']])
        await expect(status).to_have_text('Completed')
        await expect(draft).to_be_enabled()
        await expect(page.get_by_role('group', name='Human validation')).to_have_count(0)
        self.assertFalse(any(r['type'] in ('session.new', 'dive.decide', 'crewmate.update') for r in self.requests))
        self.assertEqual(sum(r['type'] == 'message.send' for r in self.requests), 1)

    async def test_dive_refusal_is_literal_retryable_and_restored_without_replay(self):
        page = self.page
        _, dive = await self.open_saved_dive()
        dive.update(status='paused', validationId='check-2')
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        draft = page.get_by_label('Discussion draft', exact=True)
        validation = page.get_by_role('group', name='Human validation')
        comment = '/new is an example, not a command.\nUse the original audience.'
        await draft.fill(comment)
        refuse = validation.get_by_role('button', name='Send and Refuse')
        await page.get_by_label('Choose documents').set_input_files(dict(name='notes.txt', mimeType='text/plain', buffer=b'notes'))
        await expect(refuse).to_be_disabled()
        await page.get_by_role('button', name='Remove notes.txt').click()
        await expect(refuse).to_be_enabled()
        await refuse.evaluate('(button) => { button.click(); button.click(); }')
        rejected = await self.next_request('dive.decide')
        self.assertEqual(rejected, dict(type='dive.decide', requestId=rejected['requestId'], mode='slop',
                                        sessionId=dive['sessionId'], validationId='check-2', verdict='refused', text=comment))
        await expect(validation).to_have_count(0)
        event = page.locator('.dive-decision')
        await expect(event).to_have_count(0)
        await self.emit(dict(type='request.failed', requestId=rejected['requestId'], error='Try again'))
        await expect(refuse).to_be_enabled()
        await expect(draft).to_have_value(comment)
        self.assertEqual(sum(r['type'] == 'dive.decide' for r in self.requests), 1)
        await refuse.click()
        retry = await self.next_request('dive.decide')
        await self.emit(dict(type='message.accepted', requestId=retry['requestId'], sessionId=dive['sessionId']))
        await expect(draft).to_have_value('')
        record = dict(id='refusal', role='user', diveDecision='refused', content=[dict(type='text', text=comment)])
        self.histories[dive['sessionId']][1].append(record)
        await self.emit(dict(type='harness.message_arrived', sessionId=dive['sessionId'], messages=[record]))
        await expect(event.locator('p')).to_have_text(comment)
        del dive['validationId']
        await self.emit(dict(type='execution.completed', sessionId=dive['sessionId']))
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(page.get_by_text('Reply to resume this dive.')).to_be_visible()
        await page.reload()
        await expect(event.locator('.event')).to_have_text('Refused by you Human validation')
        await expect(event.locator('p')).to_have_text(comment)
        await expect(page.locator('.user-message')).to_have_count(1)
        await expect(validation).to_have_count(0)
        self.assertEqual(sum(r['type'] == 'dive.decide' for r in self.requests), 2)
        self.assertFalse(any(r['type'] in ('session.new', 'message.send') for r in self.requests))

    async def test_dive_paused_during_input_or_after_stop_is_not_completed(self):
        page = self.page
        _, dive = await self.open_saved_dive()
        status = page.locator('.dive-actions').get_by_role('status')
        await self.emit(dict(type='execution.preparing', sessionId=dive['sessionId']))
        dive.update(status='paused', running=True, waitingFor='permission')
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(status).to_have_text('Paused')
        await expect(page.get_by_role('button', name='Cancel execution')).to_have_count(0)
        await self.emit(dict(type='execution.cancelled', sessionId=dive['sessionId']))
        del dive['waitingFor']
        for state in ('paused', 'stopped'):
            dive.update(status=state, running=False, pauseReason='interrupted')
            await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
            await expect(status).to_have_text('Paused')
            await expect(page.get_by_text('Awaiting validation')).to_have_count(0)
            await expect(page.get_by_role('group', name='Human validation')).to_have_count(0)
            await expect(page.get_by_text('Reply to resume this dive.')).to_be_visible()
            await expect(page.locator('.dive-status.completed')).to_have_count(0)
            await expect(page.get_by_label('Discussion draft', exact=True)).to_be_enabled()

    async def test_dive_activity_expands_below_the_answer_without_losing_the_draft(self):
        page = self.page
        summary = dict(id='summary', role='activity', content=[], count=2, kinds=['read'])
        answer = dict(id='answer', role='assistant', content=[dict(type='text', text='Reviewed the launch.')])
        _, dive = await self.open_saved_dive(summary, answer)
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this draft')
        conversation = page.get_by_role('region', name='Conversation history')
        reply = conversation.get_by_text('Reviewed the launch.')
        toggle = conversation.get_by_role('button', name='Activity · 2 steps')
        await expect(toggle).to_have_attribute('aria-expanded', 'false')
        await expect(page.get_by_role('tablist', name='Dive views')).to_have_count(0)
        await expect(page.locator('#workspace-panel[role="tabpanel"]')).to_have_count(0)
        await expect(toggle.locator('.loading-buoy')).to_have_count(0)
        await expect(reply).to_be_visible()
        answer_box = await reply.bounding_box()
        self.assertGreaterEqual((await toggle.bounding_box())['y'], answer_box['y'] + answer_box['height'])
        self.assertFalse(any(r['type'] == 'session.activities' for r in self.requests))
        await toggle.click()
        request = await self.next_request('session.activities')
        self.assertEqual((request['sessionId'], request['groupId']), (dive['sessionId'], summary['id']))
        reads = [dict(kind='tool', toolName='read', arguments=dict(filePath=path), result=dict(isError=False))
                 for path in ('plan.md', 'launch.md')]
        await self.send_history(request['requestId'], self.histories[dive['sessionId']][0],
                                [dict(summary, activities=reads)], purpose='activities')
        await expect(conversation.locator('.activity-read')).to_have_text(['read · plan.md', 'read · launch.md'])
        await expect(reply).to_be_visible()
        await expect(draft).to_be_visible()
        await toggle.click()
        await expect(conversation.locator('.activity-read')).to_have_count(0)
        await expect(draft).to_have_value('Keep this draft')
        await self.emit(dict(type='execution.preparing', sessionId=dive['sessionId']))
        await self.emit(dict(type='permission.requested', sessionId=dive['sessionId'], permissionId='p',
                             tool='write', permission='edit', patterns=['README.md'], details={}))
        await expect(page.get_by_role('button', name='Review permission')).to_have_count(0)
        await page.get_by_role('button', name='Allow once').click()
        self.assertEqual((await self.next_request('permission.reply'))['permissionId'], 'p')
        await expect(conversation.locator('.live-activity .loading-buoy')).to_be_visible()
        await self.emit(dict(type='execution.completed', sessionId=dive['sessionId']))
        await expect(conversation.locator('.loading-buoy')).to_have_count(0)
        await expect(toggle).to_be_visible()
        await expect(draft).to_be_visible()
        await expect(draft).to_have_value('Keep this draft')
        self.assertEqual(sum(r['type'] == 'session.attach' for r in self.requests), 1)

    async def check_dive_buoy(self, parent):
        await self.check_buoy(parent)
        label = parent.locator('.activity-label')
        await expect(label).to_have_css('font-size', '15px')
        await expect(label).to_have_css('color', 'rgb(178, 191, 204)')
        slot = await parent.locator('.activity-label + .buoy-slot').bounding_box()
        text = await label.bounding_box()
        self.assertGreater(slot['x'], text['x'] + text['width'])
        self.assertAlmostEqual(slot['y'] + slot['height'] / 2, text['y'] + text['height'] / 2, delta=2)

    async def test_dive_tabs_show_only_activity_status_while_reading_shared_messages(self):
        page = self.page
        owner, dive = await self.open_saved_dive()
        self.crewmate_state['crewmates'].append(dict(owner, id='peer', name='Design', dives=[]))
        owner['cocrewmateIds'] = ['peer']
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(page.get_by_role('button', name='More actions: Design')).to_be_visible()
        views = page.get_by_role('tablist', name='Dive views')
        await expect(views).to_have_count(0)
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this draft')
        await self.emit(dict(type='execution.preparing', sessionId=dive['sessionId']))
        call = dict(type='tool_call', toolName='read', callId='file', arguments=dict(filePath='private.md'))
        read = dict(id='read', role='assistant', content=[call])
        await self.emit(dict(type='provider.message_arrived', sessionId=dive['sessionId'], messages=[read]))
        activity = page.get_by_role('button', name='Activity · 1 step')
        await self.check_dive_buoy(activity)
        await expect(views).to_have_count(0)
        await activity.click()
        details = page.locator('.activity-read')
        await expect(details).to_contain_text('private.md')
        dive['exchanges'].append(dict(crewmateId='peer', sessionId='c' * 32,
                                        messages=[dict(crewmateId='peer', text='Design approved.')]))
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(views.get_by_role('tab')).to_have_text(['Discussion', 'Co-Crewmates'])
        selected = views.get_by_role('tab', selected=True)
        status = page.get_by_role('status').filter(has_text='Activity')
        await expect(status).to_have_count(0)
        await expect(details).to_be_visible()
        await expect(selected).to_have_accessible_name('Discussion')
        await selected.focus()
        for key, name in [('ArrowRight', 'Co-Crewmates'), ('Home', 'Discussion'),
                          ('End', 'Co-Crewmates'), ('ArrowLeft', 'Discussion'), ('ArrowLeft', 'Co-Crewmates')]:
            await page.keyboard.press(key)
            await expect(selected).to_have_accessible_name(name)
            await expect(selected).to_be_focused()
            if name == 'Discussion':
                await expect(status).to_have_count(0)
                await self.check_dive_buoy(activity)
            else:
                await expect(status).to_have_text('Activity')
                await self.check_dive_buoy(status)
                await expect(activity).to_be_hidden()
                await expect(details).to_be_hidden()
        await expect(page.get_by_text('Design approved.')).to_be_visible()
        reply = dict(id='answer', role='assistant', content=[dict(type='text', text='Private review complete.')])
        _, records = self.histories[dive['sessionId']]
        records.extend([dict(id='summary', role='activity', content=[], count=1, kinds=['read']), reply])
        await self.emit(dict(type='execution.completed', sessionId=dive['sessionId'], messages=[reply]))
        await expect(status).to_have_count(0)
        await expect(selected).to_have_accessible_name('Co-Crewmates')
        await expect(page.get_by_text('Design approved.')).to_be_visible()
        await expect(page.get_by_text('Private review complete.')).to_be_hidden()
        await page.keyboard.press('Escape')
        await expect(selected).to_have_accessible_name('Discussion')
        await expect(page.get_by_text('Private review complete.')).to_be_visible()
        await expect(activity).to_be_visible()
        await expect(activity.locator('.loading-buoy')).to_have_count(0)
        await expect(draft).to_have_value('Keep this draft')
        self.assertEqual(sum(r['type'] == 'session.attach' for r in self.requests), 1)

    async def test_dive_legacy_navigation_history_keeps_the_original_draft(self):
        page = self.page
        _, dive = await self.open_saved_dive()
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this draft')
        navigation = page.get_by_role('button', name='Navigation history')
        session = dict(id='c' * 32, title='Work session', mode='slop')
        work = dict(id='task', role='user', content=[dict(type='text', text='Write announcements')])
        progress = dict(id='progress', role='assistant', content=[dict(type='text', text='Preparing copy.')])
        self.histories[session['id']] = session, [work, progress]
        dive.update(navigationSessionId=session['id'], navigationRunning=True)
        await self.emit(dict(type='sessions.changed', sessions=[self.session, session]))
        await navigation.click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], session['id'])
        await expect(page.get_by_role('heading', name=dive['title'])).to_be_visible()
        await expect(page.get_by_role('tablist', name='Dive views')).to_have_count(0)
        await expect(page.locator('#session-sidebar').get_by_text('Work session')).to_have_count(0)
        await expect(page.get_by_text('Preparing copy.')).to_be_visible()
        await expect(draft).to_have_count(0)
        await self.emit(dict(type='execution.preparing', sessionId=session['id']))
        metrics = dict(running=True, messages=1, duration_ms=1000)
        job = dict(metrics, id='sub_1', name='Research', revision=1)
        flow = dict(id='review', name='Review', after='progress', running=True, duration_ms=1000,
                    status='running', completed=0, nodes=[dict(id='proof', name='Proofread', dependsOn=[],
                    status='running', preview='', job=dict(job, id='job', name='Proofread'))])
        await self.emit(dict(type='subsessions.updated', sessionId=session['id'], subsessions=dict(metrics,
            turn='task', items=[job], drawers=[dict(metrics, after='progress', ids=['sub_1'])], flows=[flow])))
        await page.get_by_role('button', name=re.compile('1 subsession')).click()
        await expect(page.locator('.subsession .name')).to_have_text('Research')
        await expect(page.get_by_role('button', name=re.compile('^Flow • Review'))).to_be_visible()
        await self.emit(dict(type='permission.requested', sessionId=session['id'], permissionId='p',
                             tool='write', permission='edit', patterns=['README.md'], details={}))
        await page.get_by_role('button', name='Allow once').click()
        self.assertEqual((await self.next_request('permission.reply'))['permissionId'], 'p')
        await page.get_by_role('button', name='Back to dive', exact=True).click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], dive['sessionId'])
        await expect(page.get_by_text('Running', exact=True)).to_be_visible()
        dive['navigationWaitingFor'] = 'permission'
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(page.locator('.dive-actions').get_by_role('status')).to_have_text('Paused')
        await expect(draft).to_have_value('Keep this draft')
        await draft.press('Enter')
        self.assertEqual((await self.next_request('message.send'))['text'], 'Keep this draft')
        await navigation.click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], session['id'])
        await expect(page.get_by_text('Preparing copy.')).to_be_visible()
        await page.reload()
        await expect(page.get_by_text('Preparing copy.')).to_be_visible()
        await expect(draft).to_have_count(0)
        await self.emit(dict(type='execution.preparing', sessionId=session['id']))
        await page.get_by_role('button', name='Cancel execution').click()
        await page.get_by_role('dialog').get_by_role('button', name='Continue').click()
        await self.next_request('execution.cancel')

    async def test_dive_exchanges_do_not_attach_or_expose_private_conversations(self):
        page = self.page
        owner, dive = await self.open_saved_dive()
        for key, name in [('c', 'Design'), ('d', 'QA')]:
            session = dict(id=key * 32, title=f'{name} dive', mode='sane')
            self.histories[session['id']] = session, [dict(id='u', role='user', content=[dict(type='text', text=f'Private {name}')])]
            peer_dive = dict(dive, title=session['title'], sessionId=session['id'], objective=f'Private {name}', exchanges=[])
            request = dict(owner['logbook'][0], diveId=session['id'], text=peer_dive['objective'])
            self.crewmate_state['crewmates'].append(dict(owner, id=key, name=name, dives=[peer_dive], logbook=[request]))
            dive['exchanges'].append(dict(crewmateId=key, sessionId=session['id'], messages=[
                dict(crewmateId=owner['id'], text=f'Ask {name}'), dict(crewmateId=key, text=f'Reply from {name}')]))
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        views = page.get_by_role('tablist', name='Dive views')
        await views.get_by_role('tab', name='Co-Crewmates').click()
        shared = page.get_by_role('region', name='Shared messages')
        await expect(shared.get_by_text('Ask QA')).to_be_visible()
        await expect(shared.get_by_text('Reply from QA')).to_be_visible()
        await expect(shared.get_by_text('Private plan')).to_have_count(0)
        await expect(page.get_by_text('Private plan')).to_be_hidden()
        await expect(page.get_by_text(re.compile('Private (Design|QA)'))).to_have_count(0)
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_hidden()
        await page.set_viewport_size(dict(width=390, height=800))
        await expect(views.get_by_role('tab', selected=True)).to_have_accessible_name('Co-Crewmates')
        self.assertEqual(sum(r['type'] == 'session.attach' for r in self.requests), 1)
        self.assertTrue(await page.evaluate('document.documentElement.scrollWidth === innerWidth'))
        await page.get_by_role('button', name='Open QA’s dive').click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], 'd' * 32)
        await expect(page.get_by_text('Private QA')).to_be_visible()
        await expect(page.get_by_text('Reply from QA')).to_have_count(0)
        await expect(views).to_have_count(0)
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_visible()

    async def test_dive_management_keeps_sharing_and_navigation_revisions(self):
        page = self.page
        owner, dive = await self.open_saved_dive()
        execution = dict(id='e' * 32, title='Work session', mode='slop')
        self.histories[execution['id']] = execution, [dict(id='turn', role='user', content=[dict(type='text', text='Write announcements')])]
        dive.update(navigationSessionId=execution['id'], navigationTurns=[dict(anchor='turn', revision=1)])
        self.crewmate_state['crewmates'].append(dict(owner, id='peer', name='Design', dives=[]))
        owner['cocrewmateIds'] = ['peer']
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        menu = page.get_by_role('navigation', name='Crewmates')
        await menu.get_by_role('button', name='Co-Crewmates').click()
        await self.confirm_dive_detach()
        await page.get_by_role('button', name='Share message').click()
        dialog = page.get_by_role('dialog', name='Share message')
        await dialog.get_by_role('button', name='Source dive').click()
        await dialog.get_by_role('option', name=dive['title']).click()
        await dialog.get_by_role('button', name='Co-Crewmate').click()
        await dialog.get_by_role('option', name='Design').click()
        await dialog.get_by_label('Message', exact=True).fill('Only this text')
        await dialog.get_by_role('button', name='Share', exact=True).click()
        share = await self.next_request('crewmate.share')
        self.assertEqual((share['sessionId'], share['peerId'], share['text']), (dive['sessionId'], 'peer', 'Only this text'))
        await self.emit(dict(type='crewmate.state', requestId=share['requestId'], state=self.crewmate_state))
        await page.get_by_role('button', name='Revision 1', exact=True).click()
        await page.get_by_role('button', name='Summer launch · Navigation · Turns 1').click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], execution['id'])
        await expect(page.get_by_text('Write announcements')).to_be_visible()
        await menu.get_by_role('button', name='Flows', exact=True).click()
        await self.confirm_dive_detach()
        await page.get_by_role('button', name='Back to dive', exact=True).click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], execution['id'])
        await expect(page.get_by_text('Write announcements')).to_be_visible()

    async def test_dive_buoys_follow_each_crewmate_independently_of_the_open_view(self):
        page = self.page
        owner = await self.create_crewmate()
        first = dict(sessionId='b' * 32, title='Summer launch', source='You', updatedAt=10,
                     running=True, turns=[], memories=[], exchanges=[])
        second = dict(first, sessionId='c' * 32, title='Winter launch', running=False,
                      navigationSessionId='d' * 32, navigationRunning=True)
        pending = dict(first, sessionId='e' * 32, title='Campaign review', waitingFor='permission', status='paused')
        owner['dives'] = [first, second, pending]
        # A running direct Session must not light up its owner's Dives.
        self.crewmate_state['crewmates'].append(dict(owner, name='Design', id='peer', dives=[],
                                                      sessions=[dict(first, sessionId='f' * 32)]))
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        sidebar = page.get_by_role('navigation', name='Crewmates')
        panel = page.get_by_role('region', name='Crewmate', exact=True)
        marketing = sidebar.locator('.crewmate-row').filter(has_text='Marketing')
        design = sidebar.locator('.crewmate-row').filter(has_text='Design')
        dives = sidebar.get_by_role('button', name='Dives')
        await expect(panel.get_by_role('status')).to_have_text('2 running')
        await expect(panel.locator('.flow-status')).to_have_text(['Running', 'Running', 'Paused'])
        await expect(panel.locator('.loading-buoy')).to_have_count(4)  # Name, section and both rows.
        await expect(dives.locator('.loading-buoy')).to_have_count(1)
        await expect(marketing.locator('.loading-buoy')).to_have_count(1)
        await expect(design.locator('.loading-buoy')).to_have_count(0)
        await panel.get_by_role('button', name='Search dives').click()
        await panel.get_by_role('searchbox').fill('review')
        await expect(panel.get_by_text(first['title'])).to_have_count(0)
        await expect(panel.locator('.loading-buoy')).to_have_count(2)
        await sidebar.get_by_role('button', name='Logbook').click()
        await expect(panel.get_by_role('heading', name='Logbook')).to_be_visible()
        await expect(dives.locator('.loading-buoy')).to_have_count(1)
        await expect(panel.locator('.loading-buoy')).to_have_count(1)
        await design.get_by_role('button', name='Design', exact=True).click()
        await expect(panel.get_by_role('status')).to_have_text('0 running')
        await expect(dives.locator('.loading-buoy')).to_have_count(0)
        await expect(marketing.locator('.loading-buoy')).to_have_count(1)
        first.update(running=False, status='completed')
        await self.emit(dict(type='sessions.changed', activity={}, sessions=[
            dict(id=first['sessionId'], title=first['title'], dive=True, unseenCompletion=True)]))
        await expect(marketing.locator('.anchor')).to_have_count(1)
        await marketing.locator('.recent-session').click()
        await expect(panel.get_by_role('status')).to_have_text('1 running')
        await expect(marketing.locator('.loading-buoy')).to_have_count(1)
        await expect(dives.locator('.loading-buoy')).to_have_count(1)
        second.update(navigationRunning=False, status='completed')
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(panel.get_by_role('status')).to_have_text('0 running')
        await expect(panel.locator('.flow-status')).to_have_text(['Completed', 'Completed', 'Paused'])
        await expect(panel.locator('.loading-buoy')).to_have_count(0)
        await expect(sidebar.locator('.loading-buoy')).to_have_count(0)
        for item in (marketing, dives, panel):
            await expect(item.locator('.anchor')).to_have_count(1)
            await expect(item.get_by_role('img', name='Awaiting decision')).to_have_count(1)

    async def test_dive_alerts_stay_with_their_crewmate_until_each_dive_opens(self):
        page = self.page
        crewmate = await self.create_crewmate()
        self.ready_info['session_pins'] = True
        first = dict(id='b' * 32, title='Summer launch', dive=True, pinned=True, unseenCompletion=True)
        second = dict(id='c' * 32, title='Winter launch', unseenCompletion=True)  # Older daemon, no flag.
        other = dict(id='d' * 32, title='Other workspace voyage', voyage=True, unseenCompletion=True)
        sessions = [first, second, other, self.session]
        for session in (first, second):
            crewmate['dives'].append(dict(sessionId=session['id'], title=session['title'], source='You',
                                              updatedAt=10, running=False, turns=[], memories=[], exchanges=[]))
            self.histories[session['id']] = session, []
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state, info=self.ready_info))
        await self.emit(dict(type='sessions.changed', sessions=sessions, activity={}))
        sidebar = page.get_by_role('navigation', name='Crewmates')
        panel = page.get_by_role('region', name='Crewmate', exact=True)
        await expect(sidebar.locator('.anchor')).to_have_count(2)
        await expect(panel.locator('.anchor')).to_have_count(2)
        await expect(page.locator('.recent-session-row .recent-session-title')).to_have_text([self.session['title']])
        await page.locator('button.sessions-more').click()
        await expect(page.get_by_role('dialog').locator('.recent-session-title')).to_have_text([self.session['title']])
        await page.keyboard.press('Escape')
        await sidebar.get_by_role('button', name='Dives').click()
        self.assertFalse(any(r['type'] == 'session.attach' for r in self.requests))
        for index, session in enumerate((first, second)):
            await panel.get_by_role('button', name=re.compile(session['title'])).click()
            self.assertEqual((await self.next_request('session.attach'))['sessionId'], session['id'])
            await expect(page.get_by_role('button', name='Back to dives')).to_be_visible()
            del session['unseenCompletion']
            await self.emit(dict(type='sessions.changed', sessions=sessions, activity={}))
            await page.get_by_role('button', name='Back to dives').click()
            await self.confirm_dive_detach()
            await expect(panel.locator('.anchor')).to_have_count(1 - index)
            await expect(sidebar.locator('.anchor')).to_have_count(2 if not index else 0)
        await self.emit(dict(type='sessions.changed', activity={first['id']: dict(waitingFor='permission', working=True)}))
        await expect(sidebar.get_by_role('img', name='Awaiting decision')).to_have_count(2)
        await expect(panel.get_by_role('img', name='Awaiting decision')).to_have_count(1)
        crewmate['dives'][1].update(navigationSessionId='e' * 32, navigationRunning=True, navigationWaitingFor='permission')
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await expect(panel.get_by_role('img', name='Awaiting decision')).to_have_count(2)
        await expect(panel.get_by_role('button', name=re.compile(second['title']))).to_contain_text('Paused')

    async def test_sidebar_imports_only_legacy_pins_without_a_daemon_choice(self):
        page = self.page
        legacy = {'id': 'b' * 32, 'title': 'Legacy'}
        unpinned = {'id': 'c' * 32, 'title': 'Removed', 'pinned': False}
        await page.evaluate("ids => localStorage.setItem('sos.web.pinnedSessions', JSON.stringify(ids))",
                            [legacy['id'], unpinned['id'], 'other-daemon'])
        await page.reload()
        await expect(page.locator('.recent-session-title')).to_have_text([self.session['title']])
        await self.emit({'type': 'session.listed', 'sessions': [legacy, unpinned], 'info': {'session_pins': True}})
        request = await self.next_request('session.set_pinned')
        self.assertEqual(request['sessionId'], legacy['id'])
        self.assertTrue(request['ifUnset'] and request['pinned'])
        await self.emit({**request, 'type': 'session.pinned'})
        pinned = page.get_by_role('navigation', name='Pinned sessions', exact=True).locator('.recent-session-title')
        await expect(pinned).to_have_text(['Legacy'])
        self.assertEqual(await page.evaluate("JSON.parse(localStorage.getItem('sos.web.pinnedSessions'))"), ['other-daemon'])
        await self.emit({'type': 'sessions.changed', 'sessions': [dict(legacy, pinned=False), unpinned]})
        await expect(pinned).to_have_count(0)
        self.assertEqual(sum(r['type'] == 'session.set_pinned' for r in self.requests), 1)

    async def test_sidebar_pins_survive_search_updates_and_reload(self):
        page = self.page
        titles = page.locator('.recent-session-title')
        headings = page.locator('.recents-heading')
        pinned = page.get_by_role('navigation', name='Pinned sessions', exact=True).locator('.recent-session-title')
        conversations = page.get_by_role('navigation', name='Sessions', exact=True).locator('.recent-session-title')
        await expect(titles).to_have_text([self.session['title']])
        await expect(headings).to_have_text(['Sessions'])
        recent = {'id': 'b' * 32, 'title': 'Recent chat', 'lastUserMessageAt': 30}
        older = {'id': 'c' * 32, 'title': 'Older chat', 'lastUserMessageAt': 10}
        sessions = [recent, older, self.session]
        await self.emit({'type': 'session.listed', 'sessions': sessions, 'info': {'session_pins': True, 'temporary_chats': True}})
        await expect(titles).to_have_text(['Recent chat', 'Older chat', self.session['title']])
        row = page.locator('.recent-session-row').filter(has_text='Older chat')
        pin = row.get_by_role('button', name='Pin session: Older chat')
        await row.hover()
        await pin.click()
        unaffected = page.locator('.recent-session').filter(has_text='Recent chat')
        await expect(unaffected).to_be_disabled()
        await expect(unaffected).to_have_css('opacity', '1')
        for label in ('New session', 'New temporary chat'):
            button = page.get_by_role('button', name=label, exact=True)
            await expect(button).to_be_disabled()
            await expect(button).to_have_css('opacity', '1')
        await self.confirm_pin(older, True)
        await expect(headings).to_have_text(['Pinned sessions', 'Sessions'])
        await expect(pinned).to_have_text(['Older chat'])
        await expect(conversations).to_have_text(['Recent chat', self.session['title']])
        picker = await self.open_sessions()
        search = picker.locator('.session-search')
        results = picker.locator('.recent-session-title')
        await expect(results).to_have_text(['Recent chat', 'Older chat', self.session['title']])
        pin = picker.get_by_role('button', name='Pin session: Older chat')
        await expect(pin).to_have_attribute('aria-pressed', 'true')
        await search.fill('older')
        await expect(results).to_have_text(['Older chat'])
        await expect(picker.locator('.session-search-empty')).to_have_count(0)
        await search.fill('recent')
        await expect(results).to_have_text(['Recent chat'])
        await search.fill('chat')
        older['title'] = 'Renamed chat'
        await self.emit({'type': 'sessions.changed', 'sessions': sessions, 'activity': {}})
        await expect(results).to_have_text(['Recent chat', 'Renamed chat'])
        self.assertFalse(any(item['type'] in ('session.attach', 'session.new') for item in self.requests))

        await page.reload()
        await expect(titles).to_have_text([self.session['title']])
        await self.emit({'type': 'session.listed', 'sessions': sessions, 'info': {'session_pins': True}})
        await expect(pinned).to_have_text(['Renamed chat'])
        pin = page.get_by_role('button', name='Pin session: Renamed chat')
        await expect(pin).to_have_attribute('title', 'Unpin session')
        await pin.click()
        await self.confirm_pin(older, False)
        await expect(headings).to_have_text(['Sessions'])
        await expect(conversations).to_have_text(['Recent chat', 'Renamed chat', self.session['title']])

    async def test_sidebar_sorts_pinned_conversations_by_last_send(self):
        page = self.page
        await expect(page.locator('.recent-session-title')).to_have_text([self.session['title']])
        first = {'id': 'b' * 32, 'title': 'First', 'lastUserMessageAt': 30}
        second = {'id': 'c' * 32, 'title': 'Second', 'lastUserMessageAt': 10, 'updatedAt': 40}
        sessions = [first, second, self.session]
        await self.emit({'type': 'session.listed', 'sessions': sessions, 'info': {'session_pins': True}})
        conversations = page.get_by_role('navigation', name='Sessions', exact=True)
        pinned = page.get_by_role('navigation', name='Pinned sessions', exact=True).locator('.recent-session-title')
        for session in (first, second):
            title = session['title']
            await conversations.locator('.recent-session-row').filter(has_text=title).hover()
            await conversations.get_by_role('button', name=f'Pin session: {title}').click()
            await self.confirm_pin(session, True)
        await expect(pinned).to_have_text(['First', 'Second'])
        await expect(conversations.locator('.recent-session-title')).to_have_text([self.session['title']])
        second['lastUserMessageAt'] = 50
        await self.emit({'type': 'sessions.changed', 'sessions': sessions, 'activity': {}})
        await expect(pinned).to_have_text(['Second', 'First'])
        toggle = page.get_by_role('button', name='Pin session: Second')
        await toggle.press('Enter')
        await self.confirm_pin(second, False)
        await expect(pinned).to_have_text(['First'])
        await expect(conversations.locator('.recent-session-title')).to_have_text(['Second', self.session['title']])
        await expect(toggle).to_be_focused()
        await page.keyboard.press('Enter')
        await self.confirm_pin(second, True)
        await expect(pinned).to_have_text(['Second', 'First'])
        await expect(toggle).to_be_focused()

    async def test_settings_are_available_without_stopping_the_running_session(self):
        page = self.page
        await page.get_by_role('button', name='Settings', exact=True).click()
        settings = page.get_by_role('dialog', name='Settings', exact=True)
        await settings.get_by_role('button', name='Providers').click()
        request = await self.next_request('provider.list')
        await self.emit({'type': 'provider.listed', 'requestId': request['requestId'], 'providers': [
            {'id': 'openai', 'name': 'OpenAI', 'connected': True}]})
        await settings.get_by_role('button', name=re.compile('OpenAI')).click()
        await expect(settings.get_by_role('button', name='Select provider')).to_be_enabled()
        await settings.get_by_role('button', name='Permissions').click()
        await expect(settings.get_by_role('radio').first).to_be_enabled()
        await settings.get_by_role('button', name='General').click()
        await settings.get_by_role('button', name='MCP servers').click()
        await self.next_request('mcp.list')
        await expect(page).to_have_title('[Running] Bash prompt test · SOS')
        self.assertFalse(any(item['type'] in ('execution.cancel', 'provider.select', 'session.new') for item in self.requests))

    async def test_sidebar_tags_survive_reload_and_combine_with_search(self):
        page = self.page
        older = {'id': 'b' * 32, 'title': 'Older chat', 'updatedAt': 10}
        recent = {'id': 'c' * 32, 'title': 'Recent chat', 'updatedAt': 20}
        sessions = [self.session, older, recent]
        info = {'session_tags': True, 'session_pins': True}
        await self.emit({'type': 'session.listed', 'sessions': sessions, 'info': info})
        titles = page.locator('.recent-session-title')
        menu = page.get_by_role('button', name='Conversation actions')
        await expect(menu).to_be_enabled()
        dialog = page.get_by_role('dialog', name='Tags')
        field = dialog.get_by_label('Add tags')

        async def edit(title):
            row = page.locator('.recent-session-row').filter(has_text=title)
            await row.hover()
            await row.get_by_role('button', name=f'More actions: {title}').click()
            await row.get_by_role('menuitem', name='Tags').click()
            await expect(field).to_be_focused()

        async def saved(session, tags):
            request = await self.next_request('session.set_tags')
            self.assertEqual((request['sessionId'], request['tags']), (session['id'], tags))
            session['tags'] = tags
            await self.emit({**request, 'type': 'session.tagged', 'info': info})
            await expect(dialog).to_be_hidden()

        await edit('Older chat')
        await field.press_sequentially('Web ')
        await expect(field).to_have_value('')
        await field.fill('  web   urgent ')
        await expect(dialog.get_by_role('button', name='Remove tag: web')).to_have_count(1)
        await dialog.get_by_role('button', name='Save').click()
        await saved(older, ['web', 'urgent'])
        await edit('Recent chat')
        await expect(dialog.get_by_role('button', name='Add tag: urgent')).to_be_visible()
        await field.fill('W')
        await expect(dialog.get_by_role('button', name='Add tag: urgent')).to_have_count(0)
        await dialog.get_by_role('button', name='Add tag: web').click()
        await expect(field).to_have_value('')
        await expect(dialog.get_by_role('button', name='Add tag: web')).to_have_count(0)
        await field.press('Enter')
        await saved(recent, ['web'])
        self.assertIsNone(await page.evaluate("localStorage.getItem('sos.web.sessionTags')"))
        await page.locator('.recent-session-row').filter(has_text='Older chat').hover()
        await page.get_by_role('button', name='Pin session: Older chat').click()
        await self.confirm_pin(older, True)
        await expect(page.get_by_role('navigation', name='Pinned sessions', exact=True)).to_be_visible()
        await page.reload()
        await expect(titles).to_have_text([self.session['title']])
        await self.emit({'type': 'session.listed', 'sessions': sessions, 'info': info})
        await menu.click()
        await page.get_by_role('menuitem', name='Filter by tag').click()
        tag_field = page.get_by_role('textbox', name='Filter by tag')
        await expect(tag_field).to_be_focused()
        await tag_field.fill('W')
        await expect(page.get_by_role('button', name='Add tag: urgent')).to_have_count(0)
        await page.get_by_role('button', name='Add tag: web').click()
        await expect(tag_field).to_be_hidden()
        await expect(titles).to_have_text(['Older chat', 'Recent chat'])
        await menu.click()
        await page.get_by_role('menuitem', name='Filter by tag').click()
        await tag_field.fill('URGENT')
        await tag_field.press('Enter')
        await expect(titles).to_have_text(['Older chat'])
        picker = await self.open_sessions()
        await picker.get_by_role('searchbox').fill('recent')
        await expect(picker.locator('.session-search-empty')).to_have_text('No matching sessions')
        await picker.get_by_role('button', name='Remove filter: urgent').click()
        await expect(picker.locator('.recent-session-title')).to_have_text(['Recent chat'])
        await picker.get_by_role('searchbox').fill('chat')
        await expect(picker.locator('.recent-session-title')).to_have_text(['Recent chat', 'Older chat'])
        await picker.get_by_role('button', name='Close sessions').click()
        await expect(picker).to_be_hidden()
        await expect(titles).to_have_text(['Older chat', 'Recent chat'])
        await edit('Recent chat')
        await dialog.get_by_role('button', name='Remove tag: web').click()
        await dialog.get_by_role('button', name='Cancel').click()
        await edit('Recent chat')
        await dialog.get_by_role('button', name='Remove tag: web').click()
        await dialog.get_by_role('button', name='Save').click()
        await saved(recent, [])
        await expect(titles).to_have_text(['Older chat'])
        recent['tags'] = ['web']
        await self.emit({'type': 'sessions.changed', 'sessions': sessions, 'catalogChanged': True})
        await expect(titles).to_have_text(['Older chat', 'Recent chat'])
        await page.get_by_role('button', name='Remove filter: web').click()
        await expect(titles).to_have_text(['Older chat', 'Recent chat', self.session['title']])

    async def test_sidebar_selection_preserves_filters_and_retries_only_unfinished_tags(self):
        page = self.page
        first = dict(self.session, tags=['web'], pinned=True)
        second = {'id': 'c' * 32, 'title': 'Other session', 'tags': ['web', 'mobile']}
        locked = {'id': 'd' * 32, 'title': 'Locked', 'tags': ['web']}
        info = {'session_tags': True, 'session_pins': True}
        await self.emit({'type': 'session.listed', 'sessions': [first, second, locked], 'info': info,
                         'activity': {locked['id']: {'openedBy': 'mobile'}}})
        menu = page.get_by_role('button', name='Conversation actions')
        await menu.click()
        await page.get_by_role('menuitem', name='Filter by tag').click()
        await page.get_by_role('textbox', name='Filter by tag').press_sequentially('web ')
        picker = await self.open_sessions()
        menu = picker.get_by_role('button', name='Conversation actions')
        await menu.click()
        await picker.get_by_role('menuitem', name='Select').click()
        tag = picker.get_by_role('button', name='Tag selected conversations')
        await expect(tag).to_be_disabled()
        await expect(picker.get_by_role('checkbox', name='Locked')).to_be_disabled()
        await expect(picker.locator('.pin-session, .more-session')).to_have_count(0)
        await picker.get_by_text(first['title'], exact=True).click()
        await expect(picker.get_by_role('checkbox', name=first['title'])).to_be_checked()
        search = picker.get_by_role('searchbox')
        await search.fill('Other')
        await picker.get_by_role('checkbox', name='Other session').check()
        await expect(picker.get_by_text('2 selected')).to_be_visible()
        await tag.click()
        dialog = page.get_by_role('dialog', name='Tag 2 conversations')
        apply = dialog.get_by_role('button', name='Apply')
        await expect(apply).to_be_disabled()
        await dialog.get_by_role('button', name='Add tag: mobile').click()
        await dialog.get_by_label('Add tags').fill('urgent')
        await apply.click()
        req = await self.next_request('session.add_tags')
        self.assertEqual((req['sessionId'], req['tags']), (first['id'], ['mobile', 'urgent']))
        await self.emit({**req, 'type': 'session.tagged', 'tags': ['web', 'mobile', 'urgent']})
        req = await self.next_request('session.add_tags')
        self.assertEqual(req['sessionId'], second['id'])
        await self.emit({'type': 'request.failed', 'requestId': req['requestId'], 'error': 'Session busy'})
        retry = page.get_by_role('dialog', name='Tag 1 conversation')
        await expect(retry.get_by_role('alert')).to_contain_text('1 remaining')
        await retry.get_by_role('button', name='Apply').click()
        req = await self.next_request('session.add_tags')
        self.assertEqual((req['sessionId'], req['tags']), (second['id'], ['mobile', 'urgent']))
        await self.emit({**req, 'type': 'session.tagged', 'tags': ['web', 'mobile', 'urgent']})
        await expect(menu).to_be_visible()
        await expect(search).to_have_value('Other')
        await expect(picker.get_by_role('button', name='Remove filter: web')).to_be_visible()
        await search.clear()
        await expect(picker.get_by_role('button', name='Pin session: ' + first['title'])).to_have_attribute('aria-pressed', 'true')
        self.assertFalse(any(r['type'] in ('session.attach', 'session.set_tags') for r in self.requests))

    async def test_sidebar_narrow_selection_actions_and_cancel(self):
        page = self.page
        await page.set_viewport_size({'width': 390, 'height': 720})
        await page.get_by_role('button', name='Saved sessions').click()
        menu = page.get_by_role('button', name='Conversation actions')
        await menu.click()
        await page.get_by_role('menuitem', name='Filter by tag').click()
        await expect(page.get_by_text('No matching tags')).to_be_visible()
        await page.get_by_role('button', name='Clear tag filter').click()
        await menu.click()
        await page.get_by_role('menuitem', name='Select').click()
        await expect(page.locator('.new-chat-actions')).to_have_count(0)
        choice = page.get_by_role('checkbox', name=self.session['title'])
        await choice.check()
        await expect(page.get_by_text('1 selected')).to_be_visible()
        delete = page.get_by_role('button', name='Delete selected conversations')
        await expect(delete).to_be_in_viewport()
        self.assertGreater((await delete.bounding_box())['y'], 600)
        await choice.uncheck()
        await expect(delete).to_be_disabled()
        await page.get_by_role('button', name='Cancel selection').click()
        await expect(menu).to_be_visible()
        await expect(page.locator('.new-chat-actions')).to_be_visible()
        self.assertFalse(any(r['type'] in ('session.delete', 'session.new') for r in self.requests))

    async def test_sidebar_selection_delete_requires_confirmation_and_reset(self):
        page = self.page
        other = {'id': 'b' * 32, 'title': 'Old chat'}
        await self.emit({'type': 'session.listed', 'sessions': [self.session, other]})
        menu = page.get_by_role('button', name='Conversation actions')
        await menu.click()
        await page.get_by_role('menuitem', name='Select').click()
        delete = page.get_by_role('button', name='Delete selected conversations')
        await expect(delete).to_be_disabled()
        await page.get_by_role('checkbox', name='Old chat').check()
        await page.get_by_role('checkbox', name=self.session['title']).check()
        await delete.click()
        dialog = page.get_by_role('dialog', name='Delete 2 conversations?')
        await dialog.get_by_role('button', name='Cancel').click()
        self.assertFalse(any(r['type'] in ('session.new', 'session.delete') for r in self.requests))
        await delete.click()
        await dialog.get_by_role('button', name='Delete').click()
        reset = await self.next_request('session.new')
        self.assertFalse(any(r['type'] == 'session.delete' for r in self.requests))
        await self.emit({'type': 'session.reset', 'requestId': reset['requestId'], 'info': {}})
        for item in (other, self.session):
            req = await self.next_request('session.delete')
            self.assertEqual(req['sessionId'], item['id'])
            self.assertTrue(req['stopRunning'])
            await self.emit({**req, 'type': 'session.deleted'})
        await expect(menu).to_be_visible()
        await expect(page.locator('.recent-session-row')).to_have_count(0)
        self.assertFalse(any(r['type'].startswith('worktree.') for r in self.requests))

    async def preview_cleanup(self, group, *, dirty=False):
        preview = await self.next_request('worktree.preview')
        self.assertEqual((preview['cleanup'], preview['paths']), (group['cleanup'], group['paths']))
        sizes = await self.next_request('worktree.sizes')
        self.assertEqual(sizes['cleanup'], group['cleanup'])
        await self.emit({'type': 'worktree.previewed', 'requestId': preview['requestId'], 'confirmation': 'reviewed',
                         'targets': [{'path': path, 'dirty': dirty} for path in group['paths']],
                         'requiresLoss': dirty, 'conversations': []})
        dialog = self.page.get_by_role('dialog', name='Worktrees')
        await expect(dialog.get_by_role('button', name='Cancel')).to_be_focused()
        await expect(dialog).to_contain_text('The conversation was deleted. Cancel to keep its worktrees.')
        for path in group['paths']:
            await expect(dialog).to_contain_text(path)
        return dialog

    async def test_delete_session_offers_worktrees_one_repository_at_a_time(self):
        page = self.page
        await self.finish_workspace_turn()
        toggle = page.get_by_role('switch', name='Slop mode')
        await toggle.click()
        await expect(toggle).to_be_checked()
        other = {'id': 'b' * 32, 'title': 'Old chat'}
        await self.emit({'type': 'session.listed', 'sessions': [self.session, other]})
        row = page.locator('.recent-session-row').filter(has_text='Old chat')
        await row.hover()
        await row.get_by_role('button', name='More actions: Old chat').click()
        await row.get_by_role('menuitem', name='Delete').click()
        await page.get_by_role('dialog', name='Confirm action').get_by_text('Continue').click()
        request = await self.next_request('session.delete')
        first = {'paths': ['/a/one', '/a/two'], 'cleanup': 'first'}
        second = {'paths': ['/b/three'], 'cleanup': 'second'}
        await self.emit({**request, 'type': 'session.deleted', 'createdWorktrees': [first, second]})
        await expect(row).to_have_count(0)
        dialog = await self.preview_cleanup(first)
        self.assertEqual(sum(r['type'] == 'worktree.preview' for r in self.requests), 1)
        await dialog.get_by_role('button', name='Cancel').click()
        dialog = await self.preview_cleanup(second, dirty=True)
        await dialog.get_by_role('button', name='Confirm deletion').click()
        await expect(dialog).to_contain_text('Discard uncommitted changes?')
        self.assertFalse(any(r['type'] == 'worktree.remove' for r in self.requests))
        await dialog.get_by_role('button', name='Confirm permanent deletion').click()
        remove = await self.next_request('worktree.remove')
        self.assertEqual((remove['paths'], remove['cleanup'], remove['confirmation'], remove['acceptLoss'], remove['deleteSessions']),
                         (second['paths'], 'second', 'reviewed', True, False))
        await self.emit({'type': 'worktree.deleted', 'requestId': remove['requestId'], 'deleted': 1, 'error': ''})
        await expect(dialog).to_have_count(0)
        self.assertFalse(any(r['type'] in ('worktree.list', 'worktree.switch', 'workspace.switch', 'session.new', 'session.attach')
                             for r in self.requests))

    async def test_cleanup_in_sane_requires_explicit_switch_and_mode_acknowledgement(self):
        self.hold_mode = True
        page = self.page
        await self.finish_workspace_turn()
        await expect(page.locator('.recent-session-title')).to_have_text([self.session['title']])
        rows = [{'id': letter * 32, 'title': f'Old {letter}'} for letter in 'bcd']
        await self.emit({'type': 'session.listed', 'sessions': [self.session, *rows]})
        dialog = page.get_by_role('dialog', name='Confirm action')
        for item, action in zip(rows, ['cancel', 'refused', 'accepted']):
            row = page.locator('.recent-session-row').filter(has_text=item['title'])
            await row.hover()
            await row.get_by_role('button', name='More actions: ' + item['title']).click()
            await row.get_by_role('menuitem', name='Delete').click()
            await dialog.get_by_text('Continue').click()
            request = await self.next_request('session.delete')
            group = {'paths': ['/repo/' + action], 'cleanup': action}
            await self.emit({**request, 'type': 'session.deleted', 'createdWorktrees': [group], 'requiresSlop': True})
            await expect(dialog).to_contain_text('Switch to Slop to review worktrees created by the deleted conversation?')
            await expect(row).to_have_count(0)
            if action == 'cancel':
                await dialog.get_by_role('button', name='Cancel').click()
                self.assertFalse(any(r['type'] == 'mode.set' for r in self.requests))
                continue
            await dialog.get_by_text('Continue').click()
            change = await self.next_request('mode.set')
            self.assertEqual(change['mode'], 'slop')
            self.assertFalse(any(r['type'].startswith('worktree.') for r in self.requests))
            if action == 'refused':
                await self.emit({'type': 'request.failed', 'requestId': change['requestId'], 'error': 'Mode rejected'})
                await expect(page.get_by_role('switch', name='Slop mode')).not_to_have_attribute('aria-busy', 'true')
                continue
            await self.emit({**change, 'type': 'mode.updated'})
            cleanup = await self.preview_cleanup(group)
            await cleanup.get_by_role('button', name='Cancel').click()
        await expect(page.get_by_role('switch', name='Slop mode')).to_be_checked()
        self.assertFalse(any(r['type'] == 'worktree.remove' for r in self.requests))

    async def test_bulk_delete_offers_cleanup_for_successes_even_after_failure(self):
        page = self.page
        await self.finish_workspace_turn()
        toggle = page.get_by_role('switch', name='Slop mode')
        await toggle.click()
        await expect(toggle).to_be_checked()
        rows = [{'id': letter * 32, 'title': f'Old {letter}'} for letter in 'bc']
        await self.emit({'type': 'session.listed', 'sessions': [self.session, *rows]})
        await page.get_by_role('button', name='Conversation actions').click()
        await page.get_by_role('menuitem', name='Select').click()
        for row in rows:
            await page.get_by_role('checkbox', name=row['title']).check()
        await page.get_by_role('button', name='Delete selected conversations').click()
        await page.get_by_role('dialog', name='Delete 2 conversations?').get_by_role('button', name='Delete').click()
        group = {'paths': ['/repo/topic'], 'cleanup': 'topic'}
        request = await self.next_request('session.delete')
        await self.emit({**request, 'type': 'session.deleted', 'createdWorktrees': [group]})
        request = await self.next_request('session.delete')
        await self.emit({'type': 'request.failed', 'requestId': request['requestId'], 'error': 'Session busy'})
        dialog = await self.preview_cleanup(group)
        await page.keyboard.press('Escape')
        await expect(dialog).to_have_count(0)
        await expect(page.get_by_role('checkbox', name='Old c')).to_be_checked()
        self.assertFalse(any(r['type'] == 'worktree.remove' for r in self.requests))

    async def test_sidebar_legacy_tags_require_a_confirmed_save(self):
        page = self.page
        info = {'session_tags': True}
        await page.evaluate("id => localStorage.setItem('sos.web.sessionTags', JSON.stringify({[id]: 'local'}))", self.session['id'])
        await self.emit({'type': 'session.listed', 'sessions': [dict(self.session, tags=['shared'])], 'info': info})
        row = page.locator('.recent-session-row')
        await row.hover()
        await row.get_by_role('button', name='More actions: Bash prompt test').click()
        await row.get_by_role('menuitem', name='Tags').click()
        dialog = page.get_by_role('dialog', name='Tags')
        await expect(dialog.get_by_role('button', name='Remove tag: local')).to_be_visible()
        await expect(dialog.get_by_role('button', name='Remove tag: shared')).to_be_visible()
        self.assertFalse(any(item['type'] == 'session.set_tags' for item in self.requests))
        save = dialog.get_by_role('button', name='Save')
        await save.click()
        request = await self.next_request('session.set_tags')
        self.assertEqual(request['tags'], ['shared', 'local'])
        await self.emit({'type': 'request.failed', 'requestId': request['requestId'], 'error': 'Session busy', 'info': info})
        await expect(dialog.get_by_role('alert')).to_contain_text('Session busy')
        self.assertIn('local', await page.evaluate("localStorage.getItem('sos.web.sessionTags')"))
        await save.click()
        request = await self.next_request('session.set_tags')
        await self.emit({**request, 'type': 'session.tagged', 'info': info})
        await expect(dialog).to_be_hidden()
        self.assertIsNone(await page.evaluate("localStorage.getItem('sos.web.sessionTags')"))

    async def test_sidebar_rename_running_session(self):
        row = self.page.locator('.recent-session-row')
        more = row.get_by_role('button', name='More actions: Bash prompt test')
        rename = row.get_by_role('menuitem', name='Rename')
        await expect(more).to_be_hidden()
        await row.hover()
        await expect(more).to_be_enabled()
        await expect(rename).to_have_count(0)
        await more.press('ArrowDown')
        await expect(rename).to_be_focused()
        await self.page.keyboard.press('ArrowDown')
        await expect(row.get_by_role('menuitem', name='Tags')).to_be_focused()
        await self.page.keyboard.press('ArrowDown')
        await expect(row.get_by_role('menuitem', name='Delete')).to_be_focused()
        await self.page.keyboard.press('Escape')
        await expect(more).to_be_focused()
        await expect(row.get_by_role('menu')).to_have_count(0)
        await more.click()
        await rename.click()
        dialog = self.page.get_by_role('dialog', name='Rename session')
        field = dialog.get_by_label('Session title')
        await expect(field).to_have_value(self.session['title'])
        await field.fill('   ')
        await expect(dialog.get_by_text('Save')).to_be_disabled()
        await field.press('Escape')
        await expect(dialog).to_be_hidden()
        self.assertFalse(any(item['type'] == 'session.rename' for item in self.requests))
        await row.hover()
        await more.click()
        await rename.click()
        await field.fill('  New title  ')
        await field.press('Enter')
        request = await self.next_request('session.rename')
        self.assertEqual((request['sessionId'], request['title']), (self.session['id'], 'New title'))
        await self.emit({**request, 'type': 'session.renamed'})
        await expect(row.locator('.recent-session-title')).to_have_text('New title')
        await expect(self.page.locator('.session-title')).to_have_text('New title')
        await expect(self.page).to_have_title('[Running] New title · SOS')
        self.assertFalse(any(item['type'] in ('session.attach', 'session.new') for item in self.requests))

    async def test_sidebar_delete_running_session_waits_for_reset(self):
        row = self.page.locator('.recent-session-row')
        await row.hover()
        await row.get_by_role('button', name='More actions: Bash prompt test').click()
        await row.get_by_role('menuitem', name='Delete').click()
        dialog = self.page.get_by_role('dialog', name='Confirm action')
        await expect(dialog).to_contain_text('will stop')
        self.assertFalse(any(item['type'] in ('execution.cancel', 'session.new', 'session.delete') for item in self.requests))
        await dialog.get_by_text('Continue').click()
        reset = await self.next_request('session.new')
        self.assertFalse(any(item['type'] == 'session.delete' for item in self.requests))
        await self.emit({'type': 'session.reset', 'requestId': reset['requestId'], 'info': {}})
        delete = await self.next_request('session.delete')
        self.assertEqual(delete['sessionId'], self.session['id'])
        self.assertTrue(delete['stopRunning'])
        await self.emit({**delete, 'type': 'session.deleted'})
        await expect(row).to_have_count(0)

    async def test_sidebar_delete_requires_confirmation_without_switching(self):
        page = self.page
        await expect(page.locator('.recent-session-title')).to_have_text([self.session['title']])
        other = {'id': 'b' * 32, 'title': 'Old chat', 'updatedAt': 30}
        await self.emit({'type': 'session.listed', 'sessions': [self.session, other], 'info': {'session_pins': True},
                         'activity': {other['id']: {'working': True, 'waitingFor': 'permission'}}})
        row = page.locator('.recent-session-row').filter(has_text='Old chat')
        await expect(row).to_be_visible()
        more = row.get_by_role('button', name='More actions: Old chat')
        delete = row.get_by_role('menuitem', name='Delete')
        await row.hover()
        pin = row.get_by_role('button', name='Pin session: Old chat')
        await pin.click()
        await self.confirm_pin(other, True)
        await expect(pin).to_have_attribute('aria-pressed', 'true')
        await row.hover()
        await more.click()
        await expect(delete).to_be_visible()
        await page.get_by_role('heading', name='Sessions', exact=True).click()
        await expect(delete).to_have_count(0)
        await row.hover()
        await more.click()
        await delete.click()
        dialog = page.get_by_role('dialog', name='Confirm action')
        await expect(dialog).to_contain_text('Old chat')
        await dialog.get_by_text('Cancel').click()
        self.assertFalse(any(item['type'] == 'session.delete' for item in self.requests))
        await expect(pin).to_have_attribute('aria-pressed', 'true')
        await row.hover()
        await more.click()
        await delete.click()
        await dialog.get_by_text('Continue').click()
        request = await self.next_request('session.delete')
        self.assertEqual(request['sessionId'], other['id'])
        self.assertTrue(request['stopRunning'])
        await self.emit({'type': 'session.deleted', 'requestId': request['requestId'], 'sessionId': other['id']})
        await expect(row).to_have_count(0)
        await expect(page.get_by_role('heading', name='Pinned sessions', exact=True)).to_have_count(0)
        self.assertNotIn(other['id'], await page.evaluate('JSON.stringify(localStorage)'))
        self.assertFalse(any(item['type'] in ('session.attach', 'session.new') for item in self.requests))

    async def test_switch_during_execution_and_show_pending_input_from_session_list(self):
        other = dict(self.session, id='b' * 32, title='Another conversation')
        self.histories[other['id']] = (other, [])
        await self.emit({'type': 'session.listed', 'sessions': [self.session, other], 'activity': {
            self.session['id']: {'working': True, 'openedBy': 'web', 'waitingFor': 'permission'}}})
        row = self.page.locator('.recent-session').filter(has_text=self.session['title'])
        await expect(row).to_have_attribute('title', f"{self.session['title']} · Approval needed")
        await expect(row).to_have_text(self.session['title'])
        await expect(row.locator('..')).to_have_attribute('data-activity', 'waiting')
        await expect(row.locator('..')).to_have_css('background-color', 'rgba(0, 0, 0, 0)')
        hand = row.locator('.session-sprite')
        await expect(hand).to_have_css('mask-image', re.compile(r'session_hand.*\.png'))
        await expect(hand).to_have_css('background-color', 'rgb(244, 163, 138)')
        await expect(hand).not_to_have_css('mask-position', '0% 0%')
        await self.page.locator('.recent-session').filter(has_text=other['title']).click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], other['id'])
        await expect(self.page.get_by_label('Cancel execution')).to_have_count(0)
        await self.emit({'type': 'sessions.changed', 'activity': {
            self.session['id']: {'working': True, 'openedBy': None, 'waitingFor': 'question'}}})
        await expect(row).to_have_accessible_description('Reply needed')
        await expect(row).to_be_enabled()
        self.assertFalse(any(item['type'] == 'execution.cancel' for item in self.requests))

    async def test_unseen_completion_highlights_only_the_last_reply_once(self):
        page = self.page
        waves = page.locator('.completion-waves')
        self.history_records = [{'id': 'live', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Ready.'}]}]
        await self.emit({'type': 'execution.completed', 'messages': self.history_records})
        await self.next_request('session.history')
        await expect(page.locator('[data-message-id="live"]')).to_be_visible()
        await expect(waves).to_have_count(0)
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Check the build')
        await draft.press('Enter')
        send = await self.next_request('message.send')
        await self.emit({'type': 'message.accepted', 'requestId': send['requestId']})
        other = dict(self.session, id='b' * 32, title='Another conversation')
        self.histories[other['id']] = (other, [])
        sessions = [self.session, other]
        await self.emit({'type': 'session.listed', 'sessions': sessions, 'activity': {self.session['id']: {'working': True}}})
        first = page.locator('.recent-session').filter(has_text=self.session['title'])
        second = page.locator('.recent-session').filter(has_text=other['title'])
        await second.click()
        await expect(second).to_have_attribute('aria-current', 'page')
        await expect(first).to_have_accessible_description('Working')

        self.history_records.extend([
            {'id': 'prompt', 'role': 'user', 'content': [{'type': 'text', 'text': send['text']}]},
            {'id': 'final', 'role': 'assistant', 'textPart': 0, 'content': [{'type': 'text', 'text': 'Checking…'}]},
            {'id': 'activity', 'role': 'activity', 'count': 1, 'content': [], 'kinds': ['reasoning']},
            {'id': 'final', 'role': 'assistant', 'textPart': 2, 'content': [{'type': 'text', 'text': '**Passed** with `npm test`.'}]},
        ])
        self.session['unseenCompletion'] = True
        await self.emit({'type': 'sessions.changed', 'sessions': sessions, 'activity': {}})
        await expect(first).to_have_accessible_description('Finished while away')
        await expect(waves).to_have_count(0)
        await page.clock.install()
        await page.clock.pause_at(await page.evaluate('new Date(Date.now() + 1000).toISOString()'))
        await first.click()
        final = page.locator('[data-message-id="final"][data-text-part="2"]')
        await expect(final.locator('code')).to_have_text('npm test')
        del self.session['unseenCompletion']
        await self.emit({'type': 'sessions.changed', 'sessions': sessions, 'activity': {}})
        await expect(waves).to_have_count(1)
        await expect(final.locator('.completion-waves.visible')).to_have_attribute('aria-hidden', 'true')
        bounds = await final.bounding_box()
        await expect(waves).to_have_css('pointer-events', 'none')
        await expect(waves).to_have_css('color', 'rgb(39, 123, 227)')
        currents = waves.locator('svg')
        await expect(currents).to_have_count(2)
        for current in await currents.all():
            await expect(current.locator('path').first).to_have_css('fill', 'rgb(39, 123, 227)')
            await expect(current.locator('.glint')).to_have_css('stroke', 'rgb(39, 123, 227)')
        # Compare actual pixels without scrolling the target into view or touching the page.
        clip = await waves.bounding_box()
        offsets = 'nodes => nodes.map(n => n.getBoundingClientRect().left)'
        before = await currents.evaluate_all(offsets)
        initial = await page.screenshot(clip=clip)
        await page.clock.run_for(600)
        after = await currents.evaluate_all(offsets)
        self.assertGreater(after[0], before[0])
        self.assertLess(after[1], before[1])
        self.assertNotEqual(await page.screenshot(clip=clip), initial)
        await page.clock.run_for(1300)
        await expect(waves).to_have_css('opacity', '1')
        await page.clock.run_for(550)
        opacity = 'node => Number(getComputedStyle(node).opacity)'
        self.assertAlmostEqual(await waves.evaluate(opacity), .5, delta=.04)
        await final.locator('code').select_text()
        self.assertEqual(await page.evaluate('getSelection().toString()'), 'npm test')
        await page.clock.run_for(549)
        self.assertLess(await waves.evaluate(opacity), .01)
        await page.clock.run_for(1)
        await expect(waves).to_have_count(0)
        await expect(final.locator('code')).to_have_text('npm test')
        self.assertEqual(await final.bounding_box(), bounds)

        await second.click()
        await expect(second).to_have_attribute('aria-current', 'page')
        await expect(first).not_to_have_accessible_description('Finished while away')
        await first.click()
        await expect(final.locator('code')).to_have_text('npm test')
        await expect(waves).to_have_count(0)

        # Another completion in the same conversation gets its own three seconds.
        await second.click()
        await expect(second).to_have_attribute('aria-current', 'page')
        self.session['unseenCompletion'] = True
        self.history_records.append(dict(id='next', role='assistant', content=[dict(type='text', text='Next answer.')]))
        await page.emulate_media(reduced_motion='reduce')
        await first.click()
        await expect(page.locator('[data-message-id="next"] .completion-waves.visible')).to_have_count(1)
        await expect(currents).to_have_count(0)
        self.assertTrue(await waves.evaluate('''node => {
            const probe = document.createElement('span');
            probe.style.background = 'color-mix(in srgb, var(--palette-depth) 13%, transparent)';
            node.append(probe);
            const matches = getComputedStyle(node).backgroundColor === getComputedStyle(probe).backgroundColor;
            probe.remove();
            return matches;
        }'''))
        clip = await waves.bounding_box()
        initial = await page.screenshot(clip=clip)
        await page.clock.run_for(1900)
        self.assertEqual(await page.screenshot(clip=clip), initial)
        await page.clock.run_for(550)
        self.assertAlmostEqual(await waves.evaluate(opacity), .5, delta=.04)
        await page.clock.run_for(550)
        await expect(waves).to_have_count(0)

    async def test_unseen_completion_waves_stay_at_the_bottom_of_long_replies(self):
        page = self.page
        await page.clock.install()
        await page.clock.pause_at(await page.evaluate('new Date(Date.now() + 1000).toISOString()'))
        sessions = [self.session]
        for width, height in ((1440, 900), (390, 420)):
            await page.set_viewport_size(dict(width=width, height=height))
            previous_height = 0
            for lines in (1, 5, 12):
                session = dict(self.session, id=f'{len(sessions):032x}', title=f'Reply {width} {lines}', unseenCompletion=True)
                sessions.append(session)
                text = '  \n'.join(['Checks passed.'] * lines)
                reply = dict(id='answer', role='assistant', content=[dict(type='text', text=text)])
                self.histories[session['id']] = (session, [reply])
                await self.emit(dict(type='session.listed', sessions=sessions, activity={}))
                if width == 390:
                    await page.get_by_role('button', name='Saved sessions').click()
                await page.locator('.recent-session').filter(has_text=session['title']).click()
                waves = page.locator('.completion-waves.visible')
                currents = waves.locator('svg')
                await expect(currents).to_have_count(2)
                layer = await waves.bounding_box()
                self.assertGreater(layer['height'], previous_height)
                previous_height = layer['height']
                if lines > 1:
                    self.assertGreater(layer['height'], 96)
                for current in await currents.all():
                    box = await current.bounding_box()
                    self.assertEqual(box['height'], layer['height'] if lines == 1 else 96)
                    self.assertEqual(box['y'] + box['height'], layer['y'] + layer['height'])
                await page.clock.run_for(3100)
                await expect(waves).to_have_count(0)

    async def test_unseen_completion_waits_for_visible_text_without_moving_the_reader(self):
        page = self.page
        pane = page.locator('.reading-pane')
        waves = page.locator('.completion-waves.visible')
        self.history_records = [dict(id='old', role='assistant', content=[dict(type='text', text='Earlier.\n\n' * 40)])]
        await self.emit(dict(type='execution.completed', messages=self.history_records))
        await self.next_request('session.history')
        await expect(page.locator('[data-message-id="old"]')).to_be_visible()
        await pane.evaluate('node => { node.scrollTop = 90; node.dispatchEvent(new Event("scroll")); }')
        other = dict(self.session, id='b' * 32, title='Another conversation')
        self.histories[other['id']] = (other, [])
        await self.emit(dict(type='session.listed', sessions=[self.session, other], activity={}))
        second = page.locator('.recent-session').filter(has_text=other['title'])
        await second.click()
        await expect(second).to_have_attribute('aria-current', 'page')
        self.history_records.append(dict(id='last', role='assistant', content=[dict(type='text', text='Last answer.')]))
        self.session['unseenCompletion'] = True
        await page.clock.install()
        await page.clock.pause_at(await page.evaluate('new Date(Date.now() + 1000).toISOString()'))
        await page.locator('.recent-session').filter(has_text=self.session['title']).click()
        final = page.locator('[data-message-id="last"] .rich-content')
        await expect(final).to_have_text('Last answer.')
        await expect(final).not_to_be_in_viewport()
        await page.clock.run_for(3100)
        await expect(final.locator('.completion-waves')).to_be_hidden()
        self.assertEqual(await pane.evaluate('node => node.scrollTop'), 90)

        async def hide(hidden):
            await page.evaluate('''hidden => {
                if (hidden) Object.defineProperty(document, 'hidden', { value: true, configurable: true });
                else delete document.hidden;
                document.dispatchEvent(new Event('visibilitychange'));
            }''', hidden)

        await hide(True)
        await pane.evaluate('node => node.scrollTop = node.scrollHeight')
        await expect(final).to_be_in_viewport()
        await page.clock.run_for(3100)
        await expect(waves).to_have_count(0)
        await hide(False)
        await expect(waves).to_have_count(1)
        await page.clock.run_for(2000)
        await pane.evaluate('node => node.scrollTop = 0')
        await expect(final).not_to_be_in_viewport()
        await pane.evaluate('node => node.scrollTop = node.scrollHeight')
        await expect(final).to_be_in_viewport()
        await page.clock.run_for(450)
        self.assertAlmostEqual(await waves.evaluate('node => Number(getComputedStyle(node).opacity)'), .5, delta=.04)
        # Unmounting mid-fade consumes only this reply, not the next one.
        await hide(True)
        await expect(page.locator('.completion-waves')).to_have_count(0)
        await hide(False)
        await expect(page.locator('.completion-waves')).to_have_count(0)

    async def test_shared_send_pulses_without_resizing_the_composer(self):
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this draft')
        composer = self.page.locator('.chat-composer')

        async def composer_size():
            box = await composer.bounding_box()
            return box['width'], box['height']

        before = await composer_size()
        await self.page.evaluate('''() => {
            let pulses = 0;
            document.addEventListener('animationstart', event => {
                if (event.animationName === 'send-pulse') document.body.dataset.pulses = ++pulses;
            });
        }''')
        await self.emit({'type': 'session.updated', 'info': {'send_wait_ms': 10000}})
        timer = self.page.get_by_role('timer')
        await expect(timer).to_be_visible()
        await draft.press('Enter')
        await expect(self.page.locator('body')).to_have_attribute('data-pulses', '1')
        self.assertEqual(await composer_size(), before)
        await self.page.locator('.chat-composer button[type=submit]').click(force=True)
        await expect(self.page.locator('body')).to_have_attribute('data-pulses', '2')
        self.assertEqual(await composer_size(), before)
        await expect(draft).to_have_value('Keep this draft')
        self.assertFalse(any(item['type'] == 'message.send' for item in self.requests))

    async def test_sidebar_search_keeps_send_order_and_distinguishes_ownership_from_work(self):
        page = self.page
        await expect(page.locator('.recent-session-title')).to_have_text([self.session['title']])
        sessions = [
            {'id': 'b' * 32, 'title': 'Fix settings', 'updatedAt': 30},
            self.session,
            {'id': 'c' * 32, 'title': 'Fix sidebar', 'lastUserMessageAt': 10, 'updatedAt': 35, 'lastOpenedAt': 40},
        ]
        await self.emit({'type': 'session.listed', 'sessions': sessions, 'activity': {}})
        titles = page.locator('.session-sidebar .recent-session-title')
        await expect(titles).to_have_text(['Fix settings', 'Fix sidebar', self.session['title']])
        picker = await self.open_sessions()
        search = picker.locator('.session-search')
        results = picker.locator('.recent-session-title')
        await search.fill('fx s')
        await expect(results).to_have_text(['Fix settings', 'Fix sidebar'])
        sessions[2].update(lastUserMessageAt=50, updatedAt=50)
        await self.emit({'type': 'session.listed', 'sessions': sessions, 'activity': {}})
        await expect(results).to_have_text(['Fix sidebar', 'Fix settings'])
        await search.clear()
        await expect(results).to_have_text(['Fix sidebar', 'Fix settings', self.session['title']])
        await page.keyboard.press('Escape')
        await expect(picker).to_be_hidden()
        row = page.locator('.session-sidebar .recent-session').filter(has_text='Fix sidebar')
        title = row.locator('.recent-session-title')
        left = await title.evaluate('node => node.getBoundingClientRect().left')
        await self.emit({'type': 'sessions.changed', 'activity': {'c' * 32: {'openedBy': 'tui', 'working': True}}, 'catalogChanged': False})
        await expect(row).to_be_disabled()
        await expect(row.locator('..')).to_have_attribute('data-activity', 'working')
        await expect(title).to_have_css('color', 'rgb(178, 191, 204)')
        await expect(row.locator('.loading-buoy')).to_have_css('background-color', 'rgb(178, 191, 204)')
        await self.emit({'type': 'sessions.changed', 'activity': {'c' * 32: {'openedBy': None, 'working': True}}, 'catalogChanged': False})
        await expect(row).to_be_enabled()
        await expect(row).to_have_accessible_description('Working')
        await self.check_buoy(row, color='rgb(230, 237, 243)')
        await expect(row.locator('.session-signal')).to_have_css('margin-right', '0px')
        self.assertEqual(left + 36, await title.evaluate('node => node.getBoundingClientRect().left'))
        await expect(title).to_have_css('color', 'rgb(230, 237, 243)')
        await expect(title).to_have_css('background-image', 'none')
        await self.emit({'type': 'sessions.changed', 'activity': {
            'b' * 32: {'working': True}, 'c' * 32: {'working': True}}, 'catalogChanged': False})
        working = page.locator('.session-sidebar [data-activity="working"]').filter(has_text='Fix ')
        await expect(working.locator('.loading-buoy')).to_have_count(2)
        sessions[2]['unseenCompletion'] = True
        await self.emit({'type': 'sessions.changed', 'activity': {}, 'catalogChanged': True, 'sessions': sessions})
        await expect(row.locator('..')).to_have_attribute('data-activity', 'unseen')
        await expect(row).to_have_accessible_description('Finished while away')
        await expect(row.locator('..')).to_have_css('background-color', 'rgba(0, 0, 0, 0)')
        anchor = row.locator('.session-sprite')
        await expect(anchor).to_have_css('mask-image', re.compile(r'session_anchor.*\.png'))
        await expect(anchor).to_have_css('background-color', 'rgb(233, 196, 106)')
        await expect(anchor).not_to_have_css('mask-position', '0% 0%')
        await page.emulate_media(reduced_motion='reduce')
        await expect(anchor).to_have_css('mask-position', '0% 0%')
        self.assertEqual(left + 36, await title.evaluate('node => node.getBoundingClientRect().left'))
        del sessions[2]['unseenCompletion']
        await self.emit({'type': 'sessions.changed', 'activity': {}, 'catalogChanged': True, 'sessions': sessions})
        await expect(row.locator('..')).not_to_have_attribute('data-activity', 'unseen')
        await expect(row.locator('.session-signal > *')).to_have_count(0)
        self.assertEqual(left, await title.evaluate('node => node.getBoundingClientRect().left'))
        await expect(titles).to_have_text(['Fix sidebar', 'Fix settings', self.session['title']])

    async def test_temporary_sail_waits_for_catalog_removal_and_cancels_on_reattachment(self):
        other = dict(self.session, id='b' * 32, title='Temporary', ephemeral=True)
        row = self.page.locator('.recent-session').filter(has_text='Temporary')
        await self.emit({'type': 'session.listed', 'sessions': [self.session, other], 'activity': {}})
        await expect(row).to_have_accessible_description('Temporary chat')
        await self.emit({'type': 'sessions.changed', 'activity': {other['id']: {'expiresInMs': 13000}}})
        sail = row.locator('.session-sail')
        await expect(sail).to_have_css('background-color', 'rgb(178, 191, 204)')
        await expect(sail).to_have_css('mask-image', re.compile(r'session_sail.*\.png'))
        await expect(sail).not_to_have_css('mask-position', '0% 0%')
        await self.emit({'type': 'sessions.changed', 'activity': {other['id']: {'openedBy': 'mobile'}}})
        await expect(sail).to_have_count(0)
        await expect(row.locator('svg')).to_have_count(1)
        await self.emit({'type': 'sessions.changed', 'activity': {other['id']: {'expiresInMs': 100}}})
        await expect(sail).to_have_css('mask-position', '100% 100%')
        await expect(row).to_be_enabled()
        await self.emit({'type': 'sessions.changed', 'activity': {}, 'catalogChanged': True, 'sessions': [self.session]})
        await expect(row).to_have_count(0)

    async def test_sane_activity_bundles_keep_details_boundaries_and_weighted_throughput(self):
        page = self.page
        records = []
        batches = []
        for index, (tools, tokens, milliseconds) in enumerate([
                (['read', 'grep'], 40, 2000), (['bash'], 150, 3000), (['write'], 90, 1000), ([], 120, 4000)]):
            content = [{'type': 'reasoning', 'text': f'Reasoning for call {index + 1}'}]
            results = []
            for tool in tools:
                call_id = f'{index}-{tool}'
                args = {'filePath': f'src/{tool}.rs', 'content': 'pub fn ready() {}'}
                if tool == 'grep':
                    args = {'pattern': 'lifecycle', 'path': 'src'}
                elif tool == 'bash':
                    args = {'mainCommand': 'cargo', 'command': 'cargo check', 'workdir': '/workspace'}
                content.append({'type': 'tool_call', 'toolName': tool, 'callId': call_id, 'arguments': args})
                results.append({'id': f'result-{call_id}', 'role': 'tool', 'content': [
                    {'type': 'tool_result', 'callId': call_id, 'isError': tool == 'bash',
                     'output': 'cargo check failed' if tool == 'bash' else f'{tool} preserved result',
                      'metadata': {'exit': 1, 'permissions': [{'decision': 'ai_accepted', 'confidence': 1}]} if tool == 'bash' else {}}]})
            batch = [{'id': f'call-{index}', 'role': 'assistant', 'content': content,
                      'model_call': {'output_tokens': tokens, 'duration_ms': milliseconds}}] + results
            batches.append(batch)
            records.extend(batch)
        part = {'complete': False, 'started': True, 'reviewed': False, 'diffs': [], 'activity': batches[0],
                'explanation': 'The complete explanation stays outside Activity.'}
        next_part = {'complete': False, 'started': True, 'reviewed': False, 'diffs': [], 'activity': batches[3]}
        self.implementation = {'revision': 1, 'status': 'running', 'review_step': 0, 'work_step': 0, 'work_substep': 0,
            'plan': {'steps': [{'title': 'Build the engine', 'objective': 'Keep the engine independent.',
                               'substeps': [{'title': 'Implement lifecycle'}, {'title': 'Handle timing'}]}]},
            'steps': [{'whole': {'complete': False, 'reviewed': False, 'duration_ms': 120000,
                                'model_statistics': {'output_tokens': 600, 'duration_ms': 20000}},
                       'substeps': [part, next_part], 'validation': {'started': True, 'activity': batches[0]}}]}

        async def update():
            await self.emit({'type': 'implementation.updated', 'sessionId': self.session['id'],
                             'info': {'implementation_view': True}, 'implementation': self.implementation})

        await page.set_viewport_size({'width': 1440, 'height': 900})
        await update()
        await page.get_by_role('tab', name='Implement', exact=True).click()
        first = page.locator('.live-substep').nth(0)
        headers = first.locator('.conversation > .conversation-record > .live-activity > .ds-disclosure-toggle')
        await expect(headers).to_have_count(1)
        await expect(headers).to_have_text('Activity · 3 steps • 20.0 tok/s')
        await headers.click()
        await first.get_by_role('button', name='Reasoning', exact=True).click()
        await expect(first.get_by_text('Reasoning for call 1', exact=True)).to_be_visible()
        # A growing run keeps its open drawer and its nested reading state.
        part['activity'] = records
        await update()
        await expect(headers).to_have_text('Activity · 8 steps • 40.0 tok/s')
        await expect(headers).to_have_attribute('aria-expanded', 'true')
        await expect(first.get_by_text('Reasoning for call 1', exact=True)).to_be_visible()
        await expect(first.locator('.conversation-record > p.statistics')).to_have_count(0)
        labels = await first.locator('.live-activity .ds-disclosure-body > .ds-disclosure > .ds-disclosure-toggle, .activity-read').all_text_contents()
        self.assertEqual([label.split()[0] for label in labels], ['Reasoning', 'read', 'grep', 'Reasoning', 'bash', 'Reasoning', 'write', 'Reasoning'])
        await expect(first.locator('.activity-read')).to_have_text('read · src/read.rs')
        await first.get_by_role('button', name='bash • AI 100% • Completed • cargo · Exit code 1', exact=True).click()
        await expect(first.get_by_text('cargo check failed', exact=True)).to_be_visible()
        await expect(page.locator('.live-step-menu .statistics').first).to_have_text('2m 0s · 30.0 tok/s')
        code_font = await page.evaluate("getComputedStyle(document.documentElement).getPropertyValue('--font-code').trim()")
        await expect(page.locator('.live-step-menu .statistics').first).to_have_css('font-family', code_font)
        await expect(page.locator('.live-substep').nth(1).get_by_role('button', name='Activity · 1 step • 30.0 tok/s', exact=True)).to_have_count(1)
        await expect(page.locator('.technical-validation').get_by_role('button', name='Activity · 3 steps • 20.0 tok/s', exact=True)).to_have_count(1)
        self.assertFalse(any(item['type'] in ('session.activities', 'session.activity_detail') for item in self.requests))
        await headers.focus()
        await headers.press('Space')
        await expect(headers).to_have_attribute('aria-expanded', 'false')
        await page.wait_for_function('() => !document.getAnimations().some(a => a.effect.getTiming().iterations !== Infinity)')
        artifacts = ROOT / 'build-ai/activity-bundles'
        artifacts.mkdir(parents=True, exist_ok=True)
        for width in (1440, 390):
            await page.set_viewport_size({'width': width, 'height': 900})
            await headers.scroll_into_view_if_needed()
            await expect(headers).to_be_in_viewport()
            await expect(headers.locator('.statistics')).to_have_css('font-family', code_font)
            self.assertTrue(await page.evaluate('document.documentElement.scrollWidth <= innerWidth'))
            await page.screenshot(path=str(artifacts / f'bundled-{width}.png'))
        # Preserve text/compaction boundaries even though surrounding records are activity-only.
        part['activity'] = batches[0] + [{'id': 'explanation', 'role': 'assistant', 'content': [
            {'type': 'text', 'text': 'A message between activities.'}]}] + batches[1] + [
            {'id': 'compaction', 'role': 'assistant', 'compaction': True, 'content': [
                {'type': 'text', 'text': 'Preserved compaction summary.'}]}] + batches[2] + batches[3]
        await update()
        await expect(headers).to_have_count(3)
        await expect(first.get_by_text('A message between activities.', exact=True)).to_be_visible()
        checkpoint = first.get_by_role('button', name='Compaction', exact=True)
        await expect(checkpoint).to_have_attribute('aria-expanded', 'false')
        await checkpoint.click()
        await expect(first.get_by_text('Preserved compaction summary.', exact=True)).to_be_visible()
        await expect(first.get_by_text('The complete explanation stays outside Activity.', exact=True)).to_be_visible()

    async def check_buoy(self, parent, *, moving=True, dialog=False, color='rgb(178, 191, 204)'):
        buoy = parent.locator('.loading-buoy')
        await expect(buoy).to_be_visible()
        await expect(buoy).to_have_css('background-color', color)
        await expect(buoy).to_have_css('mask-image', re.compile(r'd8.*\.png'))
        await expect(buoy).to_have_css('mask-size', '1000% 2000%')
        await expect(buoy).to_have_css('mask-repeat', 'no-repeat')
        await expect(buoy).to_have_css('width', '50px' if dialog else '32px')
        await expect(buoy).to_have_css('height', '37.5px' if dialog else '24px')
        await expect(buoy).to_have_css('transform', 'none')
        if dialog:
            await expect(parent.locator('.buoy-slot')).to_have_css('height', '50px')
        if moving:
            await expect(buoy).not_to_have_css('mask-position', '0% 0%')
            position = await buoy.evaluate('n => getComputedStyle(n).maskPosition')
            await expect(buoy).not_to_have_css('mask-position', position)
        else:
            await expect(buoy).to_have_css('mask-position', '0% 0%')
            self.assertEqual(await buoy.evaluate('n => n.style.maskPosition'), '')

    async def test_auto_compaction_stays_between_activities_in_the_same_reply(self):
        conversation = self.page.get_by_role('region', name='Conversation history')
        await self.emit({'type': 'provider.message_arrived', 'messages': [
            {'id': 'user', 'role': 'user', 'metadata': {'mode': 'slop'}, 'content': [{'type': 'text', 'text': 'Build it'}]},
            {'id': 'call', 'role': 'assistant', 'content': [{'type': 'reasoning', 'text': 'First call'}]},
        ]})
        await self.emit({'type': 'compaction.started', 'automatic': True})
        drawer = conversation.locator('.live-compaction')
        await expect(drawer.get_by_role('button', name='Compaction', exact=True)).to_be_visible()
        await self.check_buoy(drawer, color='rgb(245, 29, 83)')
        await expect(self.page.locator('.composer-notices .status-box')).to_have_count(0)
        await expect(conversation.locator('.live-activity .loading-buoy')).to_have_count(0)
        await self.emit({'type': 'compaction.progress', 'automatic': True, 'attempt': 2, 'limit': 3})
        await expect(drawer.locator('.statistics')).to_have_text('2 / 3')
        await self.emit({'type': 'compaction.completed', 'automatic': True, 'messages': [
            {'id': 'checkpoint', 'role': 'assistant', 'compaction': {'mode': 'slop'},
             'metadata': {'model': 'Example model', 'reasoning': 'medium', 'duration_ms': 5000},
             'content': [{'type': 'text', 'text': 'Keep **this context**.'}]},
        ]})
        await expect(drawer.locator('.loading-buoy')).to_have_count(0)
        await expect(conversation.locator('.conversation-record > .ds-disclosure > button .disclosure-title')).to_have_text(
            [re.compile('^Activity'), 'Compaction', re.compile('^Activity')])
        await self.check_buoy(conversation.locator('.live-activity').last)
        await expect(conversation.get_by_text('Assistant', exact=True)).to_have_count(1)
        toggle = drawer.get_by_role('button', name='Compaction', exact=True)
        await expect(toggle).to_have_attribute('aria-expanded', 'false')
        await expect(conversation.locator('.message-footer')).to_have_count(0)
        await toggle.press('Enter')
        await expect(drawer.locator('strong')).to_have_text('this context')
        await expect(drawer.locator('.message-footer')).to_have_text('Example model · medium · 5s')

    async def test_slop_chat_stacks_live_activity_without_merging_lazy_summaries(self):
        records = [
            {'id': 'user', 'role': 'user', 'metadata': {'mode': 'slop'}, 'content': [{'type': 'text', 'text': 'Build it'}]},
            {'id': 'a', 'role': 'assistant', 'content': [{'type': 'reasoning', 'text': 'First call'}],
             'model_call': {'output_tokens': 20, 'duration_ms': 1000}},
            {'id': 'b', 'role': 'assistant', 'content': [{'type': 'reasoning', 'text': 'Second call'}],
             'model_call': {'output_tokens': 80, 'duration_ms': 1000}},
        ]
        await self.emit({'type': 'provider.message_arrived', 'messages': records[:2]})
        conversation = self.page.locator('.discussion-column .conversation').first
        activity = conversation.get_by_role('button', name=re.compile(r'^Activity · 1 step • \d+s · 20\.0 tok\/s$'))
        await activity.click()
        await self.emit({'type': 'provider.message_arrived', 'messages': records[2:] + [
            {'id': 'reply', 'role': 'assistant', 'content': [
                {'type': 'reasoning', 'text': 'Before the reply'}, {'type': 'text', 'text': 'Done.'}]},
            {'id': 'lazy-summary', 'role': 'activity', 'content': [], 'count': 2, 'kinds': ['read']},
        ]})
        await expect(conversation.locator('.live-activity')).to_have_count(2)
        await expect(conversation.get_by_role('button', name='Activity · 3 steps • 50.0 tok/s', exact=True)).to_have_attribute('aria-expanded', 'true')
        for header in await conversation.locator('.live-activity > button').all():
            await expect(header.locator('.step-count')).to_have_css('font-size', '12px')
            await expect(header.locator('.statistics')).to_have_css('font-size', '12px')
        await expect(conversation.get_by_role('button', name='Reasoning', exact=True)).to_have_count(3)
        await expect(conversation.locator('[data-message-id="reply"]').get_by_text('Done.', exact=True)).to_be_visible()
        await expect(conversation.locator('[data-message-id="lazy-summary"]')).to_have_count(1)
        for selector in ('.disclosure-chevron', '.activity-label'):
            parts = conversation.locator(f'.live-activity > button {selector}')
            # The first chevron is rotating open; compare horizontal centers.
            centers = await parts.evaluate_all('''nodes => nodes.map(node => {
                const rect = node.getBoundingClientRect();
                return rect.left + rect.width / 2;
            })''')
            self.assertEqual(len(centers), 2)
            self.assertAlmostEqual(centers[0], centers[1], delta=.1)
        self.assertFalse(any(item['type'] in ('session.activities', 'session.activity_detail') for item in self.requests))

    async def test_outline_reads_keep_literal_ranges_and_lazy_fallback_notice(self):
        args = {'filePath': 'app.py', 'outline': True}
        saved = {'kind': 'tool', 'activityIndex': 0, 'toolName': 'read', 'callId': 'saved',
                 'arguments': args, 'result': {'isError': False}}
        group = {'id': 'group', 'role': 'activity', 'content': [], 'count': 1, 'kinds': ['read'], 'activities': [saved]}
        await self.send_history('outline', self.session, [group])
        text = '3-40  class App\n  16-21  def open(self)\nOutline truncated. Read source with offset=22.'
        display = {'type': 'file', 'path': 'app.py', 'outline': True, 'text': text}
        await self.emit({'type': 'provider.message_arrived', 'messages': [
            {'id': 'call', 'role': 'assistant', 'content': [
                {'type': 'tool_call', 'toolName': 'read', 'callId': 'live', 'arguments': args}]},
            {'id': 'result', 'role': 'tool', 'content': [
                {'type': 'tool_result', 'callId': 'live', 'isError': False, 'output': 'raw',
                 'metadata': {'display': display, 'truncated': True}}]}]})
        drawer = self.page.locator('.live-activity')
        await drawer.get_by_role('button', name='Activity · 2 steps').click()
        titles = drawer.get_by_role('button', name='read · Outline · app.py', exact=True)
        await expect(titles).to_have_count(2)
        await titles.last.click()
        self.assertEqual(await drawer.locator('pre code').text_content(), text)
        await expect(drawer.locator('.ds-code-line')).to_have_count(0)
        await expect(drawer).not_to_contain_text('Lines ')
        await expect(drawer).not_to_contain_text('Output truncated')
        self.assertFalse(any(item['type'] == 'session.activity_detail' for item in self.requests))
        await titles.first.click()
        request = await self.next_request('session.activity_detail')
        self.assertEqual((request['groupId'], request['activityIndex']), ('group', 0))
        fallback = {'type': 'file', 'path': 'app.py', 'notice': 'Outline unavailable', 'text': 'pass',
                    'lineStart': 1, 'lineEnd': 1, 'totalLines': 1}
        detail = dict(saved, result={'isError': False, 'output': 'raw', 'metadata': {'display': fallback}})
        await self.send_history(request['requestId'], self.session, [dict(group, activities=[detail])], purpose='activity-detail')
        await expect(drawer.get_by_text('Outline unavailable')).to_be_visible()
        await expect(drawer.get_by_text('Lines 1–1 · 1 total')).to_be_visible()
        await expect(drawer.locator('.ds-code-line')).to_have_text('pass')

    async def test_adjacent_saved_and_live_activity_share_one_drawer_with_original_detail_indices(self):
        groups = [{'id': name, 'role': 'activity', 'content': [], 'count': 1, 'kinds': ['reasoning']}
                  for name in ('first', 'second')]
        await self.send_history('adjacent', self.session, groups)
        await self.emit({'type': 'provider.message_arrived', 'messages': [
            {'id': 'live', 'role': 'assistant', 'content': [{'type': 'reasoning', 'text': 'Live reasoning'}]}]})
        drawer = self.page.locator('.live-activity')
        await expect(drawer).to_have_count(1)
        await expect(drawer).to_contain_text('Activity · 3 steps •')
        self.assertFalse(any(item['type'] == 'session.activities' for item in self.requests))
        await drawer.get_by_role('button', name='Activity · 3 steps').click()
        for group in groups:
            request = await self.next_request('session.activities')
            self.assertEqual(request['groupId'], group['id'])
            await self.send_history(request['requestId'], self.session, [dict(group, activities=[
                {'kind': 'reasoning', 'activityIndex': 0}])], purpose='activities')
        details = drawer.get_by_role('button', name='Reasoning', exact=True)
        await expect(details).to_have_count(3)
        await details.nth(1).click()
        request = await self.next_request('session.activity_detail')
        self.assertEqual((request['groupId'], request['activityIndex']), ('second', 0))
        await details.last.click()
        await expect(drawer.get_by_text('Live reasoning')).to_be_visible()

    async def test_subsession_drawer_and_read_only_live_history(self):
        user = {'id': 'user', 'role': 'user', 'content': [{'type': 'text', 'text': 'Original prompt'}]}
        group = {'id': 'first', 'role': 'activity', 'content': [], 'count': 1, 'kinds': ['tools']}
        earlier = dict(user, id='earlier', content=[{'type': 'text', 'text': 'Earlier message.\n' * 100}])
        progress = dict(user, id='progress', role='assistant', content=[{'type': 'text', 'text': 'Waiting for the results.'}])
        await self.send_history('original', self.session, [earlier, user, group, progress])
        await expect(self.page.get_by_text('Original prompt')).to_be_visible()
        drawer = self.page.get_by_role('button', name=re.compile('1 subsession'))
        await expect(drawer).to_have_count(0)
        async def update(running, count):
            metrics = {'running': running, 'messages': count, 'duration_ms': 10000}
            await self.emit({'type': 'subsessions.updated', 'sessionId': self.session['id'], 'subsessions': dict(metrics,
                turn='user', items=[dict(metrics, id='sub_1', name='Analysis', revision=count)],
                drawers=[dict(metrics, after='progress', ids=['sub_1'])])})
        await update(True, 1)
        await expect(drawer).to_contain_text('Subsessions')
        await expect(drawer.locator('.loading-buoy')).to_have_css('background-color', 'rgb(178, 191, 204)')
        await drawer.click()
        # Opening a drawer at the bottom edge can leave its row offscreen, where motion pauses.
        row = self.page.locator('.subsession')
        buoy = row.locator('.loading-buoy')
        await expect(buoy).to_be_visible()
        await self.page.wait_for_function('() => !document.getAnimations().some(a => a.effect.getTiming().iterations !== Infinity)')
        await buoy.scroll_into_view_if_needed()
        await expect(buoy).to_be_in_viewport()
        await self.check_buoy(row)
        for width in (390, 1280):
            await self.page.set_viewport_size({'width': width, 'height': 844})
            await expect(drawer.locator('.disclosure-title')).to_have_css('font-size', '15px')
            await expect(drawer.get_by_text('1 subsession')).to_have_css('font-size', '12px')
            await expect(drawer.locator('.statistics')).to_have_css('font-size', '12px')
            await expect(self.page.locator('.subsession .name')).to_have_css('font-size', '12px')
            await expect(self.page.locator('.subsession .statistics')).to_have_css('font-size', '12px')
        await self.page.locator('#live-draft').fill('Keep this draft')
        history = self.page.get_by_role('region', name='Conversation history')
        # The disclosure and responsive sidebar both change the final scroll height.
        await self.page.wait_for_function('() => !document.getAnimations().some(a => a.effect.getTiming().iterations !== Infinity)')
        await history.evaluate('el => el.scrollTop = el.scrollHeight - el.clientHeight - 15')
        await expect(self.page.get_by_role('button', name='Read', exact=True)).to_be_in_viewport(ratio=1)
        top = await history.evaluate('el => el.scrollTop')
        self.assertGreater(top, 0)
        await self.page.get_by_role('button', name='Read', exact=True).click()
        request = await self.next_request('session.subsession')
        self.assertEqual((request['anchor'], request['groupId']), ('user', 'sub_1'))
        parent = dict(user, id='prompt', content=[{'type': 'text', 'text': 'Investigate.\n' * 100}])
        await self.send_history(request['requestId'], self.session, [parent], purpose='subsession')
        reader = self.page.get_by_role('region', name='Subsession history')
        await expect(self.page.locator('.session-title')).to_have_text('Analysis')
        await expect(reader.get_by_text('Investigate.')).to_be_visible()
        await expect(reader.locator('.live-activity .loading-buoy')).to_be_visible()
        await self.check_buoy(self.page.get_by_label('Subsession running'), dialog=True)
        await expect(self.page.locator('#live-draft')).not_to_be_visible()
        await expect(self.page.get_by_role('button', name='Cancel execution')).to_have_count(0)
        back = self.page.get_by_role('button', name='Back', exact=True)
        await expect(back).to_be_in_viewport()
        await reader.evaluate('el => el.scrollTop = 100')
        await update(False, 2)
        request = await self.next_request('session.subsession')
        reply = dict(user, id='answer', role='assistant', content=[{'type': 'text', 'text': 'Finding.'}])
        self.assertEqual(request['offset'], 1)
        await self.send_history(request['requestId'], self.session, [reply], purpose='subsession')
        await expect(reader.get_by_text('Finding.')).to_be_visible()
        await expect(self.page.get_by_label('Subsession running')).to_have_count(0)
        self.assertEqual(await reader.evaluate('el => el.scrollTop'), 100)
        await expect(back).to_be_in_viewport()
        await back.click()
        await expect(self.page.locator('.subsession .loading-buoy')).to_have_count(0)
        await expect(self.page.locator('#live-draft')).to_have_value('Keep this draft')
        await expect(drawer).to_have_attribute('aria-expanded', 'true')
        self.assertEqual(await history.evaluate('el => el.scrollTop'), top)
        await expect(drawer).to_contain_text('10s • 2 messages')
        await expect(self.page.get_by_text('Original prompt')).to_be_visible()

    async def test_subsession_branches_expand_independently_and_survive_read(self):
        user = dict(id='u', role='user', content=[dict(type='text', text='Check the dashboard')])
        activity = dict(id='first', role='activity', content=[], count=1, kinds=['tools'])
        await self.send_history('original', self.session, [user, activity])
        await expect(self.page.get_by_text('Check the dashboard')).to_be_visible()
        root = dict(id='web', name='Web app', running=True, duration_ms=6000, messages=1, revision=1)
        branch = dict(root, id='nav', name='Navigation', parentId='web')
        done = dict(root, id='links', name='Deep links', parentId='nav', running=False, messages=2)
        live = dict(root, id='back', name='Back button', parentId='nav')
        items = [done, root, branch, live]

        async def update():
            drawer = dict(after='first', ids=[item['id'] for item in items], running=True, duration_ms=6000,
                          messages=sum(item['messages'] for item in items))
            await self.emit(dict(type='subsessions.updated', sessionId=self.session['id'],
                                 subsessions=dict(turn='u', items=items, drawers=[drawer])))

        await update()
        menu = self.page.locator('.subsessions')
        names = menu.locator('.name')

        async def expect_branches(expected):
            await expect(names).to_have_text(expected)
            # Child rows exist before the parent finishes revealing them.
            await self.page.wait_for_function('''() => !document.querySelector('.subsessions')
                .getAnimations({subtree: true}).some(a => a.effect.getTiming().iterations !== Infinity)''')

        await menu.get_by_role('button', name=re.compile('1 subsession')).click()
        await expect_branches(['Web app'])
        await menu.get_by_role('button', name=re.compile('Web app')).click()
        await expect_branches(['Web app', 'Navigation'])
        navigation = menu.get_by_role('button', name=re.compile('Navigation'))
        await navigation.click()
        await expect_branches(['Web app', 'Navigation', 'Deep links', 'Back button'])
        await expect(menu.locator('.name + .buoy-slot')).to_have_count(3)
        await expect(menu.get_by_role('button', name='Read', exact=True)).to_have_count(4)
        await self.page.set_viewport_size({'width': 390, 'height': 844})
        await menu.get_by_role('button', name='Read', exact=True).nth(2).click()
        request = await self.next_request('session.subsession')
        self.assertEqual((request['anchor'], request['groupId']), ('u', 'links'))
        await self.send_history(request['requestId'], self.session, [user], purpose='subsession')
        await expect(self.page.locator('.session-title')).to_have_text('Deep links')
        for item in (branch, live):
            item.update(running=False, messages=2, revision=2)
        await update()
        await self.page.get_by_role('button', name='Back', exact=True).click()
        await expect(navigation).to_have_attribute('aria-expanded', 'true')
        await expect(menu.locator('.name + .buoy-slot')).to_have_count(1)
        await navigation.click()
        await expect_branches(['Web app', 'Navigation'])
        await navigation.click()
        await expect_branches(['Web app', 'Navigation', 'Deep links', 'Back button'])

    async def test_subsessions_split_and_follow_the_last_parent_message(self):
        user = {'id': 'u', 'role': 'user', 'content': [{'type': 'text', 'text': 'Find the delay'}]}
        activity = {'id': 'calls', 'role': 'assistant', 'content': [{'type': 'tool_call', 'toolName': 'create_subsession',
                    'arguments': {'name': 'Cache'}, 'callId': 'c'}]}
        progress = {'id': 'progress', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Checking the trace.'}]}
        await self.emit({'type': 'provider.message_arrived', 'messages': [user, activity]})
        done = dict(id='a', name='Cache', messages=2, duration_ms=4000, running=False)
        live = dict(id='b', name='Rendering', messages=1, duration_ms=6000, running=True)
        nested = dict(done, id='c', name='Layout', parentId='b')
        first = dict(after='u/activity/0', ids=['a'], messages=2, duration_ms=4000, running=False)
        last = dict(after='progress', ids=['c', 'b'], messages=3, duration_ms=6000, running=True)

        async def update(drawers, items):
            summary = dict(turn='u', items=items, drawers=drawers, messages=sum(item['messages'] for item in items),
                           running=live['running'], duration_ms=live['duration_ms'])
            await self.emit({'type': 'subsessions.updated', 'sessionId': self.session['id'], 'subsessions': summary})
            return summary

        await update([dict(last, after=first['after'])], [nested, live])
        drawers = self.page.locator('.subsessions')
        await drawers.locator('button').first.click()
        await drawers.get_by_role('button', name=re.compile('Rendering')).click()
        items = [done, nested, live]
        await update([dict(last, after=first['after'], ids=['a', 'c', 'b'], messages=5)], items)
        await expect(drawers.locator('.name')).to_have_text(['Cache', 'Rendering', 'Layout'])
        await self.emit({'type': 'provider.message_arrived', 'messages': [progress]})
        await update([last, first], items)
        await expect(drawers).to_have_count(2)
        await expect(drawers.first).to_contain_text('1 subsession • 4s • 2 messages')
        await expect(drawers.first.locator('.name')).to_have_text('Cache')
        await expect(drawers.last.locator('.name')).to_have_text(['Rendering', 'Layout'])
        await expect(drawers.last.locator('.loading-buoy')).to_have_count(2)
        await drawers.first.locator('button').first.click()
        more = dict(progress, id='more', content=[{'type': 'text', 'text': 'Still checking.'}])
        await self.emit({'type': 'provider.message_arrived', 'messages': [more]})
        moving = self.page.locator('[data-message-id="more"] .subsession .name')
        await expect(moving).to_have_text(['Rendering', 'Layout'])
        live.update(messages=2, running=False)
        summary = await update([first, dict(last, after='more', messages=4, running=False)], items)
        self.history_records = [dict(user, subsessions=summary), dict(activity, id=first['after'], role='activity', content=[], count=1),
                                progress, more, dict(progress, id='answer', content=[{'type': 'text', 'text': 'Finished.'}])]
        await self.emit({'type': 'execution.completed'})
        await expect(self.page.get_by_text('Finished.', exact=True)).to_be_visible()
        await expect(moving).to_have_text(['Rendering', 'Layout'])
        await expect(drawers.first.locator('button').first).to_have_attribute('aria-expanded', 'false')
        await expect(drawers.locator('.loading-buoy')).to_have_count(0)
        await expect(drawers).to_have_count(2)

    async def test_discussion_flow_moves_reads_one_job_and_freezes_after_reload(self):
        page = self.page
        user = dict(id='u', role='user', content=[dict(type='text', text='Add CSV export')])
        activity = dict(id='u/activity/0', role='activity', count=1, content=[], kinds=['tools'])
        progress = dict(id='progress', role='assistant', content=[dict(type='text', text='Web export is ready.')])
        await self.send_history('original', self.session, [user, activity])

        def node(name, dependencies, status='waiting'):
            item = dict(id=name.lower(), name=name, dependsOn=dependencies, status=status, preview='')
            if status != 'waiting':
                item['job'] = dict(id='job-' + item['id'], name=name, duration_ms=7000,
                                   messages=2, running=status == 'running', revision=1)
            return item

        mobile = node('Mobile', ['contract'], 'running')
        nodes = [node('Contract', [], 'success'), node('Web', ['contract'], 'success'), mobile,
                 node('Integration', ['web', 'mobile']), node('Review', ['integration'])]
        flow = dict(id='csv', name='CSV export', after=activity['id'], running=True, duration_ms=84000,
                    status='running', completed=2, nodes=nodes)
        summary = dict(turn='u', items=[], drawers=[], flows=[flow])

        async def update():
            await self.emit(dict(type='subsessions.updated', sessionId=self.session['id'], subsessions=summary))

        await update()
        drawer = page.get_by_role('button', name=re.compile('^Flow • CSV export'))
        await expect(drawer).to_have_attribute('aria-expanded', 'false')
        await expect(drawer).to_contain_text('2/5 jobs • 1m')
        await expect(drawer.locator('.loading-buoy')).to_be_visible()
        await expect(page.locator('.subsessions')).to_have_count(0)
        await drawer.click()
        graph = page.get_by_role('group', name='Flow nodes')
        await expect(graph.locator('button.node')).to_have_count(5)
        await expect(graph.locator('svg > g > path.success')).to_have_count(5)
        await expect(graph.locator('path.success').first).to_have_css('stroke', FLOW_SUCCESS)
        web = graph.get_by_role('button', name='Read Web · Success')
        await expect(web.locator('.job-flag')).to_have_css('background-color', FLOW_SUCCESS)
        await expect(web.locator('.job-status')).to_have_css('color', FLOW_SUCCESS)
        await expect(graph.get_by_role('button', name='Integration · Waiting · Depends on Web, Mobile')).to_be_disabled()
        await expect(graph.get_by_role('button', name='Read Mobile · Running')).to_be_enabled()
        self.assertFalse(any(r['type'] == 'session.subsession' for r in self.requests))
        vertical = graph.get_by_role('button', name='Switch to vertical layout')
        horizontal = graph.get_by_role('button', name='Switch to horizontal layout')
        landscape = await vertical.locator('svg rect').bounding_box()
        self.assertGreater(landscape['width'], landscape['height'])
        await vertical.press('Enter')
        await expect(graph.locator('.diagram.vertical')).to_have_count(1)
        portrait = await horizontal.locator('svg rect').bounding_box()
        self.assertGreater(portrait['height'], portrait['width'])

        await self.emit(dict(type='provider.message_arrived', messages=[progress]))
        anchored = page.locator('[data-message-id="progress"] .discussion-flow')
        await expect(anchored.locator('.flow-graph')).to_be_visible()
        flow.update(status='paused', after='progress')
        mobile.update(status='blocked', preview='Which delimiter?')
        mobile['job'].update(running=False, revision=2)
        await update()
        await expect(drawer).to_contain_text('Paused at Mobile')
        button = graph.get_by_role('button', name='Read Mobile · Blocked · Depends on Contract · Which delimiter?')
        for width in (390, 1280):
            await page.set_viewport_size(dict(width=width, height=1120 if width == 390 else 920))
            await expect(horizontal).to_be_visible()
            await expect(graph.locator('.diagram.vertical')).to_have_count(1)
            await button.scroll_into_view_if_needed()
            await expect(button).to_be_in_viewport()
            await page.screenshot(path=str(ROOT / f'build-ai/discussion-flow-{width}.png'), animations='disabled')
            self.assertTrue(await graph.evaluate('el => el.scrollWidth <= el.clientWidth'))
        await horizontal.click()
        await expect(graph.locator('.diagram.vertical')).to_have_count(0)
        await page.set_viewport_size(dict(width=390, height=920))
        await expect(vertical).to_be_visible()
        self.assertTrue(await graph.evaluate('el => el.clientHeight === el.querySelector(".diagram").offsetHeight'))
        left = (await vertical.bounding_box())['x']
        self.assertGreater(await graph.evaluate('el => { el.scrollLeft = el.scrollWidth; return el.scrollLeft; }'), 0)
        self.assertEqual((await vertical.bounding_box())['x'], left)
        await page.screenshot(path=str(ROOT / 'build-ai/discussion-flow-scrolled.png'), animations='disabled')

        await page.locator('#live-draft').fill('Keep this draft')
        await page.set_viewport_size(dict(width=1000, height=920))
        await page.wait_for_function('() => !document.getAnimations().some(a => a.effect.getTiming().iterations !== Infinity)')
        self.assertEqual(await graph.evaluate('el => { el.scrollLeft = 32; return el.scrollLeft; }'), 32)
        await button.click()
        request = await self.next_request('session.subsession')
        self.assertEqual((request['anchor'], request['groupId'], request['offset']), ('u', 'job-mobile', 0))
        call = dict(type='tool_call', toolName='bash', callId='check', arguments=dict(mainCommand='gradle'))
        records = [dict(user, id='request'), dict(id='call', role='assistant', content=[call]),
                   dict(id='blocked', role='assistant', content=[dict(type='text', text='Which delimiter?')])]
        await self.send_history(request['requestId'], self.session, records, purpose='subsession')
        reader = page.get_by_role('region', name='Subsession history')
        await expect(reader).to_contain_text('Which delimiter?')
        await expect(page.locator('#live-draft')).not_to_be_visible()
        await reader.get_by_role('button', name='Activity · 1 step').click()
        await expect(reader.locator('.tool-title')).to_contain_text('gradle')
        flow.update(status='running')
        mobile.update(status='running', preview='')
        mobile['job'].update(running=True, revision=3)
        await update()
        request = await self.next_request('session.subsession')
        self.assertEqual((request['groupId'], request['offset']), ('job-mobile', len(records)))
        await self.send_history(request['requestId'], self.session,
                                [dict(user, id='answer', content=[dict(type='text', text='Use a comma.')])], purpose='subsession')
        await expect(reader).to_contain_text('Use a comma.')
        await expect(page.get_by_label('Subsession running')).to_be_visible()
        await page.get_by_role('button', name='Back', exact=True).click()
        await expect(page.locator('#live-draft')).to_have_value('Keep this draft')
        await expect(graph.get_by_role('button', name='Read Mobile · Running')).to_have_attribute('aria-pressed', 'true')
        await expect(graph.locator('.diagram.vertical')).to_have_count(0)
        self.assertEqual(await graph.evaluate('el => el.scrollLeft'), 32)
        await expect(drawer).not_to_contain_text('Paused')

        flow.update(status='success', running=False, duration_ms=104000, completed=5,
                    nodes=[node(item['name'], item['dependsOn'], 'success') for item in nodes])
        await update()
        await expect(anchored).to_contain_text('5/5 jobs • 1m 44s')
        await expect(anchored.locator('.loading-buoy')).to_have_count(0)
        final = dict(progress, id='answer', content=[dict(type='text', text='Finished.')])
        self.history_records = [dict(user, subsessions=summary), activity, progress, final]
        await self.emit(dict(type='execution.completed'))
        await expect(page.get_by_text('Finished.')).to_be_visible()
        await expect(anchored.locator('.flow-graph')).to_be_visible()
        await page.reload()
        await expect(anchored).to_contain_text('5/5 jobs • 1m 44s')
        await expect(drawer).to_have_attribute('aria-expanded', 'false')
        await drawer.click()
        await expect(graph.locator('.job-status')).to_have_text(['Success'] * 5)

    async def test_nested_discussion_flow_follows_caller_then_freezes_and_reads_with_its_turn(self):
        page = self.page
        user = dict(id='u', role='user', content=[dict(type='text', text='Launch both')])
        activity = dict(id='u/activity/0', role='activity', count=1, content=[])
        await self.send_history('original', self.session, [user, activity])
        metrics = dict(messages=1, duration_ms=2000, running=True)
        child = dict(metrics, id='sub_4', name='Nested flow test', revision=1)
        node = dict(id='test', name='Web', status='waiting', dependsOn=[], preview='')
        main = dict(id='once_5', name='Main flow test', after=activity['id'], running=True,
                    status='running', duration_ms=1000, completed=0, nodes=[dict(node)])
        nested = dict(id='once_9', name='Nested graph', parentId=child['id'], afterOffset=3, running=True,
                      status='running', duration_ms=1000, completed=0, nodes=[node])
        drawer = dict(metrics, after=activity['id'], ids=[child['id']])
        summary = dict(turn='u', items=[child], drawers=[drawer], flows=[main, nested])

        async def update():
            await self.emit(dict(type='subsessions.updated', sessionId=self.session['id'], subsessions=summary))

        async def send_records(turn, child_id, records, offset=0):
            request = await self.next_request('session.subsession')
            self.assertEqual((request['anchor'], request['groupId'], request['offset']), (turn, child_id, offset))
            await self.send_history(request['requestId'], self.session, records, purpose='subsession')

        await update()
        await expect(page.locator('.discussion-flow')).to_have_count(1)
        await expect(page.locator('.discussion-flow')).to_contain_text('Main flow test')
        await page.locator('#live-draft').fill('Keep this draft')
        read = page.get_by_role('button', name='Read', exact=True)
        await page.locator('.subsessions > button').click()
        await read.click()
        call = dict(type='tool_call', toolName='run_flow', callId='run', arguments={})
        start = dict(id='start', role='assistant', content=[call])
        result = dict(id='result', role='tool', content=[dict(type='tool_result', callId='run')])
        records = [dict(user, id='request'), start, result]
        await send_records('u', 'sub_4', records)
        reader = page.get_by_role('region', name='Subsession history')
        graph = reader.locator('.discussion-flow')
        await expect(graph).to_have_count(1)
        await expect(graph).to_contain_text('Nested graph')
        await graph.locator('button').click()
        await expect(graph.get_by_role('button', name='Web · Waiting')).to_be_disabled()
        # Node changes are live even though the caller has written no further records.
        job = dict(child, id='job_10', name='Web', parentId='sub_4', running=False)
        node.update(status='blocked', job=job)
        nested.update(status='paused')
        await update()
        await expect(graph).to_contain_text('Paused at Web')
        await graph.get_by_role('button', name='Read Web · Blocked').click()
        await send_records('u', 'job_10', [dict(user, id='work', content=[dict(type='text', text='Inspect job')])])
        await expect(reader).to_contain_text('Inspect job')
        await expect(reader.locator('.discussion-flow')).to_have_count(0)
        job.update(revision=2, running=True)
        node.update(status='running')
        nested.update(status='running')
        await update()
        await send_records('u', 'job_10', [dict(user, id='resume', content=[dict(type='text', text='Resume job')])], 1)
        await expect(reader).to_contain_text('Resume job')
        await page.keyboard.press('Escape')
        await expect(page.locator('.session-title')).to_have_text('Nested flow test')
        await expect(graph.get_by_role('button', name='Read Web · Running')).to_have_attribute('aria-pressed', 'true')
        job.update(revision=3, running=False)
        node.update(status='success')
        nested.update(running=False, status='success', completed=1, afterOffset=len(records))
        child.update(revision=2)
        await update()
        check = dict(start, id='verify', content=[dict(call, toolName='read', callId='check')])
        await send_records('u', 'sub_4', [check], len(records))
        await expect(reader.locator('[data-message-id="start"] .discussion-flow')).to_contain_text('1/1 job')
        await expect(reader.locator('[data-message-id="verify"] .live-activity')).to_be_visible()
        await page.screenshot(path=str(ROOT / 'build-ai/nested-discussion-flow.png'), animations='disabled')
        back = page.get_by_role('button', name='Back', exact=True)
        await back.click()
        await expect(read).to_be_visible()
        await expect(page.locator('#live-draft')).to_have_value('Keep this draft')

        # A later follow-up includes the earlier graph in its transcript, not the main page.
        follow = dict(user, id='later', subsessions=dict(summary, turn='later', flows=[],
                      items=[dict(child, running=False)], drawers=[dict(drawer, running=False, after='later')]))
        self.history_records = [follow]
        await page.reload()
        await page.locator('.subsessions > button').click()
        await read.click()
        earlier = dict(records[0], subsessions=dict(turn='u', flows=[nested]))
        await send_records('later', 'sub_4', [earlier, start, result, check, user])
        await expect(graph).to_have_count(1)
        await graph.locator('button').click()
        await graph.get_by_role('button', name='Read Web · Success').click()
        await send_records('u', 'job_10', [user])
        await expect(page.locator('.session-title')).to_have_text('Web')
        await back.click()
        await expect(graph.locator('.flow-graph')).to_be_visible()
        await back.click()
        await expect(page.locator('.discussion-flow')).to_have_count(0)

    async def test_discussion_flow_separates_adjacent_activities_and_ordinary_subsessions(self):
        page = self.page
        user = dict(id='u', role='user', content=[dict(type='text', text='Check the export')])
        call = dict(type='tool_call', toolName='run_flow', callId='run', arguments={})
        start = dict(id='start', role='assistant', content=[call])
        await self.emit(dict(type='provider.message_arrived', messages=[user, start]))
        metrics = dict(running=False, duration_ms=7000, messages=2)
        child = dict(metrics, id='sub_1', name='Documentation', revision=1)
        first = dict(id='u/activity/0', role='activity', count=1, content=[])
        flow = dict(id='once_1', name='CSV export', after=first['id'], running=False, duration_ms=5000,
                    status='error', completed=0, nodes=[
                        dict(id='web', name='Web', dependsOn=[], status='error', preview='Missing column',
                             job=dict(child, id='job_1', name='Web')),
                        dict(id='review', name='Review', dependsOn=['web'], status='cancelled', preview='')])
        summary = dict(turn='u', items=[child], drawers=[dict(metrics, after=first['id'], ids=['sub_1'])], flows=[flow])
        await self.emit(dict(type='subsessions.updated', sessionId=self.session['id'], subsessions=summary))
        report = dict(id='subsession_reply_flow_end_u_once_1_1', role='system', content=[dict(type='text', text='Model only')])
        await self.emit(dict(type='harness.message_arrived', messages=[report]))
        check = dict(start, id='check', content=[dict(call, toolName='read', callId='read')])
        await self.emit(dict(type='provider.message_arrived', messages=[check]))
        await expect(page.locator('[data-message-id="check"] .live-activity')).to_be_visible()
        await expect(page.get_by_text('Model only')).to_have_count(0)
        await expect(page.locator('[data-message-id="start"] .subsessions')).to_contain_text('1 subsession')
        drawer = page.locator('[data-message-id="start"] .discussion-flow')
        await expect(drawer).to_contain_text('0/2 jobs • 5s • Error')
        await drawer.locator('button').click()
        await expect(drawer.get_by_role('button', name='Read Web · Error')).to_be_enabled()
        await expect(drawer.get_by_role('button', name='Review · Cancelled')).to_be_disabled()

        # A retained page can start at the anchor, without the original user message.
        self.history_records = [dict(first, subsessions=summary), dict(first, id='check/activity/0')]
        await self.emit(dict(type='execution.completed'))
        await expect(page.locator('[data-message-id="u/activity/0"] .discussion-flow')).to_be_visible()
        await expect(page.locator('[data-message-id="check/activity/0"] .live-activity')).to_be_visible()
        await page.get_by_role('button', name='Read Web · Error').click()
        request = await self.next_request('session.subsession')
        self.assertEqual((request['anchor'], request['groupId']), ('u', 'job_1'))
        await self.send_history(request['requestId'], self.session, [user], purpose='subsession')

    async def test_stopped_discussion_flow_keeps_its_result_before_later_activity(self):
        page = self.page
        flow = dict(id='once_1', name='CSV export', after='u/activity/0', running=False, duration_ms=8000,
                    status='cancelled', completed=0, nodes=[
                        dict(id='review', name='Review', dependsOn=[], status='cancelled', preview='')])
        summary = dict(turn='u', items=[], drawers=[], flows=[flow])
        user = dict(id='u', role='user', content=[dict(type='text', text='Stop CSV export')], subsessions=summary)
        call = dict(type='tool_call', toolName='stop_flow', callId='stop', arguments=dict(id='once_1'))
        stop = dict(id='stop', role='assistant', content=[call])
        result = dict(type='tool_result', callId='stop', isError=False, metadata=dict(flow_stopped=True))
        check = dict(stop, id='check', content=[dict(call, toolName='read', callId='check')])
        await self.emit(dict(type='provider.message_arrived', messages=[user, stop]))
        await self.emit(dict(type='harness.message_arrived', messages=[dict(id='result', role='tool', content=[result])]))
        await self.emit(dict(type='provider.message_arrived', messages=[check]))
        await expect(page.locator('[data-message-id="check"] .live-activity')).to_be_visible()
        parent = page.locator('[data-message-id="stop"]')
        await expect(parent.locator('.discussion-flow')).to_contain_text('0/1 job • 8s • Cancelled')
        await parent.get_by_role('button', name='Activity · 1 step').click()
        await expect(parent.locator('.tool-title')).to_contain_text('Completed')

    async def test_long_activity_keeps_previous_messages_and_open_groups(self):
        user = {'id': 'user', 'role': 'user', 'content': [{'type': 'text', 'text': 'Original prompt'}]}
        first = {'id': 'first', 'role': 'assistant', 'content': [{'type': 'reasoning', 'text': 'Plan'}]}
        reply = {'id': 'reply', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Progress'}]}
        await self.emit({'type': 'provider.message_arrived', 'messages': [user, first]})
        groups = self.page.locator('.live-activity > button')
        await groups.first.click()
        await self.emit({'type': 'provider.message_arrived', 'messages': [reply, *[
            dict(first, id=f'call-{i}') for i in range(50)]]})
        await expect(groups).to_have_count(2)
        await expect(groups.last).to_contain_text('50 steps')
        await expect(groups.first).to_have_attribute('aria-expanded', 'true')
        await expect(self.page.get_by_text('Original prompt', exact=True)).to_be_visible()
        self.history_records = [user, {'id': 'user/activity/0', 'role': 'activity', 'content': [], 'count': 1,
                                       'activities': [{'kind': 'reasoning', 'text': 'Plan'}]}, reply,
                                {'id': 'call-0/activity/0', 'role': 'activity', 'content': [], 'count': 50}]
        await self.emit({'type': 'execution.completed'})
        await expect(self.page.locator('[data-message-id="user/activity/0"] button').first).to_have_attribute('aria-expanded', 'true')
        await expect(groups.last).to_have_attribute('aria-expanded', 'false')

    async def test_switch_to_split_assistant_reply_replaces_the_previous_conversation(self):
        page = self.page
        other = dict(self.session, id='b' * 32, title='Split reply')
        self.histories[other['id']] = (other, [
            {'id': 'reply', 'role': 'assistant', 'textPart': 0, 'content': [{'type': 'text', 'text': 'First part'}]},
            {'id': 'activity', 'role': 'activity', 'count': 1, 'content': [], 'kinds': ['reasoning']},
            {'id': 'reply', 'role': 'assistant', 'textPart': 2, 'content': [{'type': 'text', 'text': 'Last part'}]},
        ])
        await self.emit({'type': 'harness.message_arrived', 'sessionId': self.session['id'], 'messages': [
            {'id': 'old', 'role': 'user', 'content': [{'type': 'text', 'text': 'Previous conversation'}]}]})
        await expect(page.get_by_text('Previous conversation', exact=True)).to_be_visible()
        await self.emit({'type': 'session.listed', 'sessions': [self.session, other]})
        await page.locator('.recent-session').filter(has_text=other['title']).click()
        await expect(page.locator('.session-title')).to_have_text(other['title'])
        await expect(page.get_by_text('Previous conversation', exact=True)).to_have_count(0)
        await expect(page.locator('[data-message-id="reply"]')).to_have_count(2)
        await self.emit({'type': 'provider.message_arrived', 'sessionId': other['id'], 'messages': [
            {'id': 'live', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Next reply'}]}]})
        await expect(page.get_by_text('Next reply', exact=True)).to_be_visible()
        await expect(page.get_by_text('First part', exact=True)).to_be_visible()
        await expect(page.get_by_text('Last part', exact=True)).to_be_visible()

    async def test_sidebar_switch_does_not_dim_other_sessions(self):
        page = self.page
        self.history_records = [{'id': 'old', 'role': 'user', 'content': [{'type': 'text', 'text': 'Current page'}]}]
        await self.emit({'type': 'execution.completed'})
        await expect(page.get_by_text('Current page', exact=True)).to_be_visible()
        other = dict(self.session, id='b' * 32, title='Another session')
        shared = dict(self.session, id='c' * 32, title='Shared session')
        unread = dict(self.session, id='d' * 32, title='Unread session', unseenCompletion=True)
        self.histories[other['id']] = (other, [dict(self.history_records[0], id='new')])
        await self.emit({'type': 'session.listed', 'sessions': [self.session, other, shared, unread],
                         'info': {'shared_sessions': True, 'temporary_chats': True},
                         'activity': {self.session['id']: {'openedBy': 'web', 'working': False},
                                      shared['id']: {'openedBy': 'tui', 'working': True}}})
        # A normal loop visits frame zero, but never clears the inline mask position.
        signals = page.locator('.session-signal [style*="mask-position"]')
        await expect(signals).to_have_count(2)
        await signals.evaluate_all('''nodes => nodes.forEach(node => {
            node.dataset.continuous = 'true';
            new MutationObserver(() => {
                if (!node.style.maskPosition) delete node.dataset.continuous;
            }).observe(node, {attributeFilter: ['style']});
        })''')
        mode = page.locator('.chat-composer .mode-pill').first
        await expect(mode).to_be_enabled()
        send = page.get_by_role('button', name='Send', exact=True)
        await expect(send).to_be_disabled()
        await expect(send).to_have_css('opacity', '1')
        self.history_ready.clear()
        try:
            await page.locator('.recent-session').filter(has_text=other['title']).click()
            await self.next_request('session.attach')
            current = page.locator('.recent-session[aria-current="page"]')
            await expect(current).to_be_enabled()
            await expect(page.get_by_label('Discussion draft', exact=True)).to_have_count(0)
            await expect(current).to_contain_text(other['title'])
            await expect(current).to_have_css('opacity', '1')
            await expect(page.locator('.recent-session').filter(has_text=shared['title'])).to_have_css('opacity', '1')
            await expect(page.locator('.temporary-chat')).to_have_css('opacity', '1')
            await expect(page.locator('.conversation-actions')).to_have_css('opacity', '1')
            await expect(page.locator('.session-title')).to_have_text(other['title'])
            await expect(page.locator('.temporary-chat')).to_be_enabled()
            await expect(page.locator('.conversation-actions')).to_be_disabled()
            await expect(page.locator('[data-message-id="old"]')).to_have_count(0)
            await expect(mode).to_have_count(0)
            await expect(send).to_have_count(0)
            await expect(page.get_by_text('Restoring history', exact=True)).to_have_count(0)
            await expect(page.locator('.connection-dialog[open]')).to_have_count(0)
        finally:
            self.history_ready.set()
        await expect(page.locator('[data-message-id="new"]')).to_be_visible()
        await expect(mode).to_be_enabled()
        await expect(mode).to_have_css('opacity', '1')
        await expect(send).to_be_disabled()
        await expect(send).to_have_css('opacity', '1')
        await expect(current).to_contain_text(other['title'])
        await expect(page.locator('.session-signal [data-continuous]')).to_have_count(2)
        previous = page.locator('.recent-session').filter(has_text=self.session['title'])
        await expect(previous).to_have_css('opacity', '1')
        await self.emit({'type': 'sessions.changed', 'activity': {
            self.session['id']: {'openedBy': 'tui', 'working': False}}, 'info': {'shared_sessions': False}})
        await expect(previous).to_be_disabled()
        await expect(previous).to_have_css('opacity', '0.38')

    async def file_reply(self, path, data):
        await self.file_replies({path: data})

    async def file_replies(self, expected):
        # Visible image and video previews can request their bytes in either order.
        while expected:
            request = await self.next_request('workspace.file')
            self.assertIn(request['path'], expected)
            data = expected.pop(request['path'])
            await self.emit(dict(type='workspace.file_chunk', requestId=request['requestId'], size=len(data),
                                 device=1, inode=2, mtime=123, data=base64.b64encode(data).decode()))

    async def test_previews_follow_viewport_and_do_not_cross_workspace_or_session(self):
        page = self.page
        data = await page.evaluate("document.createElement('canvas').toDataURL().split(',')[1]")
        answer = dict(id='answer', role='assistant', content=[dict(type='text', text=(
            '[Start](old.png)\n\n' + 'Long reply.\n\n' * 120 + '[End](current.png)'))])
        await self.send_history('original', self.session, [answer], info={'workspace': '/one'})
        pending = await self.next_request('workspace.file')
        self.assertEqual(pending['path'], 'current.png')
        await self.send_history('switch', self.session, [answer], info={'workspace': '/two'})
        await self.emit(dict(type='workspace.file_chunk', requestId=pending['requestId'], size=len(base64.b64decode(data)),
                             device=1, inode=2, mtime=123, data=data))
        await self.file_reply('current.png', b'Invalid')
        await expect(page.get_by_role('link', name='End')).to_have_attribute('data-status', 'Preview unavailable')
        await expect(page.locator('.conversation img')).to_have_count(0)
        await page.get_by_role('link', name='Start').scroll_into_view_if_needed()
        await self.file_reply('old.png', base64.b64decode(data))
        await expect(page.get_by_alt_text('Start')).to_be_visible()
        await self.send_history('frozen', dict(self.session, id='b' * 32, frozen=True), [answer], info={'workspace': '/two'})
        await expect(page.locator('.conversation-image')).to_have_count(0)
        await expect(page.locator('.conversation')).to_contain_text('current.png')
        self.assertEqual([r['path'] for r in self.requests if r['type'] == 'workspace.file'],
                         ['current.png', 'current.png', 'old.png'])

    async def test_stacked_conversation_images(self):
        page = self.page
        await page.set_viewport_size(dict(width=390, height=800))
        self.history_records = [dict(id='reply', role='assistant', content=[dict(type='text', text=(
            'Here: [Sunrise](one.png)\n\n![Noon](two%20pm.png) [Evening](three.png) and done.\n\n'
            '`[Example](code.png)` private.png ![Remote](https://example.org/a.png)'))])]
        await self.emit(dict(type='provider.message_arrived', messages=self.history_records))
        cards = page.locator('.conversation-image')
        for i, path in enumerate(['one.png', 'two pm.png', 'three.png']):
            data = await page.evaluate('''color => {
                const canvas = document.createElement('canvas'), ctx = canvas.getContext('2d');
                ctx.fillStyle = color; ctx.fillRect(0, 0, 300, 150);
                return canvas.toDataURL().split(',')[1];
            }''', ['#d88556', '#42788B', '#38305b'][i])
            await self.file_reply(path, base64.b64decode(data))
            await expect(cards.nth(i).locator('img')).to_have_attribute('src', f'data:image/png;base64,{data}')
        await expect(cards.first).to_have_attribute('data-stack-count', '3')
        await expect(page.locator('.rich-content a')).to_have_count(3)
        await expect(page.get_by_alt_text('Noon')).to_be_visible()
        await cards.first.scroll_into_view_if_needed()
        await page.screenshot(path=str(ROOT / 'build-ai/conversation-stack.png'))
        await cards.nth(1).click()
        files = page.get_by_role('group', name='Files', exact=True)
        await expect(files).to_have_text('2 / 3')
        await expect(page.get_by_alt_text('two pm.png')).to_be_visible()
        await page.keyboard.press('ArrowRight')
        await expect(files).to_have_text('3 / 3')
        await expect(page.get_by_alt_text('three.png')).to_be_visible()
        await page.keyboard.press('Escape')
        await expect(cards.nth(1)).to_be_focused()
        self.assertEqual(len([r for r in self.requests if r['type'] == 'workspace.file']), 3)

    async def test_message_image_and_mixed_turn(self):
        page = self.page
        await page.set_viewport_size(dict(width=1200, height=1400))
        data = await page.evaluate("document.createElement('canvas').toDataURL().split(',')[1]")
        image = dict(id='user-pixels', mime='image/png', name='attached.png', width=300, height=150)
        await self.emit(dict(type='provider.message_arrived', messages=[
            dict(id='user', role='user', content=[], images=[image]),
            dict(id='tool', role='tool', content=[], images=[dict(image, id='private')]),
            dict(id='shot', role='activity', content=[], count=1, desktopImages=['one']),
            dict(id='reply', role='assistant', content=[dict(type='text', text='- [Local](local.png)\n- [Doc](report.pdf)')])]))
        async with asyncio.timeout(5):
            seen = set()
            while len(seen) < 3:
                request = await self.events.get()
                kind = request['type']
                if kind == 'message.image':
                    self.assertEqual((request['messageId'], request['id']), ('user', image['id']))
                    await self.emit(dict(request, image=dict(image, data=data)))
                elif kind == 'desktop.image':
                    await self.emit(dict(request, image=dict(image, id='one', data=data)))
                elif kind == 'workspace.file':
                    self.assertEqual(request['path'], 'local.png')
                    await self.emit(dict(type='workspace.file_chunk', requestId=request['requestId'],
                                         size=len(base64.b64decode(data)), device=1, inode=2, mtime=123, data=data))
                else:
                    continue
                seen.add(kind)
        await expect(page.locator('.conversation img')).to_have_count(3)
        await page.get_by_role('button', name='attached.png').click()
        files = page.get_by_role('group', name='Files', exact=True)
        await expect(files).to_have_text('1 / 4')
        await page.keyboard.press('ArrowRight')
        await expect(page.get_by_alt_text('Desktop screenshot.png')).to_be_visible()
        await page.keyboard.press('ArrowRight')
        await expect(page.get_by_alt_text('local.png')).to_be_visible()
        await expect(files).to_have_text('3 / 4')
        await page.keyboard.press('Escape')
        self.assertEqual([r['id'] for r in self.requests if r['type'] == 'message.image'], ['user-pixels'])

    async def annotation_line(self, fraction, *, touch=False):
        editor = self.page.get_by_role('dialog', name='Annotate')
        canvas = editor.locator('canvas')
        await expect(canvas).to_be_visible()
        # A visible canvas can still move as the dialog translates and scales in.
        await expect(editor).to_have_css('transform', 'none')
        await canvas.hover()
        box = await canvas.bounding_box()
        y = box['y'] + fraction * box['height']
        left, right = (box['x'] + x * box['width'] for x in (.2, .8))
        if touch:
            client = await self.page.context.new_cdp_session(self.page)
            for kind, x in [('touchStart', left), ('touchMove', right), ('touchEnd', None)]:
                await client.send('Input.dispatchTouchEvent', dict(type=kind, touchPoints=[dict(x=x, y=y)] if x else []))
            await client.detach()
        else:
            await self.page.mouse.move(left, y)
            await self.page.mouse.down()
            await self.page.mouse.move(right, y, steps=6)
            await self.page.mouse.up()

    async def annotation_pixels(self, url):
        return await self.page.evaluate('''async url => {
            const image = new Image(); image.src = url; await image.decode();
            const c = document.createElement('canvas'); c.width = image.width; c.height = image.height;
            const ctx = c.getContext('2d'); ctx.drawImage(image, 0, 0);
            return [c.width, c.height, ...[0, .25, .75].map(y => [...ctx.getImageData(c.width/2, c.height*y, 1, 1).data])];
        }''', url)

    async def test_annotation_chat_to_message(self):
        page = self.page
        data = await page.evaluate('''() => {
            const c = document.createElement('canvas'); c.width = 1200; c.height = 600;
            c.getContext('2d').fillRect(0, 0, c.width, c.height); return c.toDataURL().split(',')[1];
        }''')
        self.history_records = [dict(id='saved', role='activity', content=[], count=1, desktopImages=['shared'])]
        await self.emit(dict(type='execution.completed'))
        request = await self.next_request('desktop.image')
        await self.emit(dict(request, image=dict(id='shared', mime='image/png', data=data, width=1200, height=600)))
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Move the circled button closer to the title.')
        await page.get_by_label('Choose documents').set_input_files(dict(name='notes.txt', mimeType='text/plain', buffer=b'Keep'))
        preview = page.get_by_role('button', name='Open shared desktop screenshot')
        editor = page.get_by_role('dialog', name='Annotate')
        for cancel in (True, False):
            await preview.click()
            await page.get_by_role('button', name='Annotate', exact=True).click()
            await expect(editor.get_by_label('Yellow')).to_have_attribute('aria-pressed', 'true')
            await self.annotation_line(.25)
            if cancel:
                await page.keyboard.press('Escape')
                await expect(page.locator('.draft-attachments img')).to_have_count(0)
        await editor.get_by_label('Red', exact=True).click()
        await editor.get_by_label('Thick').click()
        await self.annotation_line(.75)
        await page.keyboard.press('Control+z')
        await expect(editor.get_by_label('Redo')).to_be_enabled()
        await page.keyboard.press('Control+Shift+z')
        await expect(editor.get_by_label('Redo')).to_be_disabled()
        await editor.get_by_text('Add to message').click()
        await expect(draft).to_be_focused()
        await expect(preview.locator('img')).to_have_attribute('src', f'data:image/png;base64,{data}')
        thumbnail = page.get_by_label('View Desktop screenshot-annotated.png').locator('img')
        first = await thumbnail.get_attribute('src')
        black, yellow, red = [0, 0, 0, 255], [255, 221, 57, 255], [255, 86, 91, 255]
        self.assertEqual(await self.annotation_pixels(first), [1200, 600, black, yellow, red])
        for cancel in (True, False):
            await page.get_by_role('button', name='Edit annotation').click()
            await editor.get_by_label('Undo').click()
            if cancel:
                await editor.get_by_text('Cancel').click()
                self.assertEqual(await thumbnail.get_attribute('src'), first)
        await editor.get_by_text('Save changes').click()
        await expect(draft).to_be_focused()
        await expect(page.locator('.draft-attachments img')).to_have_count(1)
        self.assertFalse(any(r['type'] in ('message.send', 'message.queue') for r in self.requests))
        await draft.press('Enter')
        sent = await self.next_request('message.send')
        self.assertEqual(sent['text'], 'Move the circled button closer to the title.\n\nAttached document "notes.txt":\nKeep')
        image, = sent['images']
        self.assertEqual(set(image), {'name', 'mime', 'origin', 'data'})
        self.assertEqual(await self.annotation_pixels(f"data:{image['mime']};base64,{image['data']}"),
                         [1200, 600, black, yellow, black])

    async def test_annotation_local_touch_rotation_and_session_switch(self):
        page = self.page
        await page.set_viewport_size(dict(width=375, height=780))
        data = await page.evaluate('''() => {
            const c = document.createElement('canvas'); c.width = 400; c.height = 800; return c.toDataURL().split(',')[1];
        }''')
        await page.get_by_label('Choose images').set_input_files(dict(name='local.png', mimeType='image/png', buffer=base64.b64decode(data)))
        await page.get_by_label('View local.png').click()
        await page.get_by_role('dialog').get_by_text('Annotate').click()
        await self.annotation_line(.25, touch=True)
        await page.set_viewport_size(dict(width=780, height=375))
        editor = page.get_by_role('dialog', name='Annotate')
        await editor.get_by_label('Blue').click()
        await self.annotation_line(.75, touch=True)
        await editor.get_by_label('Undo').click()
        await editor.get_by_label('Redo').click()
        await editor.get_by_text('Add to message').click()
        thumbnail = page.get_by_label('View local-annotated.png').locator('img')
        self.assertEqual(await self.annotation_pixels(await thumbnail.get_attribute('src')),
                         [400, 800, [0, 0, 0, 0], [255, 221, 57, 255], [76, 163, 255, 255]])
        await expect(page.locator('.draft-attachments img')).to_have_count(1)
        await page.get_by_text('Edit annotation').click()
        await editor.get_by_label('Undo').click()
        await self.send_history('switch', dict(self.session, id='b' * 32, title='Other'), [], info={})
        await expect(editor).to_have_count(0)
        await expect(page.locator('.draft-attachments img')).to_have_count(0)
        await self.send_history('return', self.session, [], info={})
        await page.get_by_label('Remove local-annotated.png').click()
        await expect(page.locator('.draft-attachments img')).to_have_count(0)
        self.assertFalse(any(r['type'] in ('message.send', 'message.queue') for r in self.requests))

    async def test_annotation_paste_retries_failed_export_before_explicit_send(self):
        page = self.page
        await self.emit(dict(type='execution.completed'))
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.evaluate('''async node => {
            const c = document.createElement('canvas'); c.width = 1200; c.height = 600;
            const blob = await new Promise(resolve => c.toBlob(resolve, 'image/jpeg'));
            const data = new DataTransfer();
            data.items.add(new File([blob], 'destination.jpg', {type: blob.type}));
            node.dispatchEvent(new ClipboardEvent('paste', {bubbles:true, cancelable:true, clipboardData:data}));
        }''')
        await page.get_by_role('button', name='Annotate').click()
        editor = page.get_by_role('dialog', name='Annotate')
        await self.annotation_line(.25)
        await editor.locator('canvas').evaluate('''canvas => {
            canvas.toBlob = callback => { delete canvas.toBlob; callback(null); };
        }''')
        await editor.get_by_text('Add to message').click()
        await expect(editor.get_by_role('alert')).to_contain_text('Could not export')
        await expect(page.locator('.draft-attachments img')).to_have_attribute('src', re.compile('^data:image/jpeg;'))
        await editor.get_by_text('Add to message').click()
        await expect(draft).to_be_focused()
        self.assertFalse(any(r['type'] in ('message.send', 'message.queue') for r in self.requests))
        await draft.fill('Move this button.')
        await draft.press('Enter')
        sent = await self.next_request('message.send')
        image, = sent['images']
        self.assertEqual((image['origin'], image['name'], image['mime']), ('clipboard', 'destination-annotated.png', 'image/png'))
        self.assertEqual((await self.annotation_pixels('data:image/png;base64,' + image['data']))[3], [255, 221, 57, 255])

    async def test_annotation_decode_error_preserves_draft(self):
        page = self.page
        await page.get_by_label('Choose images').set_input_files(dict(name='broken.png', mimeType='image/png', buffer=b'not an image'))
        await page.get_by_role('button', name='Annotate').click()
        editor = page.get_by_role('dialog', name='Annotate')
        await expect(editor.get_by_role('alert')).to_contain_text('Could not open')
        await expect(editor.get_by_text('Add to message')).to_be_disabled()
        await editor.get_by_text('Cancel').click()
        await expect(page.get_by_label('Remove broken.png')).to_be_enabled()

    async def test_turn_files_in_dock_and_compact_viewer(self):
        page = self.page
        def message(key, role, text):
            return dict(id=key, role=role, content=[dict(type='text', text=text)])

        await self.emit(dict(type='provider.message_arrived', messages=[
            message('a', 'assistant', '[Older](older.md)'), message('b', 'user', '[Private](private.png)'),
            message('c', 'assistant', '![Night](night.png) `[Hidden](code.md)` [Other](archive.zip)'),
            message('steer_1', 'user', 'And the coast?'),
            message('d', 'assistant', '[Sunset](sunset.png) [Coast](coast.pdf)'),
            message('e', 'user', 'Next'), message('f', 'assistant', '[Alone](alone.pdf)')]))
        sheet = await self.browser.new_page()
        await sheet.set_content(''.join(f'<p style="break-after:page">Coast {i}</p>' for i in range(6)))
        pdf = await sheet.pdf()
        await sheet.close()
        png = base64.b64decode(await page.evaluate('''() => {
            const canvas = document.createElement('canvas'), ctx = canvas.getContext('2d');
            ctx.fillStyle = '#42788B'; ctx.fillRect(0, 0, 300, 150);
            return canvas.toDataURL().split(',')[1];
        }'''))
        await page.get_by_role('link', name='Night').scroll_into_view_if_needed()
        await self.file_replies({'night.png': png, 'sunset.png': png})
        await expect(page.locator('.conversation-image img')).to_have_count(2)
        cdp = await page.context.new_cdp_session(page)
        await cdp.send('Emulation.setTouchEmulationEnabled', dict(enabled=True))

        async def swipe(dx, dy=0):
            box = await page.locator('.viewer').bounding_box()
            x, y = box['x'] + box['width'] / 2, box['y'] + box['height'] / 2
            for kind, points in [('touchStart', [dict(x=x, y=y)]), ('touchMove', [dict(x=x+dx, y=y+dy)]), ('touchEnd', [])]:
                await cdp.send('Input.dispatchTouchEvent', dict(type=kind, touchPoints=points))

        files = page.get_by_role('group', name='Files', exact=True)
        pages = page.get_by_role('group', name='PDF pages')
        trigger = page.get_by_role('link', name='Sunset')
        for width, selector in [(1280, '.image-dock'), (320, 'dialog[open]')]:
            await page.set_viewport_size(dict(width=width, height=710))
            await trigger.click()
            viewer = page.locator(selector).filter(has=files)
            await expect(viewer.get_by_alt_text('sunset.png')).to_be_visible()
            await expect(files).to_have_text('2 / 3')
            await viewer.screenshot(path=str(ROOT / f'build-ai/turn-image-{width}.png'), animations='disabled')
            await page.keyboard.press('+')
            await page.keyboard.press('ArrowRight')
            await swipe(-100)
            await expect(files).to_have_text('2 / 3')
            await expect(viewer.locator('img')).to_have_attribute('style', re.compile(r'scale\(1.2\)'))
            await viewer.get_by_role('button', name='Fit').click()
            await swipe(5, -90)
            await swipe(-100)
            await self.file_reply('coast.pdf', pdf)
            await expect(files).to_have_text('3 / 3')
            await expect(files.get_by_role('button', name='Next file')).to_be_disabled()
            await expect(pages).to_have_text('Page 1 / 6')
            await pages.get_by_role('button', name='Next page').click()
            await expect(viewer.locator('canvas')).to_have_attribute('aria-label', 'Page 2')
            await expect(pages).to_have_text('Page 2 / 6')
            await expect(files).to_have_text('3 / 3')
            await viewer.screenshot(path=str(ROOT / f'build-ai/turn-pdf-{width}.png'), animations='disabled')
            self.assertTrue(await viewer.locator('header:has(h2)').evaluate('''node => {
                const [name, files, actions] = [...node.children].map(c => c.getBoundingClientRect());
                return name.right <= files.left && files.right <= actions.left && actions.right <= innerWidth;
            }'''))
            await swipe(100)
            await expect(files).to_have_text('2 / 3')
            await expect(pages).to_have_count(0)
            await files.get_by_role('button', name='Previous file').click()
            await expect(files).to_have_text('1 / 3')
            await expect(files.get_by_role('button', name='Previous file')).to_be_disabled()
            await page.keyboard.press('ArrowLeft')
            await page.keyboard.press('ArrowRight')
            await page.keyboard.press('ArrowLeft')
            async with page.expect_download() as downloaded:
                await viewer.get_by_role('link', name='Download image').click()
            self.assertEqual((await downloaded.value).suggested_filename, 'night.png')
            await page.keyboard.press('Escape')
            await expect(trigger).to_be_focused()
        await page.get_by_role('link', name='Alone').click()
        await self.file_reply('alone.pdf', pdf)
        await expect(files).to_have_count(0)
        await expect(page.locator('header').get_by_role('group', name='PDF pages')).to_have_text('1 / 6')

    async def test_shared_exports_have_one_turn_entry_live_and_after_reload(self):
        page = self.page
        paths = {'a': 'shots/sun rise.png', 'b': './shots/noon.png', 'c': 'shots/night%20sky.png'}
        user = dict(id='u', role='user', content=[dict(type='text', text='Show the day')])
        steer = dict(id='steer_1', role='user', content=[dict(type='text', text='Describe it')])
        reply = dict(id='reply', role='assistant', content=[dict(type='text', text=(
            'From [**sunrise**](./shots/sun%20rise.png) through ![noon](shots/noon.png) '
            'to [night](shots/night%2520sky.png).'))])
        await self.emit(dict(type='provider.message_arrived', messages=[user,
            dict(id='calls', role='assistant', content=[dict(type='tool_call', toolName='desktop', callId=k) for k in paths]),
            dict(id='results', role='tool', content=[dict(type='tool_result', callId=k,
                 metadata=dict(desktop_image=k, desktop_save_path=v)) for k, v in paths.items()]), steer, reply]))
        self.history_records = [user, dict(id='saved', role='activity', content=[], count=3, desktopImages=list(paths),
                                          desktopSavePaths=list(paths.values())), steer, reply]
        images = {}
        for width, key in enumerate(paths, 100):
            data = await page.evaluate('''width => {
                const canvas = document.createElement('canvas'); canvas.width = width;
                return canvas.toDataURL().split(',')[1];
            }''', width)
            images[key] = dict(id=key, mime='image/png', data=data, width=width, height=150)
        shots = page.get_by_role('button', name='Open shared desktop screenshot')
        files = page.get_by_role('group', name='Files', exact=True)

        async def check_current(index):
            await expect(files).to_have_text(f'{index + 1} / 3')
            data = list(images.values())[index]['data']
            await expect(page.get_by_alt_text('Desktop screenshot.png')).to_have_attribute('src', f'data:image/png;base64,{data}')

        for stage in ('live', 'history'):
            if stage == 'history':
                await page.reload()
            for _ in images:
                request = await self.next_request('desktop.image')
                await self.emit(dict(request, image=images[request['id']]))
            await expect(shots).to_have_count(3)
            text = page.locator('[data-message-id="reply"] .rich-content')
            await expect(text).to_have_text('From sunrise through noon to night.')
            await expect(text.locator('strong')).to_have_text('sunrise')
            await expect(text.locator('a, button, [data-workspace-preview]')).to_have_count(0)
            for index in range(3):
                shot = shots.nth(index)
                if index == 1:
                    await shot.press('Enter')
                else:
                    await shot.click()
                await check_current(index)
                if index == 0:
                    for direction, target in [('Right', 1), ('Right', 2), ('Left', 1), ('Left', 0)]:
                        await page.keyboard.press('Arrow' + direction)
                        await check_current(target)
                await page.keyboard.press('Escape')
                await expect(shot).to_be_focused()
            self.assertFalse(any(r['type'] in ('workspace.file', 'session.activity_detail') for r in self.requests))

    async def test_shared_exports_match_only_exact_successful_paths_in_the_same_turn(self):
        page = self.page
        await page.set_viewport_size(dict(width=1200, height=2000))
        self.preview_png = await page.evaluate("document.createElement('canvas').toDataURL().split(',')[1]")
        await self.emit(dict(type='provider.message_arrived', messages=[
            dict(id='u', role='user', content=[dict(type='text', text='Show')]),
            dict(id='results', role='tool', content=[
                dict(type='tool_result', callId='private', metadata=dict(desktop_save_path='private.png')),
                dict(type='tool_result', callId='failed', isError=True,
                     metadata=dict(desktop_image='failed', desktop_save_path='failed.png'))]),
            dict(id='saved', role='activity', count=3, content=[], desktopImages=['one', '', False, 'one', 'two'],
                 desktopSavePaths=['', 'invalid.png', 'invalid.png', 'first.png', 'a/pic.png', 'orphan.png']),
            dict(id='reply', role='assistant', content=[dict(type='text', text=(
                '[First](first.png) [Invalid](invalid.png) [Orphan](orphan.png) '
                '[Image](a/pic.png) [Other](b/pic.png) [Again](b/pic.png) [Case](a/PIC.png) '
                '[Private](private.png) [Failed](failed.png) [Report](report.pdf) [External](https://example.org/a/pic.png)'))]),
            dict(id='next', role='user', content=[dict(type='text', text='Again')]),
            dict(id='answer', role='assistant', content=[dict(type='text', text='[Later](a/pic.png)')])]))
        links = page.locator('[data-workspace-preview]')
        ordinary = ['Invalid', 'Orphan', 'Other', 'Again', 'Case', 'Private', 'Failed', 'Report', 'Later']
        await expect(links).to_have_text(ordinary)
        await expect(page.get_by_role('link', name='External')).to_have_attribute('href', 'https://example.org/a/pic.png')
        data = self.preview_png
        for _ in range(2):
            request = await self.next_request('desktop.image')
            if request['id'] == 'one':
                await self.emit(dict(request, image=dict(id='one', mime='image/png', data=data, width=300, height=150)))
            else:
                self.assertEqual(request['id'], 'two')
                await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Missing'))
        fallback = page.get_by_role('link', name='Image', exact=True)
        await expect(fallback).to_be_visible()
        await expect(links).to_have_text(['Invalid', 'Orphan', 'Image', *ordinary[2:]])
        await expect(fallback.locator('img')).to_be_visible()
        self.assertNotIn('first.png', [r['path'] for r in self.requests if r['type'] == 'workspace.file'])
        await fallback.click()
        await expect(page.get_by_role('group', name='Files', exact=True)).to_have_text('4 / 10')
        await page.keyboard.press('Escape')
        await page.get_by_role('button', name='Retry', exact=True).click()
        request = await self.next_request('desktop.image')
        await self.emit(dict(request, image=dict(id='two', mime='image/png', data=data, width=300, height=150)))
        await expect(page.get_by_role('button', name='Open shared desktop screenshot')).to_have_count(2)
        await expect(links).to_have_text(ordinary)

    async def test_shared_exports_ignore_malformed_or_non_png_paths_live_and_after_reload(self):
        paths = ['x.jpg', 'x.PNG', 'x.pdf', '../x.png', '/x.png', 'x.png?d=.png', False, None, '']
        ids = [f'id{i}' for i in range(len(paths))] + ['unknown']
        reply = dict(id='reply', role='assistant', content=[dict(type='text', text=(
            '[JPEG](x.jpg) [Upper](x.PNG) [Report](x.pdf) [Image](x.png) [Unknown](unknown.png)'))])
        live = dict(id='results', role='tool', content=[dict(type='tool_result', callId=k,
                    metadata=dict(desktop_image=k, desktop_save_path=v)) for k, v in zip(ids, paths)])
        live['content'].append(dict(type='tool_result', callId='unknown', metadata=dict(desktop_image='unknown')))
        self.history_records = [dict(id='saved', role='activity', count=len(ids), content=[],
                                     desktopImages=ids, desktopSavePaths=paths), reply]
        await self.emit(dict(type='provider.message_arrived', messages=[live, reply]))
        for stage in ('live', 'history'):
            if stage == 'history':
                await self.page.reload()
            await expect(self.page.locator('[data-desktop-preview]')).to_have_count(len(ids))
            await expect(self.page.locator('[data-workspace-preview]')).to_have_text(['JPEG', 'Upper', 'Report', 'Image', 'Unknown'])
            self.assertTrue(all(r['path'] in ('x.jpg', 'x.PNG', 'x.png', 'unknown.png')
                                for r in self.requests if r['type'] == 'workspace.file'))

    async def test_mixed_screenshot_and_duplicate_links_ignore_stale_file(self):
        page = self.page
        await self.emit(dict(type='provider.message_arrived', messages=[
            dict(id='u', role='user', content=[dict(type='text', text='Show')]),
            dict(id='shot', role='activity', content=[], count=1, desktopImages=['one']),
            dict(id='reply', role='assistant', content=[dict(type='text', text='[First](same.md) [Again](same.md)')])]))
        data = await page.evaluate("document.createElement('canvas').toDataURL().split(',')[1]")
        request = await self.next_request('desktop.image')
        await self.emit(dict(request, image=dict(id='one', mime='image/png', data=data, width=300, height=150)))
        shot = page.get_by_role('button', name='Open shared desktop screenshot')
        await expect(shot).to_be_visible()
        await page.get_by_role('link', name='Again').click()
        files = page.get_by_role('group', name='Files', exact=True)
        await expect(files).to_have_text('3 / 3')
        slow = await self.next_request('workspace.file')
        await page.keyboard.press('ArrowLeft')
        await self.file_reply('same.md', b'Current')
        await self.emit(dict(type='request.failed', requestId=slow['requestId'], error='Late failure'))
        await expect(page.get_by_role('region', name='File preview')).to_have_text('Current')
        await files.get_by_role('button', name='Previous file').click()
        await expect(page.get_by_alt_text('Desktop screenshot.png')).to_have_attribute('src', f'data:image/png;base64,{data}')
        await page.keyboard.press('Escape')
        await shot.click()
        await expect(files).to_have_text('1 / 3')
        await files.get_by_role('button', name='Next file').click()
        missing = await self.next_request('workspace.file')
        await self.emit(dict(type='request.failed', requestId=missing['requestId'], error='Missing'))
        await expect(page.locator('.viewer [role=alert]')).to_be_visible()
        await page.keyboard.press('ArrowRight')
        delayed = await self.next_request('workspace.file')
        await page.keyboard.press('ArrowLeft')
        await self.file_reply('same.md', b'Newer')
        await page.keyboard.press('ArrowLeft')
        await self.emit(dict(type='workspace.file_chunk', requestId=delayed['requestId'], size=3,
                             device=1, inode=2, mtime=123, data='T2xk'))
        await expect(files).to_have_text('1 / 3')
        async with page.expect_download() as downloaded:
            await page.get_by_role('link', name='Download image').click()
        saved = await downloaded.value
        self.assertEqual(saved.suggested_filename, 'Desktop screenshot.png')
        self.assertEqual((await saved.path()).read_bytes(), base64.b64decode(data))
        await page.get_by_role('button', name='Close image viewer').click()
        await expect(shot).to_be_focused()
        self.assertEqual([r['path'] for r in self.requests if r['type'] == 'workspace.file'], ['same.md'] * 5)

    async def test_video_poster_and_native_playback_share_one_turn_position(self):
        # Two seconds of solid red (64x64 VP8, 1 fps). No external media or encoder needed.
        movie = base64.b64decode('''
            GkXfo59ChoEBQveBAULygQRC84EIQoKEd2VibUKHgQJChYECGFOAZwEAAAAAAAH8EU2bdLpNu4tTq4QVSalmU6yBoU27i1Or
            hBZUrmtTrIHGTbuMU6uEElTDZ1OsggEMTbuMU6uEHFO7a1OsggHm7AEAAAAAAABZAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
            AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAVSalmoCrX
            sYMPQkBNgIRMYXZmV0GETGF2ZkSJiECfQAAAAAAAFlSua8GuAQAAAAAAADjXgQFzxYgAAAAAAAAAAZyBACK1nIN1bmSIgQCG
            hVZfVlA4g4EBI+ODhDuaygDgibCBQLqBQJqBAhJUw2fQc3PNY8CLY8WIAAAAAAAAAAFnyJhFo4dFTkNPREVSRIeLTGF2YyBs
            aWJ2cHhnyKFFo4hEVVJBVElPTkSHkzAwOjAwOjAyLjAwMDAwMDAwMAAfQ7Z1QH/ngQCjxIEAAIDQAwCdASpAAEAAAEcIhYWI
            mYSIAgICdaoD+AP6AgcaT8gtSEwBVjAA/v1u8//kb+PnRv/I4//8Sp7jieP//EaAo7SBA+gAcQIABRCsABgMUUqS25RwEPuo
            W9UVAP7tTd/xpjz8D0A73/9b+S/t/Jf3AfzD1qAAHFO7a5G7j7OBALeK94EB8YIBYfCBAw==''')
        page = self.page
        await page.set_viewport_size(dict(width=1200, height=1400))
        await self.emit(dict(type='provider.message_arrived', messages=[
            dict(id='before', role='assistant', content=[dict(type='text', text='[Older](older.md)')]),
            dict(id='u', role='user', content=[dict(type='text', text='Show')]),
            dict(id='shot', role='activity', content=[], count=1, desktopImages=['one'], desktopSavePaths=['shared.png'])]))
        request = await self.next_request('desktop.image')
        data = await page.evaluate("document.createElement('canvas').toDataURL().split(',')[1]")
        await self.emit(dict(request, image=dict(id='one', mime='image/png', data=data, width=300, height=150)))
        await self.emit(dict(type='provider.message_arrived', messages=[dict(id='reply', role='assistant',
            content=[dict(type='text', text=(
                '[Export](./shared.png) [Recording](clip.webm) [Image](pic.png) [Remote](https://example.org/a.mp4)'))])]))
        await self.file_replies({'clip.webm': movie, 'pic.png': base64.b64decode(data)})
        await expect(page.get_by_alt_text('Image', exact=True)).to_be_visible()
        await expect(page.get_by_role('link', name='Export')).to_have_count(0)
        poster = page.locator('.conversation-video')
        await expect(poster.locator('canvas')).to_be_visible()
        await expect(poster.locator('.video-duration')).to_have_text('0:02')
        await expect(page.locator('video')).to_have_count(0)
        await poster.press('Enter')
        await self.file_reply('clip.webm', movie)
        files = page.get_by_role('group', name='Files', exact=True)
        await expect(files).to_have_text('2 / 3')
        player = page.locator('.viewer video')
        await expect(player).to_have_js_property('duration', 2)
        await expect(player).to_have_js_property('controls', True)
        await player.evaluate('v => { v.pause(); window.previous = v; }')
        await page.get_by_label('Playback speed').select_option('1.5')
        await expect(player).to_have_js_property('playbackRate', 1.5)
        await page.get_by_label('Forward 10 seconds').click()
        await expect(player).to_have_js_property('currentTime', 2)
        async with page.expect_download() as downloaded:
            await page.get_by_label('Download video').click()
        self.assertEqual((await (await downloaded.value).path()).read_bytes(), movie)
        await player.evaluate('v => v.play()')
        await files.get_by_label('Previous file').click()
        await expect(page.get_by_alt_text('Desktop screenshot.png')).to_be_visible()
        self.assertTrue(await page.evaluate('previous.paused && !previous.src'))
        await files.get_by_label('Next file').click()
        await self.file_reply('clip.webm', b'not a video')
        await expect(page.locator('.viewer [role=alert]')).to_be_visible()
        await expect(page.get_by_label('Download video')).to_be_visible()
        await files.get_by_label('Next file').click()
        await expect(page.get_by_alt_text('pic.png')).to_be_visible()
        await expect(files).to_have_text('3 / 3')
        png_reads = [r['path'] for r in self.requests if r['type'] == 'workspace.file' and r['path'].endswith('.png')]
        self.assertEqual(png_reads, ['pic.png'])
        await page.keyboard.press('Escape')
        await expect(poster).to_be_focused()
        await poster.click()
        await self.file_reply('clip.webm', movie)
        await player.evaluate('v => { window.previous = v; return v.play(); }')
        await self.emit(dict(type='session.created', session=dict(self.session, id='b' * 32)))
        await expect(player).to_have_count(0)
        self.assertTrue(await page.evaluate('previous.paused && !previous.src'))

    async def test_video_posters_read_only_visible_live_links(self):
        page = self.page
        text = '[Offscreen](above.mp4)\n\n' + 'More text.\n\n' * 100 + '[Visible](here.mp4)'
        await self.emit(dict(type='provider.message_arrived', messages=[
            dict(id='u', role='user', content=[dict(type='text', text='Show')]),
            dict(id='reply', role='assistant', content=[dict(type='text', text=text)])]))
        await self.file_reply('here.mp4', b'corrupt')
        trigger = page.locator('[data-workspace-preview="here.mp4"]')
        await trigger.click()
        request = await self.next_request('workspace.file')
        self.assertEqual(request['path'], 'here.mp4')
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Gone'))
        await expect(page.locator('.viewer [role=alert]')).to_contain_text('unavailable')
        await expect(page.get_by_label('Download video')).to_have_count(0)
        await self.emit(dict(type='session.created', session=dict(self.session, id='b' * 32, frozen=True)))
        await self.emit(dict(type='provider.message_arrived', messages=[
            dict(id='history', role='assistant', content=[dict(type='text', text='Archived [Movie](history.mp4)')])]))
        await expect(page.get_by_text('Archived', exact=False).first).to_be_visible()
        await expect(page.locator('.conversation-video')).to_have_count(0)
        self.assertEqual([r['path'] for r in self.requests if r['type'] == 'workspace.file'], ['here.mp4'] * 2)

    async def test_workspace_documents_use_private_reads_and_isolate_scripts(self):
        page = self.page
        await self.emit({'type': 'provider.message_arrived', 'messages': [
            {'id': 'docs', 'role': 'assistant', 'content': [{'type': 'text', 'text':
                '[Markup](demo.html) [Report](report.pdf) [Source](demo.js) [Readme](README.md)'}]}]})
        await expect(page.get_by_role('link', name='Markup')).to_be_visible()
        self.assertFalse(any(r['type'] == 'workspace.file' for r in self.requests))

        async def preview(label, data):
            await page.get_by_role('link', name=label, exact=True).click()
            request = await self.next_request('workspace.file')
            await self.emit({'type': 'workspace.file_chunk', 'requestId': request['requestId'], 'size': len(data),
                             'device': 1, 'inode': 2, 'mtime': 123, 'data': base64.b64encode(data).decode()})

        viewer = page.get_by_role('region', name='File preview')
        await preview('Readme', b'- [x] Ready\n\n| Key | Value |\n|---|---|\n|a|**bold**|\n\n```js\nconst demo = 1\n```')
        await expect(viewer.get_by_role('checkbox')).to_be_checked()
        await expect(viewer.locator('td strong')).to_have_text('bold')
        await expect(viewer.get_by_role('button', name='Copy js')).to_be_visible()
        await expect(viewer.locator('.hljs-keyword')).to_have_text('const')
        await preview('Source', b'const text = "<script>";')
        await expect(viewer.locator('.numbered code')).to_have_text('const text = "<script>";')
        await preview('Markup', b'''<button onclick="this.textContent='OK'">Try</button>
            <script>try { parent.document.body.textContent='unsafe' } catch {}
            fetch('/blocked').catch(() => document.body.dataset.blocked='yes')</script>''')
        frame = page.frame_locator('iframe[title="HTML preview"]')
        await expect(frame.locator('body')).to_have_attribute('data-blocked', 'yes')
        await frame.get_by_role('button', name='Try').click()
        await expect(frame.get_by_role('button', name='OK')).to_be_visible()
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_visible()
        sheet = await self.browser.new_page()
        await sheet.set_content('<p>First</p><p style="break-before:page">Second</p>')
        pdf = await sheet.pdf()
        await sheet.close()
        await preview('Report', pdf)
        await expect(viewer.locator('canvas')).to_have_attribute('aria-label', 'Page 1')
        pages = page.get_by_role('group', name='PDF pages')
        previous = pages.get_by_role('button', name='Previous page')
        following = pages.get_by_role('button', name='Next page')
        await expect(page.get_by_label('Find in PDF')).to_have_count(0)
        await expect(previous).to_be_disabled()
        await following.click()
        await expect(viewer.locator('canvas')).to_have_attribute('aria-label', 'Page 2')
        await expect(pages.get_by_text('2 / 2')).to_be_visible()
        await expect(following).to_be_disabled()
        await previous.click()
        await expect(viewer.locator('canvas')).to_have_attribute('aria-label', 'Page 1')
        async with page.expect_download() as downloaded:
            await page.get_by_role('link', name='Download file').click()
        saved = await downloaded.value
        self.assertEqual(saved.suggested_filename, 'report.pdf')
        self.assertEqual((await saved.path()).read_bytes(), pdf)
        await page.get_by_role('button', name='Close file viewer').click()
        await expect(viewer).to_have_count(0)

    async def test_small_scroll_up_pauses_live_follow_until_returning_to_bottom(self):
        pane = self.page.locator('.discussion-column > .reading-pane')

        async def reply(key, text):
            await self.emit({'type': 'provider.message_arrived', 'messages': [
                {'id': key, 'role': 'assistant', 'content': [{'type': 'text', 'text': text}]}]})
            await expect(pane.locator(f'[data-message-id="{key}"]')).to_be_visible()

        async def at_bottom():
            await self.page.wait_for_function('''() => {
                const n = document.querySelector('.discussion-column > .reading-pane');
                return n.scrollTop > 20 && n.scrollHeight - n.scrollTop - n.clientHeight < 2;
            }''')

        await reply('long', 'Line of text.\n\n' * 60)
        await at_bottom()
        await pane.hover()
        await self.page.mouse.wheel(0, -8)
        await self.page.wait_for_function("() => { const n = document.querySelector('.reading-pane'); return n.scrollHeight - n.scrollTop - n.clientHeight >= 8; }")
        top = await pane.evaluate('node => node.scrollTop')
        await reply('paused', 'More content')
        self.assertEqual(await pane.evaluate('node => node.scrollTop'), top)
        await pane.evaluate('''node => new Promise(resolve => {
            node.addEventListener('scroll', () => resolve(), { once: true });
            node.scrollTop = node.scrollHeight;
        })''')
        await at_bottom()
        await reply('resumed', 'Latest content')
        await at_bottom()

    async def test_send_resumes_follow_before_acknowledgement(self):
        pane = self.page.locator('.discussion-column > .reading-pane')
        self.history_records = [{'id': 'long', 'role': 'assistant', 'content': [
            {'type': 'text', 'text': 'Earlier reply.\n\n' * 60}]}]
        await self.emit({'type': 'execution.completed'})
        await expect(pane.locator('[data-message-id="long"]')).to_be_visible()
        await pane.evaluate('''node => new Promise(resolve => {
            node.addEventListener('scroll', () => resolve(), { once: true });
            node.scrollTop = 100;
        })''')
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Next question')
        await draft.press('Enter')
        await self.next_request('message.send')
        await expect(pane.get_by_text('Next question', exact=True)).to_be_in_viewport()
        self.assertLess(await pane.evaluate('n => n.scrollHeight - n.scrollTop - n.clientHeight'), 2)

    async def test_interleaved_activity_keeps_its_position_when_history_replaces_live_text(self):
        first = {'type': 'text', 'text': 'Checking both paths.'}
        last = {'type': 'text', 'text': 'Waiting for the results.'}
        reply = {'id': 'mixed', 'role': 'assistant', 'content': [first, {'type': 'reasoning', 'text': 'Compare'}, last]}
        await self.emit({'type': 'provider.message_arrived', 'messages': [reply]})
        rows = self.page.locator('.discussion-column .conversation-record[data-message-id]')

        async def check_order():
            await expect(rows).to_have_count(3)
            await expect(rows.nth(0)).to_contain_text(first['text'])
            await expect(rows.nth(1).locator('.live-activity')).to_contain_text('1 step')
            await expect(rows.nth(2)).to_contain_text(last['text'])

        await check_order()
        self.history_records = [dict(reply, content=[first], textPart=0),
                                {'id': 'saved', 'role': 'activity', 'count': 1, 'content': [], 'kinds': ['reasoning']},
                                dict(reply, content=[last], textPart=2)]
        await self.emit({'type': 'execution.completed'})
        await expect(rows.nth(1)).to_have_attribute('data-message-id', 'saved')
        await check_order()

    async def test_turn_footer_follows_reply_live_and_in_history(self):
        metadata = {'model': 'Example model', 'reasoning': 'medium', 'duration_ms': 65000}
        reply = {'id': 'reply', 'role': 'assistant', 'metadata': metadata,
                 'content': [{'type': 'text', 'text': 'Final answer'}]}
        live = dict(reply, content=[{'type': 'reasoning', 'text': 'Plan'}, *reply['content']])
        conversation = self.page.locator('.discussion-column .conversation')
        footer = conversation.locator('.message-footer')
        await self.emit({'type': 'session.updated', 'info': {'execution_model': 'Example model', 'execution_reasoning': 'medium'}})
        await expect(footer).to_have_text(re.compile(r'Example model · medium · [1-9]\d*s'))
        await expect(footer).to_have_css('text-align', 'right')
        before = await footer.bounding_box()
        await self.emit({'type': 'provider.message_arrived', 'messages': [
            {'id': 'reply', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Working on it'}]}]})
        await expect(conversation.get_by_text('Working on it')).to_be_visible()
        self.assertGreater((await footer.bounding_box())['y'], before['y'])
        await self.emit({'type': 'provider.message_arrived', 'messages': [live]})
        await expect(conversation.locator('[data-message-id="reply/activity/0"] .live-activity')).to_be_visible()
        await expect(footer).to_have_count(1)
        await expect(conversation.locator('[data-message-id="reply"] .message-footer')).to_have_text('Example model · medium · 1m 5s')
        self.history_records = [{'id': 'saved', 'role': 'activity', 'content': [], 'count': 1, 'metadata': metadata}, reply]
        await self.emit({'type': 'execution.completed'})
        await expect(conversation.locator('[data-message-id="saved"] .live-activity')).to_be_visible()
        await expect(footer).to_have_count(1)
        await expect(conversation.locator('[data-message-id="reply"] .message-footer')).to_be_visible()

    async def test_live_reply_sweeps_in_but_history_and_reduced_motion_do_not(self):
        page = self.page
        await page.evaluate("document.documentElement.style.setProperty('--message-enter-duration', '10s')")
        reply = {'id': 'live-reply', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Live reply'}],
                 'metadata': {'model': 'Example model', 'reasoning': 'medium'}}
        saved = {'id': 'saved-reply', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Saved reply'}]}
        # A terminal event can carry the reply, even though it also clears the running flag.
        self.history_records = [reply, saved]
        self.history_ready.clear()
        try:
            await self.emit({'type': 'execution.completed', 'messages': [reply]})
            article = page.locator('[data-message-id="live-reply"] article')
            await expect(article).to_have_css('mask-image', re.compile('linear-gradient'))
            # Svelte installs a temporary start frame before scheduling the full transition.
            await page.wait_for_function('''() => document.querySelector('[data-message-id="live-reply"] article')
                ?.getAnimations().some(animation => animation.effect.getKeyframes().filter(frame => frame.maskImage).length > 2)''')
            frames = await article.evaluate('node => node.getAnimations().flatMap(animation => animation.effect.getKeyframes().map(frame => frame.maskImage)).filter(Boolean)')
            self.assertTrue(all('to right' in frame for frame in frames))
            self.assertAlmostEqual(float(re.findall(r'-?[\d.]+(?=%)', frames[0])[0]), -20, delta=.05)
            self.assertAlmostEqual(float(re.findall(r'-?[\d.]+(?=%)', frames[-1])[-1]), 120, delta=.05)
            await article.evaluate('node => node.getAnimations().forEach(animation => animation.finish())')
        finally:
            self.history_ready.set()
        await expect(page.locator('[data-message-id="saved-reply"] article')).to_have_css('mask-image', 'none')
        await page.emulate_media(reduced_motion='reduce')
        await self.emit({'type': 'provider.message_arrived', 'messages': [{**reply, 'id': 'no-motion'}]})
        await expect(page.locator('[data-message-id="no-motion"] article')).to_have_css('mask-image', 'none')

    async def test_persisted_mode_on_startup_and_new_without_a_message(self):
        self.ready_info = {'mode': 'slop'}
        page = await self.browser.new_page()
        await page.goto(self.native.public_url)
        toggle = page.get_by_role('switch', name='Slop mode')
        await expect(toggle).to_be_checked()
        configure = [item for item in self.requests if item['type'] == 'integration.configure']
        self.assertEqual(configure[0]['mode'], 'sane')  # Legacy daemon.
        self.assertNotIn('mode', configure[1])
        await toggle.click()
        await expect(toggle).not_to_be_checked()
        await toggle.click()
        await expect(toggle).to_be_checked()
        await page.get_by_role('button', name='New session', exact=True).click()
        reset = await self.next_request('session.new')
        await self.emit({'type': 'session.reset', 'requestId': reset['requestId'], 'info': self.ready_info}, self.writers[1])
        await expect(toggle).to_be_enabled()
        await expect(toggle).to_be_checked()
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('First request')
        await draft.press('Enter')
        self.assertEqual((await self.next_request('message.send'))['mode'], 'slop')
        self.assertEqual([r['mode'] for r in self.requests if r['type'] == 'mode.set'], ['sane', 'slop'])

    async def test_old_slop_attachment_does_not_override_new_chat_mode(self):
        await self.emit({'type': 'session.reset', 'info': {'mode': 'sane'}})
        await expect(self.page).to_have_title('New session · SOS')
        self.session['mode'] = 'slop'
        await self.page.locator('.recent-session').filter(has_text=self.session['title']).click()
        toggle = self.page.get_by_role('switch', name='Slop mode')
        await expect(toggle).to_be_checked()
        await self.page.get_by_role('button', name='New session', exact=True).click()
        reset = await self.next_request('session.new')
        await self.emit({'type': 'session.reset', 'requestId': reset['requestId'], 'info': {'mode': 'sane'}})
        await expect(toggle).not_to_be_checked()
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Fresh request')
        await draft.press('Enter')
        self.assertEqual((await self.next_request('message.send'))['mode'], 'sane')
        self.assertFalse(any(r['type'] == 'mode.set' for r in self.requests))

    async def test_mode_ack_cannot_override_a_later_empty_chat_reset(self):
        self.hold_mode = True
        await self.emit({'type': 'session.reset', 'info': {}})
        toggle = self.page.get_by_role('switch', name='Slop mode')
        await toggle.click()
        change = await self.next_request('mode.set')
        await self.emit({'type': 'provider.selected', 'info': {'mode': 'slop'}})
        await expect(toggle).to_be_checked()
        await self.emit({'type': 'session.reset', 'info': {}})
        await self.emit({**change, 'type': 'mode.updated'})
        await expect(toggle).not_to_have_attribute('aria-busy', 'true')
        await expect(toggle).not_to_be_checked()

    async def test_mode_change_keeps_controls_stable_and_waits_for_confirmation(self):
        self.hold_mode = True
        await self.emit({'type': 'execution.completed'})
        toggle = self.page.get_by_role('switch', name='Slop mode')
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep draft')
        await toggle.click()
        change = await self.next_request('mode.set')
        await expect(toggle).to_have_attribute('aria-busy', 'true')
        await expect(toggle).to_be_focused()
        await expect(self.page.get_by_role('button', name='New session')).to_be_enabled()
        await expect(self.page.get_by_role('button', name='Send', exact=True)).to_be_enabled()
        await self.emit({'type': 'request.failed', 'requestId': change['requestId'], 'error': 'Mode rejected'})
        await expect(toggle).not_to_have_attribute('aria-busy', 'true')
        await expect(toggle).not_to_be_checked()
        await draft.press('Tab')
        change = await self.next_request('mode.set')
        await expect(draft).to_be_focused()
        await draft.press('Enter')
        self.assertFalse(any(item['type'] == 'message.send' for item in self.requests))
        await self.emit({'type': 'mode.updated', 'requestId': change['requestId'], 'mode': 'slop'})
        sent = await self.next_request('message.send')
        self.assertEqual((sent['mode'], sent['text']), ('slop', 'Keep draft'))

    async def test_model_popup_searches_across_providers_and_keeps_thinking_open(self):
        info = {'provider': 'openai', 'model': 'first', 'reasoning': 'medium', 'reasoning_levels': ['low', 'medium']}
        await self.emit({'type': 'execution.completed', 'info': info})
        page = self.page
        await page.get_by_role('button', name='Select model').click()
        providers = await self.next_request('provider.list')
        await self.emit({'type': 'provider.listed', 'requestId': providers['requestId'], 'providers': [
            {'id': 'openai', 'name': 'OpenAI', 'auth_method': 'device'}, {'id': 'local', 'name': 'Local'}]})
        panel = page.get_by_role('dialog', name='Model and thinking')
        await expect(panel.locator('.provider')).to_have_text('OpenAI Codex')
        await panel.get_by_role('button', name='Change model').click()
        request = await self.next_request('model.list')
        models = [{'provider': 'openai', 'model': name} for name in ('first', 'second', 'third', 'fourth')]
        models.append({'provider': 'local', 'model': 'another'})
        await self.emit({'type': 'model.listed', 'requestId': request['requestId'], 'models': models})
        await expect(panel.get_by_role('menuitemradio')).to_have_count(5)
        await expect(panel.get_by_role('menuitemradio', name='first')).to_have_attribute('aria-checked', 'true')
        await panel.get_by_role('searchbox').fill('local')
        refresh = panel.get_by_role('button', name='Refresh models')
        await refresh.click()
        request = await self.next_request('model.list')
        self.assertTrue(request['refresh'])
        await expect(refresh).to_be_disabled()
        await expect(panel.get_by_role('menuitemradio', name='another')).to_be_enabled()
        await panel.get_by_role('searchbox').fill('loc')
        models.append({'provider': 'local', 'model': 'updated'})
        await self.emit({'type': 'model.listed', 'requestId': request['requestId'], 'models': models})
        await expect(panel.get_by_role('searchbox')).to_have_value('loc')
        await expect(panel.get_by_role('menuitemradio')).to_have_count(2)
        await expect(refresh).to_be_enabled()
        await panel.get_by_role('menuitemradio', name='another').click()
        context = page.get_by_role('dialog', name='Set context limit')
        await expect(context.get_by_role('spinbutton')).to_have_value('')
        await context.get_by_role('button', name='Select model').click()
        selection = await self.next_request('model.select')
        self.assertNotIn('context_limit', selection)
        self.assertEqual((selection['provider'], selection['model']), ('local', 'another'))
        await self.emit({'type': 'model.selected', 'requestId': selection['requestId'], 'info': dict(info,
            provider='local', model='another', reasoning_levels=['medium', 'high'])})
        await expect(panel.get_by_role('menu')).to_have_count(0)
        await expect(panel.locator('.provider')).to_have_text('Local')
        trigger = page.locator('.composer-model')
        positions = '''node => [node.firstElementChild, ...node.querySelectorAll('.thinking > span')]
            .map(item => item.getBoundingClientRect().left)'''
        before = await trigger.evaluate(positions)
        self.assertEqual(before[0], before[1])
        await panel.get_by_role('slider').press('End')
        level = await self.next_request('reasoning.set')
        self.assertEqual((level['model'], level['reasoning']), ('another', 'high'))
        await self.emit({'type': 'reasoning.updated', 'requestId': level['requestId'], 'info': dict(info,
            provider='local', model='another', reasoning='high', reasoning_levels=['medium', 'high'])})
        await expect(trigger.locator('.level > span').first).to_have_text('high')
        self.assertEqual(await trigger.evaluate(positions), before)

    async def test_memory_activity_follows_calls_not_the_header_mode(self):
        page = self.page
        await self.emit(dict(type='session.updated', info=dict(memoryMode='read_only')))
        await expect(page.locator('.memory-mode svg')).to_have_css('color', DEPTH)
        drawer = page.locator('.live-activity')
        await expect(drawer.locator('.activity-dot')).to_have_count(0)
        ordinary = dict(id='ordinary', role='activity', content=[], count=1, kinds=['tools'])
        await self.send_history('ordinary', self.session, [ordinary])
        await expect(drawer.locator('.activity-dot')).to_have_attribute('data-kind', 'tools')

        await self.emit(dict(type='session.updated', info=dict(memoryMode='off')))
        legacy = dict(ordinary, id='legacy', activities=[dict(kind='tool', toolName='memory_read', activityIndex=0)])
        await self.send_history('legacy', self.session, [legacy])
        await expect(drawer.locator('.activity-dot')).to_have_attribute('data-kind', 'memory')
        tools = ('memory_read', 'memory_save', 'memory_update', 'memory_delete',
                 'crewmate_memory', 'dive_memory', 'navigator_memory', 'voyage_memory')
        saved = dict(ordinary, id='saved', kinds=['memory'], count=len(tools))
        await self.send_history('memory', self.session, [saved])
        await expect(drawer).to_contain_text('8 steps')
        dot = drawer.locator('.activity-dot[data-kind=memory]')
        await expect(dot).to_have_css('background-color', DEPTH)
        await expect(drawer.locator('.activity-dot')).to_have_count(1)
        self.assertFalse(any(request['type'] == 'session.activities' for request in self.requests))
        await self.emit(dict(type='provider.message_arrived', messages=[dict(id='live', role='assistant', content=[
            dict(type='tool_call', toolName=tool, callId=tool, arguments={}) for tool in ('grep', 'read', 'memory_read')])]))
        await expect(drawer.locator('.activity-dot')).to_have_count(3)
        await drawer.get_by_role('button', name='Activity · 11 steps').click()
        request = await self.next_request('session.activities')
        rows = [dict(kind='tool', toolName=tool, activityIndex=i, result=dict(isError=tool == 'memory_delete'))
                for i, tool in enumerate(tools)]
        await self.send_history(request['requestId'], self.session, [dict(saved, activities=rows)], purpose='activities')
        for tool in tools:
            row = drawer.get_by_role('button', name=tool + (' · Failed' if tool == 'memory_delete' else ' · Completed'))
            await expect(row.locator('.tool-title > span').first).to_have_css('color', DEPTH)
            await expect(row.locator('.disclosure-chevron')).to_have_css('color', DEPTH)
        await expect(drawer.locator('.accepted').first).to_have_css('color', FLOW_SUCCESS)
        await expect(drawer.locator('.refused')).to_have_css('color', FLOW_FAILURE)
        await expect(drawer.get_by_text('grep', exact=True)).to_have_css('color', 'rgb(244, 163, 138)')
        await expect(drawer.get_by_text('read', exact=True)).to_have_css('color', 'rgb(233, 196, 106)')
        await expect(dot).to_have_count(1)

    async def test_memory_updates_show_recorded_diffs_live_and_after_reload(self):
        calls = [dict(type='tool_call', toolName=tool, callId=str(index), arguments=dict(id='tests'))
                 for index, tool in enumerate(('memory_read', 'memory_update', 'memory_update', 'crewmate_memory'))]
        results = [dict(type='tool_result', callId=call['callId'], isError=False, output='Saved output') for call in calls]
        for result, before, after in zip(results[1:3], ('Retry once.', 'Retry twice.'), ('Retry twice.', 'Do not retry.')):
            patch = f'--- Test policy\n+++ Test policy\n@@ -1,2 +1,2 @@\n Run unit tests.\n-{before}\n+{after}\n'
            result['metadata'] = dict(memory_diffs=[dict(title='Test policy', diff=patch)])
        results[3]['metadata'] = dict(memory_diffs=[dict(title='Crewmate memory',
            diff='--- Crewmate memory\n+++ Crewmate memory\n@@ -1 +1 @@\n-Keep replies short.\n+Use one sentence.\n')])
        await self.emit(dict(type='provider.message_arrived', messages=[dict(id='calls', role='assistant', content=calls)]))
        await self.emit(dict(type='harness.message_arrived', messages=[dict(id='results', role='tool', content=results)]))
        drawer = self.page.locator('.live-activity')
        titles = drawer.locator('.activity-memory .tool-title')
        rows = [dict(kind='tool', activityIndex=i, toolName=call['toolName'], callId=call['callId'], result=dict(isError=False))
                for i, call in enumerate(calls)]
        group = dict(id='saved', role='activity', content=[], count=4, kinds=['memory'], activities=rows)
        for historical in (False, True):
            if historical:
                self.history_records = [group]
                await self.page.reload()
            await drawer.get_by_role('button', name='Activity · 4 steps').click()
            await expect(titles).to_have_text([call['toolName'] + ' · Completed' for call in calls])
            self.assertFalse(any(r['type'] == 'session.activity_detail' for r in self.requests))
            loaded = set()
            for index in (1, 2, 3, 1):
                row = drawer.locator('.activity-memory').nth(index)
                await titles.nth(index).click()
                if historical and index not in loaded:
                    request = await self.next_request('session.activity_detail')
                    self.assertEqual((request['groupId'], request['activityIndex']), ('saved', index))
                    detail = dict(rows[index], result=results[index])
                    await self.send_history(request['requestId'], self.session, [dict(group, activities=[detail])], purpose='detail')
                    loaded.add(index)
                change = results[index]['metadata']['memory_diffs'][0]
                await expect(row.locator('.ds-code header')).to_have_text('Update · ' + change['title'])
                await expect(row.locator('.ds-code-line')).to_have_text(change['diff'].splitlines()[2:])
                await expect(row.locator('.removed')).to_have_count(1)
                await expect(row.locator('.added')).to_have_count(1)
                await expect(row.locator('.ds-disclosure-body button')).to_have_count(0)
                await titles.nth(index).click()
                await expect(row.locator('pre')).to_have_count(0)
        self.assertEqual(sum(r['type'] == 'session.activity_detail' for r in self.requests), 3)
        self.assertFalse(any(r['type'].startswith('memory.') or r['type'] == 'workspace.file' for r in self.requests))

    async def test_memory_updates_without_recorded_success_keep_original_details(self):
        calls = [dict(type='tool_call', toolName=tool, callId=str(i), arguments=dict(id='tests'))
                 for i, tool in enumerate(('memory_read', 'memory_update', 'memory_update', 'dive_memory'))]
        results = [dict(type='tool_result', callId=str(i), isError=i == 2, output=output)
                   for i, output in enumerate(('Original read', 'Legacy update', 'Update failed', 'Invalid patch'))]
        results[2]['metadata'] = dict(memory_diffs=[dict(title='Rejected', diff='@@ -1 +1 @@\n-old\n+new')])
        results[3]['metadata'] = dict(memory_diffs=[dict(title='Dive memory', diff='not a patch')])
        await self.emit(dict(type='provider.message_arrived', messages=[dict(id='calls', role='assistant', content=calls),
                                                                        dict(id='results', role='tool', content=results)]))
        drawer = self.page.locator('.live-activity')
        await drawer.get_by_role('button', name='Activity · 4 steps').click()
        for index, result in enumerate(results):
            row = drawer.locator('.activity-memory').nth(index)
            await row.locator('.tool-title').click()
            await expect(row).to_contain_text(result['output'])
            await expect(row).to_contain_text('Arguments')
        await expect(drawer.locator('.ds-code-line')).to_have_count(0)

    async def test_memory_header_follows_acknowledgements_and_peer_changes_at_320px(self):
        page = self.page
        await page.set_viewport_size({'width': 320, 'height': 720})
        info = dict(workspace='/projects/main', last_turn_used_context=124200, total_context=128000,
                    model='gpt-5.4', reasoning='high', can_redo=True, send_wait_ms=10000)
        await self.emit(dict(type='session.updated', info=info))
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this draft')
        header = page.locator('.session-heading')
        trigger = header.locator('.memory-mode')
        await expect(trigger).to_have_accessible_name('Memory: Off')
        self.assertIsNone(await trigger.get_attribute('title'))
        await expect(trigger.locator('svg.off')).to_be_visible()
        await expect(trigger.locator('svg')).not_to_have_css('color', DEPTH)
        title = await header.locator('.session-title').bounding_box()
        box = await trigger.bounding_box()
        self.assertAlmostEqual(title['y'] + title['height'] / 2, box['y'] + box['height'] / 2, delta=1)
        self.assertLessEqual(title['x'] + title['width'], box['x'])
        self.assertLessEqual(box['x'] + box['width'], 320)
        for control in ('Queue message', 'Cancel execution', 'Select model', 'Redo last turn', 'Context usage'):
            await expect(page.get_by_role('button', name=control, exact=True)).to_be_in_viewport()
        await expect(page.get_by_role('timer')).to_be_in_viewport()
        await expect(page.get_by_label('Context usage', exact=True)).to_have_text('124 200 / 128 000 [97%]')
        self.assertTrue(await page.locator('.chat-composer').evaluate('node => node.scrollWidth <= node.clientWidth'))
        await trigger.click()
        picker = page.get_by_role('dialog', name='Memory', exact=True)
        await expect(picker.get_by_role('button', name='Read only')).to_be_disabled()
        await expect(picker).to_contain_text('Update the daemon')
        await self.emit(dict(type='session.updated', info=dict(info, memoryMode='off')))
        await picker.get_by_role('button', name='Read only').click()
        request = await self.next_request('memory.set')
        self.assertEqual(request['memoryMode'], 'read_only')
        await expect(picker.get_by_role('button', name='Off')).to_have_attribute('aria-pressed', 'true')
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Cannot save mode'))
        await expect(picker.get_by_role('alert')).to_have_text('Cannot save mode')
        await picker.get_by_role('button', name='Read & Write').click()
        request = await self.next_request('memory.set')
        self.assertEqual(request['memoryMode'], 'read_write')
        await self.emit(dict(type='memory.updated', requestId=request['requestId'], info=dict(info, memoryMode='read_write')))
        await expect(trigger).to_have_accessible_name('Memory: Read & Write')
        await expect(trigger.locator('svg')).to_have_css('color', DEPTH)
        await expect(trigger.locator('svg circle')).to_have_count(0)
        await self.finish_before_composer_interaction(dict(info, memoryMode='read_only'))
        await expect(trigger).to_have_accessible_name('Memory: Read only')
        await expect(trigger.locator('svg')).to_have_css('color', DEPTH)
        await expect(page.locator('.live-activity')).to_have_count(0)
        await expect(trigger.locator('svg circle')).to_have_count(1)
        await trigger.click()
        await expect(picker.get_by_role('button', name='Read only')).to_have_attribute('aria-pressed', 'true')
        await picker.get_by_role('button', name='Close memory').click()
        self.assertEqual(sum(r['type'] == 'memory.set' for r in self.requests), 2)
        await expect(page.get_by_role('button', name='Send', exact=True)).to_be_in_viewport()
        await self.emit(dict(type='session.updated', info=dict(info, memoryMode='off')))
        await expect(trigger).to_have_accessible_name('Memory: Off')
        await expect(draft).to_have_value('Keep this draft')
        await expect(page.get_by_role('alert')).to_have_count(0)

    async def test_manage_shared_memories_while_off(self):
        page = self.page
        await self.finish_before_composer_interaction(dict(workspace='/projects/main', memoryMode='off'))
        await page.get_by_role('button', name='Settings', exact=True).click()
        settings = page.get_by_role('dialog', name='Settings', exact=True)
        await settings.get_by_role('button', name='Memory', exact=True).click()
        request = await self.next_request('memory.list')
        self.assertEqual(request['scope'], 'global')
        await expect(settings.get_by_role('status')).to_have_text('Loading memories…')
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Cannot list memories'))
        await expect(settings.get_by_role('alert')).to_have_text('Cannot list memories')
        await settings.get_by_role('button', name='Retry').click()
        request = await self.next_request('memory.list')
        await self.emit(dict(type='memory.listed', requestId=request['requestId'], scope='global', memories=[]))
        await expect(settings.get_by_text('No memories yet.')).to_be_visible()
        await page.set_viewport_size({'width': 320, 'height': 480})
        await settings.get_by_text('Repository', exact=True).click()
        request = await self.next_request('memory.list')
        self.assertEqual(request['scope'], 'repository')
        item = dict(id='m1', title='Search ranking', description='Rank first', scope='repository',
                    date='2026-06-15T12:00:00Z', sourceSession='source-session')
        await self.emit(dict(type='memory.listed', requestId=request['requestId'], scope='repository', memories=[item]))
        await settings.get_by_text(item['title'], exact=True).click()
        request = await self.next_request('memory.read')
        self.assertEqual(request['id'], 'm1')
        memory = dict(item, content='Review all matches.\n<details>plain text</details>')
        await self.emit(dict(type='memory.detail', requestId=request['requestId'], memory=memory))
        await expect(settings).to_contain_text('Session: source-session')
        await expect(settings).to_contain_text('<details>plain text</details>')
        await settings.get_by_role('button', name='Edit', exact=True).click()
        await settings.get_by_label('Title', exact=True).fill('Discard')
        await settings.get_by_role('button', name='Cancel', exact=True).click()
        await expect(settings.get_by_text(item['title'], exact=True)).to_be_visible()
        self.assertFalse(any(r['type'] == 'memory.update' for r in self.requests))
        await settings.get_by_role('button', name='Edit', exact=True).click()
        for field in ('Title', 'Summary', 'Content'):
            await settings.get_by_label(field, exact=True).fill('New ' + field)
        self.assertTrue(await settings.locator('.settings-body').evaluate('node => node.scrollWidth <= node.clientWidth'))
        save = settings.get_by_role('button', name='Save', exact=True)
        await save.click()
        request = await self.next_request('memory.update')
        self.assertEqual(request, dict(type='memory.update', requestId=request['requestId'], id='m1',
                                      title='New Title', description='New Summary', content='New Content'))
        await expect(save).to_be_disabled()
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Rejected edit'))
        await expect(settings.get_by_role('alert')).to_have_text('Rejected edit')
        await expect(settings.get_by_label('Content', exact=True)).to_have_value('New Content')
        await save.click()
        request = await self.next_request('memory.update')
        await self.emit(dict(type='memory.saved', requestId=request['requestId'], memory=dict(memory, title='Saved title')))
        await expect(settings.get_by_text('Saved title', exact=True)).to_be_visible()
        remove = settings.get_by_role('button', name='Delete memory', exact=True)
        await remove.click()
        confirm = page.get_by_role('dialog', name='Delete memory?', exact=True)
        await confirm.get_by_role('button', name='Cancel').click()
        self.assertFalse(any(r['type'] == 'memory.delete' for r in self.requests))
        await remove.click()
        await confirm.get_by_role('button', name='Delete memory').click()
        request = await self.next_request('memory.delete')
        self.assertEqual(request['id'], 'm1')
        await expect(confirm).to_be_visible()
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Cannot delete memory'))
        await expect(confirm.get_by_role('alert')).to_have_text('Cannot delete memory')
        await confirm.get_by_role('button', name='Delete memory').click()
        request = await self.next_request('memory.delete')
        await self.emit(dict(type='memory.deleted', requestId=request['requestId'], id='m1'))
        request = await self.next_request('memory.list')
        self.assertEqual(request['scope'], 'repository')
        await self.emit(dict(type='memory.listed', requestId=request['requestId'], scope='repository', memories=[]))
        await expect(settings.get_by_text('No memories yet.')).to_be_visible()
        self.assertFalse(any(r['type'] == 'memory.set' for r in self.requests))

    async def test_codex_remaining_is_a_passive_composer_label(self):
        page = self.page
        info = dict(provider='openai', model='gpt-5.4', reasoning='medium')
        quota = page.locator('.codex-remaining')
        model = page.get_by_role('button', name='Select model')
        await expect(quota).to_have_count(0)
        await self.finish_before_composer_interaction(dict(info, codex_remaining_percent=72))
        await expect(quota).to_have_text('72%')
        await page.locator('.mode-toggle').press('Tab')
        await expect(model).to_be_focused()
        await quota.get_by_alt_text('Codex quota remaining:').click()
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_focused()
        await expect(model).to_have_attribute('aria-expanded', 'false')

        await page.set_viewport_size({'width': 320, 'height': 800})
        for value in (0, 100):
            await self.emit({'type': 'model.selected', 'info': dict(info, codex_remaining_percent=value)})
            await expect(quota).to_have_text(f'{value}%')
            await expect(model).to_be_visible()
            self.assertTrue(await page.locator('.chat-composer-toolbar').evaluate('node => node.scrollWidth <= node.clientWidth'))
        for selection in (info, dict(info, codex_remaining_percent=None),
                          dict(provider='local', model='another', codex_remaining_percent=72),
                          dict(info, model='', codex_remaining_percent=72)):
            await self.emit({'type': 'model.selected', 'info': dict(info, codex_remaining_percent=72)})
            await expect(quota).to_have_text('72%')
            await self.emit({'type': 'model.selected', 'info': selection})
            await expect(quota).to_have_count(0)

    async def test_composer_context_and_middle_shortened_workspace(self):
        path = '/projects/' + 'nested/' * 40 + 'workspace'
        await self.emit({'type': 'execution.completed', 'info': {'workspace': path, 'last_turn_used_context': 171658, 'total_context': 280000}})
        usage = self.page.get_by_label('Context usage', exact=True)
        await expect(usage).to_have_text('171 658 / 280 000 [61%]')
        await expect(usage).to_be_disabled()
        await expect(usage.locator('strong')).to_have_text('[61%]')
        button = self.page.locator('.chat-composer + .workspace-controls .chat-workspace').first
        await expect(button).to_have_attribute('title', path)
        await expect(button).to_contain_text('...')
        label = await button.inner_text()
        self.assertTrue(label.startswith('/projects/') and label.endswith('workspace'), label)
        self.assertTrue(await button.evaluate('node => node.scrollWidth <= node.clientWidth'))
        await expect(self.page.locator('.composer-location .chat-context-usage')).to_be_visible()

    async def test_model_command_keyboard_search_and_context(self):
        info = dict(provider='openai', model='alpha', context_limit=65536)
        await self.emit({'type': 'execution.completed', 'info': info})
        await expect(self.page.get_by_role('button', name='Send', exact=True)).to_be_visible()
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.click()
        await draft.fill('/model ')
        await draft.press('Enter')
        request = await self.next_request('model.list')
        await self.emit({'type': 'model.listed', 'requestId': request['requestId'], 'models': [
            dict(provider='openai', model='alpha', max_context=131072, auth_method='device'),
            dict(provider='openai', model='beta', max_context=98304, auth_method='device')]})
        dialog = self.page.get_by_role('dialog', name='Model catalog')
        search = dialog.get_by_role('searchbox')
        await expect(search).to_be_focused()
        await expect(dialog.get_by_role('button', name='alpha', exact=False)).to_contain_text('Current')
        await search.fill('codex be')
        await expect(dialog.get_by_role('listitem')).to_have_count(1)
        await search.press('ArrowDown')
        row = dialog.get_by_role('listitem').get_by_role('button')
        await expect(row).to_be_focused()
        await expect(row).to_contain_text('98,304')
        await row.press('Enter')
        await expect(dialog.get_by_role('spinbutton')).to_have_value('98304')
        await self.page.keyboard.press('Escape')
        await expect(search).to_have_value('codex be')
        await expect(row).to_be_focused()
        await row.press('ArrowUp')
        await search.press('Enter')
        await dialog.get_by_role('spinbutton').press('Enter')
        selection = await self.next_request('model.select')
        self.assertEqual((selection['model'], selection['context_limit']), ('beta', 98304))
        await self.emit({'type': 'model.selected', 'requestId': selection['requestId']})
        await expect(dialog).to_have_count(0)

    async def test_model_selection_asks_for_context_before_applying(self):
        info = dict(provider='openai', model='same', context_limit=65536, total_context=65536, last_turn_used_context=32768)
        await self.emit({'type': 'execution.completed', 'info': info})
        usage = self.page.get_by_label('Context usage', exact=True)
        await expect(usage).to_be_enabled()
        await self.page.get_by_role('button', name='Select model').click()
        await self.page.get_by_role('button', name='Change model').click()
        request = await self.next_request('model.list')
        await self.emit({'type': 'model.listed', 'requestId': request['requestId'], 'models': [
            dict(provider='other', model='same', max_context=65536),
            dict(provider='openai', model='same', max_context=131072)]})
        dialog = self.page.get_by_role('dialog', name='Set context limit')
        field = dialog.get_by_role('spinbutton')
        await self.page.get_by_role('menuitemradio').first.click()
        await expect(field).to_have_attribute('max', '65536')
        await dialog.get_by_role('button', name='Cancel').click()
        self.assertFalse(any(item['type'] == 'model.select' for item in self.requests))
        await self.page.get_by_role('menuitemradio').last.click()
        await expect(field).to_have_value('65536')
        for invalid in ('32767', '131073'):
            await field.fill(invalid)
            await dialog.get_by_role('button', name='Select model').click()
            await expect(dialog.get_by_role('alert')).to_be_visible()
        await field.fill('131072')
        await field.press('Enter')
        selected = await self.next_request('model.select')
        self.assertEqual((selected['provider'], selected['model'], selected['context_limit']), ('openai', 'same', 131072))
        await self.emit({'type': 'model.selected', 'requestId': selected['requestId'],
                         'info': dict(info, context_limit=131072, total_context=131072)})
        await expect(dialog).to_have_count(0)
        await expect(usage).to_have_text('32 768 / 131 072 [25%]')

    async def finish_before_composer_interaction(self, info):
        # Completion refreshes history. Wait for the saved reply before using controls disabled during restoration.
        self.history_records = [{'id': 'reply', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Saved reply'}]}]
        await self.emit({'type': 'execution.completed', 'info': info})
        await expect(self.page.get_by_text('Saved reply', exact=True)).to_be_visible()

    async def test_context_percentage_edits_the_active_pair_without_opening_the_catalog(self):
        info = dict(provider='openai', model='same', context_limit=65536, total_context=65536, last_turn_used_context=32768)
        await self.finish_before_composer_interaction(info)
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this draft')
        usage = self.page.get_by_role('button', name='Context usage')
        dialog = self.page.get_by_role('dialog', name='Set context limit')
        await usage.locator('strong').click()
        request = await self.next_request('model.list')
        await expect(dialog.get_by_role('searchbox')).to_have_count(0)
        await self.emit({'type': 'model.listed', 'requestId': request['requestId'], 'models': [
            dict(provider='other', model='same', max_context=65536),
            dict(provider='openai', model='same', max_context=131072)]})
        field = dialog.get_by_role('spinbutton')
        await expect(field).to_be_focused()
        await expect(field).to_have_value('65536')
        await expect(field).to_have_attribute('max', '131072')
        await field.fill('75321')
        await dialog.get_by_role('button', name='Save').click()
        selected = await self.next_request('model.select')
        self.assertEqual((selected['provider'], selected['model'], selected['context_limit']), ('openai', 'same', 75321))
        await expect(field).to_be_disabled()
        await self.emit({'type': 'model.selected', 'requestId': selected['requestId'],
                         'info': dict(info, context_limit=75321, total_context=75321)})
        await expect(dialog).to_have_count(0)
        await expect(usage).to_have_text('32 768 / 75 321 [44%]')
        await expect(draft).to_have_value('Keep this draft')
        self.assertFalse(any(item['type'] in ('message.send', 'provider.list', 'reasoning.set') for item in self.requests))

    async def test_context_shortcut_can_retry_and_cancel_without_changing_models(self):
        info = dict(provider='local', model='alpha', total_context=65536)
        await self.finish_before_composer_interaction(info)
        usage = self.page.get_by_role('button', name='Context usage')
        await expect(usage).to_be_enabled()
        await usage.press('Enter')
        dialog = self.page.get_by_role('dialog', name='Set context limit')
        request = await self.next_request('model.list')
        await self.emit({'type': 'model.listed', 'requestId': request['requestId'],
                         'models': [dict(provider='other', model='alpha')], 'errors': [dict(provider='local', error='Unavailable')]})
        await expect(dialog.get_by_role('alert')).to_have_text('Unavailable')
        await expect(dialog.get_by_role('spinbutton')).to_have_count(0)
        await dialog.get_by_role('button', name='Retry').click()
        retry = await self.next_request('model.list')
        self.assertTrue(retry['refresh'])
        await self.page.keyboard.press('Escape')
        cancel = await self.next_request('model.cancel')
        await self.emit({'type': 'model.cancelled', 'requestId': cancel['requestId']})
        await expect(dialog).to_have_count(0)
        self.assertFalse(any(item['type'] == 'model.select' for item in self.requests))

    async def finish_workspace_turn(self, root='/projects/main'):
        # Completion refreshes the session list, then history. Wait for both before
        # replacing the sidebar fixtures or interacting with re-enabled controls.
        self.history_records = [{'id': 'reply', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Saved reply'}]}]
        await self.emit({'type': 'execution.completed', 'info': {'workspace': root}})
        await expect(self.page).to_have_title('Bash prompt test · SOS')
        await expect(self.page.get_by_text('Saved reply', exact=True)).to_be_visible()

    async def test_composer_workspace_opens_picker_and_selects_a_worktree(self):
        page = self.page
        root, target = '/projects/main', '/projects/worktree'
        self.worktrees = [{'path': root, 'current': True, 'primary': True}, {'path': target, 'branch': 'sos/test'}]
        await self.finish_workspace_turn(root)
        workspace = page.get_by_role('button', name=f'Choose workspace: {root}', exact=True)
        dialog = page.get_by_role('dialog', name='Worktrees', exact=True)
        select = dialog.get_by_role('button', name='sos/test', exact=False)
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this draft')
        await expect(workspace).to_be_enabled()
        await workspace.press('Enter')
        folders = page.get_by_role('dialog', name='Choose workspace')
        await expect(folders.get_by_role('button', name='README.md')).to_be_disabled()
        await folders.get_by_role('button', name='docs').click()
        await expect(folders.get_by_label('Folder path')).to_have_value(root + '/docs')
        await folders.get_by_role('button', name='Cancel').click()
        git = page.get_by_role('button', name='Open worktrees: main · main')
        await git.click()
        await expect(select).to_be_disabled()
        await dialog.get_by_role('button', name='Close', exact=True).click()
        await expect(git).to_be_focused()
        mode = page.get_by_role('switch', name='Slop mode', exact=True)
        await mode.click()
        await expect(mode).to_be_checked()
        await git.click()
        await select.click()
        await expect(dialog).to_have_count(0)
        await expect(page.get_by_role('button', name=f'Choose workspace: {target}', exact=True)).to_be_enabled()
        await expect(draft).to_have_value('Keep this draft')
        self.assertEqual([item['path'] for item in self.requests if item['type'] == 'worktree.switch'], [target])

    async def test_folder_selection_and_retry_setting_current_folder_as_default(self):
        page = self.page
        root, target = '/projects/main', '/projects/main/docs'
        await self.finish_workspace_turn(root)
        await page.set_viewport_size({'width': 320, 'height': 640})
        await page.get_by_role('button', name=f'Choose workspace: {root}', exact=True).click()
        dialog = page.get_by_role('dialog', name='Choose workspace')
        path = dialog.get_by_label('Folder path')
        select = dialog.get_by_role('button', name='Select', exact=True)
        default = dialog.get_by_role('button', name='Select and set as default')
        await expect(path).to_have_value(root)
        await expect(dialog.get_by_role('button', name='New folder')).to_be_disabled()
        await path.fill(target)
        await expect(select).to_be_disabled()
        await expect(default).to_be_disabled()
        await path.press('Enter')
        await expect(default).to_be_enabled()
        self.assertTrue(await dialog.evaluate('d => d.scrollWidth <= d.clientWidth'))
        await select.click()
        request = await self.next_request('workspace.switch')
        self.assertEqual(request['path'], target)
        self.assertNotIn('set_as_default', request)
        await self.emit({'type': 'worktree.switched', 'requestId': request['requestId'], 'info': {'workspace': target}})
        await expect(dialog).to_have_count(0)

        await page.get_by_role('button', name=f'Choose workspace: {target}', exact=True).click()
        await default.click()
        request = await self.next_request('workspace.switch')
        self.assertEqual(request['path'], target)
        self.assertIs(request['set_as_default'], True)
        await expect(select).to_be_disabled()
        await expect(default).to_be_disabled()
        await self.emit({'type': 'request.failed', 'requestId': request['requestId'], 'error': 'Cannot save default folder'})
        await expect(dialog.get_by_role('alert')).to_contain_text('Cannot save default folder')
        await expect(path).to_have_value(target)
        await expect(select).to_be_enabled()
        await default.click()
        retry = await self.next_request('workspace.switch')
        self.assertEqual(retry['path'], target)
        self.assertIs(retry['set_as_default'], True)
        await self.emit({'type': 'worktree.switched', 'requestId': retry['requestId'], 'info': {'workspace': target}})
        await expect(dialog).to_have_count(0)
        await expect(page.get_by_text('Cannot save default folder')).to_have_count(0)

    async def test_first_message_after_reset_uses_daemon_workspace(self):
        page = self.page
        await self.finish_workspace_turn('/projects/previous')
        await page.get_by_role('button', name='New session', exact=True).click()
        reset = await self.next_request('session.new')
        target = '/projects/default'
        await self.emit({'type': 'session.reset', 'requestId': reset['requestId'], 'workspace': target, 'info': {'workspace': target}})
        await expect(page.get_by_role('button', name=f'Choose workspace: {target}', exact=True)).to_be_enabled()
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('First message')
        await draft.press('Enter')
        first = await self.next_request('message.send')
        self.assertEqual(first['workspace'], target)

    async def test_tool_titles_use_live_permissions_and_lazy_history_metadata(self):
        call = {'type': 'tool_call', 'toolName': 'bash', 'callId': 'shell', 'arguments': {'mainCommand': 'python'}}
        await self.emit({'type': 'provider.message_arrived', 'messages': [{'id': 'shell-call', 'role': 'assistant', 'content': [call]}]})
        await self.emit({'type': 'permission.resolved', 'permissionId': 'ai', 'callId': 'shell', 'decision': 'ai_accepted', 'confidence': 1})
        page = self.page
        await page.get_by_role('button', name=re.compile(r'^Activity · 1 step • \d+s$')).click()
        await expect(page.get_by_role('button', name='bash • AI 100% • Pending • python', exact=True)).to_be_visible()

        group = {'id': 'archived-shell', 'role': 'activity', 'content': [], 'count': 2, 'kinds': ['tools', 'refused']}
        assistant = [{'id': id, 'role': 'assistant', 'content': [{'type': 'text', 'text': id}]} for id in ('updated-turn', 'carried-turn')]
        info = {'objective_plans': [{'id': 'plan', 'content': [{'type': 'text', 'text': 'Original objective'}]}],
                'objective_plan_turns': [{'message_id': record['id'], 'objective_id': 'plan', 'updated': index == 0}
                                         for index, record in enumerate(assistant)]}
        await self.send_history('parity-history', self.session, [group, *assistant], info=info)
        updated = page.get_by_role('button', name='Objective plan · updated', exact=True)
        carried = page.get_by_role('button', name='Objective plan', exact=True)
        await expect(updated).to_be_visible()
        self.assertEqual(await updated.evaluate('node => getComputedStyle(node).color'),
                         await carried.evaluate('node => getComputedStyle(node).color'))
        self.assertFalse(any(item['type'] == 'session.activities' for item in self.requests))

        await page.get_by_role('button', name='Activity · 2 steps', exact=True).click()
        request = await self.next_request('session.activities')
        saved = {'kind': 'tool', 'toolName': 'bash', 'arguments': {'mainCommand': 'python'},
                 'result': {'isError': False, 'metadata': {'exit': 0, 'permissions': [{'decision': 'always'}]}}}
        refused = {'kind': 'tool', 'toolName': 'write', 'arguments': {'filePath': 'draft.txt'},
                   'result': {'isError': True, 'metadata': {'refused_message_id': 'refused', 'manually_approved': True,
                                                            'permissions': [{'decision': 'ai_refused', 'confidence': 0.125}]}}}
        await self.send_history(request['requestId'], self.session, [dict(group, activities=[saved, refused])], purpose='activities')
        await expect(page.get_by_role('button', name='bash • Human • Completed • python · Exit code 0', exact=True)).to_be_visible()
        await expect(page.get_by_role('button', name='write • Confidence 12.5% -> Manually approved', exact=True)).to_be_visible()
        await expect(page.get_by_role('button', name='write • AI 12.5% • Failed · draft.txt', exact=True)).to_be_visible()
        self.assertFalse(any(item['type'] == 'session.activity_detail' for item in self.requests))

    async def test_hashline_files_share_one_live_permission_and_one_lazy_detail_after_reload(self):
        files = [{'type': 'update', 'filePath': 'a.txt'},
                 {'type': 'move', 'filePath': 'old.txt', 'movePath': 'new.txt'},
                 {'type': 'add', 'filePath': 'empty.txt'}]
        args = {'files': files, 'filePaths': ['a.txt', 'new.txt', 'empty.txt']}
        call = {'type': 'tool_call', 'toolName': 'edit', 'callId': 'batch', 'arguments': args}
        await self.emit({'type': 'provider.message_arrived', 'messages': [dict(id='live', role='assistant', content=[call])]})
        drawer = self.page.locator('.live-activity').first
        await drawer.get_by_role('button', name='Activity · 1 step').click()
        titles = drawer.locator('.tool-title')
        await expect(titles).to_have_text([f'edit · Pending · {path}' for path in args['filePaths']])
        patch = '--- a.txt\n+++ a.txt\n@@ -1 +1 @@\n-previous\n+recorded'
        metadata = {'files': [dict(files[0], patch=patch), *files[1:]], 'diff': patch}
        await self.emit(dict(type='permission.requested', tool='edit', permission='edit', permissionId='ask',
                             callId='batch', always=['*'], details=dict(metadata, arguments=dict(args, edits='PRIVATE INPUT'))))
        card = self.page.get_by_role('region', name='Permission requested')
        await expect(card.locator('pre')).to_have_count(1)
        await expect(card.locator('.added')).to_have_text('+recorded')
        await expect(card).to_contain_text('Move · old.txt → new.txt')
        await expect(card).to_contain_text('Add · empty.txt')
        await expect(card).not_to_contain_text('PRIVATE INPUT')
        await expect(card.get_by_role('button', name='Technical details')).to_have_count(0)
        await card.get_by_role('button', name='Allow once').click()
        self.assertEqual((await self.next_request('permission.reply'))['permissionId'], 'ask')
        metadata['permissions'] = [{'decision': 'yes'}]
        result = dict(type='tool_result', callId='batch', isError=False, metadata=metadata, output='MODEL ONLY')
        await self.emit(dict(type='harness.message_arrived', messages=[dict(id='result', role='tool', content=[result])]))
        completed = [f'edit • Human • Completed · {path}' for path in args['filePaths']]
        await expect(titles).to_have_text(completed)
        await titles.first.click()
        await expect(drawer.locator('.removed')).to_have_text('-previous')
        await expect(drawer).not_to_contain_text('MODEL ONLY')

        row = dict(kind='tool', activityIndex=0, toolName='edit', callId='batch', arguments=args,
                   result=dict(isError=False, metadata=dict(files=files, permissions=metadata['permissions'])))
        group = dict(id='saved', role='activity', content=[], count=1, kinds=['tools'], activities=[row])
        self.history_records = [group]
        await self.page.reload()
        await drawer.get_by_role('button', name='Activity · 1 step').click()
        await expect(titles).to_have_text(completed)
        self.assertFalse(any(item['type'] == 'session.activity_detail' for item in self.requests))
        await titles.nth(1).click()
        request = await self.next_request('session.activity_detail')
        self.assertEqual((request['groupId'], request['activityIndex']), ('saved', 0))
        await self.send_history(request['requestId'], self.session, [dict(group, activities=[dict(row, result=result)])], purpose='detail')
        await expect(drawer).to_contain_text('Move · old.txt → new.txt')
        await expect(drawer.locator('pre')).to_have_count(0)
        await titles.first.click()
        await expect(drawer.locator('.added')).to_have_text('+recorded')
        self.assertEqual(sum(r['type'] == 'session.activity_detail' for r in self.requests), 1)
        self.assertEqual(sum(r['type'] == 'permission.reply' for r in self.requests), 1)

    async def test_hashline_refusal_approves_the_batch_not_each_file_and_keeps_legacy_diffs(self):
        args = dict(filePaths=['a.txt', 'b.txt'], edits='PRIVATE INPUT')
        calls = [dict(type='tool_call', callId='failed', toolName='edit', arguments=args),
                 dict(type='tool_call', callId='legacy', toolName='edit', arguments=dict(filePath='old', oldString='a', newString='b')),
                 dict(type='tool_call', callId='patch', toolName='apply_patch', arguments=dict(patchText='historic patch'))]
        denied = dict(refused_message_id='denied', permissions=[dict(decision='ai_refused', confidence=0.1)],
                      proposedFiles=[dict(type='update', filePath='a.txt', patch='-old\n+proposed'),
                                     dict(type='delete', filePath='b.txt')])
        results = [dict(type='tool_result', callId='failed', isError=True, metadata=denied),
                   dict(type='tool_result', callId='legacy', metadata=dict(diff='-a\n+b')),
                   dict(type='tool_result', callId='patch', metadata=dict(files=[dict(type='delete', filePath='gone', patch='-gone')]))]
        self.history_records = [dict(id='call', role='assistant', content=calls), dict(id='results', role='tool', content=results)]
        await self.emit(dict(type='provider.message_arrived', messages=self.history_records))
        drawer = self.page.locator('.live-activity').first
        await drawer.get_by_role('button', name='Activity · 3 steps').click()
        await drawer.get_by_role('button', name='edit • Confidence 10%', exact=True).click()
        refused = drawer.locator('.activity-error')
        await expect(refused).to_contain_text('a.txt')
        await expect(refused).to_contain_text('b.txt')
        await expect(refused.locator('.added')).to_have_text('+proposed')
        await expect(refused).not_to_contain_text('PRIVATE INPUT')
        await expect(refused.get_by_role('button', name='Approve')).to_have_count(0)
        await self.emit(dict(type='execution.completed'))
        await expect(refused.locator('.ds-disclosure-toggle').first).to_have_css('color', FLOW_FAILURE)
        await expect(refused.get_by_role('button', name='Approve')).to_have_css('background-color', FLOW_SUCCESS)
        await refused.get_by_role('button', name='Approve').click()
        request = await self.next_request('permission.manual')
        self.assertEqual(request['refusedMessageId'], 'denied')
        self.assertNotIn('arguments', request)
        await self.emit(dict(type='permission.manual_updated', requestId=request['requestId']))
        await expect(drawer).to_contain_text('Manually approved')
        await expect(drawer.locator('.activity-approved > .ds-disclosure-toggle')).to_have_css('color', FLOW_SUCCESS)
        await expect(drawer.get_by_role('button', name='Revoke approval')).to_have_css('color', FLOW_FAILURE)
        await drawer.get_by_role('button', name='edit • AI 10% • Failed · b.txt').click()
        await expect(drawer).to_contain_text('Action not executed: refused by AI verification.')
        await drawer.get_by_role('button', name='edit · Completed · old').click()
        await drawer.get_by_role('button', name='apply_patch · Completed · gone').click()
        await expect(drawer.locator('.activity-tool .removed')).to_have_text(['-a', '-gone'])

    async def test_range_read_uses_saved_sections_with_original_line_numbers_only_on_demand(self):
        normal = dict(kind='tool', toolName='read', arguments=dict(filePath='ordinary.txt'), result=dict(isError=False))
        ranged = dict(normal, arguments=dict(filePath='part.txt', ranges=[]), activityIndex=1)
        group = dict(id='history', role='activity', content=[], count=2, kinds=['read'], activities=[normal, ranged])
        await self.send_history('ranges', self.session, [group])
        drawer = self.page.locator('.live-activity').first
        await drawer.get_by_role('button', name='Activity · 2 steps').click()
        await expect(drawer.locator('.activity-read')).to_have_text('read · ordinary.txt')
        self.assertFalse(any(r['type'] == 'session.activity_detail' for r in self.requests))
        await drawer.get_by_role('button', name='read · part.txt').click()
        request = await self.next_request('session.activity_detail')
        self.assertEqual(request['activityIndex'], 1)
        display = dict(type='file', path='part.txt', totalLines=90, text='Not a contiguous page', sections=[
            dict(lineStart=2, lineEnd=3, text='two\nthree'), dict(lineStart=81, lineEnd=81, text='end')])
        detail = dict(ranged, result=dict(output='MODEL ONLY', metadata=dict(display=display)))
        await self.send_history(request['requestId'], self.session, [dict(group, activities=[detail])], purpose='detail')
        await expect(drawer.locator('.ds-code-line')).to_have_text(['two', 'three', 'end'])
        for label in ('Lines 2–3 · 90 total', 'Lines 81–81 · 90 total'):
            await expect(drawer).to_contain_text(label)
        await expect(drawer).not_to_contain_text('MODEL ONLY')

    async def test_objective_launches_displayed_version_with_defaults_and_reopens_existing_branch(self):
        page = self.page
        self.history_records = [dict(id=name, role='assistant', content=[dict(type='text', text=name)])
                                for name in ('accepted', 'earlier', 'latest')]
        info = dict(objective_plans=[dict(id=row['id'], content=row['content']) for row in self.history_records],
                    objective_plan_turns=[dict(message_id=row['id'], objective_id=row['id']) for row in self.history_records],
                    implementation_branches=[dict(id='saved-branch', objective_id='accepted')])
        await self.emit(dict(type='execution.completed', info=info))
        accepted = page.locator('[data-message-id="accepted"] .live-objective')
        await expect(accepted.get_by_role('button', name='Objective plan')).to_have_attribute('aria-expanded', 'false')
        await expect(page.locator('.live-plan')).to_have_count(0)
        await accepted.get_by_role('button', name='Implementation', exact=True).click()
        view = await self.next_request('implementation.view')
        self.assertEqual(view['branchId'], 'saved-branch')
        await self.send_history(view['requestId'], self.session, self.history_records, info=info)

        earlier = page.locator('[data-message-id="earlier"] .live-objective')
        await earlier.get_by_role('button', name='Objective plan').click()
        await expect(earlier.locator('.plan-actions button')).to_have_count(2)
        await earlier.get_by_role('button', name='Implementation settings').click()
        settings = page.get_by_role('dialog', name='Implementation settings')
        for selected in ('Auto plan', 'Everything'):
            await expect(settings.get_by_role('radio', name=selected)).to_be_checked()
        await settings.get_by_text('Review plan first', exact=True).click()
        await settings.get_by_text('Step by step', exact=True).click()
        await expect(settings.locator('section p').first).to_contain_text('Review and adjust')
        await expect(settings.locator('section p').last).to_contain_text('Wait for your validation')
        await page.keyboard.press('Escape')
        self.assertFalse(any(item['type'] in ('implementation.open', 'implementation.auto_plan', 'message.send') for item in self.requests))
        await earlier.get_by_role('button', name='Implement', exact=True).click()
        launch = await self.next_request('implementation.open')
        self.assertEqual(launch['objectiveId'], 'earlier')
        branch = dict(self.session, id='b' * 32)
        await self.send_history(launch['requestId'], branch, [], info=dict(implementation_view=True, discussion_id=self.session['id']))
        auto = await self.next_request('implementation.auto_plan')
        self.assertEqual((auto['sessionId'], auto['pace']), (branch['id'], 'everything'))
        self.assertFalse(any(item['type'] == 'implementation.start' for item in self.requests))

    async def test_shared_desktop_image_live_and_collapsed_history(self):
        page = self.page
        data = await page.evaluate("document.createElement('canvas').toDataURL().split(',')[1]")
        image = dict(id='shared', mime='image/png', data=data, width=300, height=150)
        await self.emit(dict(type='provider.message_arrived', messages=[
            dict(id='call', role='assistant', content=[dict(type='tool_call', toolName='desktop', callId='share')]),
            dict(id='result', role='tool', images=[dict(id='shared')], content=[
                dict(type='tool_result', callId='share', metadata={'desktop_image': 'shared'}),
                dict(type='tool_result', callId='bad', isError=True, metadata={'desktop_image': 'failed'})]),
            dict(id='ordinary', role='tool', images=[dict(id='private')], content=[
                dict(type='tool_result', callId='inspect', metadata={'mcp_server': 'desktop', 'mcp_tool': 'screenshot'})]),
        ]))
        preview = page.get_by_role('button', name='Open shared desktop screenshot')
        for stage in ('live', 'history'):
            if stage == 'history':
                self.history_records = [dict(id='saved', role='activity', content=[], count=2, desktopImages=['shared', '', False, 'shared'])]
                await self.emit(dict(type='execution.completed'))
            request = await self.next_request('desktop.image')
            self.assertEqual((request['sessionId'], request['id']), (self.session['id'], 'shared'))
            await expect(page.locator('.message-images')).to_have_count(0)
            if stage == 'history':
                await self.emit(dict(request, sessionId='different-session', image=image))
                await expect(page.get_by_text('Shared screenshot unavailable.')).to_be_visible()
                await expect(page.get_by_role('link', name='Open PNG')).to_have_count(0)
                await page.get_by_role('button', name='Retry', exact=True).click()
                request = await self.next_request('desktop.image')
                await page.evaluate('''() => {
                    const decode = HTMLImageElement.prototype.decode;
                    HTMLImageElement.prototype.decode = async () => {
                        HTMLImageElement.prototype.decode = decode;
                        throw new Error('Preview unavailable');
                    };
                }''')
                await self.emit(dict(request, image=image))
                async with page.expect_download() as downloaded:
                    await page.get_by_role('link', name='Open PNG').click()
                png = await downloaded.value
                self.assertEqual((await png.path()).read_bytes(), base64.b64decode(data))
                await page.get_by_role('button', name='Retry', exact=True).click()
                request = await self.next_request('desktop.image')
            await self.emit(dict(request, image=image))
            await expect(preview.locator('img')).to_have_js_property('naturalWidth', 300)
            await preview.click()
            viewer = page.get_by_role('dialog', name='Image viewer')
            await expect(viewer.locator('img')).to_have_attribute('src', f'data:image/png;base64,{data}')
            await page.keyboard.press('Escape')
            await expect(viewer).to_have_count(0)
        self.assertFalse(any(item['type'] in ('desktop.view', 'session.activities', 'session.activity_detail', 'workspace.image')
                             for item in self.requests))

    async def desktop_request(self, action, **fields):
        request = await self.next_request('desktop.view')
        self.assertEqual(request, dict(type='desktop.view', requestId=request['requestId'],
                                       sessionId=self.session['id'], action=action, **fields))
        return {name: value for name, value in request.items() if name not in ('action', 'afterFrame')}

    async def test_desktop_is_a_single_read_only_tail_row_and_side_panel(self):
        page = self.page
        data = await page.evaluate("document.createElement('canvas').toDataURL().split(',')[1]")
        await page.get_by_role('button', name='Add to conversation').click()
        await expect(page.get_by_text('View desktop', exact=True)).to_have_count(0)
        await page.keyboard.press('Escape')
        self.assertFalse(any(r['type'] == 'desktop.view' for r in self.requests))
        await self.emit(dict(type='provider.message_arrived', info=dict(desktop_view=True), messages=[
            dict(id='u', role='user', content=[dict(type='text', text='Check the app')])]))
        await self.emit(dict(await self.desktop_request('status'), active=True, desktopId='screen'))
        history = page.get_by_role('region', name='Conversation history')
        row = history.get_by_role('button', name='Desktop is open')
        await expect(row).to_have_attribute('aria-expanded', 'false')
        await expect(row).to_have_css('color', 'rgb(233, 196, 106)')
        await expect(row.locator('svg').first).to_have_css('color', 'rgb(233, 196, 106)')
        await row.press('Enter')
        frame = await self.desktop_request('frame', desktopId='screen')
        await self.emit(dict(frame, active=True, data=data, width=300, height=150))
        viewer = page.get_by_role('region', name='Agent desktop')
        await expect(row).to_have_attribute('aria-expanded', 'true')
        await expect(viewer.get_by_role('img')).to_have_js_property('naturalWidth', 300)
        await expect(viewer.get_by_role('img')).to_have_css('object-fit', 'contain')
        await expect(viewer.get_by_text('Live', exact=True)).to_be_visible()
        await expect(viewer.locator('.details')).to_contain_text('View only300 × 150')
        await expect(viewer.get_by_role('textbox')).to_have_count(0)
        await expect(page.get_by_role('dialog')).to_have_count(0)
        before = await viewer.bounding_box()
        await page.get_by_role('button', name='Resize desktop viewer').press('ArrowLeft')
        self.assertGreater((await viewer.bounding_box())['width'], before['width'])
        pending_frame = await self.desktop_request('frame', desktopId='screen', afterFrame=frame['requestId'])
        await self.emit(dict(type='message.queue_changed', sessionId=self.session['id'], queued=dict(requestId='q', text='Pending')))
        await page.locator('#live-draft').fill('Keep typing')
        for i in range(3):
            await self.emit(dict(type='provider.message_arrived', messages=[
                dict(id=f'update{i}', role='assistant', content=[dict(type='text', text=f'Progress {i}')])]))
        await expect(history.get_by_text('Progress 2')).to_be_visible()
        await expect(history.locator('.reading-body > :last-child').get_by_role('button', name='Desktop is open')).to_be_visible()
        await expect(row).to_have_count(1)
        await viewer.get_by_role('button', name='Full screen').click()
        await expect(page.get_by_role('dialog', name='Agent desktop')).to_be_visible()
        await page.keyboard.press('Escape')
        await expect(page.get_by_role('button', name='Resize desktop viewer')).to_be_visible()
        await expect(viewer.get_by_role('img')).to_be_visible()
        await viewer.get_by_role('button', name='Close desktop viewer').click()
        await expect(row).to_have_attribute('aria-expanded', 'false')
        await self.emit(dict(pending_frame, active=True, data=data, width=300, height=150))
        await self.emit(dict(await self.desktop_request('status'), active=False))
        await expect(viewer).to_have_count(0)
        await expect(row).to_have_count(0)
        await expect(page.get_by_label('Pending message', exact=True)).to_be_visible()
        await expect(page.locator('#live-draft')).to_have_value('Keep typing')
        await expect(page.get_by_role('button', name='Cancel execution')).to_be_visible()
        self.assertFalse(any(r['type'] == 'execution.cancel' for r in self.requests))

    async def open_desktop_with_clock(self):
        page = self.page
        await page.clock.install()
        await page.clock.pause_at(await page.evaluate('new Date(Date.now() + 1000).toISOString()'))
        data = await page.evaluate('''() => {
            const canvas = document.createElement('canvas');
            canvas.width = 800; canvas.height = 600;
            return canvas.toDataURL().split(',')[1];
        }''')
        await self.emit(dict(type='session.created', session=self.session, info=dict(desktop_view=True)))
        await self.emit(dict(await self.desktop_request('status'), active=True, desktopId='screen'))
        await page.get_by_role('button', name='Desktop is open').click()
        return dict(active=True, width=800, height=600, data=data)

    async def test_desktop_cues_fit_the_pixels_and_keep_clicks_at_their_original_location(self):
        page = self.page
        image = await self.open_desktop_with_clock()
        viewer = page.get_by_role('region', name='Agent desktop')
        screen, halo, pulses = viewer.locator('.screen'), viewer.locator('.halo'), viewer.locator('.pulse')

        async def at_pixel(marker, x, y):
            # Sample both rectangles in the same paint during the dialog's entrance transition.
            box, dot = await marker.evaluate("node => [node.closest('.screen'), node].map(n => n.getBoundingClientRect().toJSON())")
            scale = min(box['width'] / 800, box['height'] / 600)
            self.assertAlmostEqual(dot['x'] + dot['width'] / 2, box['x'] + box['width'] / 2 + (x + .5 - 400) * scale, delta=.1)
            self.assertAlmostEqual(dot['y'] + dot['height'] / 2, box['y'] + box['height'] / 2 + (y + .5 - 300) * scale, delta=.1)

        frame = await self.desktop_request('frame', desktopId='screen')
        await self.emit(dict(frame, **image, pointer=dict(x=799, y=599)))
        await expect(halo).to_have_css('stroke', 'rgb(233, 196, 106)')
        await expect(halo).to_have_css('pointer-events', 'none')
        await expect(halo).to_have_css('fill', 'none')
        await expect(screen.locator('svg')).to_have_attribute('aria-hidden', 'true')
        await at_pixel(halo, 799, 599)
        await page.get_by_role('button', name='Resize desktop viewer').press('ArrowLeft')
        await at_pixel(halo, 799, 599)
        await page.clock.run_for(250)
        click = dict(x=100, y=150)
        frame = await self.desktop_request('frame', desktopId='screen', afterFrame=frame['requestId'])
        await self.emit(dict(frame, **image, pointer=click, clicks=[click, click]))
        await expect(pulses).to_have_count(1)
        await expect(pulses.locator('circle').first).to_have_attribute('r', '8')
        await at_pixel(halo, 100, 150)
        await page.clock.run_for(160)
        await expect(pulses).to_have_count(2)
        await viewer.get_by_role('button', name='Full screen').click()
        await expect(page.get_by_role('dialog', name='Agent desktop')).to_be_visible()
        await at_pixel(halo, 100, 150)
        await page.clock.run_for(100)
        frame = await self.desktop_request('frame', desktopId='screen', afterFrame=frame['requestId'])
        await self.emit(dict(frame, **image, pointer=dict(x=0, y=0)))
        await expect(halo).to_have_attribute('cx', '0.0625%')
        await at_pixel(halo, 0, 0)
        for pulse in (pulses.first, pulses.last):
            await at_pixel(pulse, 100, 150)
        self.assertLess(float(await pulses.first.get_attribute('opacity')), float(await pulses.last.get_attribute('opacity')))
        radius = float(await pulses.first.locator('circle').first.get_attribute('r'))
        self.assertTrue(8 < radius < 24)
        await page.clock.run_for(160)
        await expect(pulses).to_have_count(1)
        await page.keyboard.press('Escape')
        await page.clock.run_for(140)
        await expect(pulses).to_have_count(0)
        await at_pixel(halo, 0, 0)

    async def test_desktop_click_burst_starts_within_one_frame_interval(self):
        image = await self.open_desktop_with_clock()
        frame = await self.desktop_request('frame', desktopId='screen')
        await self.emit(dict(frame, **image))
        screen = self.page.locator('#agent-desktop .screen')
        await expect(screen.locator('img')).to_have_attribute('decoding', 'sync')
        await self.page.clock.run_for(250)
        frame = await self.desktop_request('frame', desktopId='screen', afterFrame=frame['requestId'])
        other = dict(x=0, y=0)
        clicks = [other, *([dict(x=100, y=150)] * 64), None, other]
        await self.emit(dict(frame, **image, clicks=clicks))
        pulses = screen.locator('.pulse')
        await expect(pulses).to_have_count(2)
        await self.page.clock.run_for(270)
        await expect(pulses).to_have_count(66)
        await self.page.clock.run_for(400)
        await expect(pulses).to_have_count(0)

    async def test_desktop_reduced_motion_separates_static_rings_and_reopen_starts_clean(self):
        page = self.page
        await page.emulate_media(reduced_motion='reduce')
        image = await self.open_desktop_with_clock()
        invalid = [None, {}, dict(x=-1, y=0), dict(x=0, y=600), dict(x='4', y=1), dict(x=1, y=.5)]
        click = dict(x=100, y=150)
        frame = await self.desktop_request('frame', desktopId='screen')
        await self.emit(dict(frame, **image, pointer=click, clicks='bad'))
        screen = page.locator('#agent-desktop .screen')
        await expect(screen.locator('.halo')).to_have_count(1)
        await page.clock.run_for(250)
        frame = await self.desktop_request('frame', desktopId='screen', afterFrame=frame['requestId'])
        await self.emit(dict(frame, **image, pointer=dict(x=800, y=0), clicks=[click, *invalid, click]))
        await expect(screen.locator('.halo')).to_have_count(0)
        pulses = screen.locator('.pulse')
        for elapsed, count in ((0, 1), (100, 1), (80, 0), (65, 1)):
            await page.clock.run_for(elapsed)
            await expect(pulses).to_have_count(count)
            if count:
                await expect(pulses.locator('circle').first).to_have_attribute('r', '18')
                await expect(pulses).to_have_attribute('opacity', '1')
        await page.get_by_role('button', name='Close desktop viewer').click()
        await self.emit(dict(await self.desktop_request('status'), active=True, desktopId='screen'))
        await page.get_by_role('button', name='Desktop is open').click()
        await self.emit(dict(await self.desktop_request('frame', desktopId='screen'), **image))
        await expect(screen.locator('img')).to_be_visible()
        await expect(screen.locator('circle')).to_have_count(0)

    async def test_desktop_stalled_capture_is_not_displayed_or_overlapped_on_reopen(self):
        page = self.page
        await page.clock.install()
        data = await page.evaluate("document.createElement('canvas').toDataURL().split(',')[1]")
        await self.emit(dict(type='session.created', session=self.session, info=dict(desktop_view=True)))
        await self.emit(dict(await self.desktop_request('status'), active=True, desktopId='screen'))
        row = page.get_by_role('button', name='Desktop is open')
        await row.click()
        frame = await self.desktop_request('frame', desktopId='screen')
        await self.emit(dict(frame, active=True, data=data, width=300, height=150, pointer=dict(x=42, y=57)))
        image = page.get_by_role('img', name='Live agent desktop')
        await expect(image).to_be_visible()
        stalled = await self.desktop_request('frame', desktopId='screen', afterFrame=frame['requestId'])
        await page.clock.fast_forward(5100)
        await expect(image).to_have_count(0)
        await expect(page.get_by_text('Live', exact=True)).to_have_count(0)
        await self.emit(dict(stalled, active=True, data=data, width=300, height=150, clicks=[dict(x=10, y=12)]))
        retry = await self.desktop_request('frame', desktopId='screen')
        await expect(image).to_have_count(0)
        await expect(page.locator('#agent-desktop .screen circle')).to_have_count(0)
        await row.click()
        status = await self.desktop_request('status')
        await row.click()
        await self.emit(dict(status, active=False))
        await expect(row).to_have_attribute('aria-expanded', 'true')
        self.assertEqual(sum(r.get('action') == 'frame' for r in self.requests), 3)
        await self.emit(dict(retry, active=True, data=data, width=300, height=150))
        current = await self.desktop_request('frame', desktopId='screen')
        await expect(image).to_have_count(0)
        await self.emit(dict(current, active=False))
        await expect(row).to_have_count(0)

    async def test_desktop_rejects_replaced_frames_and_clears_on_hide_or_disconnect(self):
        page = self.page
        await self.observe_browser_socket()
        await page.emulate_media(reduced_motion='reduce')
        data = await page.evaluate("document.createElement('canvas').toDataURL().split(',')[1]")
        await self.emit(dict(type='session.created', session=dict(self.session, mode='slop'), info=dict(desktop_view=True)))
        row = page.get_by_role('button', name='Desktop is open')
        image = page.get_by_role('img', name='Live agent desktop')
        for step in ('replaced', 'hidden', 'disconnected'):
            await self.emit(dict(await self.desktop_request('status'), active=True, desktopId=step))
            await expect(row).to_have_attribute('aria-expanded', 'false')
            self.assertFalse(await row.evaluate('node => node.getAnimations({subtree:true}).some(a => a.effect.getTiming().iterations === Infinity)'))
            await row.click()
            request = await self.desktop_request('frame', desktopId=step)
            await self.emit(dict(request, active=True, data=data, width=300, height=150))
            await expect(image).to_be_visible()
            next_frame = await self.desktop_request('frame', desktopId=step, afterFrame=request['requestId'])
            if step == 'replaced':
                await self.emit(dict(next_frame, active=True, desktopId='another', data=data, width=300, height=150))
            elif step == 'hidden':
                await page.evaluate('''() => {
                    Object.defineProperty(document, 'hidden', { value: true, configurable: true });
                    document.dispatchEvent(new Event('visibilitychange'));
                }''')
                await self.emit(dict(next_frame, active=True, data=data, width=300, height=150))
            else:
                await page.evaluate('testSockets[0].close(4000)')
            await expect(image).to_have_count(0)
            await expect(row).to_have_count(0)
            if step == 'hidden':
                await page.evaluate("delete document.hidden; document.dispatchEvent(new Event('visibilitychange'))")

    async def test_desktop_follows_only_the_live_subsession_reader(self):
        page = self.page
        user = dict(id='turn', role='user', content=[dict(type='text', text='Delegate')])
        metrics = dict(running=True, messages=1, duration_ms=10)
        child = dict(metrics, id='sub_1', name='Child', revision=1)
        user['subsessions'] = dict(metrics, turn='turn', items=[child])
        await self.send_history('start', self.session, [user], info=dict(desktop_view=True))
        await self.emit(dict(await self.desktop_request('status'), active=True, desktopId='parent'))
        row = page.get_by_role('button', name='Desktop is open')
        await row.click()
        data = await page.evaluate("document.createElement('canvas').toDataURL().split(',')[1]")
        pixels = dict(active=True, data=data, width=300, height=150)
        frame = await self.desktop_request('frame', desktopId='parent')
        await self.emit(dict(frame, **pixels))
        image = page.get_by_role('img', name='Live agent desktop')
        await expect(image).to_have_js_property('naturalWidth', 300)
        parent_frame = await self.desktop_request('frame', desktopId='parent', afterFrame=frame['requestId'])
        await page.get_by_role('button', name=re.compile('1 subsession')).click()
        await page.get_by_role('button', name='Read', exact=True).click()
        async with asyncio.timeout(5):
            pair = [await self.events.get(), await self.events.get()]
        history = next(r for r in pair if r['type'] == 'session.subsession')
        status = next(r for r in pair if r['type'] == 'desktop.view')
        scope = dict(anchor='turn', groupId='sub_1')
        self.assertEqual(status, dict(type='desktop.view', sessionId=self.session['id'], requestId=status['requestId'], action='status', **scope))
        prompt = dict(id='prompt', role='user', content=[dict(type='text', text='Check the app')])
        await self.send_history(history['requestId'], self.session, [prompt], purpose='subsession')
        await self.emit(dict(parent_frame, **pixels))
        await self.emit(dict(status, active=True, desktopId='child'))
        await expect(page.get_by_role('region', name='Subsession history').get_by_role('button', name='Desktop is open')).to_have_attribute('aria-expanded', 'false')
        viewer = page.get_by_role('region', name='Agent desktop')
        await expect(viewer).to_have_count(0)
        await row.click()
        frame = await self.desktop_request('frame', desktopId='child', **scope)
        await expect(image).to_have_count(0)
        await self.emit(dict(frame, groupId='sibling', **pixels))
        await expect(row).to_have_count(0)
        await self.emit(dict(await self.desktop_request('status', **scope), active=True, desktopId='child'))
        await row.click()
        frame = await self.desktop_request('frame', desktopId='child', **scope)
        await self.emit(dict(frame, **pixels))
        await expect(image).to_have_js_property('naturalWidth', 300)
        pending = await self.desktop_request('frame', desktopId='child', afterFrame=frame['requestId'], **scope)

        # A new reader revision does not change the desktop target, even mid-capture.
        await self.emit(dict(type='subsessions.updated', sessionId=self.session['id'],
                             subsessions=dict(user['subsessions'], items=[dict(child, revision=2)])))
        refresh = await self.next_request('session.subsession')
        progress = dict(id='progress', role='assistant', content=[dict(type='text', text='Checking the app')])
        await self.send_history(refresh['requestId'], self.session, [progress], purpose='subsession')
        await expect(page.get_by_text('Checking the app')).to_be_visible()
        await expect(row).to_have_attribute('aria-expanded', 'true')
        await expect(image).to_be_visible()
        updated = await page.evaluate("Object.assign(document.createElement('canvas'), {width: 320}).toDataURL().split(',')[1]")
        await self.emit(dict(pending, active=True, data=updated, width=320, height=150))
        await expect(image).to_have_js_property('naturalWidth', 320)
        late = await self.desktop_request('frame', desktopId='child', afterFrame=pending['requestId'], **scope)

        await self.emit(dict(type='harness.message_arrived', messages=[dict(user, id='later', subsessions=None)]))
        await expect(row).to_have_count(0)
        await expect(viewer).to_have_count(0)
        await expect(image).to_have_count(0)
        await self.emit(dict(late, **pixels))
        await page.get_by_role('button', name='Back', exact=True).click()
        status = await self.desktop_request('status')
        await expect(viewer).to_have_count(0)
        await expect(image).to_have_count(0)
        await self.send_history('switch', dict(self.session, id='b' * 32), [user], info=dict(desktop_view=True, implementation_archive=True))
        await self.emit(dict(status, active=True, desktopId='parent'))
        await expect(page.get_by_text('Historical implementation · read-only.')).to_be_visible()
        await expect(row).to_have_count(0)

    async def test_explain_changes_is_scoped_to_the_saved_slop_reply_and_stays_collapsed(self):
        page = self.page
        self.history_records = [
            dict(id='request', role='user', content=[dict(type='text', text='Fix it')], metadata=dict(mode='slop')),
            dict(id='unchanged', role='assistant', content=[dict(type='text', text='Looking')], metadata=dict(model='Example')),
            dict(id='changed', role='assistant', content=[dict(type='text', text='Done')],
                 metadata=dict(model='Example', reasoning='medium', duration_ms=1200, explain_changes='saved-turn')),
            dict(id='next', role='user', content=[dict(type='text', text='Plan')], metadata=dict(mode='sane')),
            dict(id='sane', role='assistant', content=[dict(type='text', text='Discuss')], metadata=dict(model='Example')),
        ]
        await self.emit(dict(type='execution.completed'))
        row = page.locator('[data-message-id="changed"]')
        action = page.get_by_role('button', name='Explain changes', exact=True)
        await expect(action).to_have_count(1)
        footer = row.locator('.message-footer')
        for prop in ('color', 'font-size', 'font-family', 'font-weight'):
            await expect(action).to_have_css(prop, await footer.evaluate('(node, prop) => getComputedStyle(node).getPropertyValue(prop)', prop))
        await expect(action).to_have_css('text-decoration-line', 'underline')
        self.assertLess((await action.bounding_box())['x'], (await footer.bounding_box())['x'])
        await page.get_by_label('Discussion draft', exact=True).fill('Keep this draft')
        self.assertFalse(any(item['type'] == 'changes.explain' for item in self.requests))
        await action.click()
        request = await self.next_request('changes.explain')
        self.assertEqual((request['sessionId'], request['turnId']), (self.session['id'], 'saved-turn'))
        await expect(action).to_have_attribute('aria-expanded', 'false')
        await expect(action.locator('.loading-buoy')).to_be_visible()
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Try again'))
        await expect(row.get_by_role('alert')).to_have_text('Try again')
        await expect(page.locator('.composer-notices')).not_to_contain_text('Try again')
        await action.click()
        retry = await self.next_request('changes.explain')
        await self.emit(dict(retry, type='changes.explained', text='Uses **saved changes**.'))
        await expect(action.locator('.loading-buoy')).to_have_count(0)
        await expect(action).to_have_attribute('aria-expanded', 'false')
        await expect(row).not_to_contain_text('saved changes')
        await action.click()
        await expect(row.locator('.rich-content strong')).to_have_text('saved changes')
        await expect(row.locator('article')).not_to_contain_text('saved changes')
        await action.click()
        await expect(action).to_have_attribute('aria-expanded', 'false')
        await expect(page.get_by_label('Discussion draft', exact=True)).to_have_value('Keep this draft')
        self.assertEqual([item['type'] for item in self.requests if item['type'] in ('message.send', 'changes.explain')],
                         ['changes.explain', 'changes.explain'])

    async def test_timing_and_rate_indicators_use_code_font_without_changing_labels(self):
        page = self.page
        self.history_records = [
            {'id': 'answer', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Use `code` as the font reference.'}],
             'metadata': {'model': 'Example model', 'reasoning': 'medium', 'duration_ms': 65000},
             'model_call': {'output_tokens': 40, 'duration_ms': 2000}},
            {'id': 'summary', 'role': 'activity', 'content': [], 'count': 2, 'kinds': ['read'],
             'duration_ms': 12000, 'model_call': {'output_tokens': 80, 'duration_ms': 1000}},
        ]
        await self.emit({'type': 'execution.completed'})
        conversation = page.locator('.discussion-column .conversation').first
        await expect(conversation.locator('code')).to_have_text('code')
        code_font = await conversation.locator('code').evaluate('node => getComputedStyle(node).fontFamily')
        text_font = await page.locator('body').evaluate('node => getComputedStyle(node).fontFamily')
        await expect(conversation.locator('.statistics')).to_have_text(['20.0 tok/s', '1m 5s', '12s · 80.0 tok/s'])
        for indicator in await conversation.locator('.statistics').all():
            await expect(indicator).to_have_css('font-family', code_font)
        await expect(conversation.locator('.message-footer')).to_have_css('font-family', text_font)
        await expect(conversation.locator('.disclosure-title')).to_have_css('font-family', text_font)
        await expect(conversation.locator('.disclosure-title')).to_have_text('Activity · 2 steps • 12s · 80.0 tok/s')
        self.assertFalse(any(item['type'] in ('session.activities', 'session.activity_detail') for item in self.requests))

        await self.emit({'type': 'execution.preparing'})
        await expect(page.get_by_role('button', name='Cancel execution')).to_be_visible()
        await expect(page.locator('.composer-notices')).to_have_text('')
        await expect(conversation.locator('.message-footer')).to_have_text('Example model · medium · 1m 5s')
        await self.emit({'type': 'execution.retry', 'retry': {'attempt': 1, 'limit': 3, 'seconds': 30}})
        countdown = page.locator('.composer-notices p[role="status"] .statistics')
        await expect(countdown).to_be_visible()
        await expect(countdown).to_have_css('font-family', code_font)
        await expect(page.locator('.composer-notices p[role="status"]')).to_contain_text('Retry 1/3 · Retrying in')
        await expect(page.locator('.composer-notices p[role="status"]')).to_have_css('font-family', text_font)

    async def observe_browser_socket(self):
        await self.page.add_init_script('''
            window.testSockets = [];
            window.WebSocket = class extends WebSocket {
                constructor(...args) { super(...args); window.testSockets.push(this); }
            };
            // Loopback reconnection must not depend on Internet connectivity.
            Object.defineProperty(navigator, 'onLine', { get: () => false });
        ''')
        await self.page.reload()
        await expect(self.page.get_by_label('Discussion draft', exact=True)).to_be_enabled()

    async def hold_handshake(self, *, managed=False):
        page = self.page
        await page.set_viewport_size({'width': 390, 'height': 660})
        await page.evaluate('sessionStorage.clear()')
        sockets = []
        if managed:
            document = (self.native.assets / 'index.html').read_text().replace(
                '</head>', '<meta name="sos-managed" content="test-binding"></head>')
            await page.route(self.native.public_url + '/', lambda route: route.fulfill(body=document, content_type='text/html'))
        await page.route_web_socket('**/*', lambda socket: sockets.append(socket))
        await page.reload()
        connecting = page.get_by_role('dialog', name='Connecting to your daemon')
        await self.check_buoy(connecting, dialog=True)
        await expect(connecting.get_by_role('button')).to_have_count(0)
        self.assertEqual(len(sockets), 1)
        return sockets

    async def test_sidebar_version_is_informational_on_desktop_and_narrow_screens(self):
        page = self.page
        calls = []

        async def host(route):
            calls.append(route.request.post_data_json)
            await route.fulfill(json={'enabled': True, 'phase': 'idle', 'current': 'v1.9.0',
                                      'available': 'v1.10.0', 'offerId': 'test-offer'})

        await page.route('**/host/update', host)
        await page.reload()
        await page.get_by_role('button', name='Not now', exact=True).click()
        await expect(page.locator('.sidebar-portal-status')).to_have_count(0)
        row = page.locator('#session-sidebar .sidebar-brand + .web-version')
        indicator = row.locator('span')
        for width in (1200, 390):
            await page.set_viewport_size({'width': width, 'height': 844})
            if width == 390:
                await expect(row).to_be_hidden()
                await page.get_by_role('button', name='Saved sessions', exact=True).click()
            await expect(page.locator('.web-version')).to_have_count(1)
            await expect(row).to_have_text('1.9.0 [1.10.0 available]')
            await expect(row).to_have_css('color', 'rgb(178, 191, 204)')
            await expect(indicator).to_have_css('color', 'rgb(233, 196, 106)')
            await expect(row).to_have_css('white-space', 'nowrap')
            self.assertTrue(await indicator.evaluate('el => !el.closest("button, a, [role=button], [tabindex]")'))
            await indicator.click()
            await expect(indicator).not_to_be_focused()
            await expect(page.get_by_role('dialog', name='Update SOS')).to_have_count(0)
            if width == 1200:
                await page.get_by_role('button', name='Collapse sidebar').click()
                await expect(row).to_be_hidden()
                await page.get_by_role('button', name='Expand sidebar').click()
                await expect(row).to_be_visible()
        self.assertEqual(calls, [{'type': 'update.status'}])

    async def test_managed_version_precedes_portal_status_without_host_offers(self):
        page = self.page
        current = await page.locator('.web-version').inner_text()
        await page.route('**/webapp/releases/latest', lambda route: route.fulfill(json={'version': 'v99.0.0'}))
        sockets = await self.hold_handshake(managed=True)
        sockets[0].send(json.dumps({'type': 'daemon.ready', 'protocolVersion': 7}))
        await page.get_by_role('button', name='Saved sessions', exact=True).click()
        await expect(page.locator('.web-version')).to_have_count(1)
        await expect(page.locator('.sidebar-brand + .web-version + .sidebar-portal-status')).to_have_text('Connected to portal')
        await expect(page.locator('.web-version')).to_have_text(current if current == 'dev' else f'{current} [99.0.0 available]')
        await expect(page.get_by_role('button', name='Review update')).to_have_count(0)

    async def test_standalone_connection_dialog_and_daemon_selection(self):
        page = self.page
        sockets = await self.hold_handshake()
        await sockets[0].close(code=1000)
        lost = page.get_by_role('dialog', name='Connection lost')
        await expect(lost.get_by_role('alert')).to_have_text('We couldn’t reach your daemon.')
        await self.check_buoy(lost, dialog=True, moving=False)
        await expect(lost.get_by_role('button', name='Retry')).to_be_focused()
        await page.keyboard.press('Escape')
        await expect(lost).to_be_visible()
        await page.screenshot(path=str(ROOT / 'build-ai/connection-lost.png'), animations='disabled')

        choose = lost.get_by_role('button', name='Select or add a daemon')
        await choose.click()
        form = page.get_by_role('dialog', name='Daemon connection')
        await form.locator('select').select_option('remote')
        token = form.get_by_label('Bearer token')
        await expect(token).to_have_attribute('type', 'password')
        await token.fill('temporary-test-value')
        await form.get_by_role('button', name='Back').click()
        await expect(lost).to_be_visible()
        await choose.click()
        await form.locator('select').select_option('remote')
        await expect(token).to_have_value('')
        await page.keyboard.press('Escape')
        await lost.get_by_role('button', name='Retry').click()
        connecting = page.get_by_role('dialog', name='Connecting to your daemon')
        await self.check_buoy(connecting, dialog=True)
        await page.keyboard.press('Enter')
        self.assertEqual(len(sockets), 2)
        sockets[1].send(json.dumps({'type': 'daemon.ready', 'protocolVersion': 7}))
        await expect(page.locator('.connection-dialog[open]')).to_have_count(0)
        await expect(page.get_by_label('Discussion draft')).to_be_enabled()

    async def test_daemon_switch_confirms_draft_and_blocks_while_connecting(self):
        await self.observe_browser_socket()
        page = self.page
        # Reload can briefly enable the empty composer before session restoration.
        await expect(page.get_by_role('heading', name=self.session['title'], exact=True)).to_be_visible()
        await self.emit({'type': 'execution.completed'})
        await expect(page.get_by_role('button', name='Send', exact=True)).to_be_visible()
        draft = page.get_by_label('Discussion draft')
        await draft.click()
        await draft.fill('Keep this draft')
        await expect(page.get_by_role('button', name='Send', exact=True)).to_be_enabled()
        await page.evaluate('testSockets[0].close(1000)')
        await page.get_by_role('button', name='Connection lost').click()
        await page.get_by_role('button', name='Select or add a daemon').click()
        form = page.get_by_role('dialog', name='Daemon connection')
        response = asyncio.Event()
        self.addCleanup(response.set)

        async def reject_switch(route):
            await response.wait()
            await route.fulfill(status=502, body='Daemon unavailable')

        await page.route('**/host/daemon', reject_switch)
        await form.get_by_role('button', name='Connect', exact=True).click()
        confirm = page.get_by_role('dialog', name='Confirm action')
        await expect(confirm).to_contain_text('discard unsent drafts')
        await confirm.get_by_role('button', name='Continue').click()
        connecting = page.get_by_role('dialog', name='Connecting to your daemon')
        await self.check_buoy(connecting, dialog=True)
        await page.keyboard.press('Escape')
        await expect(connecting).to_be_visible()
        response.set()
        await expect(form.get_by_role('alert')).to_have_text('Daemon unavailable')
        await form.get_by_role('button', name='Back').click()
        await expect(page.get_by_role('dialog', name='Connection lost')).to_be_visible()
        await expect(draft).to_have_value('Keep this draft')

    async def test_portal_connection_dialog_only_retries_and_respects_expiry(self):
        page = self.page
        sockets = await self.hold_handshake(managed=True)
        self.assertIn('/webapp/ws?', sockets[0].url)
        await sockets[0].close(code=1000)
        lost = page.get_by_role('dialog', name='Connection lost')
        await expect(lost.get_by_role('button')).to_have_text(['Retry'])
        await expect(lost.get_by_role('link')).to_have_count(0)
        await self.check_buoy(lost, dialog=True, moving=False)
        await lost.get_by_role('button', name='Retry').click()
        await expect(page.get_by_role('dialog', name='Connecting to your daemon')).to_be_visible()
        self.assertEqual(len(sockets), 2)
        self.assertEqual(sockets[0].url, sockets[1].url)
        await sockets[1].close(code=4401)
        await expect(lost.get_by_role('alert')).to_contain_text('Sign in again')
        await page.route('**/webapp/', lambda route: route.fulfill(body='Portal sign-in', content_type='text/html'))
        await lost.get_by_role('button', name='Retry').click()
        await expect(page).to_have_url(self.native.public_url + '/webapp/')

    async def test_auto_reconnect_preserves_view_draft_and_attachment_without_replaying_send(self):
        await self.observe_browser_socket()
        page = self.page
        self.history_records = [{'id': 'saved', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Preserved conversation'}]}]
        await self.emit({'type': 'execution.completed'})
        await expect(page.get_by_text('Preserved conversation', exact=True)).to_be_visible()
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Send this only once')
        await page.get_by_label('Choose documents', exact=True).set_input_files(
            {'name': 'notes.txt', 'mimeType': 'text/plain', 'buffer': b'Keep this attachment'})
        await page.get_by_role('button', name='Send', exact=True).click()
        await self.next_request('message.send')
        await draft.focus()
        self.history_ready.clear()
        try:
            await page.evaluate('testSockets.at(-1).close(4000, "Test network loss")')
            restoring = page.locator('.recovery-pill')
            await expect(restoring).to_have_text('Reconnecting…')
            await self.check_buoy(restoring)
            await expect(page.locator('.connection-dialog[open]')).to_have_count(0)
            await expect(draft).to_have_value('Send this only once')
            await expect(draft).to_be_focused()
            await page.keyboard.press('End')
            await page.keyboard.type(' with edits')
            await page.keyboard.press('Enter')
            await expect(page.get_by_role('button', name='Send', exact=True)).to_be_disabled()
            await expect(page.get_by_text('Preserved conversation', exact=True)).to_be_visible()
            await expect(page.get_by_label('Remove notes.txt', exact=True)).to_be_visible()
            # The replacement socket opens automatically, but a partial snapshot is not ready.
            await self.next_request('session.history')
            await expect(restoring).to_be_visible()
            await expect(restoring).to_have_text('Reconnecting…')
            await expect(draft).to_be_focused()
            await draft.select_text()
            self.assertEqual(await draft.evaluate('n => n.selectionEnd - n.selectionStart'), len('Send this only once with edits'))
            await expect(page.get_by_text('Preserved conversation', exact=True)).to_be_visible()
            await page.screenshot(path=str(ROOT / 'build-ai/reconnecting-snapshot.png'))
        finally:
            self.history_ready.set()
        await expect(restoring).to_have_count(0)
        await expect(draft).to_be_focused()
        await expect(draft).to_have_value('Send this only once with edits')
        await expect(page.get_by_role('button', name='Remove notes.txt', exact=True)).to_be_visible()
        self.assertEqual(await page.evaluate('testSockets.length'), 2)
        self.assertTrue(await page.evaluate('testSockets[0].url === testSockets[1].url'))
        self.assertEqual(len(self.writers), 1)
        self.assertEqual(sum(item['type'] == 'message.send' for item in self.requests), 1)
        self.assertFalse(any(item['type'] == 'session.attach' for item in self.requests))

    async def test_fast_reconnect_preserves_reading_position_and_selection_without_a_flash(self):
        await self.observe_browser_socket()
        page = self.page
        self.history_records = [{'id': f'line-{i}', 'role': 'user', 'content': [{'type': 'text', 'text': f'Message {i}'}]}
                                for i in range(20)]
        await self.emit({'type': 'execution.completed'})
        await expect(page.get_by_text('Message 19', exact=True)).to_be_visible()
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this selection')
        await draft.evaluate('n => n.setSelectionRange(5, 9)')
        pane = page.locator('.discussion-column > .reading-pane')
        await pane.evaluate('n => n.scrollTop = 100')
        await page.clock.install()
        await page.clock.pause_at(await page.evaluate('new Date(Date.now() + 1000).toISOString()'))
        send = page.get_by_role('button', name='Send', exact=True)
        await expect(send).to_be_enabled()
        await page.evaluate('testSockets.at(-1).close(4000)')
        await expect(send).to_be_disabled()
        await page.clock.run_for(499)
        indicator = page.locator('.recovery-pill, .connection-dialog[open]')
        await expect(indicator).to_have_count(0)
        await page.evaluate("window.dispatchEvent(new Event('focus'))")
        await expect(send).to_be_enabled()
        await page.clock.run_for(500)
        await expect(indicator).to_have_count(0)
        await expect(draft).to_be_focused()
        self.assertEqual(await draft.evaluate('n => [n.selectionStart, n.selectionEnd]'), [5, 9])
        self.assertEqual(await pane.evaluate('n => n.scrollTop'), 100)

    async def test_offline_session_choice_waits_for_recovery_in_the_center(self):
        await self.observe_browser_socket()
        page = self.page
        other = dict(self.session, id='b' * 32, title='Another conversation')
        self.histories[other['id']] = (other, [])
        await self.emit({'type': 'session.listed', 'sessions': [self.session, other]})
        row = page.locator('.recent-session').filter(has_text=other['title'])
        await expect(row).to_be_enabled()
        await page.clock.install()
        await page.clock.pause_at(await page.evaluate('new Date(Date.now() + 1000).toISOString()'))
        self.history_ready.clear()
        await page.evaluate('testSockets.at(-1).close(4000)')
        await expect(page.get_by_role('button', name='Add to conversation')).to_be_disabled()
        await row.click()
        await page.clock.resume()
        await expect(page.get_by_role('status', name='Loading conversation')).to_be_visible()
        await expect(page.get_by_role('button', name='New session', exact=True)).to_be_enabled()
        self.assertFalse(any(item['type'] == 'session.attach' for item in self.requests))
        self.history_ready.set()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], other['id'])
        await expect(page.locator('.session-title')).to_have_text(other['title'])
        await expect(page.locator('.connection-dialog[open]')).to_have_count(0)
        self.assertEqual(sum(item['type'] == 'session.attach' for item in self.requests), 1)

    async def test_deliberate_disconnect_and_protocol_error_do_not_auto_reconnect(self):
        await self.observe_browser_socket()
        page = self.page
        await page.clock.install()
        await page.keyboard.press('Control+q')
        await page.get_by_role('dialog', name='Confirm action').get_by_role('button', name='Continue', exact=True).click()
        await expect(page.get_by_role('button', name='Reconnect', exact=True)).to_be_enabled()
        await self.check_buoy(page.get_by_role('dialog', name='Disconnected'), dialog=True, moving=False)
        await page.evaluate('''() => {
            window.dispatchEvent(new PageTransitionEvent('pagehide', {persisted: true}));
            window.dispatchEvent(new PageTransitionEvent('pageshow', {persisted: true}));
            document.dispatchEvent(new Event('visibilitychange'));
        }''')
        await page.clock.run_for(60000)
        self.assertEqual(await page.evaluate('testSockets.length'), 1)
        self.assertEqual(len(self.writers), 1)
        await page.get_by_role('button', name='Reconnect', exact=True).click()
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_enabled()
        self.assertEqual(len(self.writers), 2)
        self.assertFalse(any(item['type'] == 'session.attach' for item in self.requests))
        await self.emit({'type': 'session.history_chunk', 'requestId': 'missing-transfer'}, self.writers[-1])
        await page.get_by_role('button', name='Connection lost').click()
        await expect(page.get_by_text('Invalid or incomplete daemon history', exact=False)).to_be_visible()
        await page.clock.run_for(60000)
        self.assertEqual(await page.evaluate('testSockets.length'), 2)
        await page.keyboard.press('Escape')
        await expect(page.locator('.connection-dialog[open]')).to_have_count(0)
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_enabled()

    async def lose_background_attachment(self):
        await self.page.evaluate("Object.defineProperty(document, 'hidden', {value: true, configurable: true})")
        self.writers[0].close()
        await self.writers[0].wait_closed()
        while len(self.writers) < 2:
            await self.next_request('session.list')
        await expect(self.page.locator('.recovery-pill')).to_be_visible()
        self.assertFalse(any(item['type'] == 'session.attach' for item in self.requests))

    async def test_foreground_resumes_lost_attachment_once_and_keeps_draft(self):
        page = self.page
        await page.set_viewport_size({'width': 390, 'height': 844})
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this after the server restarts')
        await self.lose_background_attachment()
        self.history_ready.clear()
        await page.evaluate('''() => {
            delete document.hidden;
            document.dispatchEvent(new Event('visibilitychange'));
            window.dispatchEvent(new Event('focus'));
        }''')
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], self.session['id'])
        await expect(draft).to_be_focused()
        restoring = page.locator('.recovery-pill')
        await self.check_buoy(restoring)
        pill, form = await restoring.bounding_box(), await page.locator('.chat-composer').bounding_box()
        self.assertLess(pill['y'] + pill['height'], form['y'])
        self.assertAlmostEqual(pill['x'] + pill['width'], form['x'] + form['width'], delta=1)
        await page.emulate_media(reduced_motion='reduce')
        await self.check_buoy(restoring, moving=False)
        self.history_ready.set()
        await expect(restoring).to_have_count(0)
        await expect(draft).to_have_value('Keep this after the server restarts')
        self.assertEqual(sum(item['type'] == 'session.attach' for item in self.requests), 1)
        self.assertFalse(any(item['type'] == 'message.send' for item in self.requests))

    async def test_reload_without_server_attachment_resumes_only_the_saved_conversation(self):
        page = self.page
        state, self.attach_info = await self.validation_inbox()
        await page.get_by_label('Discussion draft', exact=True).fill('Never persist this draft')
        await self.lose_background_attachment()
        self.history_records = [{'id': 'saved', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Finished while away'}]}]
        self.history_ready.clear()
        await page.reload()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], self.session['id'])
        await expect(page.get_by_role('status', name='Loading conversation')).to_be_visible()
        await expect(page.get_by_role('button', name='New session', exact=True)).to_be_enabled()
        await self.emit(dict(type='flow.state', flowRevision=2, state=state, info=self.attach_info), self.writers[-1])
        await page.set_viewport_size(dict(width=390, height=800))
        menu = page.get_by_role('button', name='Saved sessions')
        await menu.click()
        await page.get_by_role('button', name='Delivery').click(timeout=2000)
        await expect(page.get_by_role('button', name='Add task')).to_be_disabled()
        await menu.click()
        await page.get_by_role('button', name='Flow Inbox', exact=True).click(timeout=2000)
        await expect(page.locator('.result')).to_have_count(2)
        self.history_ready.set()
        await expect(page.get_by_role('button', name='Approve', exact=True).first).to_be_enabled()
        await menu.click()
        await page.get_by_role('button', name=self.session['title'], exact=True).click()
        self.assertEqual(sum(r['type'] == 'session.attach' for r in self.requests), 1)
        await expect(page.get_by_text('Finished while away', exact=True)).to_be_visible()
        await expect(page.get_by_label('Discussion draft', exact=True)).to_have_value('')
        self.assertFalse(any(item['type'] == 'message.send' for item in self.requests))

    async def test_missing_auto_resume_clears_only_this_tabs_target_and_draft(self):
        page = self.page
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Do not send this in New chat')
        key = await page.evaluate("'sos.web.session.' + sessionStorage.getItem('sos.web.client')")
        self.assertEqual(await page.evaluate('key => sessionStorage.getItem(key)', key), self.session['id'])
        await page.evaluate("sessionStorage.setItem('sos.web.session.other', 'unrelated')")
        await self.lose_background_attachment()
        self.history_error = 'Session not found'
        await page.evaluate("delete document.hidden; document.dispatchEvent(new Event('visibilitychange'))")
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], self.session['id'])
        await expect(page).to_have_title('New session · SOS')
        await expect(draft).to_be_enabled()
        await expect(draft).to_have_value('')
        await expect(page.locator('.connection-dialog[open], .recovery-pill')).to_have_count(0)
        self.assertIsNone(await page.evaluate('key => sessionStorage.getItem(key)', key))
        self.assertEqual(await page.evaluate("sessionStorage.getItem('sos.web.session.other')"), 'unrelated')
        await page.reload()
        await expect(draft).to_be_enabled()
        self.assertEqual(sum(r['type'] == 'session.attach' for r in self.requests), 1)
        self.assertFalse(any(r['type'] == 'message.send' for r in self.requests))
        await draft.fill('Fresh start')
        await draft.press('Enter')
        self.assertEqual((await self.next_request('message.send'))['text'], 'Fresh start')

    async def test_refused_auto_resume_keeps_draft_and_offers_manual_retry(self):
        page = self.page
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this after the server restarts')
        self.history_error = 'History refused before its header'
        self.writers[0].close()
        await self.writers[0].wait_closed()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], self.session['id'])
        notice = page.get_by_role('dialog', name='Connection lost')
        lost = page.get_by_role('button', name='Connection lost')
        await expect(lost).to_be_visible()
        await expect(draft).to_be_focused()
        await lost.click()
        await expect(notice.get_by_role('alert')).to_contain_text('History refused')
        self.assertEqual(await page.evaluate("sessionStorage.getItem('sos.web.session.' + sessionStorage.getItem('sos.web.client'))"), self.session['id'])
        await self.check_buoy(notice, dialog=True, moving=False)
        await page.evaluate("document.dispatchEvent(new Event('visibilitychange'))")
        self.assertEqual(len(self.writers), 2)
        await expect(draft).to_have_value('Keep this after the server restarts')
        await notice.get_by_role('button', name='Back to conversation').click()
        await expect(draft).to_be_enabled()
        await lost.click()
        self.history_error = ''
        self.history_ready.clear()
        await notice.get_by_role('button', name='Retry', exact=True).click()
        reply = await self.next_request('session.attach')
        self.assertEqual(reply['sessionId'], self.session['id'])
        await self.check_buoy(page.locator('.recovery-pill'))
        self.history_ready.set()
        await expect(page.locator('.recovery-pill')).to_have_count(0)
        await expect(page.locator('.connection-dialog[open]')).to_have_count(0)
        await expect(draft).to_have_value('Keep this after the server restarts')
        self.assertEqual(sum(item['type'] == 'session.attach' for item in self.requests), 2)
        self.assertFalse(any(item['type'] == 'message.send' for item in self.requests))

    async def test_question_recommendation_is_a_quiet_halo_not_an_automatic_choice(self):
        page = self.page
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this draft')
        await self.emit({'type': 'question.requested', 'questionId': 'question-style', 'sessionId': self.session['id'],
            'question': 'Would you like Snake in a graphical desktop window or in the terminal?',
            'options': ['Graphical desktop window (recommended)', 'Terminal game']})
        card = page.get_by_role('region', name='Question', exact=True)
        suggested = card.get_by_role('button', name='Graphical desktop window', exact=True)
        other = card.get_by_role('button', name='Terminal game', exact=True)
        await expect(suggested).to_have_accessible_description('Recommended option')
        await expect(suggested).not_to_have_css('box-shadow', 'none')
        await expect(other).to_have_css('box-shadow', 'none')
        await expect(card).not_to_contain_text('recommended')
        await expect(draft).to_be_focused()
        self.assertIsNone(await suggested.get_attribute('aria-pressed'))
        self.assertFalse(any(item['type'] == 'question.reply' for item in self.requests))
        artifacts = ROOT / 'build-ai/question-appearance'
        artifacts.mkdir(parents=True, exist_ok=True)
        for width in (1440, 390):
            await page.set_viewport_size({'width': width, 'height': 900})
            await expect(suggested).to_be_in_viewport()
            self.assertTrue(await page.evaluate('document.documentElement.scrollWidth <= innerWidth'))
            await card.screenshot(path=str(artifacts / f'question-{width}.png'))
        await page.emulate_media(reduced_motion='reduce')
        await expect(suggested).not_to_have_css('box-shadow', 'none')
        self.assertFalse(await suggested.evaluate('node => node.getAnimations().some(a => a.effect.getTiming().iterations === Infinity)'))
        await suggested.focus()
        await suggested.press('ArrowRight')
        await expect(other).to_be_focused()
        await other.press('Enter')
        reply = await self.next_request('question.reply')
        self.assertEqual((reply['questionId'], reply['choice']), ('question-style', 1))
        await expect(card).to_have_count(0)
        await expect(draft).to_have_value('Keep this draft')
        # Only the trailing marker is presentation metadata; ordinary label text stays literal.
        labels = ['Keep recommended in this label', 'Do not choose this (not recommended)',
                  'A (recommended) example', '(recommended)', {'label': 'Alternative (RECOMMENDED)   '}]
        await self.emit({'type': 'question.requested', 'questionId': 'question-labels', 'sessionId': self.session['id'],
                         'question': 'Choose an alternative', 'options': labels})
        await expect(card.locator('.question-recommended')).to_have_count(1)
        for label in labels[:4]:
            await expect(card.get_by_role('button', name=label, exact=True)).to_have_text(label)
        await card.get_by_role('button', name='Alternative', exact=True).click()
        reply = await self.next_request('question.reply')
        self.assertEqual((reply['questionId'], reply['choice']), ('question-labels', 4))

    async def open_review(self):
        self.implementation = {'revision': 1, 'status': 'awaiting_review', 'review_step': 0, 'work_step': 0,
            'plan': {'steps': [{'title': 'Inspect the result', 'objective': 'Read the preserved changes.', 'substeps': []}]},
            'steps': [{'whole': {'complete': True, 'reviewed': False}, 'substeps': []}]}
        await self.page.set_viewport_size({'width': 1440, 'height': 900})
        await self.emit({'type': 'implementation.updated', 'sessionId': self.session['id'],
                         'info': {'implementation_view': True}, 'implementation': self.implementation})
        await self.page.get_by_role('tab', name='Implement', exact=True).click()
        await self.page.get_by_role('button', name='Toggle review', exact=True).click()
        return self.page.get_by_role('region', name='Step review', exact=True)

    async def review_history(self, count, status='completed'):
        header = {'requestId': f'review-{count}-{status}', 'sessionId': self.session['id'], 'messageCount': count,
                  'branch': {'id': 'review-test', 'review': True, 'review_step': 0, 'status': status}}
        await self.emit(dict(header, type='btw.started'))
        for index in range(count):
            record = {'id': f'review-message-{index}', 'role': 'assistant' if index % 2 else 'user',
                      'content': [{'type': 'text', 'text': f'Review message {index}\n\n' + 'Preserve the reading position. ' * 8}]}
            await self.emit(dict(header, type='btw.chunk', messageIndex=index, partIndex=0, last=True, data=json.dumps(record)))
        await self.emit(dict(header, type='btw.finished'))
        await expect(self.page.locator('.review-thread .conversation-record')).to_have_count(count)

    async def test_review_quotes_are_visible_through_the_native_field(self):
        review = await self.open_review()
        await self.page.get_by_role('button', name='Review step for validation', exact=True).click()
        draft = review.get_by_label('Review draft', exact=True)
        await draft.fill("Explain 'this change'")
        await expect(draft.locator('+ .draft-ink .inline-quote')).to_have_text("'this change'")
        await expect(draft).to_have_css('background-color', 'rgba(0, 0, 0, 0)')

    async def test_review_approval_does_not_take_focus_or_block_read_only_send(self):
        review = await self.open_review()
        await self.page.get_by_role('button', name='Review step for validation', exact=True).click()
        draft = review.get_by_label('Review draft', exact=True)
        await draft.fill('Explain this result without running corrections.')
        await self.emit({'type': 'permission.requested', 'permissionId': 'construction-approval', 'tool': 'write',
                         'permission': 'edit', 'arguments': {'filePath': '/fixture/next.txt'}, 'always': ['*']})
        attention = self.page.get_by_role('button', name='Approval needed · construction is paused', exact=True)
        await expect(attention).to_have_attribute('aria-expanded', 'false')
        await expect(draft).to_be_focused()
        await expect(review.get_by_role('region', name='Permission requested')).to_have_count(0)
        await expect(review.get_by_role('button', name='Send', exact=True)).to_be_enabled()
        await expect(self.page.get_by_role('button', name='Validate step', exact=True)).to_be_disabled()
        await expect(self.page.get_by_role('button', name='Validate step', exact=True).locator('.implement-glow')).to_have_count(0)
        await draft.press('Enter')
        request = await self.next_request('implementation.review')
        self.assertEqual(request['text'], 'Explain this result without running corrections.')
        await expect(review.get_by_role('button', name='Cancel review response')).to_be_enabled()
        await draft.fill('Keep this next question.')
        await draft.press('Escape')
        await self.next_request('implementation.review.cancel')
        self.assertFalse(any(item['type'] == 'permission.reply' for item in self.requests))
        await self.review_history(2)
        await expect(review.get_by_role('button', name='Cancel review response')).to_have_count(0)
        await draft.press('Escape')
        await expect(draft).to_have_value('Keep this next question.')
        self.assertFalse(any(item['type'] in ('permission.reply', 'implementation.rework', 'implementation.validate') for item in self.requests))
        # Opening the separate approval area by keyboard does not send an answer.
        await attention.focus()
        await attention.press('Enter')
        await expect(attention).to_have_attribute('aria-expanded', 'true')
        card = self.page.get_by_role('region', name='Permission requested', exact=True)
        await expect(card).to_be_visible()
        self.assertFalse(any(item['type'] == 'permission.reply' for item in self.requests))
        await card.get_by_role('button', name='Allow once', exact=True).click()
        reply = await self.next_request('permission.reply')
        self.assertEqual((reply['permissionId'], reply['decision']), ('construction-approval', 'yes'))
        await expect(attention).to_have_count(0)
        await expect(draft).to_have_value('Keep this next question.')

    async def test_workspace_tabs_during_planning_send_and_pending_preview(self):
        page = self.page
        parent = self.session
        branch = dict(parent, id='b' * 32, title='Plan')
        info = dict(implementation_view=True, discussion_id=parent['id'])
        self.history_records = [dict(id='parent', role='user', content=[dict(type='text', text='Parent history')])]
        await self.send_history('planning', branch, [], info=info)
        draft = page.get_by_label('Planning draft', exact=True)
        await draft.fill('Plan this')
        await draft.press('Enter')
        sent = await self.next_request('message.send')
        self.history_ready.clear()
        discussion = page.get_by_role('tab', name='Discussion')
        implement = page.get_by_role('tab', name='Implement')
        await discussion.click(timeout=2000)
        await expect(discussion).to_have_attribute('aria-selected', 'true')
        self.assertEqual((await self.next_request('session.history'))['sessionId'], parent['id'])
        await page.set_viewport_size(dict(width=390, height=800))
        await discussion.press('ArrowRight')
        await expect(implement).to_have_attribute('aria-selected', 'true')
        await draft.fill('Follow up')
        await discussion.click(timeout=2000)
        await implement.click(timeout=2000)
        self.history_ready.set()
        await self.emit(dict(type='request.failed', requestId=sent['requestId'], error='Rejected planning request'))
        await expect(draft).to_have_value('Plan this\nFollow up')
        await expect(implement).to_have_attribute('aria-selected', 'true')
        await expect(page.get_by_role('button', name='Send', exact=True)).to_be_enabled()
        await expect(page.get_by_text('Parent history')).to_have_count(0)
        self.assertEqual([r['type'] for r in self.requests if r['type'] in ('session.history', 'message.send',
                         'implementation.view', 'implementation.close')], ['message.send', 'session.history'])

    async def test_return_to_planning_while_switching_to_idle_discussion(self):
        page = self.page
        branch = dict(self.session, id='b' * 32, title='Plan')
        info = dict(implementation_view=True, discussion_id=self.session['id'])
        await self.send_history('planning', branch, [], info=info)
        draft = page.get_by_label('Planning draft', exact=True)
        await draft.fill('Planning notes')
        await page.get_by_role('tab', name='Discussion').click()
        view = await self.next_request('implementation.view')
        await page.get_by_role('tab', name='Implement').click(timeout=2000)
        await expect(draft).to_have_value('Planning notes')
        await self.send_history(view['requestId'], self.session, [], info={})
        back = await self.next_request('implementation.view')
        self.assertEqual(back['branchId'], branch['id'])
        await self.send_history(back['requestId'], branch, [], info=info)
        await expect(draft).to_have_value('Planning notes')
        await expect(page.get_by_role('tab', name='Implement')).to_have_attribute('aria-selected', 'true')

    async def test_planning_drawer_tracks_the_current_plan_and_start_restrictions(self):
        page = self.page
        branch = dict(self.session, id='b' * 32, title='Planning session')
        records = [dict(id='answer', role='assistant', content=[dict(type='text', text='Planning history')])]
        info = dict(implementation_view=True, discussion_id=self.session['id'])
        await self.send_history('open-planning', branch, records, info=info)
        draft = page.get_by_label('Planning draft', exact=True)
        await draft.fill('Unsent feedback')
        plan = page.locator('.live-plan')
        await expect(plan).to_have_count(0)

        def proposal(identity, title):
            return dict(id=identity, role='assistant', content=[dict(type='text', text=f'## {title}')],
                        implementation_plan=dict(steps=[dict(title=title)]))

        first = proposal('first', 'First proposal')
        info.update(implementation_plan_ready=False, implementation_plan=first)
        await self.emit(dict(type='session.updated', info=info))
        toggle = plan.get_by_role('button', name='Implementation plan', exact=True)
        await expect(toggle).to_have_attribute('aria-expanded', 'false')
        await expect(draft).to_be_focused()
        await toggle.click()
        await expect(plan.get_by_role('heading')).to_have_text('First proposal')
        start = plan.get_by_role('button', name='Implement', exact=True)
        await expect(start).to_be_disabled()
        info.update(implementation_plan_ready=True)
        await self.emit(dict(type='session.updated', info=info))
        await expect(start).to_be_enabled()
        await plan.get_by_text('Step by step', exact=True).click()
        await self.emit(dict(type='execution.preparing'))
        await expect(start).to_be_disabled()
        await expect(page.get_by_role('button', name='Cancel execution')).to_be_visible()

        revised = proposal('second', 'Revised proposal')
        info.update(implementation_plan=revised)
        reply = dict(id='reply', role='assistant', content=[dict(type='text', text='The revision is ready.')])
        followup = dict(id='followup', role='user', content=[dict(type='text', text='Explain step one.')])
        self.histories[branch['id']] = (branch, [*records, first, reply, revised, followup])
        await self.emit(dict(type='execution.completed', info=info))
        await expect(page.get_by_text('The revision is ready.', exact=True)).to_be_visible()
        await expect(page.locator('[data-message-id="reply"] + :has(> .live-plan) + [data-message-id="followup"]')).to_have_count(1)
        await expect(toggle).to_have_attribute('aria-expanded', 'false')
        await expect(page.get_by_text('First proposal', exact=True)).to_have_count(0)
        await expect(page.get_by_text('Revised proposal', exact=True)).to_have_count(0)
        await toggle.click()
        await expect(plan.get_by_role('heading')).to_have_text('Revised proposal')
        await expect(plan).to_have_count(1)
        await expect(plan.get_by_role('radio', name='Step by step', exact=True)).to_be_checked()
        await expect(start).to_be_enabled()
        await expect(draft).to_have_value('Unsent feedback')
        await self.emit(dict(type='session.updated', info=dict(info, implementation_archive=True)))
        await expect(start).to_be_disabled()
        await expect(plan.get_by_role('radio', name='Everything', exact=True)).to_be_disabled()
        await expect(draft).to_have_count(0)
        self.assertFalse(any(item['type'] in ('message.send', 'implementation.start') for item in self.requests))

    async def test_planning_and_discussion_keep_separate_drafts_and_selected_history(self):
        page = self.page
        parent = self.session
        parent_records = [{'id': 'parent-message', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Discussion history'}]}]
        self.history_records = parent_records
        await self.emit({'type': 'execution.completed'})
        await expect(page.get_by_text('Discussion history', exact=True)).to_be_visible()
        await page.get_by_label('Discussion draft', exact=True).fill('Unsent Discussion text')
        await page.get_by_label('Choose documents', exact=True).set_input_files(
            {'name': 'discussion.txt', 'mimeType': 'text/plain', 'buffer': b'Discussion attachment'})
        branch = {'id': 'b' * 32, 'title': 'Planning session', 'mode': 'sane'}
        records = [{'id': 'plan-message', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Planning history'}]}]
        self.histories = {parent['id']: (parent, parent_records), branch['id']: (branch, records)}
        info = {'implementation_view': True, 'discussion_id': parent['id']}
        await self.send_history('open-planning', branch, records, info=info)
        planning = page.get_by_label('Planning draft', exact=True)
        await expect(planning).to_have_value('')
        await expect(page.get_by_role('button', name='Remove discussion.txt', exact=True)).to_have_count(0)
        await planning.fill('Only the Planning text')
        await page.get_by_label('Choose documents', exact=True).set_input_files(
            {'name': 'planning.txt', 'mimeType': 'text/plain', 'buffer': b'Planning attachment'})
        await self.emit({'type': 'execution.preparing'})
        await page.get_by_role('tab', name='Discussion', exact=True).click()
        await expect(page.get_by_text('Discussion history', exact=True)).to_be_visible()
        await expect(planning).to_have_count(0)
        info.update(implementation_plan_ready=True, implementation_plan=dict(
            id='plan', role='assistant', content=[dict(type='text', text='## Planning result')]))
        await self.emit({'type': 'execution.completed', 'info': info})
        await expect(page.get_by_role('tab', name='Discussion', exact=True)).to_have_attribute('aria-selected', 'true')
        await expect(page.get_by_text('Discussion history', exact=True)).to_be_visible()
        await expect(page.get_by_text('Planning history', exact=True)).to_have_count(0)
        await expect(page.locator('.live-plan')).to_have_count(0)
        await expect(page.locator('#live-draft')).to_have_count(0)
        self.assertFalse(any(item['type'] == 'message.send' for item in self.requests))
        await page.get_by_role('tab', name='Implement', exact=True).click()
        await expect(planning).to_have_value('Only the Planning text')
        toggle = page.get_by_role('button', name='Implementation plan', exact=True)
        await expect(toggle).to_have_attribute('aria-expanded', 'false')
        await expect(page.get_by_role('button', name='Remove planning.txt', exact=True)).to_be_visible()
        await planning.press('Enter')
        sent = await self.next_request('message.send')
        self.assertIn('Only the Planning text', sent['text'])
        self.assertNotIn('retractable', sent)
        self.assertIn('Planning attachment', sent['text'])
        self.assertNotIn('Discussion', sent['text'])
        await self.emit({'type': 'request.failed', 'requestId': sent['requestId'], 'error': 'Keep the rejected Planning draft'})
        await page.get_by_role('tab', name='Discussion', exact=True).click()
        back = await self.next_request('implementation.view')
        await self.send_history(back['requestId'], parent, parent_records, info={})
        await expect(page.get_by_label('Discussion draft', exact=True)).to_have_value('Unsent Discussion text')
        await expect(page.get_by_role('button', name='Remove discussion.txt', exact=True)).to_be_visible()
        await expect(page.get_by_role('button', name='Remove planning.txt', exact=True)).to_have_count(0)
        await self.send_history('reopen-planning', branch, records, info=info)
        await expect(planning).to_have_value('Only the Planning text')
        await expect(toggle).to_have_attribute('aria-expanded', 'false')
        await toggle.click()
        await expect(page.locator('.live-plan h2')).to_have_text('Planning result')
        await expect(page.get_by_role('button', name='Remove planning.txt', exact=True)).to_be_visible()

    async def test_first_send_shows_a_centered_buoy_until_the_title_arrives(self):
        await self.emit({'type': 'session.reset', 'info': {}})
        await self.emit({'type': 'session.listed', 'sessions': []})
        conversations = self.page.locator('.recent-sessions')
        empty = conversations.get_by_text('No saved sessions')
        pending = conversations.get_by_role('status', name='Generating title')
        await expect(empty).to_be_visible()
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.fill('First message')
        await draft.press('Enter')
        first = await self.next_request('message.send')
        await expect(empty).to_have_count(0)
        await expect(pending).to_have_text('')
        await self.check_buoy(pending)
        row = await pending.bounding_box()
        buoy = await pending.locator('.loading-buoy').bounding_box()
        for axis, size in [('x', 'width'), ('y', 'height')]:
            self.assertAlmostEqual(buoy[axis] + buoy[size] / 2, row[axis] + row[size] / 2, delta=1)

        await self.emit({'type': 'request.failed', 'requestId': first['requestId'], 'error': 'Send rejected'})
        await expect(empty).to_be_visible()
        await expect(pending).to_have_count(0)
        await expect(draft).to_have_value('First message')
        await draft.press('Enter')
        retry = await self.next_request('message.send')
        await expect(pending).to_be_visible()
        await self.emit({'type': 'session.created', 'requestId': retry['requestId'], 'session': self.session})
        await expect(conversations.get_by_role('button', name=self.session['title'], exact=True)).to_be_visible()
        await expect(pending).to_have_count(0)

    async def test_new_chat_during_first_send(self):
        await self.emit({'type': 'session.reset', 'info': {}})
        await expect(self.page).to_have_title('New session · SOS')
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.fill('First message')
        await draft.press('Enter')
        send = await self.next_request('message.send')
        new = self.page.get_by_role('button', name='New session', exact=True)
        await new.click(timeout=2000)
        reset = await self.next_request('session.new')
        await self.emit({'type': 'session.created', 'requestId': send['requestId'], 'session': self.session})
        await expect(self.page.locator('.session-title')).to_have_text('New session')
        await expect(new).to_be_enabled()
        await self.emit({'type': 'session.reset', 'requestId': reset['requestId'], 'info': {}})
        await expect(self.page.locator('.chat-composer .mode-pill').first).to_be_enabled()
        await expect(self.page).to_have_title('New session · SOS')
        await expect(draft).to_have_value('')
        self.assertEqual([r for r in self.requests if r['type'] in ('message.send', 'session.new', 'execution.cancel')], [send, reset])

    async def test_rejected_first_send_stays_in_new_chat_after_switch(self):
        await self.emit({'type': 'session.reset', 'info': {}})
        await expect(self.page).to_have_title('New session · SOS')
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Rejected first message')
        await draft.press('Enter')
        send = await self.next_request('message.send')
        self.history_ready.clear()
        await self.page.locator('.recent-session').filter(has_text=self.session['title']).click(timeout=2000)
        await self.next_request('session.attach')
        await self.emit({'type': 'request.failed', 'requestId': send['requestId'], 'error': 'Send rejected'})
        self.history_ready.set()
        await expect(self.page).to_have_title('Bash prompt test · SOS')
        await expect(draft).to_have_value('')
        await self.page.get_by_role('button', name='New session', exact=True).click(timeout=2000)
        reset = await self.next_request('session.new')
        await self.emit({'type': 'session.reset', 'requestId': reset['requestId'], 'info': {}})
        await expect(draft).to_have_value('Rejected first message')
        self.assertEqual([r for r in self.requests if r['type'] == 'message.send'], [send])

    async def test_temporary_chat_is_opt_in_for_one_conversation(self):
        temporary = self.page.get_by_role('button', name='New temporary chat', exact=True)
        await expect(temporary).to_have_count(0)  # Older daemon without expiry support.
        info = {'temporary_chats': True}
        await self.emit({'type': 'execution.completed', 'info': info})
        await temporary.hover()
        await expect(self.page.get_by_role('tooltip')).to_have_text('New temporary chat')
        await temporary.click()
        reset = await self.next_request('session.new')
        self.assertTrue(reset['ephemeral'])
        await self.emit({'type': 'session.reset', 'requestId': reset['requestId'], 'info': dict(info, ephemeral=True)})
        pane = self.page.locator('.discussion-column > .reading-pane')
        indicator = pane.locator('.temporary-notice')
        await expect(indicator).to_contain_text('Temporary chat')
        await expect(indicator).to_contain_text('Auto-deletes after 30 seconds')
        await expect(indicator).to_be_in_viewport()
        self.session = dict(self.session, id='b' * 32, title='Short discussion', ephemeral=True)
        await self.emit({'type': 'session.created', 'session': self.session, 'info': dict(info, ephemeral=True)})
        await expect(self.page.locator('.recent-session').filter(has_text='Short discussion')).to_have_accessible_description('Temporary chat · Working')
        await self.emit({'type': 'provider.message_arrived', 'messages': [
            {'id': 'first', 'role': 'user', 'content': [{'type': 'text', 'text': 'First message'}]},
            {'id': 'long', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Reply.\n\n' * 60}]}]})
        await expect(indicator).not_to_be_in_viewport()
        await pane.evaluate('node => node.scrollTop = 0')
        await expect(indicator).to_be_in_viewport()
        first = pane.locator('[data-message-id="first"]')
        notice = await indicator.bounding_box()
        self.assertLessEqual(notice['y'] + notice['height'], (await first.bounding_box())['y'])
        await self.emit({'type': 'execution.completed', 'info': dict(info, ephemeral=True)})
        await self.page.get_by_role('button', name='New session', exact=True).click()
        reset = await self.next_request('session.new')
        self.assertNotIn('ephemeral', reset)
        await self.emit({'type': 'session.reset', 'requestId': reset['requestId'], 'info': info})
        await expect(indicator).to_have_count(0)
        await self.emit({'type': 'sessions.changed', 'sessions': [], 'catalogChanged': True})
        await expect(self.page.locator('.recent-session')).to_have_count(0)

    async def test_switch_during_message_preparation(self):
        await self.emit({'type': 'execution.completed'})
        await expect(self.page.get_by_role('button', name='Send', exact=True)).to_be_visible()
        other = dict(self.session, id='b' * 32, title='Another session')
        self.histories[other['id']] = (other, [])
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.click()
        await draft.fill('Keep working')
        await expect(self.page.get_by_role('button', name='Send', exact=True)).to_be_enabled()
        await draft.press('Enter')
        send = await self.next_request('message.send')
        await expect(self.page.get_by_role('status', name='Generating title')).to_have_count(0)
        await self.emit({'type': 'execution.preparing', 'requestId': send['requestId']})
        await self.emit({'type': 'session.listed', 'sessions': [self.session, other]})
        self.history_ready.clear()
        await self.page.locator('.recent-session').filter(has_text=other['title']).click(timeout=2000)
        switch = await self.next_request('session.attach')
        self.assertEqual(switch['sessionId'], other['id'])
        self.assertNotIn('steeringToken', switch)
        token = 'a' * 64
        await self.emit(dict(type='message.accepted', requestId=send['requestId'], session=self.session, steeringToken=token))
        self.history_ready.set()
        await expect(self.page).to_have_title('Another session · SOS')
        await expect(self.page.get_by_text('Keep working', exact=True)).to_have_count(0)
        self.assertFalse(any(item['type'] == 'execution.cancel' for item in self.requests))
        await self.page.locator('.recent-session').filter(has_text=self.session['title']).click()
        back = await self.next_request('session.attach')
        self.assertEqual((back['sessionId'], back['steeringToken']), (self.session['id'], token))
        self.assertNotIn(token, await self.page.evaluate('JSON.stringify([localStorage, sessionStorage])'))

    async def test_inline_quotes_from_draft_through_reopen(self):
        page = self.page
        await self.emit({'type': 'execution.completed'})
        await expect(page).to_have_title('Bash prompt test · SOS')
        draft = page.get_by_label('Discussion draft', exact=True)
        ink = draft.locator('+ .draft-ink')
        await draft.fill('Avant ')
        await draft.press_sequentially('"bonjour')
        await expect(ink.locator('.inline-quote')).to_have_text('"bonjour')
        await draft.press_sequentially('" après')
        await expect(ink.locator('.inline-quote')).to_have_text('"bonjour"')
        self.assertEqual(await draft.evaluate('e => e.selectionStart'), len('Avant "bonjour" après'))

        long_quote = '"' + 'words ' * 35 + 'end"'
        text = f'''Avant "bonjour" après
> {long_quote} and "draft
L'utilisateur dit 'c'est prêt'.'''
        closed = ['"bonjour"', long_quote, "'c'est prêt'"]
        await draft.fill(text)
        await draft.evaluate('e => e.setSelectionRange(6, 15)')
        await page.get_by_label('Choose documents', exact=True).set_input_files(
            {'name': 'test "A".txt', 'mimeType': 'text/plain', 'buffer': b'Attachment'})
        await expect(page.get_by_role('button', name='Remove test "A".txt', exact=True)).to_be_enabled()
        self.assertEqual(await draft.evaluate('e => e.value.slice(e.selectionStart, e.selectionEnd)'), '"bonjour"')
        await expect(ink).to_have_js_property('textContent', text)
        await expect(ink.locator('.inline-quote')).to_have_text([*closed[:2], '"draft', closed[2]])
        await expect(ink.locator('.inline-quote').first).to_have_css('color', 'rgb(233, 196, 106)')
        await expect(ink.locator('.quote-line')).to_have_css('background-color', 'rgb(37, 45, 56)')
        self.assertTrue(await ink.locator('.quote-line').evaluate('e => e.offsetHeight > parseFloat(getComputedStyle(e).lineHeight)'))
        await draft.press('Enter')
        request = await self.next_request('message.send')
        sent = text + '\n\nAttached document "test \\"A\\".txt":\nAttachment'
        self.assertEqual(request['text'], sent)
        message = page.locator('.user-message .plain-message')
        await expect(message.locator('.inline-quote')).to_have_text(closed)
        self.history_records = [
            {'id': 'user', 'role': 'user', 'content': [{'type': 'text', 'text': sent}]},
            {'id': 'assistant', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Reply "bonjour"'}]}]
        await self.emit({'type': 'message.accepted', 'requestId': request['requestId']})
        await self.emit({'type': 'harness.message_arrived', 'messages': self.history_records[:1]})
        await self.emit({'type': 'execution.completed'})
        await expect(page.get_by_text('Reply "bonjour"')).to_be_visible()
        await page.reload()
        await expect(page.get_by_text('Reply "bonjour"')).to_be_visible()
        await expect(page.locator('.conversation .inline-quote')).to_have_text(closed)
        await expect(message.locator('.inline-quote').first).to_have_css('color', 'rgb(233, 196, 106)')
        await expect(message.locator('.quote-line')).to_have_css('background-color', 'rgb(17, 20, 25)')
        self.assertEqual(await message.inner_text(), sent)


    async def test_first_message_acknowledgement_keeps_subsequent_typing(self):
        await self.emit({'type': 'session.reset', 'info': {}})
        await expect(self.page).to_have_title('New session · SOS')
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await expect(self.page.get_by_role('button', name='Send', exact=True)).to_be_disabled()
        await draft.fill('First message')
        await self.page.get_by_label('Choose documents', exact=True).set_input_files(
            {'name': 'first.txt', 'mimeType': 'text/plain', 'buffer': b'First attachment'})
        await expect(self.page.get_by_role('button', name='Remove first.txt', exact=True)).to_be_enabled()
        await draft.press('Enter')
        request = await self.next_request('message.send')
        sent = self.page.locator('.conversation .user-message').filter(has_text='First message')
        generating = self.page.get_by_label('Assistant generating', exact=True)
        await expect(draft).to_have_value('')
        await expect(sent).to_contain_text('First attachment')
        await expect(generating).to_be_visible()
        await expect(generating.locator('.live-activity')).to_contain_text('Activity · 0 steps • 0s')
        await draft.fill('Typed while awaiting acknowledgement')
        self.session = {'id': 'c' * 32}
        await self.emit({'type': 'session.created', 'requestId': request['requestId'], 'session': self.session})
        await expect(sent).to_have_count(1)
        await expect(generating).to_be_visible()
        record = {'id': 'saved-user', 'role': 'user', 'content': [{'type': 'text', 'text': request['text']}]}
        await self.emit({'type': 'harness.message_arrived', 'messages': [record]})
        await expect(self.page.locator('[data-message-id="saved-user"]')).to_be_visible()
        await expect(sent).to_have_count(1)
        await expect(generating).to_be_visible()
        await expect(generating.locator('.statistics')).to_have_text('1s')
        await self.check_buoy(generating)
        header = await generating.locator('.live-activity > button').element_handle()
        before = await header.bounding_box()
        slot = await generating.locator('.buoy-slot').bounding_box()
        label = await generating.locator('.activity-label').bounding_box()
        gap = slot['x'] - (label['x'] + label['width'])
        self.assertGreater(gap, 0)
        bullet = await generating.locator('.step-separator').bounding_box()
        self.assertEqual(bullet['x'] - (slot['x'] + slot['width']), gap)
        reasoning = {'id': 'thinking', 'role': 'assistant', 'content': [{'type': 'reasoning', 'text': 'Checking'}]}
        await self.emit({'type': 'harness.message_arrived', 'messages': [reasoning]})
        activity = self.page.locator('[data-message-id="thinking"]')
        await expect(activity.locator('.conversation-message > strong')).to_contain_text('Assistant')
        await expect(activity.locator('.conversation-message > strong')).to_have_css('font-size', '16px')
        await expect(activity.locator('.activity-label')).to_have_css('font-size', '15px')
        heading = await activity.locator('.conversation-message').bounding_box()
        self.assertEqual(heading['y'] + heading['height'], before['y'])
        letter_x = await activity.locator('.conversation-message > strong').evaluate('''node => {
            const range = document.createRange();
            range.selectNodeContents(node.lastChild);
            return range.getBoundingClientRect().left;
        }''')
        arrow = await activity.locator('.live-activity > button .disclosure-chevron path').bounding_box()
        self.assertAlmostEqual(arrow['x'], letter_x, delta=1)
        await self.check_buoy(activity.locator('.live-activity'))
        await expect(activity.locator('.live-activity')).to_contain_text(re.compile(r'1 step • [1-9]\d*s'))
        self.assertEqual(await header.bounding_box(), before)
        await expect(generating).to_have_count(0)
        read = {'id': 'reading', 'role': 'assistant', 'content': [
            {'type': 'tool_call', 'toolName': 'read', 'callId': 'read-file', 'arguments': {'filePath': 'README.md'}}]}
        await self.emit({'type': 'provider.message_arrived', 'messages': [read]})
        await expect(activity.locator('[data-kind="read"]')).to_be_visible()
        await expect(activity.locator('[data-kind="reasoning"]')).to_be_visible()
        indicators = await activity.locator('.activity-indicators').bounding_box()
        self.assertEqual(indicators['x'] - (slot['x'] + slot['width']), gap)
        separator = await activity.locator('.step-separator').bounding_box()
        steps = await activity.locator('.step-count').bounding_box()
        self.assertLess(indicators['x'] + indicators['width'], separator['x'])
        self.assertLess(separator['x'] + separator['width'], steps['x'])
        self.assertEqual(await activity.locator('.buoy-slot').bounding_box(), slot)
        self.assertEqual(await activity.locator('.activity-label').bounding_box(), label)
        await self.page.emulate_media(reduced_motion='reduce')
        await self.check_buoy(activity, moving=False)
        await self.page.emulate_media(reduced_motion='no-preference')
        await self.check_buoy(activity)
        reply = {'id': 'saved-reply', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'First answer'}]}
        self.history_records = [record, reasoning, read, reply]
        await self.emit({'type': 'execution.completed', 'messages': [reply]})
        await expect(self.page.locator('.conversation .loading-buoy')).to_have_count(0)
        await expect(self.page.locator('.conversation .buoy-slot')).to_have_count(0)
        await expect(self.page.locator('.conversation .activity-label + .activity-markers')).to_be_visible()
        await expect(self.page.locator('.conversation-message > strong').filter(has_text='Assistant')).to_have_count(1)
        await expect(self.page.get_by_text('First answer', exact=True)).to_be_visible()
        toggle = await self.page.locator('.conversation .live-activity > button').bounding_box()
        answer = await self.page.get_by_text('First answer', exact=True).bounding_box()
        self.assertAlmostEqual(toggle['y'] + toggle['height'], answer['y'], delta=1)
        await expect(draft).to_have_value('Typed while awaiting acknowledgement')
        await expect(self.page.get_by_role('button', name='Remove first.txt', exact=True)).to_have_count(0)
        self.assertIn('First attachment', request['text'])
        self.assertEqual(sum(item['type'] == 'message.send' for item in self.requests), 1)

    async def test_undo_send_restores_only_after_confirmation_including_pending_and_new_drafts(self):
        page = self.page
        await self.emit({'type': 'session.reset', 'info': {'message_queue': True}})
        await expect(page).to_have_title('New session · SOS')
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Initial request')
        await page.get_by_label('Choose documents', exact=True).set_input_files(
            {'name': 'request.txt', 'mimeType': 'text/plain', 'buffer': b'Some context'})
        await expect(page.get_by_label('Remove request.txt')).to_be_enabled()
        await draft.press('Enter')
        sent = await self.next_request('message.send')
        self.assertTrue(sent['retractable'])
        undo = page.get_by_role('button', name=re.compile(r'^Undo · [1-5]s$'))
        await expect(undo).to_have_count(0)
        await self.emit({'type': 'session.created', 'session': self.session, 'requestId': sent['requestId'], 'retractMs': 5000})
        await expect(undo).to_be_enabled()
        await self.emit({'type': 'harness.message_arrived', 'messages': [
            {'id': 'saved', 'role': 'user', 'content': [{'type': 'text', 'text': sent['text']}]}]})
        await expect(page.locator('[data-message-id="saved"]')).to_contain_text('Undo ·')
        await draft.fill('Another instruction')
        await page.get_by_label('Choose images', exact=True).set_input_files(
            {'name': 'more.png', 'mimeType': 'image/png', 'buffer': b'image'})
        await expect(page.get_by_label('Remove more.png')).to_be_enabled()
        await draft.press('Enter')
        queued = await self.next_request('message.queue')
        self.assertNotIn('retractable', queued)
        await self.emit({'type': 'message.queued', 'requestId': queued['requestId']})
        pending = page.get_by_label('Pending message', exact=True)
        await expect(pending).to_be_visible()
        await draft.fill('Still typing')
        await undo.click()
        request = await self.next_request('message.retract')
        self.assertEqual((request['sessionId'], request['afterRequestId']), (self.session['id'], sent['requestId']))
        await expect(draft).to_have_value('Still typing')
        await self.emit({'type': 'message.retracted', 'requestId': request['requestId'], 'sessionId': self.session['id'], 'messageId': 'saved'})
        await expect(draft).to_have_value('Initial request\nAnother instruction\nStill typing')
        for name in ('request.txt', 'more.png'):
            await expect(page.get_by_label('Remove ' + name)).to_be_enabled()
        await expect(pending).to_have_count(0)
        await expect(page.locator('[data-message-id="saved"]')).to_have_count(0)
        await expect(page.get_by_role('button', name='Send', exact=True)).to_be_enabled()

    async def test_undo_send_survives_fast_answer_but_not_deadline_or_observer_broadcast(self):
        page = self.page
        await page.clock.install()
        await self.emit({'type': 'execution.completed'})
        draft = page.get_by_label('Discussion draft', exact=True)
        toggle = page.get_by_role('switch', name='Slop mode', exact=True)
        await toggle.click()
        await expect(toggle).to_be_checked()
        await draft.fill('Quick question')
        await draft.press('Enter')
        sent = await self.next_request('message.send')
        self.assertTrue(sent['retractable'])
        self.assertEqual(sent['mode'], 'slop')
        await self.emit({'type': 'message.accepted', 'requestId': sent['requestId'], 'retractMs': 2900})
        self.history_records = [
            {'id': 'u', 'role': 'user', 'content': [{'type': 'text', 'text': sent['text']}]},
            {'id': 'a', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Quick answer'}]}]
        await self.emit({'type': 'harness.message_arrived', 'messages': self.history_records[:1]})
        await self.emit({'type': 'execution.completed'})
        await expect(page.get_by_text('Quick answer', exact=True)).to_be_visible()
        undo = page.get_by_role('button', name=re.compile(r'^Undo · [1-3]s$'))
        await expect(undo).to_be_enabled()
        await draft.fill('Keep this')
        await undo.click()
        request = await self.next_request('message.retract')
        await self.emit({'type': 'request.failed', 'requestId': request['requestId'], 'error': 'Withdrawal refused'})
        await expect(page.get_by_text('Withdrawal refused')).to_be_visible()
        await expect(draft).to_have_value('Keep this')
        await page.clock.fast_forward(3100)
        await expect(undo).to_have_count(0)
        await expect(page.get_by_text('Quick answer', exact=True)).to_be_visible()
        self.history_records = []
        await self.emit({'type': 'message.retracted', 'sessionId': self.session['id'], 'messageId': 'u'})
        await expect(page.get_by_text('Quick answer', exact=True)).to_have_count(0)
        await expect(draft).to_have_value('Keep this')

    async def test_late_queue_acknowledgement_cannot_restore_an_already_delivered_message(self):
        session = self.session['id']
        await self.emit(dict(type='message.accepted', session=self.session, turnRequestId='first', info=dict(message_queue=True)))
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Check this too')
        await draft.press('Enter')
        queued = await self.next_request('message.queue')
        self.assertEqual(queued['afterRequestId'], 'first')
        await self.emit(dict(type='message.queue_changed', sessionId=session))
        steer = dict(id='steer_1', role='user', content=[dict(type='text', text=queued['text'])])
        await self.emit(dict(type='harness.message_arrived', sessionId=session, messages=[steer]))
        await self.emit(dict(type='message.queued', sessionId=session, requestId=queued['requestId']))
        await expect(draft).to_have_value('')
        await expect(self.page.get_by_label('Pending message', exact=True)).to_have_count(0)
        await expect(self.page.locator('[data-message-id="steer_1"]')).to_contain_text(queued['text'])
        await draft.fill('One more')
        await draft.press('Enter')
        follow = await self.next_request('message.queue')
        self.assertEqual((follow['afterRequestId'], follow['previousQueueId'], follow['text']), ('first', '', 'One more'))
        await self.emit(dict(type='execution.completed', sessionId=session, continued=follow['requestId']))
        await self.emit(dict(type='message.queued', sessionId=session, requestId=follow['requestId']))
        await expect(draft).to_have_value('')
        await expect(self.page.get_by_label('Pending message', exact=True)).to_have_count(0)
        await expect(self.page.get_by_label('Cancel execution')).to_be_enabled()
        self.assertFalse(any(item['type'] == 'message.send' for item in self.requests))

    async def test_waits_follow_the_last_record_and_finish_independently(self):
        page = self.page
        history = page.get_by_role('region', name='Conversation history')
        labels = page.locator('.wait-label')
        cancel = page.get_by_role('button', name='Cancel execution')
        await self.emit(dict(type='harness.message_arrived', info=dict(model='test-model'), messages=[
            dict(id='earlier', role='assistant', content=[dict(type='text', text='Earlier messages.\n\n' * 40)]),
            dict(id='user', role='user', metadata=dict(mode='sane'), content=[dict(type='text', text='Run both checks.')])]))
        await expect(labels).to_have_count(0)
        statuses = ['Running search tests', 'Checking the web build']
        for index, status in enumerate(statuses):
            call = dict(type='tool_call', toolName='wait', callId=str(index), arguments=dict(status=status))
            await self.emit(dict(type='provider.message_arrived', messages=[
                dict(id=f'wait-{index}', role='assistant', content=[call])]))
            await expect(labels).to_have_text(statuses[:index + 1])
            await expect(labels.last).to_be_in_viewport()
        await expect(history.locator('.wait-label')).to_have_text(statuses)
        await expect(page.locator('.composer-notices .status-box')).to_have_count(0)
        await expect(history.locator('.live-activity .loading-buoy')).to_have_count(1)
        await page.emulate_media(reduced_motion='reduce')
        await expect(labels.first).to_have_css('animation-name', 'none')
        activity = history.locator('.live-activity')
        for expanded in (False, True):
            if expanded:
                await activity.locator('.activity-label').click()
                await expect(activity.locator('.activity-tool')).to_have_count(2)
            # Let the history follow the resized Activity before measuring the wait rows.
            await expect(labels.last).to_be_in_viewport(ratio=1)
            drawer = await activity.bounding_box()
            first, second = [await line.bounding_box() for line in await labels.all()]
            self.assertAlmostEqual(first['x'], (await activity.locator('.activity-label').bounding_box())['x'], delta=1)
            self.assertGreaterEqual(first['y'], drawer['y'] + drawer['height'])
            self.assertGreater(second['y'], first['y'])
        await activity.locator('.activity-label').click()
        await expect(activity.locator('.activity-tool')).to_have_count(0)
        await expect(labels.last).to_be_in_viewport(ratio=1)
        await self.emit(dict(type='harness.message_arrived', messages=[
            dict(id='moved', role='tool', content=[dict(type='tool_result', callId=str(i),
                 metadata=dict(background_job=f'job{i}')) for i in range(2)]),
            dict(id='steer_1', role='user', content=[dict(type='text', text='Which finishes first?')])]))
        await expect(history.get_by_text('Which finishes first?')).to_be_visible()
        await expect(history.locator('[data-message-id="steer_1"] + div .wait-label')).to_have_text(statuses)
        await expect(labels.last).to_be_in_viewport(ratio=1)
        await expect(history.locator('.message-footer')).to_be_in_viewport(ratio=1)
        await history.evaluate('node => node.scrollTop = 0')
        await expect(labels.first).not_to_be_in_viewport()
        await self.emit(dict(type='harness.message_arrived', messages=[dict(id='background_job1', role='system', content=[])]))
        await expect(labels).to_have_text([statuses[0]])
        await expect(labels.first).not_to_be_in_viewport()
        await expect(cancel).to_be_in_viewport()
        await cancel.click()
        await page.get_by_role('dialog', name='Confirm action').get_by_role('button', name='Continue').click()
        await self.next_request('execution.cancel')
        await self.emit(dict(type='execution.cancelled', sessionId=self.session['id']))
        await expect(page.locator('.wait-status')).to_have_count(0)

    async def test_job_wait_keeps_cancel_without_a_fixed_status(self):
        run = dict(id='run', agentName='Builder', sessionId=self.session['id'], parents=[], status='running')
        state = dict(flows=[], tasks=[], runs=[run], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        await self.emit(dict(type='provider.message_arrived', messages=[dict(id='wait', role='assistant', content=[
            dict(type='tool_call', toolName='wait', callId='job', arguments=dict(status='Checking build'))])]))
        cancel = self.page.get_by_role('button', name='Cancel execution')
        await expect(self.page.locator('.reading-pane .wait-label')).to_have_text('Checking build')
        await expect(cancel).to_be_enabled()
        await self.emit(dict(type='message.accepted', info=dict(agent_flows=True, flow_message_queue=True)))
        await expect(self.page.get_by_label('Job message', exact=True)).to_be_enabled()
        await expect(cancel).to_be_enabled()
        await expect(self.page.locator('.composer-notices .status-box')).to_have_count(0)

    async def test_waits_only_appear_in_the_active_substep_or_validation(self):
        calls = [dict(type='tool_call', toolName='wait', callId=key, arguments=dict(status=key)) for key in ('First', 'Second')]
        part = dict(started=True, diffs=[], activity=[dict(id='calls', role='assistant', content=calls)])
        self.implementation = dict(status='running', revision=1, work_step=0, work_substep=0,
            plan=dict(steps=[dict(title='Build', objective='Check changes', substeps=[dict(title='Run tests')])]),
            steps=[dict(whole=dict(complete=False), substeps=[part], validation=dict(started=False))])

        async def update():
            await self.emit(dict(type='implementation.updated', sessionId=self.session['id'],
                info=dict(implementation_view=True, implementation_execution=True), implementation=self.implementation))

        await update()
        await self.page.get_by_role('tab', name='Implement', exact=True).click()
        await expect(self.page.locator('.live-substep .wait-label')).to_have_text(['First', 'Second'])
        await expect(self.page.get_by_role('button', name='Cancel', exact=True)).to_be_enabled()
        part['activity'].append(dict(id='result', role='tool', content=[dict(type='tool_result', callId='Second', isError=True)]))
        await update()
        await expect(self.page.locator('.wait-label')).to_have_text(['First'])
        self.implementation['work_substep'] = 1
        self.implementation['steps'][0]['validation'] = part
        await update()
        await expect(self.page.locator('.technical-validation .wait-label')).to_have_text(['First'])
        await expect(self.page.locator('.wait-label')).to_have_count(1)
        self.implementation['status'] = 'interrupted'
        await update()
        await expect(self.page.locator('.wait-status')).to_have_count(0)

    async def test_steering_clears_pending_splits_activity_and_keeps_background_command_live(self):
        await self.check_background_completion(structured=True)

    async def test_legacy_background_completion_hides_opaque_output(self):
        await self.check_background_completion(structured=False)

    async def check_background_completion(self, *, structured):
        page = self.page
        await page.clock.install()
        session = self.session['id']
        await self.emit({'type': 'message.queue_changed', 'sessionId': session, 'queued': {'text': 'Please check', 'requestId': 'q'}})
        pending = page.get_by_label('Pending message', exact=True)
        await expect(pending).to_be_visible()
        call = {'id': 'tool', 'role': 'assistant', 'content': [{'type': 'tool_call', 'toolName': 'bash', 'callId': 'c',
                'arguments': {'mainCommand': 'pytest', 'command': 'pytest -v'}}]}
        await self.emit({'type': 'provider.message_arrived', 'sessionId': session, 'messages': [call]})
        await expect(page.locator('.live-activity')).to_contain_text('1 step')
        label = page.locator('.wait-label')
        await page.clock.fast_forward(15000)  # Approval time is not process time.
        await expect(label).to_have_count(0)
        await self.emit({'type': 'execution.command_slow', 'sessionId': session, 'callId': 'c'})
        await expect(label).to_have_text('Running pytest')
        await self.emit({'type': 'harness.message_arrived', 'sessionId': session, 'messages': [
            {'id': 'result', 'role': 'tool', 'content': [{'type': 'tool_result', 'callId': 'c', 'metadata': {'background_job': 'opaque-job'}}]}]})
        await self.emit({'type': 'message.queue_changed', 'sessionId': session})
        await expect(pending).to_have_count(0)
        await self.emit({'type': 'harness.message_arrived', 'sessionId': session, 'messages': [
            {'id': 'steer_1', 'role': 'user', 'content': [{'type': 'text', 'text': 'Please check'}]}]})
        await self.emit({'type': 'provider.message_arrived', 'messages': [
            {'id': 'after', 'role': 'assistant', 'content': [{'type': 'reasoning', 'text': 'Responding'}]}]})
        await expect(page.locator('.live-activity')).to_have_count(2)
        await expect(page.locator('[data-message-id="steer_1"]')).to_contain_text('Please check')
        await expect(label).to_have_text('Running pytest')
        completion = {'id': 'background_opaque-job', 'role': 'system', 'content': [{'type': 'text', 'text': 'Raw model-only output'}]}
        if structured:
            completion['background_result'] = {
                'callId': 'c', 'toolName': 'bash', 'arguments': call['content'][0]['arguments'], 'isError': False,
                'metadata': {'background_result': True, 'exit': 1, 'timedOut': False, 'truncated': False}}
        await self.emit({'type': 'harness.message_arrived', 'sessionId': session, 'messages': [completion]})
        await expect(label).to_have_count(0)
        await expect(page.get_by_text('Background command finished · pytest')).to_be_visible()
        await expect(page.get_by_text('Raw model-only output')).to_have_count(0)
        await self.emit({'type': 'provider.message_arrived', 'messages': [
            {'id': 'wait', 'role': 'assistant', 'content': [{'type': 'tool_call', 'toolName': 'wait', 'callId': 'wait',
             'arguments': {'status': 'Waiting for CI'}}]}]})
        await expect(label).to_have_text('Waiting for CI')
        await self.emit({'type': 'execution.completed'})
        await expect(label).to_have_count(0)
        self.assertFalse(any(item['type'] == 'message.send' for item in self.requests))

    async def test_flow_memory_graph_and_settings_share_only_the_agent_draft(self):
        page = self.page
        model = dict(provider='openai', model='first')
        build = dict(id='build', name='Build', mode='slop', memoryMode='off', selection=model, rules=[],
                     instructions='Code', criterion='Done', onSuccess='Ready', onFailure='Blocked')
        downstream = dict(rules=[dict(agentId='build', event='success')])
        review = dict(id='review', name='Review', mode='sane', instructions='Review', criterion='Done',
                      onSuccess='Ready', onFailure='Blocked', **downstream)
        validation = dict(id='check', name='Check', humanValidation=True, **downstream)
        switch = dict(id='router', name='Router', switchNode=True, **downstream,
                      conditions=[dict(id='code', name='Code', criterion='Code changed')])
        flow = dict(id='f', name='Delivery', stages=[[build, review, dict(review, id='test', name='Test'), validation, switch]])
        state = dict(flows=[flow], runs=[], tasks=[], queues=[], defaultMemoryMode='read_only')
        info = dict(agent_flows=True, flow_model_selection=True, flow_switch=True, flow_human_validation=True,
                    memoryMode='read_write')
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=info))
        await page.get_by_role('button', name='Delivery').click()
        edit = page.get_by_role('button', name='Edit flow')
        settings = page.get_by_role('dialog', name='Node settings')
        done = settings.get_by_role('button', name='Done')
        picker = page.get_by_role('dialog', name='Memory', exact=True)
        graph = page.get_by_role('group', name='Flow nodes')
        books = graph.get_by_role('button', name=re.compile('^Memory for '))
        build_book = graph.get_by_role('button', name='Memory for Build: Off')
        review_book = graph.get_by_role('button', name='Memory for Review: Read only')
        await edit.click()
        await expect(books).to_have_count(3)
        await expect(build_book.locator('svg.off')).to_be_visible()
        await expect(review_book.locator('svg')).to_have_css('color', DEPTH)
        await expect(review_book.locator('circle')).to_have_count(1)
        for name in ('Input', 'Check', 'Router'):
            await graph.get_by_role('button', name=name, exact=True).click()
            await expect(settings.get_by_text('Memory', exact=True)).to_have_count(0)
            await done.click()

        await graph.get_by_role('button', name='Success from Build').click()
        await review_book.click()
        await expect(picker).to_contain_text('New jobs for Review')
        await expect(picker).not_to_contain_text('chat')
        await expect(picker.get_by_role('button', name='Read only')).to_have_attribute('aria-pressed', 'true')
        await page.keyboard.press('Escape')
        await expect(review_book).to_be_focused()
        await expect(graph.get_by_role('button', name='Input of Review')).to_be_visible()
        await page.keyboard.press('Escape')
        await build_book.click()
        await picker.get_by_role('button', name='Read only').click()
        await graph.get_by_role('button', name='Build', exact=True).click()
        request = await self.next_request('reasoning.list')
        await self.emit(dict(type='reasoning.listed', requestId=request['requestId'], **model, levels=['high']))
        await expect(settings.get_by_role('slider', name='Thinking')).to_be_visible()
        await settings.get_by_role('button', name='Memory: Read only').click()
        await picker.get_by_role('button', name='Read & Write').click()
        await expect(settings.get_by_role('button', name='Memory: Read & Write')).to_be_visible()
        await done.click()
        await expect(graph.get_by_role('button', name='Memory for Build: Read & Write')).to_be_visible()
        await page.get_by_role('button', name='Cancel', exact=True).click()
        self.assertFalse(any(r['type'] in ('flow.save', 'memory.set') for r in self.requests))

        await edit.click()
        await page.set_viewport_size(dict(width=320, height=800))
        await graph.get_by_role('button', name='Switch to vertical layout').click()
        await build_book.click()
        await picker.get_by_role('button', name='Read & Write').click()
        await review_book.click()
        await picker.get_by_role('button', name='Read only').click()
        await page.get_by_role('button', name='Save flow').click()
        request = await self.next_request('flow.save')
        saved = request['flow'].copy()
        self.assertTrue(saved.pop('memorySupport'))
        entry, source, target, untouched, check, router = saved['stages'][0]
        for node in (entry, untouched, check, router):
            self.assertNotIn('memoryMode', node)
        self.assertEqual(source['memoryMode'], 'read_write')
        self.assertEqual(target['memoryMode'], 'read_only')
        self.assertEqual(target['rules'], review['rules'])
        self.assertFalse(any(r['type'] == 'memory.set' for r in self.requests))
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=2,
                             state=dict(state, flows=[saved], defaultMemoryMode='off'), info=info))
        await edit.click()
        await expect(review_book).to_be_visible()
        await expect(graph.get_by_role('button', name='Memory for Test: Off')).to_be_visible()
        pencil = graph.get_by_role('button', name='Memory for Build: Read & Write')
        await expect(pencil.locator('svg')).to_have_css('color', DEPTH)
        await expect(pencil.locator('circle')).to_have_count(0)
        await graph.get_by_role('button', name='Review', exact=True).click()
        await settings.get_by_role('button', name='Memory: Read only').click()
        await picker.get_by_role('button', name='Off', exact=True).click()
        await expect(settings.get_by_role('button', name='Memory: Off')).to_be_in_viewport()
        self.assertTrue(await settings.evaluate('dialog => dialog.scrollWidth <= dialog.clientWidth'))
        await done.click()
        await page.get_by_role('button', name='Save flow').click()
        updated = (await self.next_request('flow.save'))['flow']
        self.assertEqual(updated['stages'][0][2]['memoryMode'], 'off')

    async def test_flow_model_draft_inherits_resets_and_never_selects_for_chat(self):
        page = self.page
        agent = dict(id='build', name='Build', mode='sane', icon='bot', color='mist', rules=[], instructions='Build',
                     criterion='Done', onSuccess='Ready', onFailure='Blocked', policy='any', minimum=1,
                     notify=False, notifySuccess=False, notifyFailure=False)
        build_rule = dict(agentId='build', event='success', count=1, match='', required=False)
        other = dict(agent, id='review', name='Review', rules=[build_rule],
                     selection=dict(provider='openai', model='first', reasoning='high'))
        join = dict(agent, id='ship', name='Ship', rules=[build_rule, dict(build_rule, agentId='review')])
        state = dict(flows=[dict(id='f', name='Delivery', stages=[[agent, other, join]])], runs=[], tasks=[], queues=[])
        info = dict(agent_flows=True, provider='openai', model='chat', reasoning='low', reasoning_levels=['low'])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=info))
        await page.get_by_role('button', name='Delivery').click()
        edit = page.get_by_role('button', name='Edit flow')
        graph = page.get_by_role('group', name='Flow nodes')
        settings = page.get_by_role('dialog', name='Node settings')
        choice = settings.get_by_role('button', name='Select model')
        done = settings.get_by_role('button', name='Done', exact=True)
        save = page.get_by_role('button', name='Save flow')
        reset = settings.get_by_role('button', name='Reset')
        await edit.click()
        await graph.get_by_role('button', name='Build', exact=True).click()
        await expect(choice).to_have_count(0)
        info['flow_model_selection'] = True
        await self.emit(dict(type='flow.state', flowRevision=2, state=state, info=info))
        await expect(choice).to_have_text('Select model')
        await expect(reset).to_have_count(0)
        await done.click()
        await graph.get_by_role('button', name='Input', exact=True).click()
        await expect(choice).to_have_count(0)
        await done.click()

        async def choose(provider, budget, levels):
            await choice.click()
            request = await self.next_request('model.list')
            models = [dict(provider=p, model='first', max_context=65536) for p in ('openai', 'openrouter')]
            await self.emit(dict(type='model.listed', requestId=request['requestId'], models=models))
            catalog = page.get_by_role('dialog', name='Model catalog')
            await catalog.get_by_role('searchbox').fill(provider)
            await catalog.get_by_role('button', name='first').click()
            await catalog.get_by_role('spinbutton').fill(budget)
            await catalog.get_by_role('button', name='Select model').click()
            await respond(provider, levels)

        async def respond(provider, levels):
            request = await self.next_request('reasoning.list')
            self.assertEqual((request['provider'], request['model']), (provider, 'first'))
            await self.emit(dict(type='reasoning.listed', requestId=request['requestId'], provider=provider,
                                 model='first', levels=levels))

        await save.click()
        await expect(settings.get_by_label('Name', exact=True)).to_have_value('Build')
        await expect(choice).to_be_focused()
        await expect(choice).to_have_accessible_description('Model required')
        self.assertFalse(any(r['type'] == 'flow.save' for r in self.requests))
        await choose('openai', '48000', ['none', 'high'])
        await expect(reset).to_have_count(0)
        slider = settings.get_by_role('slider', name='Thinking')
        await expect(slider).to_have_attribute('aria-valuetext', 'Inherit from task')
        await slider.press('ArrowRight')
        await expect(slider).to_have_attribute('aria-valuetext', 'No reasoning')
        await expect(settings.get_by_text('No reasoning', exact=True)).to_be_visible()
        await slider.press('End')
        await expect(slider).to_have_attribute('aria-valuetext', 'high')
        await done.click()
        await graph.get_by_role('button', name='Ship', exact=True).click()
        await expect(choice).to_have_text('Same as input node')
        await expect(settings.get_by_text('Model required')).to_have_count(0)
        await done.click()
        await graph.get_by_role('button', name='Review', exact=True).click()
        await respond('openai', ['none', 'high'])
        await choose('openrouter', '', [])
        await expect(settings.get_by_text('No reasoning levels available.')).to_be_visible()
        await done.click()
        await save.click()
        await expect(settings.get_by_label('Name', exact=True)).to_have_value('Ship')
        await expect(choice).to_have_text('Select model')
        await expect(choice).to_have_accessible_description('Model required')
        self.assertFalse(any(r['type'] == 'flow.save' for r in self.requests))
        await choose('openai', '', [])
        await expect(reset).to_have_count(0)
        await done.click()
        await save.click()
        request = await self.next_request('flow.save')
        entry, build, review, ship = request['flow']['stages'][0]
        self.assertNotIn('selection', entry)
        self.assertEqual(build['mode'], 'sane')
        self.assertEqual(build['selection'], dict(provider='openai', model='first', contextLimit=48000, reasoning='high'))
        self.assertEqual(review['selection'], dict(provider='openrouter', model='first'))
        self.assertEqual(ship['selection'], dict(provider='openai', model='first'))
        state['flows'] = [request['flow']]
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=3, state=state))
        await edit.click()
        await graph.get_by_role('button', name='Build', exact=True).click()
        await respond('openai', ['none', 'high'])
        await expect(slider).to_have_attribute('aria-valuetext', 'high')
        await expect(reset).to_have_count(0)
        await done.click()
        await graph.get_by_role('button', name='Review', exact=True).click()
        await respond('openrouter', [])
        await reset.click()
        await expect(choice).to_have_text('Same as input node')
        await expect(slider).to_have_count(0)
        await done.click()
        await graph.get_by_role('button', name='Ship', exact=True).click()
        await respond('openai', [])
        await expect(choice).to_have_text('first')
        await reset.click()
        await expect(choice).to_have_text('Same as input node')
        await done.click()

        async def toggle_direct_input():
            await graph.get_by_role('button', name='Output from Input').click()
            await graph.get_by_role('button', name='Input of Ship').click()

        await toggle_direct_input()
        await save.click()
        await expect(settings.get_by_label('Name', exact=True)).to_have_value('Ship')
        await expect(choice).to_have_text('Select model')
        self.assertEqual(sum(r['type'] == 'flow.save' for r in self.requests), 1)
        await done.click()
        await toggle_direct_input()
        await save.click()
        request = await self.next_request('flow.save')
        _, root, review, ship = request['flow']['stages'][0]
        self.assertEqual(root['selection'], build['selection'])
        self.assertNotIn('selection', review)
        self.assertNotIn('selection', ship)
        state['flows'] = [request['flow']]
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=4, state=state))
        await edit.click()
        await graph.get_by_role('button', name='Ship', exact=True).click()
        await expect(choice).to_have_text('Same as input node')
        self.assertFalse(any(r['type'] in ('model.select', 'reasoning.set', 'mode.set') for r in self.requests))

    async def test_flow_job_model_uses_attached_info_live_and_after_flow_changes(self):
        page = self.page
        info = dict(agent_flows=True, provider='openai', model='org/original', reasoning='high')
        await self.emit(dict(type='message.accepted', sessionId=self.session['id'], info=info))
        ordinary = page.get_by_role('button', name='Select model')
        await expect(ordinary).to_contain_text('original')
        styles = '''node => [node.querySelector('.name'), node.querySelector('.thinking')].map(item => {
          const s = getComputedStyle(item); return [s.fontFamily, s.fontSize, s.fontWeight, s.color, s.lineHeight];
        })'''
        expected = await ordinary.evaluate(styles)
        agent = dict(id='a', name='Build', rules=[])
        run = dict(id='r', flowId='f', taskId='1', agentId='a', agentName='Build', sessionId=self.session['id'],
                   anchor='work', parents=[], status='running')
        state = dict(flows=[dict(id='f', name='Delivery', stages=[[agent]])], runs=[run], tasks=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state))
        label = page.get_by_role('group', name='Job model and thinking')
        await expect(label).to_contain_text('original')
        await expect(label.locator('.level')).to_have_text('high')
        await expect(ordinary).to_have_count(0)
        self.assertEqual(await label.evaluate(styles), expected)
        run['status'] = 'success'
        agent['selection'] = dict(provider='openrouter', model='new-model', reasoning='low')
        self.history_records = [dict(id='work', role='user', content=[dict(type='text', text='Build this')])]
        await self.emit(dict(type='execution.completed', info=info))
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await expect(page.get_by_text('Build this', exact=True)).to_be_visible()
        await self.send_history('chat', dict(self.session, id='b' * 32), [], info=dict(info, model='chat'))
        await expect(ordinary).to_contain_text('chat')
        await self.send_history('job', self.session, self.history_records, info=info)
        await expect(label).to_contain_text('original')
        await expect(label.locator('.level')).to_have_text('high')
        await expect(ordinary).to_have_count(0)
        bounds = await label.bounding_box()
        pane = await page.locator('.reading-pane').bounding_box()
        self.assertGreaterEqual(bounds['y'], pane['y'] + pane['height'] - 1)
        self.assertGreater(bounds['x'], pane['x'] + pane['width'] / 2)
        await self.send_history('legacy', self.session, self.history_records, info=dict(agent_flows=True))
        await expect(label).to_have_count(0)

    async def test_flow_editor_connects_inputs_without_moving_targets_until_the_second_click(self):
        page = self.page
        def agent(name, rules):
            return dict(id=name, name=name, icon='bot', color='mist', mode='slop', scope='task',
                        policy='all', minimum=1, rules=rules, instructions=name, criterion='Done',
                        onSuccess='Ready', onFailure='Blocked', notify=False, notifySuccess=False, notifyFailure=False)

        rule = dict(agentId='Build', event='success', count=1, match='', required=False)
        # Older daemons may still include a pause flag. Never display it or save it back.
        flow = dict(id='f', name='Delivery', paused=True,
                    stages=[[agent('Build', []), agent('Fix', [])], [agent('Review', [rule])]])
        run = dict(id='r', flowId='f', taskId='1', agentId='Review', agentName='Review', status='running', parents=[])
        state = dict(flows=[flow], runs=[run], tasks=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        await page.get_by_role('button', name='Delivery').click()
        graph = page.get_by_role('group', name='Flow nodes')
        await page.get_by_role('button', name='Show Build jobs').click()
        await expect(graph.locator('.loading-buoy')).to_have_count(1)
        await graph.get_by_role('button', name='Switch to vertical layout').click()
        await expect(page.get_by_role('button', name='Show Build jobs')).to_have_attribute('aria-pressed', 'true')
        await expect(page.get_by_role('button', name='Resume flow')).to_have_count(0)
        await expect(page.get_by_role('group', name='Flow activity').get_by_role('status')).to_have_accessible_name('0 running')
        await page.get_by_role('button', name='Edit flow').click()
        await expect(graph.locator('.loading-buoy')).to_have_count(1)
        await expect(graph.get_by_role('button', name=re.compile('^Memory for '))).to_have_count(0)

        def button(name):
            return graph.get_by_role('button', name=name, exact=True)

        await page.emulate_media(reduced_motion='reduce')
        await expect(button('Switch to vertical layout')).to_be_visible()
        await button('Output from Input').click()
        await button('Input of Fix').click()
        fix = button('Fix')
        before = await fix.bounding_box()
        await button('Failure from Review').click()
        await expect(graph.get_by_role('button', name=re.compile('^Input of '))).to_have_count(3)
        self.assertEqual(await fix.bounding_box(), before)
        await button('Input of Fix').click()
        self.assertGreater((await fix.bounding_box())['x'], (await button('Review').bounding_box())['x'])
        await page.set_viewport_size(dict(width=390, height=800))
        await button('Switch to vertical layout').click()
        for source, target in [('Success from Fix', 'Review'), ('Failure from Fix', 'Fix'),
                               ('Success from Fix', 'Fix'), ('Success from Fix', 'Fix')]:
            await button(source).click()
            await button(f'Input of {target}').click()
        await expect(page.get_by_role('dialog')).to_have_count(0)
        await page.get_by_role('button', name='Save flow').click()
        request = await self.next_request('flow.save')
        saved = request['flow']
        self.assertNotIn('paused', saved)
        self.assertNotIn('memorySupport', saved)
        self.assertTrue(saved['graph'])
        [nodes] = saved['stages']
        entry, build, fix, review = nodes
        self.assertTrue(all(node['scope'] == 'flow' for node in nodes))
        self.assertTrue(entry['input'])
        self.assertEqual(build['rules'], [dict(rule, agentId=entry['id'], event='input')])
        self.assertEqual(review['policy'], 'all')
        self.assertEqual(review['rules'], [rule, dict(rule, agentId='Fix')])
        self.assertEqual(fix['rules'], [dict(rule, agentId=source, event='failure') for source in ('Review', 'Fix')])
        self.assertNotIn('trigger', fix)
        state['flows'] = [saved]
        state['tasks'] = [dict(id='1', flowId='f', request='Ship changes', status='running')]
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=2, state=state))
        await expect(button('Input')).to_have_attribute('aria-pressed', 'true')
        await expect(page.get_by_text('#1 Ship changes', exact=True)).to_be_visible()
        await page.get_by_text('#1 Ship changes', exact=True).click()
        await expect(page.get_by_role('button', name='Jobs Review')).to_be_visible()
        await expect(page.get_by_text('All Jobs')).to_have_count(0)

    async def test_flow_switch_named_ports_and_minimal_editor(self):
        page = self.page
        agent = dict(id='impl', name='Implement', rules=[], instructions='Code', criterion='Done',
                     notify=False, notifySuccess=False, notifyFailure=False, minimum=1, policy='any',
                     onSuccess='Ready', onFailure='Blocked', mode='slop', selection=dict(provider='openai', model='first'))
        state = dict(flows=[dict(id='f', name='Delivery', stages=[[agent]])], runs=[], tasks=[], queues=[])
        info = dict(agent_flows=True, flow_model_selection=True, flow_triggers=True, flow_switch=True,
                    provider='openai', model='chat', reasoning='low')
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=info))
        await page.get_by_role('button', name='Delivery').click()
        edit = page.get_by_role('button', name='Edit flow')
        await edit.click()
        await page.get_by_role('button', name='Add node').click()
        await page.get_by_role('menuitem', name='Switch').click()
        settings = page.get_by_role('dialog', name='Node settings')
        done = settings.get_by_role('button', name='Done')
        add = settings.get_by_role('button', name='Increase conditions')
        slider = settings.get_by_role('slider', name='Thinking')
        router = dict(provider='openai', model='router')

        async def list_levels():
            request = await self.next_request('reasoning.list')
            self.assertEqual((request['provider'], request['model']), ('openai', 'router'))
            await self.emit(dict(type='reasoning.listed', requestId=request['requestId'], **router, levels=['high', 'xhigh']))

        await expect(slider).to_have_count(0)
        await expect(settings.get_by_role('button', name='Decrease conditions')).to_be_disabled()
        await expect(settings.get_by_role('button', name='Remove condition')).to_have_count(0)
        await settings.get_by_role('button', name='Select model').click()
        request = await self.next_request('model.list')
        await self.emit(dict(type='model.listed', requestId=request['requestId'], models=[dict(router, max_context=65536)]))
        catalog = page.get_by_role('dialog', name='Model catalog')
        await catalog.get_by_role('button', name='router').click()
        await expect(catalog).to_have_count(0)
        await expect(settings.get_by_role('button', name='Select model')).to_have_text('router')
        await list_levels()
        await expect(slider).to_have_attribute('aria-valuetext', 'Inherit from task')
        await slider.press('ArrowRight')
        await expect(slider).to_have_attribute('aria-valuetext', 'high')
        await expect(settings).not_to_contain_text(re.compile(r'Mode\b|Instructions|context|Push notifications|Inbox|When to trigger|Success|Failure'))
        names = ['Code', 'Tests', 'Documentation', 'Needs clarification']
        for i, name in enumerate(names, 1):
            if i > 1:
                await add.click()
            await expect(settings.locator('output')).to_have_text(f'{i}/4')
            row = settings.get_by_role('group', name=f'Condition {i}')
            await row.get_by_label('Name', exact=True).fill(name)
            await row.get_by_label('Satisfied when').fill(f'The task needs {name}.')
        await expect(add).to_be_disabled()
        await done.click()
        graph = page.get_by_role('group', name='Flow nodes')
        await expect(graph.get_by_role('button', name='Success from Switch')).to_have_count(0)
        await graph.get_by_role('button', name='Output from Input').click()
        await graph.get_by_role('button', name='Input of Switch').click()
        await page.set_viewport_size(dict(width=320, height=800))
        vertical = graph.get_by_role('button', name='Switch to vertical layout')
        horizontal = graph.get_by_role('button', name='Switch to horizontal layout')
        await expect(vertical).to_be_visible()
        for name in names + [names[-1]]:
            await graph.get_by_role('button', name=f'{name} from Switch').click()
            if name == 'Documentation':
                await vertical.click()
            await graph.get_by_role('button', name='Input of Implement').click()
        await expect(graph.locator('path.condition')).to_have_count(3)
        switch_card = graph.locator('.card').filter(has=page.get_by_role('button', name='Switch', exact=True))

        async def check_ports(axis):
            vertical = axis == 'top'
            await expect(graph.locator('.diagram.vertical')).to_have_count(int(vertical))
            await expect(switch_card.locator('.output.condition').first).to_have_css('color', FLOW_INFO)
            await expect(graph.locator('path.condition').first).to_have_css('stroke', FLOW_INFO)
            # Measure resting ports, not a dot still scaling after the last click.
            await page.mouse.move(0, 0)
            await page.wait_for_function('''() => [...document.querySelectorAll('.switch-node .dot')]
                .every(dot => getComputedStyle(dot).transform === 'none')''')
            size, inlet, ports = await switch_card.evaluate('''card => {
                const node = card.querySelector('.node').getBoundingClientRect();
                const center = dot => {
                    const rect = dot.getBoundingClientRect();
                    return [rect.x + rect.width / 2 - node.x, rect.y + rect.height / 2 - node.y];
                };
                return [[node.width, node.height], center(card.querySelector('.inlet .dot')),
                        Array.from(card.querySelectorAll('.output.condition .dot'), center)];
            }''')
            side = size[0]
            self.assertEqual(side, size[1])
            self.assertEqual(inlet, [side / 2, 0] if vertical else [0, side / 2])
            offsets = [side * (i + .5) / len(names) for i in range(len(names))]
            self.assertEqual(ports, [[pos, side] if vertical else [side, pos] for pos in offsets])

        await check_ports('top')
        await page.set_viewport_size(dict(width=1280, height=800))
        await check_ports('top')
        await horizontal.click()
        await check_ports('left')
        await page.set_viewport_size(dict(width=320, height=800))
        await check_ports('left')
        await graph.get_by_role('button', name='Implement', exact=True).click()
        await settings.get_by_role('button', name='Increase results from Switch / Tests').click()
        await settings.get_by_role('button', name='Remove condition: Switch / Documentation').click()
        restore = settings.get_by_role('button', name='Add condition')
        await restore.click()
        await expect(settings.get_by_role('menuitem')).to_have_text(['Switch / Documentation'])
        await settings.get_by_role('menuitem').click()
        await expect(restore).to_have_count(0)
        await done.click()
        save = page.get_by_role('button', name='Save flow')
        await save.click()
        request = await self.next_request('flow.save')
        flow = request['flow']
        self.assertTrue(flow['switchSupport'])
        _, target, switch = flow['stages'][0]
        self.assertTrue(switch['switchNode'])
        self.assertNotIn('trigger', switch)
        self.assertEqual(switch['selection'], dict(router, reasoning='high'))
        ids = [row['id'] for row in switch['conditions']]
        self.assertEqual([row['conditionId'] for row in target['trigger']['children']], ids[:3])
        self.assertEqual(target['trigger']['children'][1]['count'], 2)
        state['flows'] = [flow]
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=2, state=state, info=info))
        await edit.click()
        await graph.get_by_role('button', name='Switch', exact=True).click()
        await list_levels()
        await expect(slider).to_have_attribute('aria-valuetext', 'high')
        await slider.press('Home')
        await expect(slider).to_have_attribute('aria-valuetext', 'Inherit from task')
        await done.click()
        await save.click()
        request = await self.next_request('flow.save')
        self.assertEqual(request['flow']['stages'][0][-1]['selection'], router)
        self.assertFalse(any(r['type'] in ('model.select', 'reasoning.set') for r in self.requests))
        state['flows'] = [request['flow']]
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=3, state=state, info=info))
        await edit.click()
        await graph.get_by_role('button', name='Switch', exact=True).click()
        await settings.get_by_role('button', name='Remove node').click()
        await save.click()
        saved = (await self.next_request('flow.save'))['flow']
        self.assertTrue(saved['switchSupport'])
        self.assertEqual(saved['stages'][0][1]['trigger']['children'], [])

    async def test_flow_previous_context_uses_ordered_contributions_without_repeating_inputs(self):
        task = dict(id='1', request='Review changes')
        router = dict(id='route', agentName='Areas', switchNode=True, parents=[], status='success', output='Tests matched.')
        decision = dict(id='check', agentName='Sign-off', humanValidation=True, parents=[], status='success',
                        output='Legacy copy of earlier results')
        run = dict(id='review', agentName='Review', taskId='1', sessionId=self.session['id'], anchor='work',
                   parents=['route'], status='failure', output='Needs tests.', previousContext=['build', 'check', 'route'])
        state = dict(flows=[], tasks=[task], runs=[router, decision, run], queues=[], contextOutputs={
            'build': dict(agentName='Builder', status='failure', output='Missing **tests**. <img src=x>'),
            'check': dict(agentName='Sign-off', status='success', humanValidation=True, output='Looks fine.'),
        })
        self.history_records = [dict(id='work', role='user', content=[dict(type='text', text='Internal prompt')]),
                                dict(id='result', role='assistant', metadata=dict(flow_success=False),
                                     content=[dict(type='text', text=run['output'])])]
        await self.emit(dict(type='execution.completed', info=dict(agent_flows=True)))
        await self.emit(dict(type='flow.state', flowRevision=1, state=state))
        history = self.page.get_by_role('region', name='Conversation history')
        previous = history.get_by_role('button', name='Previous context', exact=True)
        await expect(previous).to_have_attribute('aria-expanded', 'false')
        await expect(history).to_contain_text(re.compile(r'Previous context.*SOS · New work.*Review changes.*Failure.*Needs tests\.', re.S))
        await expect(history).not_to_contain_text(re.compile('Legacy copy|Tests matched|Looks fine|Internal prompt'))
        await previous.click()
        await expect(history).to_contain_text(re.compile(
            r'Builder · Failure.*Missing tests.*Sign-off · Approved.*Looks fine.*Areas · Evaluated.*Tests matched.*SOS · New work', re.S))
        context = history.locator('.flow-input')
        await expect(context.get_by_text('Failure', exact=True)).to_have_css('color', FLOW_FAILURE)
        await expect(context.get_by_text('Approved', exact=True)).to_have_css('color', FLOW_SUCCESS)
        await expect(context.get_by_text('Evaluated', exact=True)).not_to_have_css('color', FLOW_SUCCESS)
        await expect(history.locator('.flow-input p strong')).to_have_text('tests')
        await expect(history.locator('.flow-input img')).to_have_count(0)
        await expect(history.get_by_text('Tests matched.', exact=True)).to_have_count(1)
        await expect(history).not_to_contain_text(re.compile('Legacy copy|Original task|Model Output'))
        run['previousContext'] = []
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await expect(previous).to_have_count(0)
        await expect(history.locator('.flow-input')).to_have_count(0)

    async def expect_job_tabs(self, total, *tabs, selected=0):
        panel = self.page.get_by_role('region', name='Flow', exact=True)
        header = panel.get_by_role('group', name='Flow activity')
        await expect(header.get_by_role('heading')).to_have_accessible_name(f'Jobs {total}')
        bar = panel.get_by_role('tablist', name='Jobs', exact=True)
        await expect(bar.get_by_role('tab')).to_have_text([*tabs, f'All {total}'])
        await expect(bar.get_by_role('tab', selected=True)).to_have_accessible_name(tabs[selected])
        await expect(panel.get_by_role('tabpanel')).to_have_accessible_name(tabs[selected])

    async def test_flow_switch_tabs_follow_condition_ids_across_live_edits(self):
        page = self.page
        tests = dict(id='b', name='Tests', criterion='Needs tests')
        docs = dict(id='a', name='Docs', criterion='Needs docs')
        mobile = dict(id='mobile', name='Mobile', criterion='Mobile changes')
        backend = dict(id='backend', name='Backend', criterion='Backend changes')
        switch = dict(id='s', name='Areas', rules=[], switchNode=True, conditions=[tests, mobile, docs, backend])
        flow = dict(id='f', name='Delivery', stages=[[switch]])

        def result(condition, matched):
            return dict(id=condition['id'], name=condition['name'], satisfied=matched, reason='Evaluation')

        runs = [dict(id=str(n), flowId='f', taskId='1', agentId='s', agentName='Areas', runNumber=n,
                     sessionId=f's{n}', parents=[], status='success', switchNode=True,
                     results=[result(tests, match_tests), result(mobile, False), result(docs, match_docs), result(backend, False)])
                for n, (match_tests, match_docs) in enumerate([(False, True), (True, True), (False, False)], 1)]
        active = dict(runs[0], id='4', runNumber=4, status='running', results=[], sessionId='s4')
        state = dict(flows=[flow], runs=[*runs, active], tasks=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True, flow_switch=True)))
        await page.get_by_role('button', name='Delivery').click()
        await page.get_by_role('button', name='Show Areas jobs').click()
        jobs = page.locator('.row .run')
        await page.set_viewport_size(dict(width=360, height=800))
        await self.expect_job_tabs(4, 'Running 1', 'Tests 1', 'Mobile 0', 'Docs 2', 'Backend 0')
        bar = page.get_by_role('tablist', name='Jobs')
        self.assertTrue(await bar.evaluate('bar => bar.scrollWidth <= bar.clientWidth'))
        await expect(bar.get_by_role('tab', name='All 4')).to_be_in_viewport()
        await expect(jobs).to_have_text([re.compile('#4')])
        await page.get_by_role('tab', name='Tests 1').click()
        await expect(jobs).to_have_text([re.compile('#2')])
        await expect(jobs.get_by_text('Evaluated', exact=True)).not_to_have_css('color', FLOW_SUCCESS)
        await expect(page.get_by_role('tab', name='Tests 1')).to_have_css('color', 'rgb(230, 237, 243)')
        await expect(jobs.locator('.job-flag')).to_have_count(0)
        await page.get_by_role('tab', name='Docs 2').click()
        await expect(jobs).to_have_text([re.compile('#2'), re.compile('#1')])

        # A renamed, reordered condition keeps its selection and matches frozen results by ID.
        switch['conditions'] = [dict(docs, name='Guides'), tests]
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await self.expect_job_tabs(4, 'Running 1', 'Guides 2', 'Tests 1', selected=1)
        active.update(status='success', results=[result(tests, False), result(mobile, False), result(docs, True), result(backend, False)])
        await self.emit(dict(type='flow.state', flowRevision=3, state=state))
        await self.expect_job_tabs(4, 'Running 0', 'Guides 3', 'Tests 1', selected=1)
        await expect(jobs).to_have_text([re.compile('#4'), re.compile('#2'), re.compile('#1')])

        switch['conditions'] = [tests]
        await self.emit(dict(type='flow.state', flowRevision=4, state=state))
        await self.expect_job_tabs(4, 'Running 0', 'Tests 1')
        await expect(page.get_by_text('No jobs in this tab.', exact=True)).to_be_visible()
        await page.get_by_role('tab', name='All 4').click()
        # No match (#3), deleted-only matches (#1 and #4) and multiple matches (#2) each occur once.
        await expect(jobs).to_have_text([re.compile(f'#{n}') for n in (4, 3, 2, 1)])

    async def test_flow_switch_reevaluates_all_conditions_in_the_same_job(self):
        page = self.page
        initial = [dict(id='web', name='Web', satisfied=False, reason='No browser changes.'),
                   dict(id='app', name='Mobile', satisfied=False, reason='No mobile changes.')]
        switch = dict(id='s', name='Switch', rules=[], switchNode=True,
                      conditions=[dict(id=r['id'], name=r['name']) for r in initial])
        task = dict(id='9', flowId='f', request='Update draft recovery.', status='success')
        run = dict(id='r', flowId='f', taskId='9', agentId='s', agentName='Switch', runNumber=1, flowVersion=3,
                   sessionId='evaluation', anchor='work', parents=[], status='success', switchNode=True, results=initial,
                   output='No matches', canReevaluate=True, switchActivation='first:opaque')
        state = dict(flows=[dict(id='f', name='Delivery', stages=[[switch]])], runs=[run], tasks=[task], queues=[])
        records = [dict(id='work', role='user', content=[dict(type='text', text='Internal instructions')]),
                   dict(id='reply', role='assistant', content=[dict(type='text', text='Raw reply')])]
        self.histories['evaluation'] = (dict(self.session, id='evaluation'), records)
        self.attach_info = dict(agent_flows=True, flow_switch=True, flow_message_queue=True, model='router', reasoning='high')
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=self.attach_info))
        await page.get_by_role('button', name='Delivery').click()
        await page.get_by_role('button', name='Show Switch jobs').click()
        await page.get_by_role('tab', name='All 1', exact=True).click()
        await page.get_by_role('button', name=re.compile('Switch .*Evaluated')).click()
        discussion = page.locator('.conversation')
        messages = discussion.locator('.plain-message')
        history = [task['request'], 'Web · Not satisfied No browser changes.', 'Mobile · Not satisfied No mobile changes.']
        await expect(messages).to_have_text(history, use_inner_text=True)
        await expect(page.locator('.run-target')).to_contain_text('Switch #1')
        await expect(page.locator('.run-composer')).to_contain_text('Same job')
        await expect(page.get_by_role('group', name='Job model and thinking')).to_contain_text('router')
        draft = page.get_by_placeholder('Message Switch to re-evaluate all conditions')
        send = page.get_by_role('button', name='Re-evaluate Switch', exact=True)
        await draft.fill('  ')
        await expect(send).to_be_disabled()
        text = 'Restore drafts on web and mobile.'
        await draft.fill(text)
        await send.evaluate('button => { button.click(); button.click(); }')
        request = await self.next_request('flow.resume')
        self.assertEqual(request, dict(type='flow.resume', requestId=request['requestId'], runId='r',
                                       sessionId='evaluation', text=text, switchActivation='first:opaque'))
        await expect(draft).to_have_count(0)
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Retry this Switch.'))
        await expect(page.get_by_role('alert').filter(has_text='Retry this Switch.')).to_be_visible()
        await expect(draft).to_have_value(text)
        await draft.press('Enter')
        retry = await self.next_request('flow.resume')
        self.assertEqual(retry, dict(request, requestId=retry['requestId']))
        await self.emit(dict(type='message.accepted', requestId=retry['requestId'], sessionId='evaluation'))
        records.append(dict(id='followup', role='user', content=[dict(type='text', text=text)]))
        await self.emit(dict(type='harness.message_arrived', sessionId='evaluation', messages=records[-1:]))
        past = [dict(id='first:opaque', status='success', output=run['output'], results=initial)]
        run.update(status='running', switchActivation='second', switchMessage=text, switchHistory=past, results=[], output='')
        del run['canReevaluate']
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await expect(discussion).to_contain_text('Switch · Running')
        await expect(messages).to_have_text(history + [text], use_inner_text=True)
        await expect(page.get_by_text('Evaluating conditions…')).to_be_visible()
        await expect(page.get_by_role('button', name='Cancel execution')).to_be_enabled()
        await expect(page.locator('.run-composer')).to_have_count(0)
        matched = [dict(initial[0], satisfied=True, reason='Restore drafts in the browser.'),
                   dict(initial[1], satisfied=True, reason='Restore drafts in the mobile app.')]
        run.update(status='success', canReevaluate=True, output='Both matched', results=matched)
        await self.emit(dict(type='flow.state', flowRevision=3, state=state))
        await self.emit(dict(type='execution.completed', sessionId='evaluation'))
        history += [text, 'Web · Satisfied Restore drafts in the browser.', 'Mobile · Satisfied Restore drafts in the mobile app.']
        await expect(messages).to_have_text(history, use_inner_text=True)
        await expect(draft).to_have_value('')
        correction = '  /new is literal\nCorrection: mobile only.  '
        await draft.fill(correction)
        await send.click()
        followup = await self.next_request('flow.resume')
        self.assertEqual(followup, dict(request, requestId=followup['requestId'], text=correction, switchActivation='second'))
        await self.emit(dict(type='message.accepted', requestId=followup['requestId'], sessionId='evaluation'))
        records.append(dict(id='correction', role='user', content=[dict(type='text', text=correction)]))
        # A fast execution can finish before any refresh updates the accepted activation.
        await self.emit(dict(type='execution.completed', sessionId='evaluation'))
        await expect(page.get_by_role('button', name='Cancel execution')).to_have_count(0)
        await expect(draft).to_have_count(0)
        past.append(dict(id='second', message=text, status='success', output=run['output'], results=matched))
        run.update(switchActivation='third', switchMessage=correction, output='Mobile only',
                   results=[dict(initial[0], reason='Web excluded.'), dict(matched[1], reason='Mobile in scope.')])
        await self.emit(dict(type='flow.state', flowRevision=4, state=state))
        history += [correction, 'Web · Not satisfied Web excluded.', 'Mobile · Satisfied Mobile in scope.']
        await expect(messages).to_have_text(history, use_inner_text=True)
        await expect(draft).to_have_value('')
        await expect(discussion.get_by_text('Switch · Evaluated', exact=True)).to_have_count(3)
        await expect(discussion).not_to_contain_text(re.compile('Raw reply|Internal instructions|Both matched'))
        await page.get_by_role('button', name='Back to flow').click()
        await page.get_by_role('button', name='Show Switch jobs').click()
        await expect(page.get_by_role('tab', name='Web 0', exact=True)).to_be_visible()
        await expect(page.get_by_role('tab', name='Mobile 1', exact=True)).to_be_visible()
        await page.get_by_role('tab', name='All 1', exact=True).click()
        await page.get_by_role('button', name=re.compile('Switch .*Evaluated')).click()
        await expect(messages).to_have_text(history, use_inner_text=True)
        self.assertEqual([r for r in self.requests if r['type'] in ('message.send', 'message.queue', 'flow.resume', 'session.new')],
                         [request, retry, followup])

    async def test_flow_switch_pending_results_resolve_each_activation_of_one_job(self):
        page = self.page
        switch = dict(id='s', name='Switch', rules=[], switchNode=True, conditions=[dict(id='app', name='Mobile')])
        ship = dict(id='ship', name='Ship', rules=[dict(agentId='s', event='condition', conditionId='app')])
        result = dict(id='app', name='Mobile', satisfied=True, reason='Earlier match.')
        prior = dict(id='job', status='success', output='First', results=[result])
        run = dict(id='job', flowId='f', taskId='9', agentId='s', agentName='Switch', runNumber=1, parents=[],
                   sessionId='evaluation', anchor='work', status='success', switchNode=True, switchActivation='next',
                   switchMessage='Clarification.', switchHistory=[prior], output='Second', results=[dict(result, reason='Latest match.')])
        trigger = dict(op='and', satisfied=False, children=[dict(ship['rules'][0], name='Switch', conditionName='Mobile',
                                                               count=3, received=2, satisfied=False)])
        batch = dict(flowId='f', agentId='ship', agentName='Ship', provider='local', version=1, taskId='',
                     runIds=['job', 'next'], trigger=trigger, canTrigger=True)
        state = dict(flows=[dict(id='f', name='Delivery', stages=[[switch, ship]])], runs=[run], tasks=[], queues=[], batches=[batch])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state,
                             info=dict(agent_flows=True, flow_switch=True, flow_triggers=True)))
        await page.get_by_role('button', name='Delivery').click()
        await page.get_by_role('button', name='Show Ship jobs').click()
        outputs = page.locator('.pending-job .ds-disclosure-toggle')
        await expect(outputs).to_have_count(2)
        await outputs.first.click()
        await outputs.last.click()
        await expect(page.locator('.pending-job .plain-message')).to_contain_text(['Earlier match.', 'Latest match.'])
        await page.get_by_role('button', name='Trigger now with 2 results').click()
        await page.get_by_role('button', name='Trigger now', exact=True).click()
        self.assertEqual((await self.next_request('flow.trigger'))['runIds'], ['job', 'next'])

    async def test_flow_switch_history_shows_frozen_facts_not_the_provider_reply(self):
        page = self.page
        switch = dict(id='s', name='Switch', rules=[], switchNode=True,
                      conditions=[dict(id='x', name='Renamed', criterion='New criterion')])
        task = dict(id='9', flowId='f', request='Classify this task', status='success')
        run = dict(id='r', flowId='f', taskId='9', agentId='s', agentName='Switch', runNumber=42,
                   sessionId='evaluation', anchor='work', parents=[], previousContext=['deleted'], status='success', switchNode=True, results=[
                       dict(id='x', name='Tests', satisfied=True, reason='The request specifies unit tests.'),
                       dict(id='z', name='Code', satisfied=True, reason='The task requires code.'),
                       dict(id='y', name='Docs', satisfied=False, reason='No documentation was requested.')])
        child = dict(id='child', flowId='f', taskId='9', agentId='agent', agentName='Review', runNumber=3,
                     sessionId='review', anchor='review-input', parents=['r'], status='success',
                     conditionSources=[dict(runId='r', conditionId='x', name='Tests')])
        state = dict(flows=[dict(id='f', name='Delivery', stages=[[switch]])], runs=[run, child], tasks=[task], queues=[],
                     contextOutputs=dict(deleted=dict(agentName='Plan', status='success', output='Review all areas.')))
        records = [dict(id='work', role='user', content=[dict(type='text', text='Internal instructions')]),
                   dict(id='reply', role='assistant', content=[dict(type='text', text='Raw provider reply')])]
        self.histories['evaluation'] = (dict(self.session, id='evaluation'), records)
        self.histories['review'] = (dict(self.session, id='review'), [dict(records[0], id='review-input')])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True, flow_switch=True)))
        await page.get_by_role('button', name='Delivery').click()
        await page.get_by_role('button', name='Show Switch jobs').click()
        await page.get_by_role('tab', name='Renamed 1', exact=True).click()
        await page.get_by_role('button', name=re.compile('Switch .*Evaluated')).click()
        discussion = page.locator('.conversation')
        await expect(discussion).to_contain_text('Tests · Satisfied')
        await expect(page.locator('.run-composer')).to_have_count(0)
        await expect(discussion).to_contain_text('Docs · Not satisfied')
        await expect(discussion).to_contain_text('No documentation was requested.')
        await expect(discussion).not_to_contain_text(re.compile('Raw provider reply|Internal instructions|Renamed|Success'))
        previous = page.get_by_role('button', name='Previous context')
        await expect(previous).to_have_attribute('aria-expanded', 'false')
        await previous.click()
        await expect(page.get_by_text('Review all areas.', exact=True)).to_be_visible()
        await self.send_history('job', *self.histories['evaluation'],
                                info=dict(agent_flows=True, flow_switch=True, discussion_id='evaluation',
                                          provider='openai', model='router', reasoning='high'))
        label = page.get_by_role('group', name='Job model and thinking')
        await expect(label).to_contain_text('router')
        await expect(label.locator('.level')).to_have_text('high')
        triggers = page.get_by_role('button', name='Triggers', exact=True)
        await triggers.click()
        await page.get_by_role('menuitem', name='Review #3 / Tests · success', exact=True).click()
        await expect(discussion.locator('.flow-input > strong')).to_have_text('Switch #42 / Tests')
        await expect(previous).to_have_count(0)
        await triggers.click()
        await page.get_by_role('menuitem', name='Switch #42 / Tests · Evaluated', exact=True).click()
        await expect(discussion).to_contain_text('Switch · Evaluated')
        await expect(previous).to_have_attribute('aria-expanded', 'false')
        for revision, status, message in [(2, 'cancelled', 'Switch evaluation cancelled.'),
                                          (3, 'error', 'Invalid or incomplete Switch evaluation.')]:
            run.update(status=status, output=message, results=[])
            await self.emit(dict(type='flow.state', flowRevision=revision, state=state))
            await expect(page.get_by_text(message, exact=True)).to_be_visible()
            await expect(discussion).not_to_contain_text('Raw provider reply')
            await expect(page.locator('.run-composer')).to_have_count(0)
        run.update(canReevaluate=True, canResume=True)
        await self.emit(dict(type='flow.state', flowRevision=4, state=state))
        await expect(page.locator('.run-composer')).to_have_count(0)
        run.update(switchActivation='opaque', status='cancelled')
        await self.emit(dict(type='flow.state', flowRevision=5, state=state))
        await expect(page.get_by_role('button', name='Re-evaluate Switch')).to_be_visible()
        run.update(status='error')
        await self.emit(dict(type='flow.state', flowRevision=6, state=state))
        await expect(discussion).to_contain_text('Switch · Error')
        await expect(page.get_by_role('button', name='Re-evaluate Switch')).to_be_visible()
        await expect(page.get_by_role('button', name='Resume', exact=True)).to_have_count(0)

    async def test_flow_editor_defaults_failure_only_for_new_agents_and_keeps_each_opt_out(self):
        page = self.page
        state = dict(flows=[], runs=[], tasks=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        graph = page.get_by_role('group', name='Flow nodes')
        settings = page.get_by_role('dialog', name='Node settings')
        done = settings.get_by_role('button', name='Done')
        push = settings.get_by_role('group', name='Push notifications')
        inbox = settings.get_by_role('group', name='Receive in Inbox')

        async def save_and_reopen(revision):
            await page.get_by_role('button', name='Save flow').click()
            request = await self.next_request('flow.save')
            state['flows'] = [dict(request['flow'], id='f')]
            await self.emit(dict(type='flow.state', requestId=request['requestId'], flowId='f',
                                 flowRevision=revision, state=state))
            await page.get_by_role('button', name='Edit flow').click()

        await page.get_by_role('button', name='New flow').click()
        await page.get_by_label('Flow name', exact=True).fill('Delivery')
        await graph.get_by_role('button', name='New agent', exact=True).click()
        for channel in (push, inbox):
            await expect(channel.get_by_label('Running')).not_to_be_checked()
            await expect(channel.get_by_label('Success')).not_to_be_checked()
            await expect(channel.get_by_label('Failure')).to_be_checked()
        await settings.get_by_label('Name', exact=True).fill('Build')
        await settings.get_by_label('Instructions', exact=True).fill('Build the app')
        await done.click()
        await graph.get_by_role('button', name='Output from Input').click()
        await graph.get_by_role('button', name='Input of Build').click()
        await save_and_reopen(2)

        await graph.get_by_role('button', name='Build', exact=True).click()
        await expect(push.get_by_label('Failure')).to_be_checked()
        await expect(inbox.get_by_label('Failure')).to_be_checked()
        await push.get_by_label('Failure').uncheck()
        await done.click()
        await page.get_by_role('button', name='Add node').click()
        await page.get_by_role('menuitem', name='Agent', exact=True).click()
        await expect(push.get_by_label('Failure')).to_be_checked()
        await expect(inbox.get_by_label('Failure')).to_be_checked()
        await inbox.get_by_label('Failure').uncheck()
        await settings.get_by_label('Name', exact=True).fill('Review')
        await settings.get_by_label('Instructions', exact=True).fill('Review the build')
        await done.click()
        await graph.get_by_role('button', name='Success from Build').click()
        await graph.get_by_role('button', name='Input of Review').click()
        await save_and_reopen(3)

        for name, enabled, disabled in [('Build', inbox, push), ('Review', push, inbox)]:
            await graph.get_by_role('button', name=name, exact=True).click()
            await expect(enabled.get_by_label('Failure')).to_be_checked()
            await expect(disabled.get_by_label('Failure')).not_to_be_checked()
            await done.click()

    async def test_flow_editor_separates_push_inbox_and_activity_for_legacy_and_saved_agents(self):
        page = self.page
        legacy = dict(id='impl', name='Implement', rules=[], instructions='Code', criterion='Done',
                      onSuccess='Ready', onFailure='Blocked', mode='slop', notify=True, notifySuccess=True, notifyFailure=False)
        review = dict(legacy, id='review', name='Review', notifyRunning=True, inboxRunning=True,
                      inboxSuccess=False, inboxFailure=True)
        state = dict(flows=[dict(id='f', name='Delivery', stages=[[legacy, review]])], runs=[], tasks=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        await page.get_by_role('button', name='Delivery').click()
        await page.get_by_role('button', name='Edit flow').click()
        graph = page.get_by_role('group', name='Flow nodes')
        settings = page.get_by_role('dialog', name='Node settings')
        push = settings.get_by_role('group', name='Push notifications')
        inbox = settings.get_by_role('group', name='Receive in Inbox')
        activity = settings.get_by_label('Show activity while running')
        await graph.get_by_role('button', name='Implement', exact=True).click()
        await expect(settings.get_by_role('checkbox')).to_have_count(7)
        for channel in (push, inbox):
            await expect(channel.get_by_label('Running')).not_to_be_checked()
            await expect(channel.get_by_label('Success')).to_be_checked()
            await expect(channel.get_by_label('Failure')).not_to_be_checked()
        await expect(activity).to_be_checked()
        await push.get_by_label('Running').check()
        await push.get_by_label('Success').uncheck()
        await inbox.get_by_label('Failure').check()
        await expect(inbox.get_by_label('Running')).not_to_be_checked()
        await expect(inbox.get_by_label('Success')).to_be_checked()
        await expect(push.get_by_label('Failure')).not_to_be_checked()
        await activity.uncheck()
        await settings.get_by_role('button', name='Done').click()
        await graph.get_by_role('button', name='Review', exact=True).click()
        await expect(inbox.get_by_label('Success')).not_to_be_checked()
        await expect(inbox.get_by_label('Failure')).to_be_checked()
        await expect(inbox.get_by_label('Running')).to_be_checked()
        await inbox.get_by_label('Running').uncheck()
        await expect(push.get_by_label('Running')).to_be_checked()
        await settings.get_by_role('button', name='Done').click()
        await page.get_by_role('button', name='Save flow').click()
        _, implement, reviewer = (await self.next_request('flow.save'))['flow']['stages'][0]
        fields = ('notify', 'notifyRunning', 'notifySuccess', 'notifyFailure', 'inboxRunning', 'inboxSuccess', 'inboxFailure')
        self.assertEqual([implement[key] for key in fields], [False, True, False, False, False, True, True])
        self.assertEqual([reviewer[key] for key in fields], [True, True, True, False, False, False, True])

    async def test_flow_crewmate_check_editor_follows_ownership_not_links(self):
        page = self.page
        crew = await self.create_crewmate()
        crew['flowIds'] = ['linked']
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        agent = dict(id='impl', name='Implement', rules=[], instructions='Code', criterion='Done',
                     onSuccess='Ready', onFailure='Blocked', mode='slop', selection=dict(provider='openai', model='first'))
        legacy = dict(id='gate', name='Legacy', humanValidation=True, humanValidationEnabled=False,
                      rules=[dict(agentId='impl', event='failure', count=1)])
        owned = dict(id='owned', name='Delivery', navigatorId=crew['id'], stages=[[agent, legacy]])
        linked = dict(id='linked', name='Personal', stages=[[agent]])
        state = dict(flows=[owned, linked], runs=[], tasks=[], queues=[], defaultMemoryMode='off')
        info = dict(self.ready_info, agent_flows=True, flow_human_validation=True, flow_triggers=True,
                    flow_model_selection=True, flow_switch=True)
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=info))
        await page.get_by_role('button', name='Delivery Crewmate: Marketing').click()
        edit = page.get_by_role('button', name='Edit flow')
        add = page.get_by_role('button', name='Add node')
        await edit.click()
        await add.click()
        await expect(page.get_by_role('menuitem')).to_have_text(['Input', 'Agent', 'Switch'])
        await page.keyboard.press('Escape')
        info['flow_crewmate_check'] = True
        await self.emit(dict(type='flow.state', flowRevision=2, state=state, info=info))
        await add.click()
        await expect(page.get_by_role('menuitem')).to_have_text(['Input', 'Agent', 'Crewmate Check', 'Switch'])
        await page.get_by_role('menuitem', name='Crewmate Check').click()
        settings = page.get_by_role('dialog', name='Node settings')
        await expect(settings.get_by_label('Name', exact=True)).to_have_value('Crewmate Check')
        await expect(settings.get_by_role('checkbox')).to_have_count(0)
        await expect(settings).not_to_contain_text(re.compile('Mode|Memory|thinking|notification|approval|approve'))
        await settings.get_by_label('Review instructions').fill('Review the benchmark.')
        done = settings.get_by_role('button', name='Done')
        await done.click()
        graph = page.get_by_role('group', name='Flow nodes')
        await expect(graph.get_by_role('button', name='Memory for Crewmate Check')).to_have_count(0)
        await graph.get_by_role('button', name='Success from Implement').click()
        await graph.get_by_role('button', name='Input of Crewmate Check').click()
        await graph.get_by_role('button', name='Crewmate Check', exact=True).click()
        await expect(settings).to_contain_text('Implement / Success')
        await done.click()
        await expect(graph.get_by_role('button', name='Failure from Crewmate Check')).to_have_count(0)
        await graph.get_by_role('button', name='Continue from Crewmate Check').click()
        await graph.get_by_role('button', name='Input of Implement').click()
        save = page.get_by_role('button', name='Save flow')
        await save.click()
        request = await self.next_request('flow.save')
        saved = request['flow']
        self.assertTrue(saved['crewmateCheckSupport'])
        _, node, kept, check = saved['stages'][0]
        self.assertEqual(kept, dict(legacy, scope='flow'))
        self.assertTrue(check['crewmateCheck'])
        self.assertFalse({'selection', 'trigger', 'memoryMode', 'humanValidationEnabled', 'notifyArrival'} & check.keys())
        self.assertEqual(check['instructions'], 'Review the benchmark.')
        self.assertEqual(node['trigger']['children'], [dict(agentId=check['id'], event='success', count=1)])
        owned.update(stages=saved['stages'], crewmateId=owned.pop('navigatorId'))
        await self.emit(dict(type='flow.state', flowRevision=3, state=state, requestId=request['requestId']))
        await edit.click()
        await graph.get_by_role('button', name='Crewmate Check', exact=True).click()
        await settings.get_by_role('button', name='Remove node').click()
        await save.click()
        request = await self.next_request('flow.save')
        self.assertTrue(request['flow']['crewmateCheckSupport'])
        await self.emit(dict(type='flow.state', flowRevision=4, state=state, requestId=request['requestId']))
        await page.get_by_role('button', name='Personal', exact=True).click()
        await edit.click()
        await add.click()
        await expect(page.get_by_role('menuitem')).to_have_text(['Input', 'Agent', 'Human validation', 'Switch'])

    async def test_flow_crewmate_check_job_opens_only_the_origin_dive_for_validation(self):
        page = self.page
        crew = await self.create_crewmate()
        session = dict(id='b' * 32, title='Startup latency', mode='slop')
        dive = dict(sessionId=session['id'], title=session['title'], source='You', status='paused',
                    running=False, turns=[], memories=[], exchanges=[], updatedAt=10)
        crew['dives'].append(dive)
        self.histories[session['id']] = session, [dict(id='result', role='assistant', content=[dict(type='text', text='Median: 1.48 s.')])]
        self.ready_info.update(agent_flows=True, flow_crewmate_check=True, flow_human_validation=True)
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state, info=self.ready_info))
        check = dict(id='check', name='Startup review', crewmateCheck=True, rules=[dict(agentId='benchmark', event='success')])
        flow = dict(id='f', name='Shipping', crewmateId=crew['id'], stages=[[dict(id='benchmark', name='Benchmark', rules=[]), check]])
        source = dict(id='b', flowId='f', taskId='t', agentId='benchmark', agentName='Benchmark', sessionId='d' * 32,
                      status='success', parents=[], runNumber=1, unread=False)
        job = dict(id='j', flowId='f', taskId='t', agentId='check', agentName=check['name'], crewmateCheck=True,
                   diveId=session['id'], status='waiting', checkState='review', sessionId='', parents=['b'], unread=False)
        state = dict(flows=[flow], runs=[source, job], tasks=[dict(id='t', flowId='f', taskNumber=4, request='Reduce latency.')], queues=[])
        await self.emit(dict(type='flow.state', state=state, flowRevision=1))
        await page.get_by_role('button', name='Shipping Crewmate: Marketing').click()
        await expect(page.get_by_role('button', name='Add task')).to_have_count(0)
        await page.get_by_role('button', name='Show Startup review jobs').click()
        row = page.get_by_role('button', name=re.compile('Task paused.*Open original dive'))
        await expect(row).to_contain_text('Under review')
        job['checkState'] = 'validation'
        await self.emit(dict(type='flow.state', state=state, flowRevision=2))
        await expect(row).to_contain_text('Waiting for your approval')
        validation = page.get_by_role('group', name='Human validation')
        await expect(validation).to_have_count(0)
        await row.click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], session['id'])
        await expect(page.get_by_text('Median: 1.48 s.')).to_be_visible()
        await expect(page.get_by_text('Shipping / #4 / Startup review')).to_be_visible()
        await expect(page.get_by_role('button', name='Benchmark · Job #1')).to_be_visible()
        previous = dict(id='flow_event_check-previous', role='user', crewmateFlowEvent='check',
                        content=[dict(type='text', text='Shipping / #4 / Startup review')])
        event = dict(id=f"flow_event_check-{job['id']}", role='user', crewmateFlowEvent='check',
                     content=[dict(type='text', text='Original name / #4 / Startup review')])
        await self.emit(dict(type='harness.message_arrived', sessionId=session['id'], messages=[previous, event]))
        current = page.locator('[data-message-id="flow_event_check-j"]')
        await expect(current.get_by_role('button', name='Benchmark · Job #1')).to_be_visible()
        await expect(current.get_by_text('Task paused', exact=True)).to_be_visible()
        await expect(page.locator('[data-message-id="flow_event_check-previous"]')).not_to_contain_text('Task paused')
        await expect(page.get_by_text('Shipping / #4 / Startup review')).to_have_count(1)
        await expect(validation).to_have_count(0)
        dive['validationId'] = 'pending'
        await self.emit(dict(type='crewmate.state', state=self.crewmate_state))
        await validation.get_by_role('button', name='Refuse').click()
        decision = await self.next_request('dive.decide')
        self.assertEqual((decision['validationId'], decision['verdict']), ('pending', 'refused'))
        self.assertFalse(any(r['type'] in ('flow.decide', 'flow.chat', 'flow.resume') for r in self.requests))

    async def test_flow_human_validation_editor_has_only_agent_sources_and_individual_results(self):
        page = self.page
        agent = dict(id='impl', name='Implement', rules=[], instructions='Code', criterion='Done',
                     onSuccess='Ready', onFailure='Blocked', mode='slop', selection=dict(provider='openai', model='first'))
        review = dict(agent, id='review', name='Review', selection=dict(provider='openai', model='second'))
        state = dict(flows=[dict(id='f', name='Delivery', stages=[[agent, review]])], runs=[], tasks=[], queues=[])
        info = dict(agent_flows=True, flow_model_selection=True, flow_triggers=True, flow_timers=True)
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=info))
        await page.get_by_role('button', name='Delivery').click()
        await page.get_by_role('button', name='Edit flow').click()
        add = page.get_by_role('button', name='Add node')
        await add.click()
        await expect(page.get_by_role('menuitem')).to_have_text(['Input', 'Agent'])
        await page.keyboard.press('Escape')
        await self.emit(dict(type='flow.state', flowRevision=2, state=state, info=dict(info, flow_human_validation=True)))
        await add.click()
        await page.get_by_role('menuitem', name='Human validation').click()
        settings = page.get_by_role('dialog', name='Node settings')
        await expect(settings.get_by_label('Name', exact=True)).to_have_value('Human validation')
        await expect(settings.get_by_role('checkbox', name='Enable', exact=True)).to_be_checked()
        await expect(settings).to_contain_text('When a decision is needed, it appears in Inbox even if push is off.')
        notify = settings.get_by_label('Push notifications')
        await expect(notify).not_to_be_checked()
        await notify.check()
        await expect(settings).not_to_contain_text(re.compile('Mode|Instructions|thinking|timer|Success criterion'))
        await settings.get_by_role('button', name='Done').click()
        graph = page.get_by_role('group', name='Flow nodes')
        await graph.get_by_role('button', name='Output from Input').click()
        inlet = graph.get_by_role('button', name='Input of Human validation')
        await expect(inlet).to_have_count(0)
        await graph.get_by_role('button', name='Success from Implement').click()
        await inlet.click()
        await graph.get_by_role('button', name='Failure from Review').click()
        await inlet.click()
        await graph.get_by_role('button', name='Human validation', exact=True).click()
        await expect(settings).to_contain_text('Implement / Success')
        await expect(settings).to_contain_text('Review / Failure')
        await expect(notify).to_be_checked()
        await settings.get_by_role('button', name='Done').click()
        await expect(graph.get_by_role('button', name='Approved from Human validation')).to_be_visible()
        for vertical in (False, True):
            if vertical:
                await graph.get_by_role('button', name='Switch to vertical layout').click()
            await expect(graph.locator('.diagram.vertical')).to_have_count(int(vertical))
            for event, node, decision, color in [('success', 'Implement', 'Approved', FLOW_SUCCESS),
                                                 ('failure', 'Review', 'Rejected', FLOW_FAILURE)]:
                port = graph.get_by_role('button', name=f'{event.title()} from {node}')
                await expect(port.locator('.label')).to_have_css('color', color)
                await expect(port.locator('.dot')).to_have_css('background-color', color)
                await expect(graph.locator(f'path.{event}')).to_have_css('stroke', color)
                output = graph.get_by_role('button', name=f'{decision} from Human validation')
                await expect(output.locator('.label')).to_have_css('color', color)
                await expect(output.locator('.dot')).to_have_css('border-color', color)
        await graph.get_by_role('button', name='Rejected from Human validation').click()
        await expect(inlet).to_have_count(0)
        await graph.get_by_role('button', name='Input of Implement').click()
        await page.get_by_role('button', name='Save flow').click()
        request = await self.next_request('flow.save')
        _, implement, reviewer, validation = request['flow']['stages'][0]
        self.assertEqual(implement['selection'], agent['selection'])
        self.assertEqual(reviewer['selection'], review['selection'])
        self.assertTrue(validation['humanValidation'] and validation['notifyArrival'])
        self.assertIs(validation['humanValidationEnabled'], True)
        self.assertEqual(validation['rules'], [dict(agentId='impl', event='success', count=1, match='', required=False),
                                               dict(agentId='review', event='failure', count=1, match='', required=False)])
        self.assertEqual(validation['policy'], 'any')
        self.assertNotIn('selection', validation)
        self.assertNotIn('trigger', validation)
        self.assertEqual(implement['trigger']['children'], [dict(agentId=validation['id'], event='failure', count=1)])

    async def test_flow_human_validation_enable_is_per_node_and_jobs_keep_their_own_setting(self):
        page = self.page
        agent = dict(id='impl', name='Implement', rules=[], instructions='Code', criterion='Done',
                     onSuccess='Ready', onFailure='Blocked', mode='slop')
        check = dict(id='check', name='Sign-off', humanValidation=True, notifyArrival=True,
                     rules=[dict(agentId='impl', event='failure')])
        other = dict(check, id='other', name='Review')
        flow = dict(id='f', name='Delivery', stages=[[agent, check, other]])
        approved = dict(id='first', flowId='f', taskId='1', agentId='check', agentName='Sign-off', runNumber=1,
                        sessionId='validator', parents=[], status='success', sourceName='Implement', humanValidation=True)
        automatic = dict(approved, id='second', runNumber=2, sessionId='', humanValidationEnabled=False)
        state = dict(flows=[flow], runs=[approved, automatic], tasks=[], queues=[])
        info = dict(agent_flows=True, flow_human_validation=True)
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=info))
        await page.get_by_role('button', name='Delivery').click()
        edit = page.get_by_role('button', name='Edit flow')
        graph = page.get_by_role('group', name='Flow nodes')
        settings = page.get_by_role('dialog', name='Node settings')
        enable = settings.get_by_role('checkbox', name='Enable', exact=True)
        hint = 'When disabled, this node succeeds immediately without human validation or notification.'
        await edit.click()
        await graph.get_by_role('button', name='Sign-off', exact=True).click()
        await expect(enable).to_be_checked()
        await expect(settings).to_contain_text(re.compile(r'Enable\s*' + re.escape(hint) + r'\s*Name'))
        await enable.uncheck()
        await expect(settings.get_by_text(hint, exact=True)).to_be_visible()
        await expect(settings).not_to_contain_text('for you to approve or reject')
        await settings.get_by_role('button', name='Done').click()
        await page.get_by_role('button', name='Save flow').click()
        request = await self.next_request('flow.save')
        entry, source, saved, unchanged = request['flow']['stages'][0]
        self.assertNotIn('humanValidationEnabled', entry)
        self.assertNotIn('humanValidationEnabled', source)
        self.assertEqual(saved, dict(check, scope='flow', humanValidationEnabled=False))
        self.assertIs(unchanged['humanValidationEnabled'], True)
        state['flows'] = [request['flow']]
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=2, state=state, info=info))
        await graph.get_by_role('button', name='Show Sign-off jobs').click()
        await page.get_by_role('tab', name='All 2', exact=True).click()
        await expect(page.get_by_role('button', name=re.compile('Sign-off .*Approved'))).to_be_enabled()
        await expect(page.get_by_role('button', name=re.compile('Sign-off .*Automatic success'))).to_be_disabled()
        await expect(page.get_by_text('Automatic success', exact=True)).to_have_css('color', FLOW_SUCCESS)
        await edit.click()
        await graph.get_by_role('button', name='Sign-off', exact=True).click()
        await expect(enable).not_to_be_checked()
        await expect(settings.get_by_label('Push notifications')).to_be_checked()
        await enable.check()
        await settings.get_by_role('button', name='Done').click()
        await page.get_by_role('button', name='Save flow').click()
        restored = (await self.next_request('flow.save'))['flow']['stages'][0][2]
        self.assertEqual(restored, dict(saved, humanValidationEnabled=True))

    async def validation_inbox(self):
        validation = dict(id='v', name='Human validation', humanValidation=True, notifyArrival=True,
                          rules=[dict(agentId='impl', event='success')])
        flow = dict(id='f', name='Delivery', stages=[[dict(id='impl', name='Implement', rules=[]), validation]])
        jobs = [dict(id=str(n), flowId='f', taskId=str(n), agentId='v', agentName=validation['name'], runNumber=n,
                     sessionId=f'chat{n}', parents=[], status='waiting', sourceName='Implement',
                     humanValidation=True, awaitingDecision=True, unread=True) for n in (1, 2)]
        tasks = [dict(id=job['taskId'], flowId='f', request=job['id'], status='waiting') for job in jobs]
        state = dict(flows=[flow], runs=jobs, tasks=tasks, queues=[])
        for job in jobs:
            self.histories[job['sessionId']] = (dict(self.session, id=job['sessionId']), [])
        info = dict(agent_flows=True, flow_human_validation=True)
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=info))
        return state, info

    async def first_send_with_inbox(self):
        await self.emit(dict(type='session.reset', info={}))
        await expect(self.page).to_have_title('New session · SOS')
        state, self.attach_info = await self.validation_inbox()
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.fill('First request')
        await draft.press('Enter')
        send = await self.next_request('message.send')
        await expect(self.page.locator('.user-message').filter(has_text=send['text'])).to_have_count(1)
        self.session = dict(self.session, id='c' * 32, title='First discussion')
        self.history_records = [dict(id='saved-first', role='user', content=[dict(type='text', text=send['text'])])]
        return state, send

    async def test_first_send_keeps_draft_while_visiting_flow_and_inbox(self):
        page = self.page
        _, send = await self.first_send_with_inbox()
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Follow-up draft')
        await expect(page.get_by_role('button', name='Queue message')).to_be_disabled()
        inbox = page.get_by_role('button', name='Flow Inbox', exact=True)
        await inbox.click(timeout=2000)
        await page.get_by_role('button', name='Back to chat').click(timeout=2000)
        await expect(draft).to_have_value('Follow-up draft')
        await expect(page.locator('.user-message').filter(has_text=send['text'])).to_have_count(1)
        await page.get_by_role('button', name='Delivery').click(timeout=2000)
        node = page.get_by_role('button', name='Show Human validation jobs')
        await node.click()
        await expect(page.locator('.row .run')).to_have_count(2)
        await inbox.click()
        await expect(page.locator('.result')).to_have_count(2)
        await expect(page.get_by_role('button', name='Approve', exact=True).first).to_be_disabled()
        await expect(page.get_by_role('button', name='Reject', exact=True).first).to_be_disabled()
        await self.emit(dict(type='session.created', requestId=send['requestId'], session=self.session, info=self.attach_info))
        await self.emit(dict(type='harness.message_arrived', sessionId=self.session['id'], messages=self.history_records))
        await expect(page.get_by_role('button', name='Approve', exact=True).first).to_be_enabled()
        await page.get_by_role('button', name='Back to flow').click()
        await expect(page.locator('.row .run')).to_have_count(2)
        await page.get_by_role('button', name=self.session['title'], exact=True).click()
        await expect(draft).to_have_value('Follow-up draft')
        await expect(page.locator('[data-message-id="saved-first"]')).to_be_visible()
        await expect(page.locator('.user-message').filter(has_text=send['text'])).to_have_count(1)
        self.assertEqual([r for r in self.requests if r['type'] in ('message.send', 'message.queue', 'execution.cancel',
                         'flow.read', 'flow.decide', 'session.attach', 'session.new')], [send])

    async def test_resume_while_sending_then_reject_after_attachment(self):
        page = self.page
        _, send = await self.first_send_with_inbox()
        self.session.update(updatedAt=1000, workspace='/projects/main', title='Existing discussion')
        self.history_records = [dict(id='other', role='user', content=[dict(type='text', text='Other message')])]
        await self.emit(dict(type='session.listed', sessions=[self.session]))
        await expect(page.get_by_role('button', name='Existing discussion', exact=True)).to_be_visible()
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('/resume ')
        await draft.press('Enter')
        await page.get_by_role('radio', name=re.compile('Existing discussion')).click(timeout=2000)
        self.history_ready.clear()
        await page.get_by_role('button', name='Resume', exact=True).click()
        await self.next_request('session.attach')
        await page.get_by_role('button', name='Delivery').click(timeout=2000)
        await expect(page.get_by_role('button', name='Add task')).to_be_disabled()
        await page.get_by_role('button', name='Flow Inbox', exact=True).click()
        self.history_ready.set()
        await self.next_request('btw.list')
        await self.emit(dict(type='request.failed', requestId=send['requestId'], error='Rejected first request'))
        await expect(page.get_by_role('button', name='Approve', exact=True).first).to_be_enabled()
        await expect(page.get_by_text('Rejected first request')).to_have_count(0)
        await page.get_by_role('button', name='Existing discussion', exact=True).click()
        await expect(page.get_by_text('Other message')).to_be_visible()
        await expect(draft).to_have_value('')
        await page.get_by_role('button', name='New session', exact=True).click()
        reset = await self.next_request('session.new')
        await self.emit(dict(type='session.reset', requestId=reset['requestId'], info=self.attach_info))
        await expect(draft).to_have_value(send['text'])
        self.assertEqual([r for r in self.requests if r['type'] == 'message.send'], [send])

    async def confirm_validation_visit(self, state):
        job = state['runs'][-1]
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], job['sessionId'])
        read = await self.next_request('flow.read')
        self.assertEqual(read['runId'], job['id'])
        job['unread'] = False
        await self.emit(dict(type='flow.state', requestId=read['requestId'], flowRevision=2, state=state))
        return read

    async def test_narrow_first_send_opens_inbox_job_and_returns_to_created_chat(self):
        page = self.page
        await page.set_viewport_size(dict(width=360, height=800))
        state, send = await self.first_send_with_inbox()
        await page.get_by_role('button', name='Saved sessions').click()
        await page.get_by_role('button', name='Flow Inbox', exact=True).click(timeout=2000)
        await page.get_by_role('button', name='Saved sessions').click()
        await page.get_by_role('button', name='Close sessions', exact=True).click()
        await page.locator('.result').first.click(timeout=2000)
        read = await self.confirm_validation_visit(state)
        await self.emit(dict(type='session.created', requestId=send['requestId'], session=self.session, info=self.attach_info))
        await page.get_by_role('button', name='Back to Inbox').first.click(timeout=2000)
        await expect(page.locator('.result')).to_have_count(2)
        await page.get_by_role('button', name='Back to chat').click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], self.session['id'])
        await expect(page.locator('[data-message-id="saved-first"]')).to_be_visible()
        await expect(page.locator('.user-message').filter(has_text=send['text'])).to_have_count(1)
        await expect(page.get_by_label('Discussion draft', exact=True)).to_have_value('')
        self.assertEqual([r for r in self.requests if r['type'] in ('message.send', 'flow.read', 'flow.decide',
                         'execution.cancel', 'session.new')], [send, read])

    async def test_flow_job_navigation_during_pending_history(self):
        page = self.page
        state, self.attach_info = await self.validation_inbox()
        self.history_ready.clear()
        await self.emit(dict(type='execution.completed', info=self.attach_info))
        await self.next_request('session.history')
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_disabled()
        await page.get_by_role('button', name='Delivery').click(timeout=2000)
        await page.get_by_role('button', name='Show Human validation jobs').click()
        await page.get_by_role('button', name='Flow Inbox', exact=True).click()
        await expect(page.locator('.result').first).to_be_enabled()
        await expect(page.get_by_role('button', name='Approve', exact=True).first).to_be_disabled()
        await page.get_by_role('button', name='Back to flow').click(timeout=2000)
        await page.locator('.row .run').first.click(timeout=2000)
        self.history_ready.set()
        await self.confirm_validation_visit(state)
        await page.get_by_role('button', name='Back to flow').click()
        await expect(page.locator('.row .run')).to_have_count(2)
        self.assertFalse(any(r['type'] in ('message.send', 'flow.decide', 'execution.cancel') for r in self.requests))

    async def test_late_job_attach_and_new_chat_do_not_redirect_inbox(self):
        page = self.page
        state, self.attach_info = await self.validation_inbox()
        self.history_ready.clear()
        await page.get_by_role('button', name='Flow Inbox', exact=True).click()
        await page.locator('.result').first.click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], state['runs'][-1]['sessionId'])
        await page.get_by_role('button', name='Delivery').click(timeout=2000)
        await page.get_by_role('button', name='Show Human validation jobs').click()
        await expect(page.locator('.row .run')).to_have_count(2)
        await page.get_by_role('button', name='New session', exact=True).click(timeout=2000)
        self.history_ready.set()
        reset = await self.next_request('session.new')
        await page.get_by_role('button', name='Flow Inbox', exact=True).click(timeout=2000)
        await expect(page.locator('.result')).to_have_count(2)
        await expect(page.get_by_role('button', name='Approve', exact=True).first).to_be_disabled()
        await self.emit(dict(type='session.reset', requestId=reset['requestId'], info=self.attach_info))
        await expect(page).to_have_title('New session · SOS')
        await expect(page.get_by_role('heading', name='Flow Inbox', exact=True)).to_be_visible()
        await expect(page.get_by_role('button', name='Approve', exact=True).first).to_be_enabled()
        self.assertFalse(any(r['type'] in ('flow.read', 'flow.decide', 'message.send', 'execution.cancel') for r in self.requests))

    async def test_failed_inbox_attach_does_not_redirect_later_conversation(self):
        page = self.page
        state, self.attach_info = await self.validation_inbox()
        other = dict(self.session, id='b' * 32, title='Selected discussion')
        self.histories[other['id']] = (other, [dict(id='selected', role='user', content=[dict(type='text', text='Selected')])])
        await self.emit(dict(type='session.listed', sessions=[self.session, other]))
        self.held_attaches.add(state['runs'][-1]['sessionId'])
        await page.get_by_role('button', name='Flow Inbox', exact=True).click()
        await page.locator('.result').first.click()
        pending = await self.next_request('session.attach')
        await page.get_by_role('button', name=other['title'], exact=True).click(timeout=2000)
        await self.emit(dict(type='request.failed', requestId=pending['requestId'], error='Cannot open previous job'))
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], other['id'])
        await expect(page.locator('[data-message-id="selected"]')).to_be_visible()
        await expect(page.get_by_text('Cannot open previous job')).to_have_count(0)
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_enabled()
        self.assertFalse(any(r['type'] in ('flow.read', 'flow.decide', 'message.send', 'execution.cancel') for r in self.requests))

    async def test_flow_inbox_stays_available_under_session_filters_but_not_during_selection(self):
        page = self.page
        _, info = await self.validation_inbox()
        await self.emit(dict(type='session.listed', sessions=[dict(self.session, tags=['web'])],
                             info=dict(info, session_tags=True)))
        inbox = page.get_by_role('button', name='Flow Inbox', exact=True)
        flows = page.locator('#flows-heading')
        await expect(flows).to_be_visible()
        picker = await self.open_sessions()
        await picker.get_by_role('searchbox', name='Search sessions').fill('missing')
        await expect(picker.get_by_text('No matching sessions')).to_be_visible()
        await page.keyboard.press('Escape')
        await expect(picker).to_be_hidden()
        await expect(inbox).to_be_visible()
        await expect(flows).to_be_visible()

        actions = page.get_by_role('button', name='Conversation actions')
        await actions.click()
        await page.get_by_role('menuitem', name='Filter by tag').click()
        await page.get_by_role('textbox', name='Filter by tag').press_sequentially('web ')
        await expect(flows).to_be_hidden()
        await expect(inbox).to_be_visible()
        await page.get_by_role('button', name='Remove filter: web').click()
        await expect(flows).to_be_visible()

        await actions.click()
        await page.get_by_role('menuitem', name='Select').click()
        await expect(inbox).to_have_count(0)
        await expect(flows).to_be_hidden()
        await page.get_by_role('button', name='Cancel selection').click()
        await expect(flows).to_be_visible()
        await page.get_by_role('button', name='Collapse sidebar').click()
        await expect(flows).to_be_hidden()
        await expect(inbox).to_be_visible()
        await inbox.click()
        await expect(inbox).to_have_attribute('aria-current', 'page')
        await expect(page.get_by_role('heading', name='Flow Inbox', exact=True)).to_be_visible()

    async def test_flow_inbox_decisions_return_on_success_and_restore_original_chat(self):
        page = self.page
        state, info = await self.validation_inbox()
        info['flow_decision_text'] = True
        inbox = page.get_by_role('button', name='Flow Inbox', exact=True)
        await inbox.click()
        for index, job in enumerate(reversed(state['runs'])):
            await page.locator('.result').first.click()
            read = await self.next_request('flow.read')
            self.assertEqual(read['runId'], job['id'])
            job['unread'] = False
            await self.emit(dict(type='flow.state', requestId=read['requestId'], flowRevision=2+2*index, state=state, info=info))
            await expect(inbox).to_have_count(1)
            draft = page.locator('.run-composer textarea')
            action = page.get_by_role('button', name='Send and refuse' if index else 'Approve', exact=True)
            if index:
                await draft.fill('Try again')
            else:
                await draft.fill(' \n ')
                await action.click()
                failed = await self.next_request('flow.decide')
                self.assertNotIn('text', failed)
                await self.emit(dict(type='request.failed', requestId=failed['requestId'], error='Decision refused'))
                await expect(page.get_by_text('Decision refused')).to_be_visible()
                await expect(action).to_be_enabled()
                await draft.fill('')
            await action.click()
            decision = await self.next_request('flow.decide')
            self.assertEqual((decision['runId'], decision['approved']), (job['id'], not index))
            self.assertNotIn('inbox', decision)
            self.assertEqual(decision.get('text'), 'Try again' if index else None)
            await expect(page.get_by_text('Awaiting your decision')).to_be_visible()
            job.update(status='failure' if index else 'success', awaitingDecision=False)
            if index:
                job['decisionText'] = 'Try again'
            await self.emit(dict(type='flow.state', requestId=decision['requestId'], flowRevision=3+2*index, state=state))
            await expect(page.get_by_role('heading', name='Flow Inbox')).to_be_visible()
            await expect(inbox).to_be_visible()
            await expect(inbox.locator('.session-sprite')).to_have_count(1-index)
            await expect(page.locator('.result')).to_have_count(1-index)
        await expect(page.get_by_text('No notifications.')).to_be_visible()
        await page.get_by_role('button', name='Back to chat').click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], self.session['id'])
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_visible()

    async def test_flow_inbox_hides_only_the_validator_answering_a_question(self):
        page = self.page
        state, info = await self.validation_inbox()
        result, job = state['runs']
        result.update(status='success', humanValidation=False, awaitingDecision=False, agentId='impl', agentName='Implement')
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        inbox = page.get_by_role('button', name='Flow Inbox', exact=True)
        hand = inbox.get_by_role('img', name='Awaiting decision')
        await inbox.click()
        await expect(hand).to_be_visible()
        await page.get_by_role('button', name='Human validation #2').click()
        read = await self.next_request('flow.read')
        job['unread'] = False
        await self.emit(dict(type='flow.state', requestId=read['requestId'], flowRevision=3, state=state, info=info))
        await page.locator('.run-composer textarea').fill('Why?')
        await page.get_by_role('button', name='Send', exact=True).click()
        chat = await self.next_request('flow.chat')
        await expect(hand).to_have_count(0)
        await expect(page.locator('.validation-bar')).to_have_count(0)
        await self.emit(dict(type='message.accepted', requestId=chat['requestId']))
        job['status'] = 'running'
        await self.emit(dict(type='flow.state', flowRevision=4, state=state))
        await page.get_by_role('button', name='Back to Inbox').click()
        await expect(page.locator('.result')).to_have_count(1)
        await expect(page.get_by_role('button', name='Implement #1')).to_be_visible()
        await expect(inbox.locator('.anchor')).to_be_visible()
        await expect(hand).to_have_count(0)
        await self.emit(dict(type='execution.completed', sessionId=job['sessionId']))
        job['status'] = 'waiting'
        await self.emit(dict(type='flow.state', flowRevision=5, state=state))
        await expect(hand).to_be_visible()
        await expect(page.locator('.result')).to_have_count(2)
        await expect(page.get_by_role('button', name='Reject', exact=True)).to_be_enabled()
        await expect(page.get_by_role('button', name='Approve', exact=True)).to_be_enabled()
        self.assertFalse(any(r['type'] == 'flow.decide' for r in self.requests))

    async def test_flow_inbox_active_job_manual_back_and_reopen_from_node(self):
        page = self.page
        state, info = await self.validation_inbox()
        await page.get_by_role('button', name='Delivery').click()
        await page.get_by_role('button', name='Show Human validation jobs').click()
        await self.expect_job_tabs(2, 'Awaiting decision 2', 'Approved 0', 'Rejected 0')
        job = state['runs'][-1]
        job['sessionId'] = self.session['id']
        job['status'] = 'running'
        state['flows'][0]['version'] = 2
        await self.emit(dict(type='execution.completed', info=info))
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await expect(page.get_by_role('heading', name='Delivery v2')).to_be_visible()
        await self.expect_job_tabs(2, 'Awaiting decision 2', 'Approved 0', 'Rejected 0')
        await expect(page.locator('.row .run')).to_have_count(2)
        await expect(page.get_by_role('button', name='Show Human validation jobs · 1 awaiting decision')).to_be_visible()
        job['status'] = 'waiting'
        await page.get_by_role('button', name='Flow Inbox').click()
        await expect(page.locator('.result')).to_have_count(1)
        await self.emit(dict(type='flow.state', flowRevision=3, state=state))
        await expect(page.locator('.result')).to_have_count(2)
        await page.locator('.result').first.click()
        read = await self.next_request('flow.read')
        self.assertEqual(read['runId'], job['id'])
        job['unread'] = False
        await self.emit(dict(type='flow.state', requestId=read['requestId'], flowRevision=4, state=state))
        await page.get_by_role('button', name='Back to Inbox').click()
        await expect(page.locator('.result')).to_have_count(2)
        await page.get_by_role('button', name='Back to flow').click()
        await page.locator('.row .run').first.click()
        await expect(page.get_by_role('button', name='Back to flow')).to_be_visible()
        self.assertFalse(any(r['type'] in ('flow.decide', 'session.attach') for r in self.requests))
        await page.get_by_role('button', name='Approve', exact=True).click()
        decision = await self.next_request('flow.decide')
        job.update(status='success', awaitingDecision=False)
        await self.emit(dict(type='flow.state', requestId=decision['requestId'], flowRevision=5, state=state))
        await page.get_by_role('button', name='Back to jobs').click()
        await self.expect_job_tabs(2, 'Awaiting decision 1', 'Approved 1', 'Rejected 0')
        await expect(page.locator('.row .run')).to_have_count(1)

    async def test_flow_inbox_cancelled_open_does_not_redirect_a_sidebar_visit(self):
        page = self.page
        await page.get_by_label('Discussion draft', exact=True).fill('Keep this draft')
        state, info = await self.validation_inbox()
        job = state['runs'][-1]
        session = dict(self.session, id=job['sessionId'], title='Review session')
        await self.emit(dict(type='session.listed', sessions=[self.session, session]))
        await page.get_by_role('button', name='Flow Inbox').click()
        await page.locator('.result').first.click()
        await page.get_by_role('button', name='Cancel', exact=True).click()
        await expect(page.get_by_role('heading', name='Flow Inbox')).to_be_visible()
        self.assertFalse(any(r['type'] in ('session.attach', 'flow.read') for r in self.requests))
        await page.get_by_role('button', name='Review session', exact=True).click()
        await page.get_by_role('button', name='Continue', exact=True).click()
        read = await self.next_request('flow.read')
        job['unread'] = False
        await self.emit(dict(type='flow.state', requestId=read['requestId'], flowRevision=2, state=state, info=info))
        await page.get_by_role('button', name='Back to flow').click()
        await expect(page.locator('.row .run')).to_have_count(2)

    async def test_flow_inbox_failed_attach_and_late_decision_do_not_redirect(self):
        page = self.page
        state, info = await self.validation_inbox()
        await page.get_by_role('button', name='Delivery').click()
        await page.get_by_role('button', name='Flow Inbox').click()
        self.history_error = 'Cannot open validation'
        await page.locator('.result').first.click()
        await expect(page.get_by_text(self.history_error)).to_be_visible()
        self.assertFalse(any(r['type'] == 'flow.read' for r in self.requests))
        self.history_error = ''
        await page.locator('.result').first.click()
        read = await self.next_request('flow.read')
        job = state['runs'][-1]
        job['unread'] = False
        await self.emit(dict(type='flow.state', requestId=read['requestId'], flowRevision=2, state=state, info=info))
        await page.get_by_role('button', name='Reject', exact=True).click()
        decision = await self.next_request('flow.decide')
        await page.get_by_role('button', name='Settings', exact=True).click()
        settings = page.get_by_role('dialog', name='Settings')
        await expect(settings).to_be_visible()
        job.update(status='failure', awaitingDecision=False)
        await self.emit(dict(type='flow.state', requestId=decision['requestId'], flowRevision=3, state=state))
        await expect(page.locator('.validation-bar')).to_contain_text('Rejected')
        await expect(settings).to_be_visible()
        await page.keyboard.press('Escape')
        await expect(page.get_by_role('button', name='Back to Inbox').first).to_be_visible()

    async def test_flow_inbox_decides_in_other_sessions_without_switching_or_losing_the_draft(self):
        page = self.page
        validation = dict(id='v', name='Human validation', humanValidation=True, rules=[])
        flows = [dict(id='f', name='Delivery', stages=[[validation]]), dict(id='g', name='Release', stages=[[validation]])]
        jobs = [dict(id=str(n), flowId=flow['id'], taskId=str(n), agentId='v', agentName=validation['name'], runNumber=n,
                     sessionId=f'chat{n}', parents=[], status='waiting', sourceName='Implement',
                     humanValidation=True, awaitingDecision=True, unread=n == 1) for n, flow in enumerate(flows, 1)]
        tasks = [dict(id=job['taskId'], flowId=job['flowId'], request=text, status='waiting')
                 for job, text in zip(jobs, ('Restore unsent drafts', 'Publish release notes'))]
        state = dict(flows=flows, runs=jobs, tasks=tasks, queues=[])
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this draft')
        await self.emit(dict(type='flow.state', flowRevision=1, state=state,
                             info=dict(agent_flows=True, flow_human_validation=True, flow_decision_text=True)))
        inbox = page.get_by_role('button', name='Flow Inbox', exact=True)
        await inbox.click()
        delivery = page.get_by_role('region', name='Delivery')
        release = page.get_by_role('region', name='Release')
        await expect(delivery).to_contain_text(tasks[0]['request'])
        await expect(release).to_contain_text(tasks[1]['request'])
        await expect(page.get_by_role('button', name='Clear', exact=True)).to_have_count(0)
        await expect(page.get_by_role('button', name='Clear all', exact=True)).to_be_disabled()
        approve = delivery.get_by_role('button', name='Approve')
        reject = release.get_by_role('button', name='Reject')
        await expect_validation_colors(approve, reject)
        await expect(delivery.locator('.flow-status')).to_have_css('color', 'rgb(244, 163, 138)')
        jobs[1]['status'] = 'running'
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await expect(release).to_have_count(0)
        await expect(inbox.get_by_role('img', name='Awaiting decision')).to_be_visible()
        await approve.evaluate('button => { button.click(); button.click(); }')
        refused = await self.next_request('flow.decide')
        await expect(delivery.get_by_role('button', name='Reject')).to_be_disabled()
        await expect(approve).to_be_disabled()
        await self.emit(dict(type='request.failed', requestId=refused['requestId'], error='Decision refused'))
        await expect(page.get_by_text('Decision refused')).to_be_visible()
        refresh = await self.next_request('flow.list')
        jobs[1]['status'] = 'waiting'
        await self.emit(dict(type='flow.state', flowRevision=3, state=state, requestId=refresh['requestId']))
        await expect(reject).to_be_enabled()
        for index, (job, group, action) in enumerate(zip(jobs, (delivery, release), (approve, reject))):
            await action.click()
            decision = await self.next_request('flow.decide')
            self.assertEqual(decision, dict(type='flow.decide', requestId=decision['requestId'], runId=job['id'],
                                            sessionId=job['sessionId'], approved=not index, inbox=True))
            await expect(group).to_be_visible()
            await expect(action).to_be_disabled()
            if not index:
                await expect(reject).to_be_disabled()
            job.update(status='failure' if index else 'success', awaitingDecision=False, unread=False)
            await self.emit(dict(type='flow.state', flowRevision=4+index, state=state, requestId=decision['requestId']))
            await expect(group).to_have_count(0)
            await expect(inbox).to_be_visible()
            await expect(inbox.get_by_role('img', name='Awaiting decision')).to_have_count(1-index)
            await expect(inbox.locator('.anchor')).to_have_count(0)
            await expect(page.get_by_role('heading', name='Flow Inbox')).to_be_visible()
        await expect(page.get_by_text('No notifications.')).to_be_visible()
        await page.get_by_role('button', name='Back to chat').click()
        await expect(draft).to_have_value('Keep this draft')
        await expect(page).to_have_title('[Running] Bash prompt test · SOS')
        self.assertEqual([r['runId'] for r in self.requests if r['type'] == 'flow.decide'], ['1', '1', '2'])
        self.assertFalse(any(r['type'] in ('flow.read', 'session.attach', 'execution.cancel') for r in self.requests))

    async def test_flow_inbox_does_not_retry_a_decision_committed_elsewhere(self):
        page = self.page
        validation = dict(id='v', name='Human validation', humanValidation=True, rules=[])
        run = dict(id='job', flowId='f', taskId='1', agentId='v', agentName=validation['name'], sessionId='',
                   parents=[], status='waiting', humanValidation=True, awaitingDecision=True, unread=True)
        state = dict(flows=[dict(id='f', name='Release', stages=[[validation]])], runs=[run], tasks=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True, flow_human_validation=True)))
        await page.get_by_role('button', name='Flow Inbox', exact=True).click()
        reject = page.get_by_role('button', name='Reject', exact=True)
        await expect(reject).to_be_disabled()
        await expect(page.get_by_role('button', name='Approve', exact=True)).to_be_disabled()
        run['sessionId'] = 'validator'
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await reject.click()
        decision = await self.next_request('flow.decide')
        await self.emit(dict(type='request.failed', requestId=decision['requestId'], error='Already decided'))
        refresh = await self.next_request('flow.list')
        run.update(status='success', awaitingDecision=False, unread=False)
        await self.emit(dict(type='flow.state', flowRevision=3, state=state, requestId=refresh['requestId']))
        await expect(page.get_by_text('Already decided')).to_be_visible()
        await expect(page.get_by_text('No notifications.')).to_be_visible()
        stale = dict(run, status='waiting', awaitingDecision=True, unread=True)
        await self.emit(dict(type='flow.state', flowRevision=2, state=dict(state, runs=[stale])))
        await page.get_by_role('button', name='Back to chat').click()
        await expect(page.get_by_role('button', name='Flow Inbox', exact=True).locator('.session-sprite')).to_have_count(0)
        await expect(reject).to_have_count(0)
        self.assertEqual([r for r in self.requests if r['type'] in ('flow.read', 'flow.decide', 'session.attach')], [decision])

    async def open_pending_validation(self, outputs, records=(), workspace='/projects/main'):
        page = self.page
        task = dict(id='9', flowId='f', request='Restore unsent drafts', status='waiting')
        validation = dict(id='v', name='Human validation', humanValidation=True, rules=[])
        run = dict(id='check', flowId='f', taskId='9', agentId='v', agentName=validation['name'],
                   sessionId='b' * 32, anchor='', parents=[], status='waiting', sourceName='Implement',
                   humanValidation=True, awaitingDecision=True, unread=False,
                   validationContext=dict(task=task['request'], outputs=outputs))
        state = dict(flows=[dict(id='f', name='Delivery', stages=[[validation]])], runs=[run], tasks=[task], queues=[])
        self.histories[run['sessionId']] = (dict(self.session, id=run['sessionId']), records)
        self.attach_info = dict(agent_flows=True, flow_human_validation=True, workspace=workspace,
                                configuration_workspace='/projects/main')
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=self.attach_info))
        await page.get_by_role('button', name='Flow Inbox', exact=True).click()
        await page.get_by_role('button', name=re.compile('Human validation.*Restore unsent drafts')).click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], run['sessionId'])
        return task

    async def test_flow_human_validation_single_output_without_source_job(self):
        page = self.page
        output = dict(agentName='Implement', status='failure', output='Missing **drafts**\n\n' + 'Long explanation. ' * 300)
        task = await self.open_pending_validation([output])
        previous = page.get_by_role('button', name='Previous context')
        await expect(previous).to_have_attribute('aria-expanded', 'false')
        await expect(page.get_by_text(task['request'])).to_have_count(0)
        await expect(previous).to_be_in_viewport()
        await expect(page.get_by_text('Model Output', exact=True)).to_be_in_viewport()
        await expect(page.get_by_text('Missing drafts', exact=True)).to_be_visible()
        await expect(page.get_by_text('Failure', exact=True)).to_be_visible()
        await expect(page.get_by_text('Send a message to begin')).to_have_count(0)
        await previous.click()
        await expect(page.get_by_text('Original task')).to_be_visible()
        await expect(page.get_by_text(task['request'])).to_have_count(1)
        await expect(page.get_by_text('Missing drafts', exact=True)).to_have_count(1)
        await expect(page.get_by_role('button', name='Triggers')).to_be_disabled()
        self.assertFalse(any(request['type'] in ('flow.chat', 'flow.decide', 'flow.read') for request in self.requests))

    async def test_flow_human_validation_model_output_viewer_before_chat(self):
        # Two seconds of blue, VP9 in MP4 for Chromium without proprietary codecs.
        movie = base64.b64decode('''
            AAAAHGZ0eXBpc29tAAACAGlzb21pc28ybXA0MQAAAvZtb292AAAAbG12aGQAAAAAAAAAAAAAAAAAAAPoAAAH0AABAAABAAAA
            AAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAEAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAC
            AAACRXRyYWsAAABcdGtoZAAAAAMAAAAAAAAAAAAAAAEAAAAAAAAH0AAAAAAAAAAAAAAAAAAAAAAAAQAAAAAAAAAAAAAAAAAA
            AAEAAAAAAAAAAAAAAAAAAEAAAAAAQAAAAEAAAAAAACRlZHRzAAAAHGVsc3QAAAAAAAAAAQAAB9AAAAAAAAEAAAAAAb1tZGlh
            AAAAIG1kaGQAAAAAAAAAAAAAAAAAAEAAAACAAFXEAAAAAAAtaGRscgAAAAAAAAAAdmlkZQAAAAAAAAAAAAAAAFZpZGVvSGFu
            ZGxlcgAAAAFobWluZgAAABR2bWhkAAAAAQAAAAAAAAAAAAAAJGRpbmYAAAAcZHJlZgAAAAAAAAABAAAADHVybCAAAAABAAAB
            KHN0YmwAAACoc3RzZAAAAAAAAAABAAAAmHZwMDkAAAAAAAAAAQAAAAAAAAAAAAAAAAAAAAAAQABAAEgAAABIAAAAAAAAAAEP
            TGF2YyBsaWJ2cHgtdnA5AAAAAAAAAAAAAAAAAAAAAAAY//8AAAAUdnBjQwEAAAAACoICAgIAAAAAAApmaWVsAQAAAAAQcGFz
            cAAAAAEAAAABAAAAFGJ0cnQAAAAAAAAA5AAAAOQAAAAYc3R0cwAAAAAAAAABAAAAAgAAQAAAAAAUc3RzcwAAAAAAAAABAAAA
            AQAAABxzdHNjAAAAAAAAAAEAAAABAAAAAgAAAAEAAAAcc3RzegAAAAAAAAAAAAAAAgAAACoAAAAPAAAAFHN0Y28AAAAAAAAA
            AQAAAyIAAAA9dWR0YQAAADVtZXRhAAAAAAAAACFoZGxyAAAAAAAAAABtZGlyYXBwbAAAAAAAAAAAAAAAAAhpbHN0AAAACGZy
            ZWUAAABBbWRhdIJJg0IAA/AD9gA4JBwYSgAAMGAAAGc///7/Tv/////Udh////1fHUTAAIYAQJKcAFAAAANgAABUcA==''')
        page = self.page
        await page.set_viewport_size(dict(width=1280, height=1200))
        png = base64.b64decode(await page.evaluate("document.createElement('canvas').toDataURL().split(',')[1]"))
        await self.open_pending_validation([dict(agentName='Implement', status='success', output=(
            '![After](after.png) [Demo](./clips/demo%20run.mp4) [Report](report.md)'))])
        output = page.get_by_role('article').filter(has_text='Model Output')
        image = output.get_by_role('link', name='After')
        await expect(image).to_be_visible()
        await self.file_replies({'after.png': png, 'clips/demo run.mp4': movie})
        await expect(output.get_by_alt_text('After')).to_be_visible()
        poster = output.locator('.conversation-video')
        await expect(poster.locator('canvas')).to_be_visible()
        await expect(poster.locator('.video-duration')).to_have_text('0:02')
        draft = page.get_by_placeholder('Message validator…')
        await draft.fill('What changed?')
        files = page.get_by_role('group', name='Files', exact=True)
        await image.click()
        await expect(page.locator('.image-dock').get_by_alt_text('after.png')).to_be_visible()
        await expect(files).to_have_text('1 / 3')
        await page.get_by_role('button', name='Close image viewer').click()
        await expect(image).to_be_focused()
        await poster.press('Enter')
        await self.file_reply('clips/demo run.mp4', movie)
        await expect(files).to_have_text('2 / 3')
        player = page.locator('.viewer video')
        await expect(player).to_have_js_property('duration', 2)
        await expect(player).to_have_js_property('videoWidth', 64)
        await player.evaluate('video => video.play()')
        await expect(player).not_to_have_js_property('currentTime', 0)
        await page.keyboard.press('Escape')
        await expect(poster).to_be_focused()
        await expect(player).to_have_count(0)
        await page.set_viewport_size(dict(width=360, height=800))
        await output.get_by_role('link', name='Report').click()
        await self.file_reply('report.md', b'**Checked** on mobile')
        await expect(page.locator('dialog[open] .viewer strong')).to_have_text('Checked')
        await expect(files).to_have_text('3 / 3')
        await page.get_by_role('button', name='Close file viewer').click()
        await expect(page.locator('.viewer')).to_have_count(0)
        await expect(draft).to_have_value('What changed?')
        await expect(page.get_by_text('Awaiting your decision')).to_be_visible()
        for label in ('Approve', 'Reject'):
            await expect(page.get_by_role('button', name=label, exact=True)).to_be_enabled()
        self.assertFalse(any(r['type'] in ('flow.chat', 'flow.decide', 'message.send') for r in self.requests))
        await page.get_by_role('button', name='Approve', exact=True).click()
        decision = await self.next_request('flow.decide')
        self.assertEqual((decision['runId'], decision['approved']), ('check', True))
        self.assertNotIn('text', decision)  # Older daemons cannot store a decision note.

    async def test_flow_human_validation_only_previews_the_attached_checkout(self):
        page = self.page
        await self.open_pending_validation([
            dict(agentName='Plan', status='success', output='[Original](report.md)'),
            dict(agentName='Implement', status='success', sourceWorkspace='/projects/branch',
                 output='[Updated](report.md) [Outside](../secret.png)')], workspace='/projects/branch')
        await page.get_by_role('button', name='Previous context').click()
        await expect(page.get_by_role('link', name='Original')).to_have_count(0)
        await expect(page.locator('[data-workspace-preview]')).to_have_count(1)
        await page.get_by_role('link', name='Updated').click()
        await self.file_reply('report.md', b'Branch report')
        await expect(page.get_by_role('region', name='File preview')).to_have_text('Branch report')
        await self.emit(dict(type='session.updated', info=dict(self.attach_info, workspace='/projects/main')))
        await expect(page.locator('.viewer')).to_have_count(0)
        await expect(page.get_by_role('link', name='Updated')).to_have_count(0)
        await expect(page.get_by_role('link', name='Original')).to_be_visible()
        self.assertEqual([(r['sessionId'], r['path']) for r in self.requests if r['type'] == 'workspace.file'],
                         [('b' * 32, 'report.md')])

    async def test_flow_human_validation_previous_context_and_chat_viewers(self):
        page = self.page
        await self.open_pending_validation([
            dict(agentName='Plan', status='success', output='[Before](before.png)'),
            dict(agentName='Review', status='success', sourceWorkspace='/other',
                 output='[Foreign](foreign.png) [Docs](https://example.org/docs)'),
            dict(agentName='Implement', status='success', output='[Missing](gone.md)')], [
            dict(id='question', role='user', content=[dict(type='text', text='What changed?')]),
            dict(id='answer', role='assistant', content=[dict(type='text', text='[Changes](changes.md)')])])
        previous = page.get_by_role('button', name='Previous context')
        await expect(previous).to_have_attribute('aria-expanded', 'false')
        await expect(page.get_by_text('Before', exact=True)).to_have_count(0)
        await page.get_by_role('link', name='Changes').click()
        await self.file_reply('changes.md', b'Validator notes')
        await expect(page.get_by_role('region', name='File preview')).to_have_text('Validator notes')
        await expect(page.get_by_role('group', name='Files', exact=True)).to_have_count(0)
        await page.keyboard.press('Escape')
        await previous.click()
        await expect(previous).to_have_attribute('aria-expanded', 'true')
        await expect(page.get_by_text('Original task')).to_be_visible()
        await expect(page.get_by_text('Foreign', exact=False)).to_be_visible()
        await expect(page.locator('[data-workspace-preview="foreign.png"], a[href$="foreign.png"]')).to_have_count(0)
        await expect(page.get_by_role('link', name='Docs')).to_have_attribute('href', 'https://example.org/docs')
        png = base64.b64decode(await page.evaluate("document.createElement('canvas').toDataURL().split(',')[1]"))
        await self.file_reply('before.png', png)
        await page.get_by_role('link', name='Before', exact=True).click()
        await expect(page.locator('.viewer').get_by_alt_text('before.png')).to_be_visible()
        await expect(page.get_by_role('group', name='Files', exact=True)).to_have_count(0)
        await page.keyboard.press('Escape')
        await expect(previous).to_have_attribute('aria-expanded', 'true')
        await page.get_by_role('link', name='Missing').click()
        missing = await self.next_request('workspace.file')
        self.assertEqual(missing['path'], 'gone.md')
        await self.emit(dict(type='request.failed', requestId=missing['requestId'], error='Gone'))
        await expect(page.locator('.viewer [role=alert]')).to_contain_text('unavailable')
        await page.keyboard.press('Escape')
        await page.get_by_role('link', name='Before', exact=True).click()
        await expect(page.locator('.viewer').get_by_alt_text('before.png')).to_be_visible()
        await self.send_history('switch', self.session, [], info=dict(discussion_id=self.session['id']))
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_visible()
        await expect(page.locator('.viewer')).to_have_count(0)
        await expect(previous).to_have_count(0)
        self.assertEqual([r['path'] for r in self.requests if r['type'] == 'workspace.file'],
                         ['changes.md', 'before.png', 'gone.md'])

    async def test_flow_human_validation_chat_signals_and_explicit_decisions(self):
        page = self.page
        source = dict(id='impl', name='Implement', rules=[])
        validation = dict(id='check', name='Human validation', humanValidation=True, icon='user-round-check',
                          rules=[dict(agentId='impl', event='success')], notifyArrival=True)
        task = dict(id='9', flowId='f', request='Restore unsent drafts', status='waiting')
        plan = dict(id='before', flowId='f', taskId='9', agentId='plan', agentName='Plan', parents=[],
                    sessionId='plan', status='success', output='Preserve the draft')
        parent = dict(id='p', flowId='f', taskId='9', agentId='impl', agentName='Implement', parents=['before'],
                      sessionId='original', status='success', output='Patch ready')
        run = dict(id='v', flowId='f', taskId='9', agentId='check', agentName=validation['name'], runNumber=42,
                   sessionId='validation', anchor='work', parents=['p'], status='waiting', sourceName='Implement',
                   humanValidation=True, awaitingDecision=True, unread=True)
        other = dict(run, id='another', runNumber=41, taskId='8', sessionId='second', unread=False)
        run.update(anchor='', validationContext=dict(task=task['request'], outputs=[
            dict(agentName='Plan', status='success', output=plan['output']),
            dict(agentName='Check', status='failure', humanValidation=True, output='Keep drafts on reconnect.'),
            dict(agentName='Implement', status='success', output=parent['output'])]))
        state = dict(flows=[dict(id='f', name='Delivery', stages=[[source, validation]])], runs=[plan, parent, other, run],
                     tasks=[task, dict(task, id='8', request='Pin favorite workspaces')], queues=[])
        info = dict(agent_flows=True, flow_human_validation=True, flow_message_queue=True, flow_decision_text=True)
        records = [dict(id='work', role='user', content=[dict(type='text', text='Original user message')]),
                   dict(id='reply', role='assistant', metadata=dict(flow_success=True), content=[dict(type='text', text='Patch ready')])]
        self.histories['second'] = (dict(self.session, id='second', mode='slop'), records)
        self.histories['validation'] = (dict(self.session, id='validation'), [])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=info))
        delivery = page.get_by_role('button', name='Delivery')
        await delivery.click()
        node = page.get_by_role('button', name='Show Human validation jobs')
        await node.click()
        jobs = page.locator('.row .run')
        await expect(jobs).to_have_count(2)
        await expect(jobs.first).to_contain_text('Restore unsent drafts')
        await expect(jobs.first).to_contain_text('#42 · Implement')
        await expect(jobs.last).to_contain_text('Pin favorite workspaces')
        await expect(jobs.last.locator('.anchor')).to_have_count(0)
        inbox = page.get_by_role('button', name='Flow Inbox', exact=True)
        for target in (jobs.first, delivery, page.locator('#flows-heading'), page.locator('.flow-panel header')):
            await expect(target.locator('.session-sprite')).to_have_count(0)
        for target in (node, inbox):
            hand = target.get_by_role('img', name='Awaiting decision').locator('.session-sprite')
            await expect(hand).to_have_css('mask-image', re.compile('session_hand'))
            await expect(hand).not_to_have_css('mask-position', '0% 0%')
            await expect(target.locator('.anchor')).to_have_count(0)
        await page.set_viewport_size(dict(width=360, height=800))
        await expect(node.get_by_role('img', name='Awaiting decision')).to_be_visible()
        self.assertTrue(await page.locator('.flow-panel').evaluate('el => el.scrollWidth <= el.clientWidth'))
        await jobs.first.click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], 'validation')
        read = await self.next_request('flow.read')
        self.assertEqual(read['runId'], 'v')
        run['unread'] = False
        await self.emit(dict(type='flow.state', flowRevision=2, state=state, requestId=read['requestId'], info=info))
        await expect(page.get_by_role('heading', name='Human validation #42')).to_be_visible()
        previous = page.get_by_role('button', name='Previous context')
        await expect(previous).to_have_attribute('aria-expanded', 'false')
        await expect(page.get_by_text('Chat from Implement')).to_have_count(0)
        await expect(page.get_by_text('Restore unsent drafts', exact=True)).to_have_count(0)
        await expect(page.get_by_text('Preserve the draft')).to_have_count(0)
        await expect(page.get_by_text('Patch ready')).to_be_visible()
        await expect(page.get_by_role('button', name='Triggers')).to_be_enabled()
        await previous.click()
        history = page.get_by_role('region', name='Conversation history')
        await expect(history).to_contain_text(re.compile(
            r'Original task.*Restore unsent drafts.*Plan · Success.*Preserve the draft.*Check · Rejected.*'
            r'Keep drafts on reconnect\..*Model Output · Implement · Success.*Patch ready', re.S))
        await expect(history.locator('.flow-input').get_by_text('Rejected', exact=True)).to_have_css('color', FLOW_FAILURE)
        latest = history.locator('[data-preview-turn="model-output"]')
        await expect(latest.get_by_text('Success', exact=True)).to_have_css('color', FLOW_SUCCESS)
        await expect(page.get_by_text('Patch ready')).to_have_count(1)
        await expect(page.locator('.run-heading .session-sprite')).to_have_count(0)
        await previous.click()
        draft = page.get_by_placeholder('Message validator…')
        approve = page.get_by_role('button', name='Approve', exact=True)
        reject = page.get_by_role('button', name='Reject', exact=True)
        await expect_validation_colors(approve, reject)
        composer = page.locator('.run-composer')
        await expect(composer.locator('.run-target')).to_contain_text('Validator')
        await expect(composer).to_contain_text('Ask a question')
        await expect(composer).to_contain_text('Message only')
        await expect(composer.get_by_role('button')).to_have_count(1)
        await expect(page.get_by_role('group', name='Human validation').locator('.session-sprite')).to_have_count(0)
        self.assertTrue(await composer.evaluate('node => node.scrollWidth <= node.clientWidth'))
        accept = page.get_by_role('button', name='Send and Accept', exact=True)
        refuse = page.get_by_role('button', name='Send and refuse', exact=True)
        await draft.fill('Why?')
        await expect(refuse).to_be_enabled()
        await expect_validation_colors(accept, refuse)
        await page.get_by_role('button', name='Send', exact=True).click()
        refused = await self.next_request('flow.chat')
        await expect(page.locator('.validation-bar')).to_have_count(0)
        await self.emit(dict(type='request.failed', requestId=refused['requestId'], error='Chat refused'))
        await expect(page.get_by_text('Chat refused')).to_be_visible()
        await expect(draft).to_have_value('Why?')
        await expect(accept).to_be_enabled()
        await expect(refuse).to_be_enabled()
        for index, text in enumerate(('Why?', 'Fix it.')):
            await draft.fill(text)
            await draft.press('Enter')
            chat = await self.next_request('flow.chat')
            self.assertEqual(chat, dict(type='flow.chat', runId='v', sessionId='validation', requestId=chat['requestId'], text=text))
            await self.emit(dict(type='message.accepted', requestId=chat['requestId']))
            run['status'] = 'running'
            await self.emit(dict(type='flow.state', flowRevision=3+index*2, state=state))
            await expect(draft).to_have_value('')
            await expect(page.locator('.run-heading .loading-buoy')).to_be_visible()
            await expect(page.locator('.validation-bar')).to_have_count(0)
            await expect(composer.get_by_role('button', name='Cancel execution')).to_be_enabled()
            await expect(composer.get_by_role('button', name='Send', exact=True)).to_be_disabled()
            await expect(composer.get_by_role('button', name='Queue message')).to_have_count(0)
            self.histories['validation'][1].extend([
                dict(id=f'question{index}', role='user', content=[dict(type='text', text=text)]),
                dict(id=f'answer{index}', role='assistant', content=[dict(type='text', text='Explanation. ' * 100)])])
            await self.emit(dict(type='execution.completed', sessionId='validation'))
            run['status'] = 'waiting'
            await self.emit(dict(type='flow.state', flowRevision=4+index*2, state=state))
            await expect(page.locator(f'[data-message-id="answer{index}"]')).to_be_visible()
            await expect(approve).to_be_enabled()
            await expect(reject).to_be_enabled()
        await expect(history).to_contain_text(re.compile(r'Patch ready.*You.*Why\?.*Validator.*Explanation', re.S))
        await page.locator('.reading-pane').evaluate('el => el.scrollTop = 0')
        await expect(reject).to_be_in_viewport()
        await expect(approve).to_be_in_viewport()
        self.assertLess((await approve.bounding_box())['y'], (await draft.bounding_box())['y'])
        self.assertFalse(any(r['type'] in ('flow.decide', 'flow.resume', 'message.queue', 'message.send') for r in self.requests))
        note = '  Keep the original text.\nIncluding **formatting**.  '
        await draft.fill(note)
        await expect(refuse).to_be_in_viewport()
        await expect(accept).to_be_in_viewport()
        await accept.click()
        refused = await self.next_request('flow.decide')
        self.assertEqual(refused['text'], note)
        await expect(refuse).to_be_disabled()
        await expect(draft).to_have_value(note)
        await self.emit(dict(type='request.failed', requestId=refused['requestId'], error='Decision refused'))
        await expect(page.get_by_text('Decision refused')).to_be_visible()
        await expect(draft).to_have_value(note)
        await accept.click()
        unconfirmed = await self.next_request('flow.decide')
        await self.emit(dict(type='flow.state', requestId=unconfirmed['requestId'], flowRevision=6, state=state))
        await expect(page.get_by_text('The daemon did not confirm the decision.')).to_be_visible()
        await expect(draft).to_have_value(note)
        parent['unread'] = True
        header = page.locator('.flow-panel header')
        for index, job in enumerate((run, other)):
            if index:
                await jobs.last.click()
                await expect(page.get_by_role('heading', name='Human validation #41')).to_be_visible()
                # Legacy jobs keep their copied transcript and source attribution.
                await expect(previous).to_have_count(0)
                await expect(page.get_by_text('Chat from Implement')).to_be_visible()
                await expect(page.get_by_text('Original user message')).to_be_visible()
                await expect(page.get_by_text('Preserve the draft')).to_have_count(1)
                await expect(page.get_by_text('Patch ready')).to_have_count(1)
                await self.emit(dict(type='flow.state', flowRevision=8, state=state, info=info))
                draft = page.get_by_placeholder('Message Implement…')
                await expect_validation_colors(approve, reject)
                await draft.fill(note)
                await expect_validation_colors(accept, refuse)
            await (refuse if index else accept).click()
            decision = await self.next_request('flow.decide')
            self.assertEqual(decision, dict(type='flow.decide', requestId=decision['requestId'], runId=job['id'],
                                            sessionId=job['sessionId'], approved=not index, text=note))
            await expect(page.get_by_text('Awaiting your decision')).to_be_visible()
            if index:
                await draft.fill('Newer draft')
            job.update(status='failure' if index else 'success', awaitingDecision=False, decisionText=note)
            await self.emit(dict(type='flow.state', requestId=decision['requestId'], flowRevision=7+index*2, state=state))
            await expect(page.locator('.run-composer')).to_have_count(0)
            await expect(page.locator('.validation-bar')).to_contain_text('Rejected' if index else 'Approved')
            color = FLOW_FAILURE if index else FLOW_SUCCESS
            await expect(page.locator('.validation-bar').get_by_role('status')).to_have_css('color', color)
            await expect(page.locator('.run-heading .job-flag')).to_have_css('background-color', color)
            await expect(history.locator('.conversation-record').last.locator('.user-message')).to_have_text(note)
            await expect(page.locator('.run-draft')).to_have_count(index)
            if index:
                await expect(page.locator('.run-draft')).to_have_text('Newer draft')
            await page.get_by_role('button', name='Back to jobs').click()
            await self.expect_job_tabs(2, f'Awaiting decision {1-index}', 'Approved 1', f'Rejected {index}')
            await expect(jobs).to_have_count(1-index)
            await expect(node.locator('.session-sprite')).to_have_count(1-index)
            await expect(header.get_by_role('img', name='Awaiting decision')).to_have_count(0)
            await expect(header.get_by_role('img', name='Unread results')).to_have_count(0)
        await expect(page.get_by_text('No jobs in this tab.', exact=True)).to_be_visible()
        await page.get_by_role('tab', name='Rejected 1').click()
        await expect(jobs).to_have_text([re.compile('Pin favorite workspaces.*Rejected')])
        await expect(page.get_by_role('tab', name='Rejected 1')).to_have_css('color', FLOW_FAILURE)
        await expect(jobs.locator('.flow-status')).to_have_css('color', FLOW_FAILURE)
        await page.get_by_role('tab', name='All 2').click()
        await expect(jobs).to_have_text([re.compile('Approved'), re.compile('Rejected')])
        await page.get_by_role('tab', name='Approved 1').click()
        await expect(jobs).to_have_text([re.compile('Restore unsent drafts.*Approved')])
        await expect(page.get_by_role('tab', name='Approved 1')).to_have_css('color', FLOW_SUCCESS)
        await expect(jobs.locator('.flow-status')).to_have_css('color', FLOW_SUCCESS)
        self.assertEqual([r['type'] for r in self.requests if r['type'] in ('flow.chat', 'flow.decide', 'message.send')],
                         ['flow.chat'] * 3 + ['flow.decide'] * 4)
        await jobs.first.click()
        await page.get_by_role('button', name='Continue', exact=True).click()
        await expect(page.locator('.validation-bar')).to_contain_text('Approved')
        await expect(previous).to_have_attribute('aria-expanded', 'false')
        await expect(page.get_by_text('Patch ready')).to_have_count(1)
        await expect(page.get_by_text('Fix it.')).to_be_visible()
        await expect(history.locator('.user-message').last).to_have_text(note)
        await expect(history.get_by_text('Including **formatting**.')).to_have_count(1)
        await expect(approve).to_have_count(0)

    async def test_flow_trigger_editor_groups_adjacent_rows_and_restores_the_saved_tree(self):
        page = self.page
        await page.emulate_media(reduced_motion='reduce')
        names = ['Build', 'Review', 'Tests', 'Audit', 'Ship']
        nodes = [dict(id=name, name=name, icon='bot', color='mist', mode='slop', scope='task',
                      policy='any', minimum=1, rules=[], instructions=name, criterion='Done',
                      onSuccess='Ready', onFailure='Blocked', notify=False, notifySuccess=False, notifyFailure=False)
                 for name in names]
        flow = dict(id='f', name='Delivery', graph=True, stages=[nodes])
        state = dict(flows=[flow], runs=[], tasks=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True, flow_triggers=True)))
        await page.get_by_role('button', name='Delivery').click()
        edit = page.get_by_role('button', name='Edit flow')
        await edit.click()
        graph = page.get_by_role('group', name='Flow nodes')
        ship = graph.get_by_role('button', name='Ship', exact=True)
        for port in [*(f'Success from {name}' for name in names[:-1]), 'Failure from Build']:
            await graph.get_by_role('button', name=port).click()
            await graph.get_by_role('button', name='Input of Ship').click()
        for event, color in [('success', FLOW_SUCCESS), ('failure', FLOW_FAILURE)]:
            output = graph.get_by_role('button', name=f'{event.title()} from Build')
            await expect(output.locator('.dot')).to_have_css('background-color', color)
            await expect(graph.locator(f'path.{event}').first).to_have_css('stroke', color)
        await ship.click()
        section = page.get_by_role('region', name='When to trigger')
        await expect(section.get_by_role('button', name='Add condition')).to_have_count(0)
        operators = section.get_by_role('button', name=re.compile('between'))
        await expect(operators).to_have_text(['OR', 'OR', 'OR'])
        await expect(section.get_by_role('button', name='Verdict from Tests: Success')).to_be_disabled()
        await expect(section.get_by_role('button', name='Verdict from Tests: Success').get_by_text('Success')).to_have_css('color', FLOW_SUCCESS)
        await expect(section.get_by_role('button', name='Decrease results from Tests')).to_be_disabled()
        await section.get_by_role('button', name='Verdict from Build: Either').click()
        await expect(page.get_by_role('option', name='Failure').get_by_text('Failure')).to_have_css('color', FLOW_FAILURE)
        await page.get_by_role('option', name='Failure').click()
        await expect(section.get_by_role('button', name='Verdict from Build: Failure').get_by_text('Failure')).to_have_css('color', FLOW_FAILURE)
        await section.get_by_role('button', name='Increase results from Tests').click()
        scope = section.get_by_role('button', name=re.compile('Trigger scope|Same task|Across tasks'))
        await expect(scope).to_have_count(0)

        async def change(index, action):
            await operators.nth(index).click()
            menu = page.get_by_role('menu')
            await expect(menu.get_by_role('menuitemradio', checked=True)).to_have_count(1)
            await menu.get_by_text(action, exact=True).click()

        await change(2, 'Group both')
        await change(2, 'AND')
        await change(1, 'Group both')
        await change(0, 'AND')
        await expect(operators).to_have_text(['AND', 'OR', 'AND'])
        await expect(section.locator('.bracket .bracket')).to_have_count(1)
        await page.get_by_role('button', name='Done').click()
        await page.get_by_role('button', name='Save flow').click()
        request = await self.next_request('flow.save')
        saved = request['flow']
        target = saved['stages'][0][-1]
        self.assertEqual(target['scope'], 'flow')
        self.assertEqual(target['rules'][1]['event'], 'finished')  # Both ports still connected.
        self.assertNotIn('trigger', saved['stages'][0][0])
        build, nested = target['trigger']['children']
        self.assertEqual(build, dict(agentId='Build', event='failure', count=1))
        self.assertEqual(nested['children'][1]['children'][0], dict(agentId='Tests', event='success', count=2))
        state['flows'] = [saved]
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=2, state=state))
        await page.set_viewport_size(dict(width=360, height=800))
        await edit.click()
        await ship.click()
        await expect(operators).to_have_text(['AND', 'OR', 'AND'])
        await expect(scope).to_have_count(0)
        self.assertTrue(await section.evaluate('el => el.scrollWidth <= el.clientWidth'))
        await change(1, 'Ungroup')
        await expect(operators).to_have_text(['AND', 'AND', 'AND'])
        await expect(section.locator('.bracket')).to_have_count(1)

    async def test_flow_timer_only_preserves_links_and_restores_missing_conditions(self):
        page = self.page
        nodes = [dict(id=name, name=name, icon='bot', color='mist', mode='slop', scope='flow',
                      policy='any', minimum=1, rules=[], instructions=name, criterion='Done',
                      onSuccess='Ready', onFailure='Blocked', notify=False, notifySuccess=False, notifyFailure=False)
                 for name in ['Build', 'Review', 'Ship']]
        nodes[0].update(icon='code-xml', color='yellow')
        build = dict(agentId='Build', event='success', count=1)
        review = dict(agentId='Review', event='failure', count=1)
        timer = dict(timerId='delay', durationSeconds=60)
        links = [dict(leaf, match='', required=False) for leaf in [build, review]]
        nodes[1].update(humanValidation=True, icon='user-round-check', rules=links[:1])
        pair = dict(op='and', children=[dict(build, count=3), timer])
        nodes[-1].update(rules=links, trigger=dict(op='or', children=[review, pair]))
        state = dict(flows=[dict(id='f', name='Delivery', graph=True, stages=[nodes])], runs=[], tasks=[], queues=[])
        info = dict(agent_flows=True, flow_triggers=True, flow_timers=True, flow_human_validation=True)
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=info))
        await page.get_by_role('button', name='Delivery').click()
        edit = page.get_by_role('button', name='Edit flow')
        ship = page.get_by_role('group', name='Flow nodes').get_by_role('button', name='Ship', exact=True)
        section = page.get_by_role('region', name='When to trigger')
        trash = section.get_by_role('button', name=re.compile('^Remove '))
        await edit.click()
        await ship.click()
        await expect(trash).to_have_count(3)
        await section.get_by_role('button', name='Remove condition: Review').click()
        await expect(section.locator('.bracket')).to_have_count(1)
        await expect(trash).to_have_count(2)
        await section.get_by_role('button', name='Remove condition: Build').click()
        await expect(section.locator('.bracket')).to_have_count(0)
        await expect(trash).to_have_count(0)
        await page.get_by_role('button', name='Done').click()
        await page.get_by_role('button', name='Save flow').click()
        request = await self.next_request('flow.save')
        target = request['flow']['stages'][0][-1]
        self.assertEqual(target['rules'], links)
        self.assertEqual(target['trigger'], dict(op='or', children=[timer]))
        state['flows'] = [request['flow']]
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=2, state=state))
        await edit.click()
        await ship.click()
        await expect(trash).to_have_count(0)
        add = section.get_by_role('button', name='Add condition')
        await add.click()
        await expect(section.get_by_role('menuitem')).to_have_text(['Timer', 'Build / Success', 'Review / Rejected'])
        restore = section.get_by_role('menuitem', name='Build / Success')
        await expect(restore.get_by_text('Success', exact=True)).to_have_css('color', FLOW_SUCCESS)
        await expect(section.get_by_role('menuitem', name='Review / Rejected').get_by_text('Rejected')).to_have_css('color', FLOW_FAILURE)
        await expect(restore.locator('svg.lucide-code-xml')).to_be_visible()
        await restore.click()
        await expect(trash).to_have_count(2)
        await add.click()
        await expect(section.get_by_role('menuitem')).to_have_text(['Timer', 'Review / Rejected'])
        await page.keyboard.press('Escape')
        await page.get_by_role('button', name='Done').click()
        await page.get_by_role('button', name='Save flow').click()
        target = (await self.next_request('flow.save'))['flow']['stages'][0][-1]
        self.assertEqual(target['rules'], links)
        self.assertEqual(target['trigger'], dict(op='or', children=[timer, build]))

    async def test_flow_timer_editor_drag_group_save_and_reopen(self):
        page = self.page
        await page.emulate_media(reduced_motion='reduce')
        names = ['Build', 'Review', 'Audit', 'Ship']
        nodes = [dict(id=name, name=name, icon='bot', color='mist', mode='slop', scope='task',
                      policy='any', minimum=1, rules=[], instructions=name, criterion='Done',
                      onSuccess='Ready', onFailure='Blocked', notify=False, notifySuccess=False, notifyFailure=False)
                 for name in names]
        links = [dict(agentId=name, event='success', count=1, match='', required=False) for name in names[:-1]]
        leaves = [dict(agentId=name, event='success', count=1) for name in names[:-1]]
        nodes[-1].update(rules=links, trigger=dict(op='or', children=leaves))
        flow = dict(id='f', name='Delivery', graph=True, stages=[nodes])
        state = dict(flows=[flow], runs=[], tasks=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state,
                             info=dict(agent_flows=True, flow_triggers=True, flow_timers=True)))
        await page.get_by_role('button', name='Delivery').click()
        edit = page.get_by_role('button', name='Edit flow')
        ship = page.get_by_role('group', name='Flow nodes').get_by_role('button', name='Ship', exact=True)
        await edit.click()
        await ship.click()
        section = page.get_by_role('region', name='When to trigger')
        add = section.get_by_role('button', name='Add condition')
        await expect(add.locator('svg.lucide-plus')).to_be_visible()
        await expect(add.locator('svg.lucide-clock')).to_have_count(0)

        async def add_timer():
            await add.click()
            await expect(section.get_by_role('menuitem')).to_have_text(['Timer'])
            timer = section.get_by_role('menuitem', name='Timer')
            await expect(timer.locator('svg.lucide-clock')).to_be_visible()
            await timer.click()

        await add_timer()
        control = section.get_by_role('button', name='Timer duration: 1 min')
        await control.click()
        await expect(page.get_by_role('option')).to_have_text(['1 min', '5 min', '15 min', '1 hour', 'Custom…'])
        await page.get_by_role('option', name='Custom…').click()
        seconds = page.get_by_role('spinbutton', name='Duration in seconds')
        apply = page.get_by_role('button', name='Apply', exact=True)
        for invalid in ['0', '1.5', '2147483648']:
            await seconds.fill(invalid)
            await expect(apply).to_be_disabled()
        await seconds.fill('45')
        await apply.click()
        await section.get_by_role('button', name='Timer duration: 45 sec').click()
        await page.get_by_role('option', name='5 min', exact=True).click()
        await section.get_by_role('button', name='Increase results from Audit').click()
        await section.evaluate('el => el.scrollIntoView({block: "center"})')

        async def position(name):
            box = await section.get_by_role('button', name=re.compile(f'^Move {name}')).bounding_box()
            return dict(x=box['x'] + box['width'] / 2, y=box['y'] + box['height'] / 2)

        rows = section.locator('.source')
        for cancel in (True, False):
            start, end = await position('Timer'), await position('Audit')
            await page.mouse.move(**start)
            await page.mouse.down()
            await page.mouse.move(end['x'], end['y'] - 4, steps=4)
            await expect(section.locator('.lifted')).to_contain_text('Timer')
            await expect(rows).to_have_text(['Build', 'Review', 'Timer', 'Audit'])
            if cancel:
                await page.keyboard.press('Escape')
            await page.mouse.up()
            await expect(section.locator('.lifted')).to_have_count(0)
            if cancel:
                await expect(rows).to_have_text(['Build', 'Review', 'Audit', 'Timer'])
        operators = section.get_by_role('button', name=re.compile('between'))
        await operators.nth(1).click()
        await page.get_by_role('menu').get_by_text('Group both', exact=True).click()
        await operators.first.click()
        await page.get_by_role('menu').get_by_text('AND', exact=True).click()

        await page.set_viewport_size(dict(width=360, height=800))
        await section.evaluate('el => el.scrollIntoView({block: "center"})')
        touch = await page.context.new_cdp_session(page)
        start, end = await position('Audit'), await position('Timer')
        end['y'] -= 4
        for kind, points in [('touchStart', [start]), ('touchMove', [end]), ('touchEnd', [])]:
            await touch.send('Input.dispatchTouchEvent', dict(type=kind, touchPoints=points))
        nested = section.locator('.bracket .source')
        await expect(nested).to_have_text(['Review', 'Audit', 'Timer'])
        await expect(operators).to_have_text(['AND', 'OR', 'OR'])
        self.assertTrue(await section.evaluate('el => el.scrollWidth <= el.clientWidth'))
        await page.get_by_role('button', name='Done').click()
        await page.get_by_role('button', name='Save flow').click()
        request = await self.next_request('flow.save')
        saved = request['flow']
        target = saved['stages'][0][-1]
        self.assertEqual(target['rules'], links)
        timer = target['trigger']['children'][1]['children'][2]
        self.assertTrue(timer['timerId'])
        self.assertEqual(timer, dict(timerId=timer['timerId'], durationSeconds=300))
        self.assertEqual(target['trigger'], dict(op='and', children=[leaves[0], dict(op='or', children=[
            leaves[1], dict(leaves[2], count=2), timer])]))
        state['flows'] = [saved]
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=2, state=state))
        await edit.click()
        await ship.click()
        await expect(nested).to_have_text(['Review', 'Audit', 'Timer'])
        await section.evaluate('el => el.scrollIntoView({block: "center"})')
        start, end = await position('Timer'), await position('Build')
        await page.mouse.move(**start)
        await page.mouse.down()
        await page.mouse.move(end['x'], start['y'], steps=3)
        await page.mouse.up()
        await expect(nested).to_have_text(['Review', 'Audit'])
        await expect(operators).to_have_text(['AND', 'OR', 'AND'])
        await page.mouse.down()
        await page.mouse.move(**start, steps=3)
        await page.mouse.up()
        await expect(nested).to_have_text(['Review', 'Audit', 'Timer'])
        await add_timer()
        await add_timer()
        await expect(control).to_have_count(2)
        await page.get_by_role('button', name='Done').click()
        await page.get_by_role('button', name='Save flow').click()
        request = await self.next_request('flow.save')
        saved = request['flow']
        build, group, first, second = saved['stages'][0][-1]['trigger']['children']
        self.assertEqual(group['children'][-1], timer)
        self.assertEqual([first['durationSeconds'], second['durationSeconds']], [60, 60])
        self.assertEqual(len({item['timerId'] for item in (timer, first, second)}), 3)
        state['flows'] = [saved]
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=3, state=state))
        await edit.click()
        await ship.click()
        await section.get_by_role('button', name='Remove timer: 1 min').first.click()
        await expect(control).to_have_count(1)
        await expect(nested).to_have_text(['Review', 'Audit', 'Timer'])
        await section.locator('.bracket').get_by_role('button', name='Remove timer: 5 min').click()
        await expect(nested).to_have_text(['Review', 'Audit'])
        await expect(control).to_have_count(1)
        await expect(operators).to_have_text(['AND', 'OR', 'AND'])
        await page.get_by_role('button', name='Done').click()
        await page.get_by_role('button', name='Save flow').click()
        final = (await self.next_request('flow.save'))['flow']['stages'][0][-1]
        self.assertEqual(final['trigger'], dict(op='and', children=[build, dict(op='or', children=[
            leaves[1], dict(leaves[2], count=2)]), second]))

    async def test_flow_trigger_batches_are_live_isolated_and_confirmed_by_exact_ids(self):
        page = self.page
        await page.emulate_media(reduced_motion='reduce')
        flow = dict(id='f', name='Delivery', graph=True, version=2,
                    stages=[[dict(id=name, name=name, rules=[]) for name in ('Build', 'Ship')]])
        runs = [dict(id=f'r{i}', flowId='f', taskId=str(i), agentId='Build', agentName='Build', runNumber=i,
                     flowVersion=1 if i == 1 else 2, status='success', parents=[], output=f'Output {i}', sessionId=f's{i}')
                for i in range(1, 5)]
        build = dict(agentId='Build', name='Build', icon='bot', color='mist', event='success', count=1,
                     received=2, satisfied=True)
        timer = dict(timerId='limit', durationSeconds=300, deadlineMs=301000, serverNowMs=1000, satisfied=False)
        trigger = dict(op='and', satisfied=False, children=[build, dict(op='or', satisfied=False, children=[
            dict(build, agentId=name, name=name, received=0, satisfied=False) for name in ('Review', 'Audit')]), timer])
        batch = dict(flowId='f', agentId='Ship', agentName='Ship', provider='local', version=2, taskId='',
                     runIds=['r2', 'r1'], trigger=trigger, hint='Need Review or Audit.', canTrigger=True)
        other = dict(batch, provider='remote', version=2, taskId='3', runIds=['r3'], canTrigger=False,
                     trigger=dict(trigger, children=[dict(build, received=1), trigger['children'][1]]))
        queue = dict(flowId='f', agentId='Ship', sourceId='Build', runIds=['r2', 'r1', 'r3'])
        state = dict(flows=[flow], runs=runs, tasks=[], queues=[queue], batches=[batch, other])
        await page.clock.install()
        await self.emit(dict(type='flow.state', flowRevision=1, state=state,
                             info=dict(agent_flows=True, flow_triggers=True, flow_timers=True)))
        await page.get_by_role('button', name='Delivery').click()
        await page.clock.fast_forward(120_000)
        batches = page.get_by_role('region', name='Pending results for Ship')
        await expect(batches).to_have_count(0)
        await page.get_by_role('button', name='Show Ship jobs · 0 running · 3 pending').click()
        await expect(batches).to_have_count(2)
        await expect(page.get_by_role('region', name='Waiting results')).to_have_count(0)
        local = batches.filter(has_text='Across tasks · Version 2 · local')
        await expect(local.get_by_role('timer')).to_have_text(re.compile(r'03:00|02:5\d'))
        await expect(local).to_contain_text('5 min · Waiting')
        await page.clock.fast_forward(180_000)
        await expect(local.get_by_role('timer')).to_have_text('00:00')
        self.assertFalse(any(request['type'] == 'flow.trigger' for request in self.requests))
        await expect(local).to_contain_text('2/1 · Satisfied')
        await expect(local.locator('.outcome').first).to_have_css('color', FLOW_SUCCESS)
        await expect(local).to_contain_text('Need Review or Audit.')
        await expect(local.locator('.bracket')).to_have_count(1)
        await expect(batches.filter(has_text='Task #3 · Version 2 · remote')).not_to_contain_text('Trigger now')
        outputs = local.locator('.pending-job .ds-disclosure-toggle')
        await expect(outputs).to_contain_text(['Build #2 · Flow v2 · Success', 'Build #1 · Flow v1 · Success'])
        await outputs.first.click()
        await expect(local.get_by_text('Output 2', exact=True)).to_be_visible()
        await expect(local.get_by_role('button', name='Open conversation: Build · #2')).to_be_enabled()
        start = local.get_by_role('button', name='Trigger now with 2 results')
        dialog = page.get_by_role('dialog', name='Trigger Ship now?')
        confirm = dialog.get_by_role('button', name='Trigger now', exact=True)
        await start.click()
        await expect(dialog).to_contain_text('resets its counters')
        # A flow edit changes the destination version even when the exact results are unchanged.
        flow['version'] = batch['version'] = other['version'] = 3
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await expect(confirm).to_be_disabled()
        await expect(dialog).to_contain_text('This batch changed.')
        await dialog.get_by_role('button', name='Cancel').click()
        local = batches.filter(has_text='Across tasks · Version 3 · local')
        await expect(local.locator('.pending-job .ds-disclosure-toggle')).to_contain_text(
            ['Build #2 · Flow v2 · Success', 'Build #1 · Flow v1 · Success'])
        await local.get_by_role('button', name='Trigger now with 2 results').click()
        batch['runIds'].append('r4')
        queue['runIds'].append('r4')
        build['received'] = 3
        timer.update(satisfied=True, serverNowMs=301000)
        await self.emit(dict(type='flow.state', flowRevision=3, state=state))
        await expect(local).to_contain_text('5 min · Satisfied')
        await expect(confirm).to_be_disabled()
        await dialog.get_by_role('button', name='Cancel').click()
        self.assertFalse(any(request['type'] == 'flow.trigger' for request in self.requests))
        await page.set_viewport_size(dict(width=360, height=800))
        await expect(local).to_contain_text('3/1 · Satisfied')
        self.assertTrue(await local.evaluate('el => el.scrollWidth <= el.clientWidth'))
        await local.get_by_role('button', name='Trigger now with 3 results').click()
        await confirm.click()
        request = await self.next_request('flow.trigger')
        self.assertEqual((request['flowId'], request['agentId'], request['runIds']), ('f', 'Ship', ['r2', 'r1', 'r4']))
        state['batches'] = [other]
        queue['runIds'] = ['r3']
        runs.append(dict(runs[-1], id='ship', runNumber=1, flowVersion=3, agentId='Ship', agentName='Ship', manual=True,
                         parents=batch['runIds']))
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=4, state=state))
        await expect(dialog).to_have_count(0)
        await expect(batches).to_have_count(1)
        await page.get_by_role('tab', name='Success 1').click()
        await expect(page.get_by_role('button', name=re.compile('^Ship · #1 · Flow v3 · Manual'))).to_be_visible()
        # Older daemons can still report frozen batches for removed receivers.
        flow['stages'][0].pop()
        other['canTrigger'] = True
        state['batches'].append(dict(other, agentId='archive', agentName='Archive'))
        await self.emit(dict(type='flow.state', flowRevision=5, state=state))
        await expect(batches.get_by_role('button', name='Trigger now with 1 result')).to_be_enabled()
        await expect(page.get_by_role('region', name='Pending results for Archive')).to_be_visible()

    async def test_flow_agent_tabs_track_live_verdicts_and_keyboard_focus(self):
        page = self.page
        flow = dict(id='f', name='Delivery', stages=[[dict(id='b', name='Build', rules=[])]])
        runs = [dict(id=str(n), flowId='f', taskId=str(n), agentId='b', agentName='Build', runNumber=n,
                     status='running', parents=[], sessionId=f's{n}') for n in (1, 2)]
        state = dict(flows=[flow], runs=runs, tasks=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        await page.get_by_role('button', name='Delivery').click()
        await page.get_by_role('button', name='Show Build jobs').click()
        await self.expect_job_tabs(2, 'Running 2', 'Success 0', 'Failure 0')
        jobs = page.locator('.row .run')
        selected = page.get_by_role('tab', selected=True)
        await expect(jobs).to_have_count(2)
        await selected.focus()

        async def press(key, name):
            await page.keyboard.press(key)
            await expect(selected).to_have_accessible_name(name)
            await expect(selected).to_be_focused()

        await press('ArrowRight', 'Success 0')
        await expect(selected).to_have_css('color', FLOW_SUCCESS)
        await expect(page.get_by_text('No jobs in this tab.', exact=True)).to_be_visible()
        runs[0]['status'] = 'success'
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await self.expect_job_tabs(2, 'Running 1', 'Success 1', 'Failure 0', selected=1)
        await expect(jobs).to_have_text([re.compile('#1')])
        await press('ArrowLeft', 'Running 1')
        await expect(jobs).to_have_text([re.compile('#2')])
        runs[1]['status'] = 'failure'
        await self.emit(dict(type='flow.state', flowRevision=3, state=state))
        await self.expect_job_tabs(2, 'Running 0', 'Success 1', 'Failure 1')
        await expect(jobs).to_have_count(0)
        await press('End', 'All 2')
        await expect(jobs).to_have_text([re.compile('#2'), re.compile('#1')])
        await press('ArrowLeft', 'Failure 1')
        await expect(selected).to_have_css('color', FLOW_FAILURE)
        await expect(jobs).to_have_text([re.compile('#2')])
        await press('Home', 'Running 0')

    async def test_flow_jobs_follow_the_selected_node_and_reset_on_switch(self):
        page = self.page
        agent = dict(id='build', name='Builder', rules=[], mode='slop')
        reviewer = dict(agent, id='review', name='Reviewer', rules=[dict(agentId='build', event='success')])
        flow = dict(id='f', name='Delivery', stages=[[agent], [reviewer]])
        empty = dict(flow, id='g', name='Empty')
        task = dict(id='1', flowId='f', request='Build changes', status='running')
        build = dict(id='b', flowId='f', taskId='1', agentId='build', agentName='Builder',
                     runNumber=1, status='success', parents=[], unread=True, sessionId='s1')
        review = dict(build, id='r', agentId='review', agentName='Reviewer', parents=['b'], unread=False, sessionId='s2')
        retry = dict(build, id='retry', runNumber=2, status='running', unread=False, sessionId='s3')
        queue = dict(flowId='f', agentId='review', sourceId='build', runIds=['b'])
        state = dict(flows=[flow, empty], tasks=[task], runs=[build, review, retry], queues=[queue])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        delivery = page.get_by_role('navigation', name='Flows').get_by_role('button', name='Delivery')
        entry = page.get_by_role('button', name='Input', exact=True)
        activity = page.get_by_role('group', name='Flow activity')
        jobs = page.locator('.row .run')
        waiting = page.get_by_role('region', name='Waiting results')
        clear = page.get_by_role('button', name='Clear all', exact=True)
        inbox = page.get_by_role('button', name='Flow Inbox', exact=True)

        async def counts(heading, running):
            await expect(activity.get_by_role('heading')).to_have_accessible_name(heading)
            await expect(page.get_by_role('tablist')).to_have_count(0)
            await expect(activity.get_by_role('status')).to_have_accessible_name(f'{running} running')
            await expect(activity.get_by_role('status')).to_be_empty()
            await expect(page.get_by_text('All Jobs')).to_have_count(0)

        async def input_tasks():
            await counts('Tasks 1', 1)
            await expect(entry).to_have_attribute('aria-pressed', 'true')
            task_row = page.get_by_role('button', name='#1 Build changes')
            await expect(task_row).to_have_attribute('aria-expanded', 'false')
            await expect(task_row).to_contain_text('3 jobs')
            await expect(page.get_by_role('group', name='Job history')).to_have_count(0)
            await task_row.click()
            await expect(page.get_by_role('button', name='Jobs Builder · #2')).to_be_visible()
            await page.get_by_role('button', name='Previous step').click()
            await expect(page.get_by_role('button', name='Jobs Reviewer')).to_be_visible()
            await expect(jobs).to_have_count(0)
            await expect(inbox).to_be_visible()
            await expect(clear).to_have_count(0)

        await delivery.click()
        await input_tasks()
        await expect(page.get_by_role('heading', name='Delivery').get_by_role('button')).to_have_count(0)
        builder = page.get_by_role('button', name='Show Builder jobs')
        await builder.click()
        await self.expect_job_tabs(2, 'Running 1', 'Success 1', 'Failure 0')
        await expect(jobs).to_have_text([re.compile('Builder.*#2')])
        await page.get_by_role('tab', name='All 2').click()
        await expect(jobs).to_have_text([re.compile('Builder.*#2'), re.compile('Builder.*#1')])
        await expect(waiting).to_have_count(0)
        await expect(clear).to_have_count(0)
        await page.get_by_role('button', name='Show Reviewer jobs').click()
        await self.expect_job_tabs(1, 'Running 0', 'Success 1', 'Failure 0')
        await expect(jobs).to_have_count(0)
        await page.get_by_role('tab', name='Success 1').click()
        await expect(jobs).to_have_text([re.compile('Reviewer.*#1')])
        await expect(waiting).to_contain_text('1 waiting')
        await expect(clear).to_have_count(0)
        await inbox.click()
        await expect(page.get_by_role('region', name='Delivery').get_by_role('button', name='Builder')).to_be_enabled()
        await page.get_by_role('button', name='Back to flow').click()
        await expect(waiting).to_be_visible()
        self.assertFalse(any(request['type'] == 'flow.read' for request in self.requests))
        await entry.click()
        await input_tasks()
        await builder.click()
        await page.get_by_role('tab', name='All 2').click()
        await page.get_by_role('button', name='Empty', exact=True).click()
        await counts('Tasks 0', 0)
        await expect(inbox).to_be_visible()  # Delivery still has an unread result.
        await expect(entry).to_have_attribute('aria-pressed', 'true')
        await expect(page.get_by_text('No tasks yet.')).to_be_visible()
        await builder.click()
        await self.expect_job_tabs(0, 'Running 0', 'Success 0', 'Failure 0')
        await delivery.click()
        await input_tasks()

    async def test_flow_task_numbers_are_per_input_and_open_their_own_jobs(self):
        page = self.page
        inputs = [dict(id=f'input-{name}', name=f'Renamed {name}', input=True, rules=[]) for name in ('A', 'B')]
        agent = dict(id='build', name='Builder', rules=[dict(agentId=node['id'], event='input') for node in inputs])
        flow = dict(id='f', name='Delivery', stages=[[*inputs, agent]], graph=True)
        history = [('A', 1, 'Restore draft history'), ('B', 1, 'Check the release notes'),
                   ('A', 2, 'Fix drafts'), ('A', 3, 'Verify drafts'), ('B', 2, 'Publish notes')]
        tasks = [dict(id=str(i), flowId='f', inputId=f'input-{name}', inputName=name,
                      taskNumber=number, request=text, status='success')
                 for i, (name, number, text) in enumerate(history, 41)]
        runs = [dict(id=f'r{i}', flowId='f', taskId=task['id'], agentId='build', agentName='Builder',
                     runNumber=i, status='success', parents=[], sessionId=f's{i}') for i, task in enumerate(tasks, 1)]
        state = dict(flows=[flow], tasks=tasks, runs=runs, queues=[])
        self.attach_info = dict(agent_flows=True)
        await self.emit(dict(type='execution.completed', info=self.attach_info))
        await self.emit(dict(type='flow.state', flowRevision=1, state=state))
        await page.get_by_role('button', name='Delivery').click()
        await expect(page.locator('.row.tasks .task .clip')).to_have_text(
            [f'{name} #{number} {text}' for name, number, text in reversed(history)])
        for i, (name, number, text) in enumerate(history[:2], 1):
            session = f's{i}'
            self.histories[session] = (dict(self.session, id=session), [])
            await page.get_by_role('button', name=f'{name} #{number} {text}').click()
            await page.get_by_role('button', name=f'Jobs Builder · #{i} {text}').click()
            self.assertEqual((await self.next_request('session.attach'))['sessionId'], session)
            await expect(page.get_by_role('heading', name=f'Builder #{i}', exact=True)).to_be_visible()
            await page.get_by_role('button', name='Back to flow').click()

    async def test_flow_task_labels_keep_legacy_ids_and_tasks_without_jobs(self):
        flow = dict(id='f', name='Delivery', stages=[[dict(id='build', name='Builder', rules=[])]])
        tasks = [dict(id='17', request='Legacy'), dict(id='22', taskNumber=0, request='Invalid'),
                 dict(id='25', inputId='retired', taskNumber=6, request='Previous input'),
                 dict(id='31', inputName='Input', taskNumber=2, request='Single input'),
                 dict(id='38', taskNumber=1, request='Broadcast')]
        state = dict(flows=[flow], runs=[], queues=[],
                     tasks=[dict(task, flowId='f', status='no runs') for task in tasks])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        await self.page.get_by_role('button', name='Delivery').click()
        await expect(self.page.locator('.row.tasks .task .clip')).to_have_text([
            '#1 Broadcast', 'Input #2 Single input', 'retired #6 Previous input', '#22 Invalid', '#17 Legacy'])
        await expect(self.page.get_by_role('button', name='#17 Legacy')).to_be_disabled()

    async def test_flow_task_history_follows_latest_and_stacks_parallel_jobs(self):
        page = self.page
        flow = dict(id='f', name='Delivery', stages=[[dict(id='build', name='Builder', rules=[])]])
        task = dict(id='1', flowId='f', request='Build changes\n' * 20, status='failure')
        runs = [dict(id=str(i), flowId='f', taskId='1', agentId='build', agentName='Builder',
                     runNumber=i, status='success', parents=[], sessionId=f's{i}') for i in range(1, 11)]
        runs[-1]['status'] = 'failure'
        review = dict(runs[0], id='r', parents=['10'], agentId='review', agentName='Review', status='running')
        tests = dict(review, id='t', agentId='tests', agentName='Tests', sessionId='s2')
        runs.extend([review, tests])
        state = dict(flows=[flow], tasks=[task], runs=runs, queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        await page.get_by_role('button', name='Delivery').click()
        row = page.get_by_role('button', name=re.compile('^#1 Build changes'))
        history = page.get_by_role('group', name='Job history')
        await expect(row).to_contain_text('12 jobs')
        await expect(row.locator('.loading-buoy')).to_be_visible()
        await expect(row).not_to_contain_text('Failure')
        await expect(history).to_have_count(0)
        for width in (1280, 390):
            await page.set_viewport_size(dict(width=width, height=800))
            await row.click()
            await expect(history).to_contain_text('11 of 11')
            jobs = history.get_by_role('button', name=re.compile('^Jobs '))
            await expect(jobs).to_have_text([re.compile('Review'), re.compile('Tests')])
            self.assertLess((await jobs.first.bounding_box())['y'], (await jobs.last.bounding_box())['y'])
            self.assertTrue(await history.evaluate('el => el.scrollWidth <= el.clientWidth'))
            await history.get_by_role('button', name='Previous step').click()
            await expect(jobs).to_have_count(1)
            await expect(jobs).to_contain_text('Failure')
            await history.get_by_role('button', name='First step').click()
            await expect(history).to_contain_text('1 of 11')
            await row.click()
            await expect(history).to_have_count(0)

        await row.click()
        await history.get_by_role('button', name='Previous step').click()
        runs.append(dict(review, id='manual', agentId='ship', agentName='Ship', manual=True))
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await expect(history).to_contain_text('10 of 12')
        await history.get_by_role('button', name='Latest step').click()
        await expect(history).to_contain_text('Manual')
        runs.append(dict(review, id='new', parents=['manual'], runNumber=2))
        await self.emit(dict(type='flow.state', flowRevision=3, state=state))
        await expect(history).to_contain_text('13 of 13')
        await expect(history.get_by_role('button', name='Jobs Review · #2')).to_be_visible()

    async def test_flow_submit_shows_running_and_queued_tasks_on_first_input(self):
        page = self.page
        first = dict(id='start', name='Input', input=True, rules=[])
        other = dict(first, id='other', name='Other')
        agent = dict(id='build', name='Builder', mode='slop',
                     rules=[dict(agentId=node['id'], event='input') for node in (first, other)])
        flow = dict(id='f', name='Delivery', stages=[[first, other, agent]], graph=True)
        state = dict(flows=[flow], tasks=[], runs=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        await page.get_by_role('button', name='Delivery').click()
        await expect(page.get_by_role('heading', name='Delivery', exact=True)).to_be_visible()
        await expect(page.get_by_role('button', name='Pause flow')).to_have_count(0)
        entry = page.get_by_role('button', name='Input', exact=True)
        for number, status in enumerate(('running', 'queued'), 1):
            await page.get_by_role('button', name='Other', exact=True).click()
            await page.get_by_role('button', name='Add task').click()
            dialog = page.get_by_role('dialog', name='Add task')
            await dialog.get_by_label('What needs to be done?').fill('Build changes')
            await dialog.get_by_role('button', name='Add task').click()
            request = await self.next_request('flow.submit')
            self.assertEqual(request['flowId'], flow['id'])
            self.assertNotIn('inputId', request)
            self.assertNotIn('taskNumber', request)
            task = dict(id=str(number + 10), taskNumber=number, flowId='f', request=request['request'], status=status)
            state['tasks'].append(task)
            state['runs'].append(dict(id=f'r{number}', flowId='f', taskId=task['id'], runNumber=number, agentId='build',
                                      agentName='Builder', status=status, parents=[]))
            await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=number + 1, state=state))
            await expect(dialog).to_have_count(0)
            await expect(entry).to_have_attribute('aria-pressed', 'true')
            await expect(page.get_by_role('heading', name=f'Tasks {number}')).to_be_visible()
            activity = page.get_by_role('group', name='Flow activity')
            await expect(activity.get_by_role('status')).to_have_accessible_name('1 running')
            await expect(page.get_by_text(f'#{number} Build changes', exact=True)).to_be_visible()
            await expect(page.get_by_text('1 job', exact=True)).to_have_count(number)
            await expect(page.locator('.tasks').get_by_role('img', name=status.capitalize())).to_be_visible()
            await expect(page.get_by_text('All Jobs')).to_have_count(0)
            await expect(page.locator('.row .run')).to_have_count(0)

        await page.get_by_role('button', name='Show Builder jobs').click()
        await page.get_by_role('tab', name='All 2').click()
        await expect(page.get_by_role('button', name='Builder · #2 Build changes · Queued', exact=True)).to_be_disabled()
        # A concurrent edit removes the selected agent, not the task or its queued job.
        flow['stages'] = [[first, other, dict(agent, id='review', name='Reviewer')]]
        await self.emit(dict(type='flow.state', flowRevision=4, state=state))
        await expect(entry).to_have_attribute('aria-pressed', 'true')
        await expect(page.get_by_text('1 job', exact=True)).to_have_count(2)

    async def test_flow_sidebar_tracks_running_jobs_independently_of_notifications_and_decisions(self):
        agent = dict(id='build', name='Builder', rules=[], notify=False)
        flow = dict(id='f', name='Delivery', stages=[[agent]])
        first = dict(id='r1', flowId='f', agentId='build', status='running', parents=[])
        second = dict(first, id='r2', flowId='g')
        state = dict(flows=[flow, dict(flow, id='g', name='Docs')], runs=[first, second], tasks=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        heading = self.page.locator('#flows-heading')
        menu = self.page.get_by_role('navigation', name='Flows')
        delivery = menu.get_by_role('button', name='Delivery')
        docs = menu.get_by_role('button', name='Docs')
        for target in (heading, delivery, docs):
            buoy = target.locator('.loading-buoy')
            await expect(buoy).to_be_visible()
            await expect(buoy).not_to_have_css('mask-position', '0% 0%')
            title = target.locator('.recent-session-title')
            self.assertLess((await buoy.bounding_box())['x'], (await title.bounding_box())['x'])
        await expect(menu.locator('.recent-session .ds-icon')).to_have_count(0)

        first['status'] = 'success'
        validation = dict(first, id='v', agentId='check', humanValidation=True,
                          status='waiting', awaitingDecision=True, parents=['r1'])
        state['runs'].append(validation)
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await expect(delivery.locator('.ds-icon')).to_be_visible()
        await expect(delivery.locator('.loading-buoy')).to_have_count(0)
        await expect(docs.locator('.loading-buoy')).to_be_visible()
        await expect(heading.locator('.loading-buoy')).to_be_visible()
        hand = self.page.get_by_role('button', name='Flow Inbox', exact=True).get_by_role('img', name='Awaiting decision')
        await expect(hand).to_be_visible()
        await expect(heading.get_by_role('img', name='Awaiting decision')).to_have_count(0)

        second['status'] = 'success'
        state['runs'].append(dict(second, id='r3', status='queued'))
        await self.emit(dict(type='flow.state', flowRevision=3, state=state))
        await expect(heading.locator('.loading-buoy')).to_have_count(0)
        await expect(menu.locator('.loading-buoy')).to_have_count(0)
        await expect(docs.locator('.ds-icon')).to_be_visible()
        await expect(hand).to_be_visible()
        await expect(heading.get_by_role('img', name='Awaiting decision')).to_have_count(0)

        # A reply shows activity instead of a request for intervention.
        validation['status'] = 'running'
        await self.emit(dict(type='flow.state', flowRevision=4, state=state))
        for target in (heading, delivery):
            await expect(target.locator('.loading-buoy')).to_be_visible()
            await expect(target.get_by_role('img', name='Awaiting decision')).to_have_count(0)
        await expect(hand).to_have_count(0)
        await self.page.emulate_media(reduced_motion='reduce')
        for target in (heading, delivery):
            await expect(target.locator('.loading-buoy')).to_have_css('mask-position', '0% 0%')
        validation['status'] = 'waiting'
        await self.emit(dict(type='flow.state', flowRevision=5, state=state))
        await expect(hand).to_be_visible()

    async def test_unread_flow_jobs_show_anchor_only_on_inbox_and_keep_status_on_read(self):
        page = self.page
        build = dict(id='a', name='Build', rules=[], notify=True, notifyFailure=True, notifySuccess=True)
        review = dict(id='b', name='Review', rules=[])
        flow = dict(id='f', name='Delivery', stages=[[build, review]])
        task = dict(id='1', flowId='f', request='Check the release', status='failure')
        failure = dict(id='r1', flowId='f', taskId='1', agentId='a', agentName='Build', parents=[],
                       sessionId=self.session['id'], status='failure', unread=False)
        quiet = dict(failure, id='r2', agentId='b', agentName='Review', sessionId='s2', status='success')
        running = dict(failure, id='r3', runNumber=3, sessionId='s3', status='running')
        success = dict(failure, id='r4', runNumber=4, sessionId='b' * 32, status='success')
        self.histories[success['sessionId']] = (dict(self.session, id=success['sessionId']), [])
        queued = dict(failure, id='r5', runNumber=5, sessionId='', status='queued')
        read = dict(success, id='r6', runNumber=6, sessionId='s6')
        state = dict(flows=[flow, dict(flow, id='other', name='Other')], tasks=[task],
                     runs=[quiet, failure, running, success, queued, read], queues=[])
        await self.emit(dict(type='execution.completed', info=dict(agent_flows=True)))
        await self.emit(dict(type='flow.state', flowRevision=1, state=state))
        menu = page.get_by_role('navigation', name='Flows')
        delivery = menu.get_by_role('button', name='Delivery')
        await delivery.click()
        node = page.get_by_role('button', name='Show Build jobs')
        await node.click()
        await page.get_by_role('tab', name='All 5').click()
        job = page.get_by_role('button', name='Build · #1 Check the release · Failure', exact=True)
        anchor = '.session-sprite.anchor'
        await expect(job).to_be_visible()
        await expect(page.locator(anchor)).to_have_count(0)
        inbox = page.get_by_role('button', name='Flow Inbox', exact=True)
        await inbox.click()
        await expect(page.get_by_text('No notifications.')).to_be_visible()
        await expect(page.get_by_role('button', name='Clear all')).to_be_disabled()
        await page.get_by_role('button', name='Back to flow').click()

        failure['unread'] = success['unread'] = True
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))

        async def aggregates(unread):
            await expect(inbox).to_be_visible()
            await expect(inbox.locator(anchor)).to_have_count(int(unread))
            await expect(page.locator(anchor)).to_have_count(int(unread))
            await expect(page.locator('.flow-panel header .loading-buoy')).to_be_visible()
            for scope in (page.locator('#flows-heading'), delivery, node):
                await expect(scope.locator('.loading-buoy')).to_be_visible()
                await expect(scope.locator('.job-flag')).to_have_count(0)
            await expect(menu.get_by_role('button', name='Other').locator('.flow-signals')).to_have_count(0)
            await expect(page.get_by_role('button', name='Show Review jobs').locator('.flow-signals')).to_have_count(0)

        await aggregates(True)
        await expect(delivery.locator('.ds-icon')).to_have_count(0)
        await expect(node).to_have_text('Build')
        await expect(node).to_have_attribute('title', re.compile('1 running'))
        rows = page.locator('.row .run')
        alerts = page.locator('.flow-panel .result')
        await expect(alerts).to_have_count(0)

        await inbox.click()
        await expect(alerts).to_have_count(2)
        await expect(page.get_by_role('group', name='Flow nodes')).to_have_count(0)
        await expect(alerts.locator('.job-flag.success')).to_have_count(1)
        await expect(alerts.locator('.job-flag:not(.success)')).to_have_count(1)
        for status, color in [('Success', FLOW_SUCCESS), ('Failure', FLOW_FAILURE)]:
            await expect(alerts.get_by_text(status, exact=True)).to_have_css('color', color)
        await expect(inbox.locator(anchor)).to_have_css('mask-image', re.compile('session_anchor'))
        await page.get_by_role('button', name='Back to flow').click()
        await expect(rows.locator('.job-flag')).to_have_count(3)
        positions = await rows.locator('.summary').evaluate_all('els => els.map(el => el.getBoundingClientRect().left)')
        self.assertEqual(len(set(positions)), 1)
        flag_left = (await job.locator('.job-flag').bounding_box())['x']
        await page.get_by_role('button', name='Input', exact=True).click()
        await page.get_by_text('#1 Check the release', exact=True).click()
        await page.get_by_role('button', name='First step').click()
        related = page.get_by_role('button', name='Jobs Build · #1')
        await expect(related.locator('.job-flag:not(.success)')).to_be_visible()
        for _ in range(2):
            await page.get_by_role('button', name='Next step').click()
        await expect(page.get_by_role('button', name='Jobs Build · #4').locator('.job-flag.success')).to_be_visible()
        await page.get_by_role('button', name='First step').click()
        await expect(page.locator('.flow-panel').locator(anchor)).to_have_count(0)
        await related.click()
        request = await self.next_request('flow.read')
        self.assertEqual(request['runId'], failure['id'])
        failure['unread'] = False
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=3, state=state))
        await page.get_by_role('button', name='Back to flow').click()
        await page.get_by_text('#1 Check the release', exact=True).click()
        await page.get_by_role('button', name='First step').click()
        await expect(related.locator('.job-flag')).to_be_visible()
        await node.click()
        await page.get_by_role('tab', name='All 5').click()
        await aggregates(True)
        self.assertEqual((await job.locator('.job-flag').bounding_box())['x'], flag_left)
        self.assertEqual((await job.locator('.summary').bounding_box())['x'], positions[0])
        await inbox.click()
        await expect(alerts).to_have_count(1)
        await alerts.click()
        self.assertEqual((await self.next_request('session.attach'))['sessionId'], success['sessionId'])
        request = await self.next_request('flow.read')
        self.assertEqual(request['runId'], success['id'])
        success['unread'] = False
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=4, state=state, info=dict(agent_flows=True)))
        await page.get_by_role('button', name='Back to Inbox').click()
        await expect(page.get_by_text('No notifications.')).to_be_visible()
        await page.get_by_role('button', name='Back to flow').click()
        await aggregates(False)
        await expect(alerts).to_have_count(0)
        build['notify'] = False
        await self.emit(dict(type='flow.state', flowRevision=5, state=state))
        await expect(page.locator('.flow-panel h1 .flow-signals')).to_have_count(0)
        for scope in (delivery, page.locator('#flows-heading'), node):
            await expect(scope.locator('.loading-buoy')).to_be_visible()

    async def test_flow_sessionless_error_and_long_names_fit_without_hiding_signals(self):
        page = self.page
        name = 'Integration checks for all supported release platforms'
        agent = dict(id='a', name=name, rules=[], notify=True, notifyFailure=True)
        flow = dict(id='f', name='Delivery of a feature with a long title', version=12, stages=[[agent]])
        error = dict(id='err', flowId='f', taskId='1', agentId='a', agentName=name, parents=[],
                     sessionId='', status='error', output='Missing provider', unread=True)
        state = dict(flows=[flow], tasks=[], runs=[error], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        delivery = page.get_by_role('navigation', name='Flows').get_by_role('button', name='Delivery')
        await expect(delivery.locator('.loading-buoy')).to_have_count(0)
        await expect(delivery.locator('.anchor')).to_have_count(0)
        await delivery.click()
        state['runs'].append(dict(error, id='active', status='running', sessionId='s2', output='', unread=False))
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        node = page.get_by_role('button', name=f'Show {name} jobs')
        await node.click()
        await page.get_by_role('tab', name='All 2').click()
        job = page.locator('.run').filter(has=page.locator('.job-flag'))
        await expect(job).to_be_enabled()
        sidebar = page.locator('#session-sidebar')
        new_chat = sidebar.get_by_role('button', name='New session', exact=True)
        inbox = sidebar.get_by_role('button', name='Flow Inbox', exact=True)
        flows = sidebar.locator('#flows-heading')
        for width in (1280, 360):
            await page.set_viewport_size(dict(width=width, height=800))
            await expect(node.locator('.loading-buoy')).to_be_visible()
            await expect(job.locator('.job-flag:not(.success)')).to_be_visible()
            await expect(page.locator('.flow-panel h1 .loading-buoy')).to_be_visible()
            self.assertTrue(await node.evaluate('''el => {
                const text = el.querySelector('.name').getBoundingClientRect();
                const pair = el.querySelector('.flow-signals').getBoundingClientRect();
                const port = el.parentElement.querySelector('.output .dot').getBoundingClientRect();
                return text.width > 0 && text.bottom <= pair.top && pair.bottom <= port.top;
            }'''))
            self.assertTrue(await page.locator('.flow-panel').evaluate('el => el.scrollWidth <= el.clientWidth'))
            if width == 360:
                await page.get_by_role('button', name='Saved sessions').click()
            await expect(inbox).to_have_text('Flow Inbox')
            await expect(inbox).to_have_attribute('title', 'Flow Inbox')
            await expect(flows).to_have_text('Flows')
            await expect(inbox.locator('.session-sprite.anchor')).to_be_visible()
            for item in (new_chat, flows, inbox, delivery):
                await expect(item).to_be_in_viewport()
            chat_box = await new_chat.bounding_box()
            heading_box = await flows.bounding_box()
            inbox_box = await inbox.bounding_box()
            delivery_box = await delivery.bounding_box()
            self.assertLessEqual(heading_box['y'] + heading_box['height'], inbox_box['y'])
            self.assertLessEqual(inbox_box['y'] + inbox_box['height'], delivery_box['y'])
            self.assertLessEqual(delivery_box['y'] + delivery_box['height'], chat_box['y'])
        await inbox.click()
        await expect(page.get_by_role('heading', name='Flow Inbox', exact=True)).to_be_visible()
        self.assertTrue(await page.locator('.flow-panel').evaluate('el => el.scrollWidth <= el.clientWidth'))
        result = page.locator('.flow-panel .result')
        await expect(result).to_contain_text('No session')
        await expect(result).to_contain_text('Missing provider')
        await expect(result.locator('.flow-status')).to_have_css('color', FLOW_FAILURE)
        await expect(result).to_be_disabled()
        await result.click(force=True)
        self.assertFalse(any(r['type'] == 'flow.read' for r in self.requests))
        await page.get_by_role('button', name='Clear', exact=True).click()
        request = await self.next_request('flow.read')
        self.assertEqual(request['runId'], error['id'])
        error['unread'] = False
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=3, state=state))
        await expect(page.get_by_text('No notifications.')).to_be_visible()
        await expect(page.get_by_role('button', name='Clear all', exact=True)).to_be_disabled()
        await page.get_by_role('button', name='Back to flow').click()
        await expect(job.locator('.anchor')).to_have_count(0)
        await expect(job.locator('.job-flag')).to_be_visible()
        await expect(job).to_be_disabled()
        await expect(page.get_by_text('Missing provider')).to_be_visible()
        self.assertFalse(any(r['type'] == 'session.attach' for r in self.requests))
        await page.get_by_role('button', name='Saved sessions').click()
        await expect(inbox.locator('.session-sprite')).to_have_count(0)
        for item, box in ((flows, heading_box), (inbox, inbox_box)):
            await expect(item).to_be_in_viewport()
            self.assertEqual((await item.bounding_box())['y'], box['y'])
        await expect(delivery).to_be_in_viewport()
        await expect(new_chat).to_be_in_viewport()
        # Clearing the unread signal changes the Inbox height above both rows.
        self.assertEqual((await new_chat.bounding_box())['y'] - (await delivery.bounding_box())['y'],
                         chat_box['y'] - delivery_box['y'])

    async def test_flow_inbox_running_and_completion_acknowledge_the_same_run_separately(self):
        page = self.page
        agent = dict(id='build', name='Build', rules=[], notify=False, inboxRunning=True, inboxSuccess=True)
        flow = dict(id='f', name='Delivery', stages=[[agent]])
        run = dict(id='job', flowId='f', taskId='1', agentId='build', agentName='Build', sessionId=self.session['id'],
                   parents=[], status='running', unread=False)
        state = dict(flows=[flow], runs=[run], tasks=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        inbox = page.get_by_role('button', name='Flow Inbox', exact=True)
        await inbox.click()
        await expect(page.get_by_text('No notifications.')).to_be_visible()
        run['unread'] = True
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        row = page.get_by_role('button', name='Build #1 · Running')
        await expect(row.locator('.loading-buoy')).to_be_visible()
        await expect(inbox.locator('.anchor')).to_be_visible()
        await expect(page.locator('#flows-heading .loading-buoy')).to_be_visible()
        self.assertFalse(any(request['type'] == 'flow.read' for request in self.requests))
        await row.click()
        started = await self.next_request('flow.read')
        self.assertEqual((started['runId'], started['status']), ('job', 'running'))
        run['status'] = 'success'
        await self.emit(dict(type='flow.state', flowRevision=3, state=state, requestId=started['requestId']))
        finished = await self.next_request('flow.read')
        self.assertEqual((finished['runId'], finished['status']), ('job', 'success'))
        run['unread'] = False
        await self.emit(dict(type='flow.state', flowRevision=4, state=state, requestId=finished['requestId']))
        await expect(inbox.locator('.anchor')).to_have_count(0)
        await page.get_by_role('button', name='Back to Inbox').click()
        await expect(page.get_by_text('No notifications.')).to_be_visible()

    async def test_flow_inbox_clear_and_swipe_acknowledge_only_the_chosen_job(self):
        page = self.page
        validation = dict(id='v', name='Human validation', humanValidation=True, rules=[])
        flow = dict(id='f', name='Delivery', stages=[[dict(id='a', name='Build', rules=[]), validation]])
        runs = [dict(id=str(n), flowId='f', taskId=str(n), agentId='a', agentName='Build', status='success',
                     parents=[], sessionId=f'chat{n}', unread=True) for n in range(1, 13)]
        runs[-1]['status'] = 'failure'
        runs[-2]['status'] = 'running'
        runs.append(dict(runs[-1], id='waiting', agentId='v', agentName=validation['name'], sessionId='validator',
                         status='waiting', humanValidation=True, awaitingDecision=True, sourceName='Build'))
        state = dict(flows=[flow], runs=runs, queues=[], tasks=[
            dict(id='12', flowId='f', request='Restore unsent drafts on reconnection', status='waiting'),
            dict(id='11', flowId='f', request='Add keyboard shortcuts', status='running')])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True, flow_human_validation=True)))
        await page.get_by_role('button', name='Flow Inbox', exact=True).click()
        group = page.get_by_role('region', name='Delivery')
        pending = group.get_by_role('button', name='Human validation #12')
        failure = group.get_by_role('button', name='Build #12')
        clear = group.get_by_role('group', name='Build #12', exact=True).get_by_role('button', name='Clear')
        for width in (1280, 390):
            await page.set_viewport_size(dict(width=width, height=800))
            await expect(pending).to_be_in_viewport()
            await expect(group.get_by_role('button', name='Approve')).to_be_in_viewport()
            await expect(clear).to_be_in_viewport()
            body = await failure.bounding_box()
            self.assertLessEqual(body['x'] + body['width'], (await clear.bounding_box())['x'])
            self.assertTrue(await group.evaluate('el => el.scrollWidth <= el.clientWidth'))
            await page.screenshot(path=str(ROOT / f'build-ai/flow-inbox-{width}.png'), animations='disabled')

        cdp = await page.context.new_cdp_session(page)
        await cdp.send('Emulation.setTouchEmulationEnabled', {'enabled': True})

        async def swipe(button, dx, dy=0, end='touchEnd'):
            box = await button.bounding_box()
            x, y = box['x'] + box['width'] * .8, box['y'] + box['height'] / 2
            for kind, points in [('touchStart', [dict(x=x, y=y)]), ('touchMove', [dict(x=x+dx, y=y+dy)]), (end, [])]:
                await cdp.send('Input.dispatchTouchEvent', dict(type=kind, touchPoints=points))

        await swipe(pending, -120)
        await swipe(failure, -120, end='touchCancel')
        await swipe(failure, -25)
        await expect(failure).to_be_enabled()
        self.assertFalse(any(r['type'] in ('flow.read', 'flow.decide', 'session.attach') for r in self.requests))

        async def acknowledge(run, revision):
            request = await self.next_request('flow.read')
            self.assertEqual((request['runId'], request['status']), (run['id'], run['status']))
            run['unread'] = False
            await self.emit(dict(type='flow.state', flowRevision=revision, state=state, requestId=request['requestId']))
            await expect(group.get_by_role('group', name=f"Build #{run['id']}", exact=True)).to_have_count(0)
            await expect(pending).to_be_visible()

        await swipe(failure, -120)
        await acknowledge(runs[-2], 2)
        await group.get_by_role('group', name='Build #11').get_by_role('button', name='Clear').click()
        await acknowledge(runs[-3], 3)
        await swipe(group.get_by_role('button', name='Build #10'), -10, -140)
        await expect(group.get_by_role('heading', name='Delivery')).not_to_be_in_viewport()
        self.assertEqual([r['runId'] for r in self.requests if r['type'] == 'flow.read'], ['12', '11'])
        self.assertFalse(any(r['type'] in ('flow.decide', 'session.attach') for r in self.requests))

    async def test_flow_inbox_clears_one_snapshot_across_flows_except_pending_jobs(self):
        page = self.page
        builder = dict(id='build', name='Build', rules=[])
        reviewer = dict(id='review', name='Review', rules=[])
        validation = dict(id='confirm', name='Human validation', humanValidation=True, rules=[])
        flow = dict(id='f', name='Delivery', stages=[[builder, reviewer, validation]])
        success = dict(id='s', flowId='f', taskId='1', agentId='build', agentName='Build',
                       status='success', parents=[], sessionId='s1', unread=True)
        error = dict(success, id='e', taskId='2', status='error', sessionId='')
        review = dict(success, id='r', agentId='review', agentName='Review', sessionId='s2')
        other = dict(success, id='o', flowId='g', sessionId='s3', status='running')
        elsewhere = dict(success, id='read-elsewhere', sessionId='s5')
        waiting = dict(success, id='waiting', flowId='g', agentId='confirm', agentName=validation['name'], status='waiting',
                       sessionId='validator', humanValidation=True, awaitingDecision=True, sourceName='Build')
        runs = [success, elsewhere, error, review, other, waiting, dict(success, id='old', sessionId='s4', unread=False)]
        state = dict(flows=[flow, dict(flow, id='g', name='Other')], tasks=[], runs=runs, queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True, flow_human_validation=True)))
        inbox = page.get_by_role('button', name='Flow Inbox', exact=True)
        await expect(inbox.get_by_role('img', name='Awaiting decision')).to_be_visible()
        await expect(inbox.locator('.anchor')).to_be_visible()
        await inbox.click()
        delivery = page.get_by_role('region', name='Delivery')
        other_group = page.get_by_role('region', name='Other')
        await expect(other_group.locator('.result')).to_have_count(2)
        await expect(delivery.locator('.result')).to_have_count(4)
        await page.get_by_role('button', name='Back to chat').click()
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_visible()
        self.assertFalse(any(request['type'] == 'flow.read' for request in self.requests))
        await page.get_by_role('button', name='New flow').click()
        name = page.get_by_label('Flow name', exact=True)
        await name.fill('Draft')
        await inbox.click()
        await expect(name).to_be_hidden()
        await page.get_by_role('button', name='Back to flow').click()
        await expect(name).to_have_value('Draft')
        await page.get_by_role('button', name='Cancel', exact=True).click()
        await page.get_by_role('button', name='Delivery').click()
        build = page.get_by_role('button', name='Show Build jobs')
        await build.click()
        clear = page.get_by_role('button', name='Clear all', exact=True)
        await expect(clear).to_have_count(0)
        await inbox.click()
        await expect(clear).to_have_count(1)
        alerts = delivery.locator('.result')
        await expect(alerts).to_have_count(4)
        await expect(alerts.first).to_contain_text('Review')
        await clear.click()
        pending = {run['id']: run for run in (success, error, review, other)}
        for revision in (2, 3, 4, 5):
            request = await self.next_request('flow.read')
            await expect(clear).to_be_disabled()
            pending.pop(request['runId'])['unread'] = False
            if revision == 2:
                elsewhere['unread'] = False
                runs.append(dict(error, id='new', taskId='3', unread=True))
            await self.emit(dict(type='flow.state', flowRevision=revision, requestId=request['requestId'], state=state))

        await expect(clear).to_be_enabled()
        await expect(alerts).to_have_count(1)
        await expect(alerts).to_contain_text('#3')
        single = delivery.get_by_role('button', name='Clear', exact=True)
        await single.click()
        refused = await self.next_request('flow.read')
        await self.emit(dict(type='request.failed', requestId=refused['requestId'], error='Could not clear'))
        await expect(page.get_by_text('Could not clear')).to_be_visible()
        await single.click()
        request = await self.next_request('flow.read')
        self.assertEqual(request['runId'], 'new')
        runs[-1]['unread'] = False
        await self.emit(dict(type='flow.state', flowRevision=6, requestId=request['requestId'], state=state))
        await expect(clear).to_be_disabled()
        await expect(other_group.locator('.result')).to_have_count(1)
        await page.get_by_role('button', name='Back to flow').click()
        await expect(inbox).to_be_visible()
        await expect(inbox.locator('.anchor')).to_have_count(0)
        await expect(inbox.get_by_role('img', name='Awaiting decision')).to_be_visible()
        await expect(page.get_by_role('button', name='Other').locator('.session-sprite')).to_have_count(0)
        self.assertFalse(any(r['type'] in ('flow.decide', 'session.attach') for r in self.requests))

    async def test_flow_job_flags_keep_exact_status_and_respect_reduced_motion(self):
        page = self.page
        await self.finish_workspace_turn()
        toggle = page.get_by_role('switch', name='Slop mode')
        await toggle.click()
        await expect(toggle).to_be_checked()
        flow = dict(id='f', name='Delivery', stages=[[dict(id='build', name='Builder', rules=[])]])
        task = dict(id='1', flowId='f', request='Build changes', status='running')
        runs = [dict(id=status, flowId='f', taskId='1', agentId='build', agentName='Builder',
                     runNumber=i, status=status, parents=[], sessionId=status if status != 'error' else '')
                for i, status in enumerate(('success', 'failure', 'error', 'running', 'queued'), 1)]
        state = dict(flows=[flow], tasks=[task], runs=runs, queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        await page.get_by_role('button', name='Delivery').click()
        await page.get_by_role('button', name='Show Builder jobs').click()
        await self.expect_job_tabs(5, 'Running 1', 'Success 1', 'Failure 1')
        await page.get_by_role('tab', name='All 5').click()
        await expect(page.get_by_role('tab', name='Success 1')).to_have_css('color', FLOW_SUCCESS)
        await expect(page.get_by_role('tab', name='Failure 1')).to_have_css('color', FLOW_FAILURE)

        def job(number, status):
            return page.get_by_role('button', name=f'Builder · #{number} Build changes · {status}', exact=True)

        for number, status in enumerate(('Success', 'Failure', 'Error'), 1):
            row = job(number, status)
            flag = row.locator('.job-flag')
            sprite = 'job_success' if status == 'Success' else 'job_torn'
            color = FLOW_SUCCESS if status == 'Success' else FLOW_FAILURE
            await expect(row.locator('.flow-status')).to_have_css('color', color)
            await expect(row.locator('.session-signal > *')).to_have_count(1)
            await expect(flag).to_have_css('mask-image', re.compile(rf'{sprite}.*\.png'))
            await expect(flag).to_have_css('background-color', color)
            await expect(flag).not_to_have_css('mask-position', '0% 0%')
            await expect(row).to_contain_text(status)
        await expect(job(3, 'Error')).to_be_disabled()
        await expect(job(4, 'Running').locator('.loading-buoy')).to_be_visible()
        await expect(job(4, 'Running')).to_contain_text('Running')
        await expect(job(4, 'Running').locator('.flow-status')).to_have_css('color', FLOW_INFO)
        await expect(job(5, 'Queued')).to_contain_text('Queued')
        await expect(job(5, 'Queued').locator('.flow-status')).to_have_css('color', 'rgb(230, 237, 243)')
        flags = page.locator('.run .job-flag')
        await expect(flags).to_have_count(3)

        await page.emulate_media(reduced_motion='reduce')
        await page.set_viewport_size(dict(width=390, height=800))
        await expect(flags).to_have_count(3)
        for flag in await flags.all():
            await expect(flag).to_be_visible()
            await expect(flag).to_have_css('mask-position', '0% 0%')
        await page.get_by_role('button', name='Input', exact=True).click()
        await page.get_by_text('#1 Build changes', exact=True).click()
        for _ in range(2):
            await page.get_by_role('button', name='Previous step').click()
        await expect(page.get_by_role('group', name='Job history').locator('.job-flag')).to_have_count(1)
        await expect(page.get_by_role('button', name='Jobs Builder · #3')).to_contain_text('Error')

    async def test_flow_jobs_show_agent_numbers_and_frozen_versions(self):
        builder = dict(id='build', name='Builder', rules=[])
        reviewer = dict(id='review', name='Reviewer', rules=[dict(agentId='build')])
        flow = dict(id='flow', name='Delivery', stages=[[builder], [reviewer]])
        task = dict(id='42', flowId='flow', request='Review changes', status='success')
        parent = dict(id='input', flowId='flow', taskId='42', agentId='build', agentName='Builder',
                      status='success', output='Patch ready', parents=[])
        run = dict(id='run', flowId='flow', taskId='42', agentId='review', agentName='Reviewer',
                   sessionId=self.session['id'], anchor='work', parents=['input'], status='success')
        state = dict(flows=[flow], tasks=[task], runs=[parent, run], queues=[])
        self.history_records = [dict(id='work', role='user', content=[dict(type='text', text=task['request'])])]
        await self.emit(dict(type='execution.completed', info=dict(agent_flows=True)))
        await self.emit(dict(type='flow.state', flowRevision=1, state=state))
        # Older daemons only supply the task identifier.
        await expect(self.page.get_by_role('heading', name='Reviewer #42', exact=True)).to_be_visible()

        flow['version'] = 3
        parent['runNumber'], run['runNumber'] = 2, 1
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await expect(self.page.get_by_role('heading', name='Reviewer #1', exact=True)).to_be_visible()

        parent['flowVersion'] = run['flowVersion'] = 1
        await self.emit(dict(type='flow.state', flowRevision=8, state=state))
        await expect(self.page.get_by_role('heading', name='Reviewer #1 · Flow v1', exact=True)).to_be_visible()
        await expect(self.page.locator('.flow-input strong')).to_have_text('Builder #2 · Flow v1')
        await expect(self.page.locator('.flow-input').get_by_text('Success', exact=True)).to_have_css('color', FLOW_SUCCESS)
        state['runs'].append(dict(parent, id='next', parents=['run'], status='running', runNumber=3))
        await self.emit(dict(type='flow.state', flowRevision=9, state=state))
        await self.page.set_viewport_size(dict(width=360, height=800))
        await self.page.get_by_role('button', name='Triggers', exact=True).click()
        result = self.page.get_by_role('menuitem', name='Builder #2 · Flow v1 · success')
        await expect(result.locator('.job-flag.success')).to_be_visible()
        await expect(result.locator('.job-flag')).to_have_css('background-color', FLOW_SUCCESS)
        active = self.page.get_by_role('menuitem', name='Builder #3 · Flow v1 · running')
        await expect(active.locator('.loading-buoy')).to_be_visible()
        await expect(active.get_by_text('Builder #3 · Flow v1', exact=True)).to_be_visible()
        await expect(active).not_to_contain_text('running')
        await self.page.keyboard.press('Escape')
        await self.page.set_viewport_size(dict(width=1280, height=800))
        state['runs'].pop()
        await self.emit(dict(type='flow.state', flowRevision=10, state=state))
        await self.page.get_by_role('button', name='Back to flow').click()
        panel = self.page.get_by_role('region', name='Flow', exact=True)
        await expect(panel.get_by_role('heading', name='Delivery v3', exact=True)).to_be_visible()
        activity = panel.get_by_role('group', name='Flow activity')
        await expect(activity.get_by_role('heading')).to_have_accessible_name('Tasks 1')
        await panel.get_by_role('button', name='#42 Review changes').click()
        await expect(panel.get_by_role('button', name='Jobs Reviewer')).to_contain_text('#1 · Flow v1')
        await panel.get_by_role('button', name='Show Reviewer jobs').click()
        await panel.get_by_role('tab', name='Success 1').click()
        await expect(panel.get_by_role('button', name='Reviewer · #1 · Flow v1 Review changes · Success', exact=True)).to_contain_text('#1 · Flow v1 Review changes')
        await panel.get_by_role('button', name='Show Builder jobs').click()
        await panel.get_by_role('tab', name='All 1').click()
        await expect(panel.get_by_role('button', name='Builder · #2 · Flow v1 Review changes · Success', exact=True)).to_be_visible()
        await expect(activity.get_by_role('heading')).to_have_accessible_name('Jobs 1')
        await expect(panel.get_by_text('Triggered', exact=True)).to_have_count(0)
        await expect(panel.get_by_role('button', name='Triggered Reviewer')).to_have_count(0)

    async def test_flow_verdicts_render_live_and_survive_resuming_and_history_refresh(self):
        session = self.session['id']
        task = dict(id='1', request='Review changes')
        run = dict(id='run', agentName='Reviewer', taskId='1', sessionId=session, anchor='work',
                   parents=[], status='running', output='')
        state = dict(flows=[], tasks=[task], runs=[run], queues=[])

        def message(key, role, text, **metadata):
            return dict(id=key, role=role, metadata=metadata, content=[dict(type='text', text=text)])

        records = [message('work', 'user', task['request']),
                   message('failed', 'assistant', 'Need **context**', flow_success=False),
                   message('resume', 'user', 'Try again'),
                   message('progress', 'assistant', 'Checking', flow_success='false'),
                   message('passed', 'assistant', 'Looks **good**', flow_success=True)]
        await self.emit(dict(type='flow.state', flowRevision=1, state=state))
        await self.emit(dict(type='harness.message_arrived', sessionId=session, messages=records[:1]))
        await self.emit(dict(type='provider.message_arrived', sessionId=session, messages=records[1:2]))
        failed = self.page.locator('[data-message-id="failed"]')
        failure = failed.locator('.run-verdict strong')
        await expect(failure).to_have_text('Failure')
        await expect(failure).to_have_css('color', FLOW_FAILURE)
        await expect(failed.locator('p strong')).to_have_text('context')
        await self.emit(dict(type='harness.message_arrived', sessionId=session, messages=records[2:3]))
        await self.emit(dict(type='provider.message_arrived', sessionId=session, messages=records[3:]))
        passed = self.page.locator('[data-message-id="passed"]')
        success = passed.get_by_text('Success', exact=True)
        await expect(success).to_be_visible()
        await expect(passed.locator('.run-verdict')).to_have_text('Reviewer · Success')
        await expect(success).to_have_css('color', FLOW_SUCCESS)
        await expect(passed.locator('p strong')).to_have_text('good')
        await expect(self.page.locator('[data-message-id="progress"]')).not_to_contain_text(re.compile('Success|Failure'))
        await expect(failure).to_have_text('Failure')

        run.update(status='success', output='Looks **good**')
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        self.history_records = [*records[:-1], dict(records[-1], textPart=0)]
        await self.emit(dict(type='execution.completed'))
        await expect(passed).to_have_attribute('data-text-part', '0')
        await expect(failure).to_have_text('Failure')
        await expect(failure).to_have_css('color', FLOW_FAILURE)
        await expect(failed.locator('p strong')).to_have_text('context')
        await expect(success).to_be_visible()
        await expect(success).to_have_css('color', FLOW_SUCCESS)

    async def test_flow_sharing_empty_catalog_cancel_and_retry(self):
        page = self.page
        state = dict(flows=[], tasks=[], runs=[], queues=[])
        info = dict(agent_flows=True, flow_sharing=True)
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=info))
        await page.set_viewport_size(dict(width=320, height=640))
        await page.get_by_role('button', name='Saved sessions').click()
        start = page.get_by_role('button', name='Import', exact=True)
        await start.click()
        dialog = page.get_by_role('dialog', name='Import flow')
        field = dialog.get_by_label('Flow string')
        await field.fill('discarded')
        await dialog.get_by_role('button', name='Cancel').click()
        await start.click()
        await expect(field).to_have_value('')
        confirm = dialog.get_by_role('button', name='Import', exact=True)
        await field.fill('  \n  ')
        await expect(confirm).to_be_disabled()
        await field.fill('SOSF1:' + 'é' * (256 * 1024))
        await confirm.click()
        await expect(dialog.get_by_role('alert')).to_contain_text('512 KiB')
        self.assertFalse(any(r['type'] == 'flow.import' for r in self.requests))

        await field.fill('SOSF1:short')
        await confirm.evaluate('button => { button.click(); button.click(); }')
        request = await self.next_request('flow.import')
        await expect(confirm).to_be_disabled()
        await page.keyboard.press('Escape')
        await expect(dialog).to_be_visible()
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Incomplete flow string.'))
        await expect(dialog.get_by_role('alert')).to_have_text('Incomplete flow string.')
        await expect(field).to_have_value('SOSF1:short')
        self.assertTrue(await dialog.evaluate('el => el.scrollWidth <= el.clientWidth'))
        await field.fill('\n SOSF1:corrected \n')
        await expect(dialog.get_by_role('alert')).to_have_count(0)
        await confirm.click()
        request = await self.next_request('flow.import')
        self.assertEqual(request, dict(type='flow.import', requestId=request['requestId'], blueprint='SOSF1:corrected'))
        flow = dict(id='copy', name='Delivery', version=1, stages=[[dict(id='build', name='Build', rules=[])]])
        await self.emit(dict(type='flow.state', flowRevision=2, flowId='copy', state=dict(state, flows=[flow]),
                             requestId=request['requestId']))
        await expect(dialog).to_have_count(0)
        await expect(page.get_by_text('No tasks yet.')).to_be_visible()
        self.assertTrue(await page.locator('.flow-panel header').evaluate('el => el.scrollWidth <= el.clientWidth'))
        await page.get_by_role('button', name='Edit flow').click()
        await expect(page.get_by_label('Flow name', exact=True)).to_have_value('Delivery')
        self.assertEqual([r['type'] for r in self.requests if r['type'].startswith('flow.')], ['flow.import'] * 2)

    async def test_flow_sharing_exports_saved_definition_and_imports_separate_copy(self):
        page = self.page
        flow = dict(id='f', name='Delivery', version=3, stages=[[dict(id='build', name='Build', rules=[])]])
        task = dict(id='1', flowId='f', request='Build changes', status='success')
        state = dict(flows=[flow], tasks=[task], runs=[], queues=[])
        info = dict(agent_flows=True)
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=info))
        rows = page.get_by_role('navigation', name='Flows').get_by_role('button', name='Delivery')
        await rows.click()
        export = page.get_by_role('button', name='Export', exact=True)
        start = page.get_by_role('button', name='Import', exact=True)
        await expect(page.get_by_role('button', name='Edit flow')).to_be_visible()
        await expect(export).to_have_count(0)
        await expect(start).to_have_count(0)
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(info, flow_sharing=True)))
        await export.click()
        request = await self.next_request('flow.export')
        self.assertEqual(request, dict(type='flow.export', requestId=request['requestId'], flowId='f'))
        blueprint = 'SOSF1:' + 'aB7+/' * 80 + 'Xg=='
        await self.emit(dict(type='flow.chunk', requestId=request['requestId'], partIndex=0, data=json.dumps(state)))
        await self.emit(dict(type='flow.state', flowRevision=1, flowId='f', parts=1,
                             requestId=request['requestId'], blueprint=blueprint))
        dialog = page.get_by_role('dialog', name='Export flow')
        await expect(dialog).to_contain_text('not encrypted')
        field = dialog.get_by_label('Flow string')
        await expect(field).to_have_value(blueprint)
        await expect(field).not_to_be_editable()
        await page.context.grant_permissions(['clipboard-read', 'clipboard-write'], origin=self.native.public_url)
        await dialog.get_by_role('button', name='Copy').click()
        await expect(dialog.get_by_role('button', name='Copied')).to_be_visible()
        self.assertEqual(await page.evaluate('navigator.clipboard.readText()'), blueprint)
        await dialog.get_by_role('button', name='Close').click()
        await start.click()
        dialog = page.get_by_role('dialog', name='Import flow')
        await dialog.get_by_label('Flow string').fill(blueprint)
        await dialog.get_by_role('button', name='Import', exact=True).click()
        request = await self.next_request('flow.import')
        self.assertEqual(request['blueprint'], blueprint)
        copy = dict(flow, id='g', version=1)
        await self.emit(dict(type='flow.state', flowRevision=2, flowId='g', state=dict(state, flows=[flow, copy]),
                             requestId=request['requestId']))
        await expect(rows).to_have_count(2)
        await expect(rows.last).to_have_attribute('aria-current', 'page')
        await expect(page.get_by_text('No tasks yet.')).to_be_visible()
        await rows.first.click()
        await expect(page.get_by_text('1 Build changes', exact=False)).to_be_visible()
        self.assertFalse(any(r['type'] in ('flow.save', 'flow.submit') for r in self.requests))

    async def test_flow_retention_saves_only_the_automatic_draft_and_tracks_the_shared_policy(self):
        page = self.page
        state = dict(flows=[], tasks=[], runs=[], queues=[], retention=dict(amount=30, unit='days', automatic=False))
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        await expect(page.get_by_role('button', name='New flow')).to_be_visible()
        action = page.locator('.flow-heading').get_by_role('button', name='Retention')
        await expect(action).to_have_count(0)
        await self.emit(dict(type='flow.state', flowRevision=2, state=state,
                             info=dict(agent_flows=True, flow_retention=True, flow_sharing=True)))
        await expect(page.locator('.flow-heading').get_by_role('button', name='Import')).to_be_visible()
        await action.click()
        dialog = page.get_by_role('dialog', name='Job conversations')
        manual = dialog.get_by_role('spinbutton', name='Delete older than')
        automatic = dialog.get_by_role('spinbutton', name='Automatic deletion age')
        enabled = dialog.get_by_role('checkbox', name='Delete automatically older than')
        save = dialog.get_by_role('button', name='Save')
        saved = dialog.get_by_role('status').filter(has_text='Saved:')
        await expect(saved).to_have_text('Saved: Off')
        await expect(manual).to_have_value('30')
        await expect(automatic).to_have_value('30')
        await expect(enabled).not_to_be_checked()
        await manual.fill('7')
        await expect(save).to_be_disabled()
        await enabled.check()
        for invalid in ('', '1.5', '10000'):
            await automatic.fill(invalid)
            await expect(save).to_be_disabled()
        await automatic.fill('3')
        await dialog.get_by_role('button', name='Automatic deletion age unit').click()
        await dialog.get_by_role('option', name='Months').click()
        await expect(saved).to_have_text('Saved: Off')
        await save.click()
        request = await self.next_request('flow.retention')
        policy = dict(amount=3, unit='months', automatic=True)
        self.assertEqual(request, dict(type='flow.retention', requestId=request['requestId'], **policy))
        await expect(save).to_be_disabled()
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Cannot save policy'))
        await expect(dialog).to_contain_text('Cannot save policy')
        await expect(saved).to_have_text('Saved: Off')
        await save.click()
        request = await self.next_request('flow.retention')
        state['retention'] = policy
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=3, state=state))
        await expect(saved).to_have_text('Saved: On · 3 months')
        await expect(save).to_be_disabled()
        await expect(manual).to_have_value('7')
        await automatic.fill('2')
        await self.emit(dict(type='sessions.changed', flowRevision=4))
        refresh = await self.next_request('flow.list')
        state.update(retention=dict(amount=1, unit='months', automatic=True), retentionError='Automatic deletion failed')
        await self.emit(dict(type='flow.state', requestId=refresh['requestId'], flowRevision=4, state=state))
        await expect(saved).to_have_text('Saved: On · 1 month')
        await expect(automatic).to_have_value('2')
        await expect(dialog).to_contain_text('Automatic deletion failed')
        await dialog.get_by_role('button', name='Close').click()
        await action.click()
        await expect(manual).to_have_value('1')
        await expect(dialog.get_by_role('button', name='Delete older than unit')).to_have_text('Months')
        await enabled.uncheck()
        await save.click()
        request = await self.next_request('flow.retention')
        state['retention']['automatic'] = False
        self.assertEqual(request, dict(type='flow.retention', requestId=request['requestId'], **state['retention']))
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=5, state=state))
        await expect(saved).to_have_text('Saved: Off')
        self.assertFalse(any(r['type'] == 'flow.purge' for r in self.requests))

    async def test_flow_retention_confirms_manual_purge_and_refreshes_jobs_and_inbox(self):
        page = self.page
        flow = dict(id='f', name='Delivery', stages=[[dict(id='build', name='Builder', rules=[])]])
        task = dict(id='1', flowId='f', request='Build changes', status='success')
        job = dict(id='done', flowId='f', taskId='1', agentId='build', agentName='Builder',
                   sessionId='s1', parents=[], status='success', unread=True)
        state = dict(flows=[flow], tasks=[task], runs=[job], queues=[], retention=dict(amount=30, unit='days', automatic=False))
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True, flow_retention=True)))
        await page.get_by_role('button', name='Delivery').click()
        await page.get_by_role('button', name='Show Builder jobs').click()
        await page.get_by_role('tab', name='Success 1').click()
        link = page.get_by_role('button', name='Builder · #1 Build changes')
        inbox = page.get_by_role('button', name='Flow Inbox', exact=True)
        unread = inbox.get_by_role('img', name='Unread results')
        await expect(link).to_be_visible()
        await expect(unread).to_be_visible()
        await page.get_by_role('button', name='Retention').click()
        dialog = page.get_by_role('dialog', name='Job conversations')
        manual = dialog.get_by_role('spinbutton', name='Delete older than')
        trash = dialog.get_by_role('button', name='Delete conversations')
        await expect(trash).to_have_text('')
        await manual.fill('0')
        await expect(trash).to_be_disabled()
        await manual.fill('7')
        await dialog.get_by_role('checkbox').check()
        await trash.click()
        confirmation = page.get_by_role('dialog', name='Delete conversations?')
        await expect(confirmation).to_contain_text('more than 7 days across all persistent flows? This cannot be undone.')
        await confirmation.get_by_role('button', name='Cancel').click()
        await expect(manual).to_have_value('7')
        await expect(dialog.get_by_role('checkbox')).to_be_checked()
        self.assertFalse(any(r['type'] in ('flow.purge', 'flow.retention') for r in self.requests))
        await trash.click()
        confirm = confirmation.get_by_role('button', name='Delete conversations')
        await confirm.evaluate('button => { button.click(); button.click(); }')
        request = await self.next_request('flow.purge')
        self.assertEqual(request, dict(type='flow.purge', requestId=request['requestId'], amount=7, unit='days', confirmed=True))
        await expect(confirm).to_be_disabled()
        await page.keyboard.press('Escape')
        await expect(confirmation).to_be_visible()
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Cannot purge conversations'))
        await expect(confirmation).to_contain_text('Cannot purge conversations')
        self.assertEqual(sum(r['type'] == 'flow.purge' for r in self.requests), 1)
        await confirm.click()
        request = await self.next_request('flow.purge')
        purged = dict(state, runs=[], tasks=[dict(task, status='no runs')])
        data = json.dumps(purged)
        for i, part in enumerate((data[:50], data[50:])):
            await self.emit(dict(type='flow.chunk', requestId=request['requestId'], partIndex=i, data=part))
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=2, parts=2, deleted=3))
        await expect(dialog).to_contain_text('Deleted 3 job conversations.')
        await expect(dialog.get_by_role('checkbox')).to_be_checked()
        await expect(dialog).to_contain_text('Saved: Off')
        await manual.fill('1')
        await dialog.get_by_role('button', name='Delete older than unit').click()
        await dialog.get_by_role('option', name='Months').click()
        await trash.click()
        await expect(confirmation).to_contain_text('more than 1 month across all persistent flows')
        await confirm.click()
        request = await self.next_request('flow.purge')
        self.assertEqual(request, dict(type='flow.purge', requestId=request['requestId'], amount=1, unit='months', confirmed=True))
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=2, state=purged, deleted=0))
        await expect(dialog).to_contain_text('No conversations to delete.')
        await dialog.get_by_role('button', name='Close').click()
        await self.emit(dict(type='flow.state', flowRevision=1, state=state))
        await expect(page.get_by_role('tab', name='All 0')).to_be_visible()
        await expect(page.get_by_text('No jobs in this tab.')).to_be_visible()
        await expect(link).to_have_count(0)
        await expect(inbox).to_be_visible()
        await expect(unread).to_have_count(0)
        self.assertFalse(any(r['type'] in ('flow.retention', 'flow.delete', 'flow.read', 'session.delete') for r in self.requests))

    async def test_flow_retention_removes_trigger_links_after_a_remote_purge(self):
        page = self.page
        agents = [dict(id=name, name=name, rules=[]) for name in ('Build', 'Test')]
        flow = dict(id='f', name='Delivery', stages=[agents])
        parent = dict(id='build', flowId='f', taskId='1', agentId='Build', agentName='Build',
                      sessionId='s1', parents=[], status='success', unread=True)
        child = dict(parent, id='test', sessionId=self.session['id'], agentId='Test', agentName='Test',
                     parents=['build'], unread=False)
        state = dict(flows=[flow], tasks=[], runs=[parent, child], queues=[], retention=dict(amount=3, unit='months', automatic=True))
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True, flow_retention=True)))
        inbox = page.get_by_role('button', name='Flow Inbox', exact=True)
        unread = inbox.get_by_role('img', name='Unread results')
        await expect(unread).to_be_visible()
        triggers = page.get_by_role('button', name='Triggers')
        await triggers.click()
        link = page.get_by_role('menuitem', name='Build #1')
        await expect(link).to_be_visible()
        await self.emit(dict(type='sessions.changed', flowRevision=2))
        request = await self.next_request('flow.list')
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=2,
                             state=dict(state, runs=[dict(child, parents=[])])))
        await expect(triggers).to_be_disabled()
        await expect(link).to_have_count(0)
        await expect(inbox).to_be_visible()
        await expect(unread).to_have_count(0)
        self.assertFalse(any(r['type'] in ('session.attach', 'flow.purge', 'flow.retention') for r in self.requests))

    async def test_remove_flow_waits_for_confirmation_and_refreshes_jobs_and_inbox(self):
        page = self.page
        agent = dict(id='build', name='Builder', rules=[])
        flow = dict(id='f', name='Delivery', stages=[[agent]], canDelete=True)
        other = dict(flow, id='g', name='Other')
        task = dict(id='1', flowId='f', request='Build changes', status='success')
        job = dict(id='done', flowId='f', taskId='1', agentId='build', agentName='Builder',
                   sessionId='s1', parents=[], status='success', unread=True)
        state = dict(flows=[flow, other], tasks=[task], runs=[job], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        menu = page.get_by_role('navigation', name='Flows')
        trash = page.get_by_title('Delete flow: Delivery')
        await expect(trash).to_have_accessible_name('Delete flow')
        await expect(trash).to_have_text('')
        await menu.get_by_role('button', name='Delivery').click()
        await page.get_by_role('button', name='Show Builder jobs').click()
        await page.get_by_role('tab', name='Success 1').click()
        await expect(page.get_by_role('button', name='Flow Inbox', exact=True)).to_be_visible()
        await trash.click()
        dialog = page.get_by_role('dialog', name='Delete flow?')
        await expect(dialog).to_contain_text('“Delivery” and all its jobs, tasks and pending triggers. Conversations are kept.')
        await dialog.get_by_role('button', name='Cancel').click()
        await expect(page.get_by_role('button', name='Builder · #1 Build changes')).to_be_visible()
        self.assertFalse(any(r['type'] in ('flow.remove', 'flow.delete', 'flow.read') for r in self.requests))

        await trash.click()
        confirm = dialog.get_by_role('button', name='Delete flow', exact=True)
        await confirm.evaluate('button => { button.click(); button.click(); }')
        request = await self.next_request('flow.remove')
        self.assertEqual(request, dict(type='flow.remove', requestId=request['requestId'], flowId='f'))
        await expect(confirm).to_be_disabled()
        await page.keyboard.press('Escape')
        await expect(dialog).to_be_visible()
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Flow is in use'))
        await expect(dialog).to_contain_text('Flow is in use')
        await expect(trash).to_be_visible()
        self.assertEqual(len([r for r in self.requests if r['type'] == 'flow.remove']), 1)
        await confirm.click()
        request = await self.next_request('flow.remove')
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowId='f', flowRevision=2,
                             state=dict(flows=[other], tasks=[], runs=[], queues=[])))
        await expect(dialog).to_have_count(0)
        await expect(trash).to_have_count(0)
        await expect(menu.get_by_role('button', name='Other')).to_have_attribute('aria-current', 'page')
        await expect(page.get_by_role('button', name='Input', exact=True)).to_have_attribute('aria-pressed', 'true')
        await expect(page.get_by_text('No tasks yet.')).to_be_visible()
        await expect(page.get_by_role('button', name='Flow Inbox')).to_be_visible()
        await expect(page.get_by_role('button', name='Flow Inbox').locator('.anchor')).to_have_count(0)
        await expect(page.locator('#flows-heading .anchor')).to_have_count(0)

    async def test_remove_flow_honors_daemon_lock_and_remote_removal_of_last_flow(self):
        page = self.page
        flow = dict(id='f', name='Delivery', stages=[[dict(id='build', name='Builder', rules=[])]])
        state = dict(flows=[flow], tasks=[], runs=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        menu = page.get_by_role('navigation', name='Flows')
        trash = menu.get_by_role('button', name='Delete flow')
        await expect(trash).to_be_disabled()
        await expect(trash).to_have_accessible_description(re.compile('Update the daemon'))
        flow['canDelete'] = True
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await menu.get_by_role('button', name='Delivery').click()
        await page.set_viewport_size(dict(width=390, height=800))
        await page.get_by_role('button', name='Saved sessions').click()
        await trash.click()
        dialog = page.get_by_role('dialog', name='Delete flow?')
        flow['canDelete'] = False
        await self.emit(dict(type='flow.state', flowRevision=3, state=state))
        await expect(dialog.get_by_role('button', name='Delete flow')).to_be_disabled()
        await expect(dialog).to_contain_text('pending human validations')
        await dialog.get_by_role('button', name='Cancel').click()
        await expect(trash).to_be_disabled()
        await expect(trash).to_have_accessible_description(re.compile('queued or running jobs'))
        flow['canDelete'] = True
        await self.emit(dict(type='flow.state', flowRevision=4, state=state))
        await trash.click()
        await self.emit(dict(type='sessions.changed', flowRevision=5))
        request = await self.next_request('flow.list')
        state['flows'] = []
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=5, state=state))
        await expect(dialog).to_have_count(0)
        await expect(menu).to_have_count(0)
        await expect(page.get_by_role('button', name='New flow')).to_be_enabled()
        await page.get_by_role('button', name='Close sessions').click()
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_visible()
        self.assertFalse(any(r['type'] in ('flow.remove', 'flow.delete') for r in self.requests))

    async def test_remove_flow_keeps_open_conversation_without_job_controls(self):
        page = self.page
        flow = dict(id='f', name='Delivery', stages=[[dict(id='build', name='Builder', rules=[])]], canDelete=True)
        job = dict(id='done', flowId='f', taskId='1', agentId='build', agentName='Builder', sessionId=self.session['id'],
                   anchor='work', parents=[], status='success')
        self.history_records = [dict(id='work', role='user', content=[dict(type='text', text='Build this')])]
        await self.emit(dict(type='execution.completed', info=dict(agent_flows=True)))
        await self.emit(dict(type='flow.state', flowRevision=1, state=dict(flows=[flow], runs=[job], tasks=[], queues=[])))
        back = page.get_by_role('button', name='Back to flow')
        await expect(back).to_be_visible()
        await page.get_by_title('Delete flow: Delivery').click()
        await page.get_by_role('dialog').get_by_role('button', name='Delete flow').click()
        request = await self.next_request('flow.remove')
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowId='f', flowRevision=2,
                             state=dict(flows=[], tasks=[], runs=[], queues=[])))
        await expect(back).to_have_count(0)
        await expect(page.get_by_text('Build this', exact=True)).to_be_visible()
        await expect(page.get_by_label('Discussion draft', exact=True)).to_be_enabled()
        self.assertFalse(any(r['type'] in ('session.delete', 'session.attach', 'flow.delete') for r in self.requests))

    async def test_delete_run_from_flow_requires_confirmation_and_waits_for_daemon(self):
        page = self.page
        agent = dict(id='build', name='Builder', icon='book', color='blue', rules=[])
        flow = dict(id='f', name='Delivery', stages=[[agent]])
        task = dict(id='1', flowId='f', request='Build changes', status='success')
        run = dict(id='done', flowId='f', taskId='1', agentId='build', agentName='Builder', sessionId='s1',
                   parents=[], status='success', canDelete=True)
        active = dict(run, id='active', taskId='2', status='running', sessionId='s2', canDelete=False)
        state = dict(flows=[flow], tasks=[task, dict(task, id='2', status='running')], runs=[run, active], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        await page.get_by_role('button', name='Delivery').click()
        await page.get_by_role('button', name='Show Builder jobs').click()
        await page.get_by_role('tab', name='All 2').click()
        job = page.get_by_role('button', name='Builder · #1 Build changes · Success', exact=True)
        await expect(job).to_be_visible()
        await expect(page.get_by_role('button', name=re.compile('^More actions: Builder'))).to_have_count(0)
        header = page.get_by_role('group', name='Flow activity')
        select = header.get_by_role('button', name='Select', exact=True)
        await select.click()
        await expect(page.get_by_role('checkbox', name='Select Builder · #2')).to_be_disabled()
        done = page.get_by_role('checkbox', name='Select Builder · #1')
        await done.check()
        dialog = page.get_by_role('dialog', name='Delete job?')
        for width in (1280, 390):
            await page.set_viewport_size(dict(width=width, height=800))
            await header.get_by_role('button', name='Delete selected jobs').click()
            await expect(dialog).to_contain_text('Builder · #1 Build changes')
            if width == 1280:
                await dialog.get_by_role('button', name='Cancel').click()
                await expect(dialog).to_have_count(0)
                await expect(done).to_be_checked()
        self.assertFalse(any(r['type'] in ('session.attach', 'flow.delete') for r in self.requests))
        confirm = dialog.get_by_role('button', name='Delete job')
        await confirm.click()
        request = await self.next_request('flow.delete')
        self.assertEqual(request, dict(type='flow.delete', requestId=request['requestId'], runId='done'))
        await expect(confirm).to_be_disabled()
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Job is in use'))
        await expect(dialog).to_contain_text('Job is in use')
        await confirm.click()
        request = await self.next_request('flow.delete')
        state['runs'] = [active]
        task['status'] = 'no runs'
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=2, state=state))
        await expect(dialog).to_have_count(0)
        await expect(select).to_be_disabled()
        await expect(job).to_have_count(0)
        await expect(page.get_by_role('heading', name='Jobs 1')).to_be_visible()
        await page.get_by_role('button', name='Input', exact=True).click()
        await expect(page.get_by_role('heading', name='Tasks 2')).to_be_visible()
        await expect(page.get_by_text('No jobs', exact=True)).to_be_visible()

    async def test_flow_job_delete_never_includes_hidden_selection(self):
        page = self.page
        flow = dict(id='f', name='Delivery', stages=[[dict(id='b', name='Build', rules=[])]])
        runs = [dict(id=str(n), flowId='f', taskId=str(n), agentId='b', agentName='Build', runNumber=n,
                     status=status, parents=[], canDelete=True, sessionId=f's{n}')
                for n, status in enumerate(('success', 'failure', 'failure'), 1)]
        state = dict(flows=[flow], runs=runs, tasks=[], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        await page.get_by_role('button', name='Delivery').click()
        await page.get_by_role('button', name='Show Build jobs').click()
        header = page.get_by_role('group', name='Flow activity')
        select = header.get_by_role('button', name='Select', exact=True)
        trash = header.get_by_role('button', name='Delete selected jobs')
        await page.get_by_role('tab', name='Success 1').click()
        await select.click()
        await page.get_by_role('checkbox', name='Select Build · #1').check()
        await expect(trash).to_be_enabled()
        await page.get_by_role('tab', name='Failure 2').click()
        await expect(trash).to_have_count(0)
        await select.click()
        await expect(trash).to_be_disabled()
        await expect(page.get_by_role('checkbox', name='Select Build · #1')).to_have_count(0)
        for n in (2, 3):
            await page.get_by_role('checkbox', name=f'Select Build · #{n}').check()
        await expect(header).to_contain_text('2 selected')

        # A resumed job succeeded elsewhere. It is still deletable, but no longer visible here.
        runs[1]['status'] = 'success'
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await expect(header).to_contain_text('1 selected')
        await trash.click()
        dialog = page.get_by_role('dialog', name='Delete job?')
        await expect(dialog).to_contain_text('Build · #3')
        await dialog.get_by_role('button', name='Delete job').click()
        request = await self.next_request('flow.delete')
        self.assertEqual(request['runId'], '3')
        runs.pop()
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=3, state=state))
        await expect(dialog).to_have_count(0)
        await self.expect_job_tabs(2, 'Running 0', 'Success 2', 'Failure 0', selected=2)
        await expect(select).to_be_disabled()
        self.assertEqual([r['runId'] for r in self.requests if r['type'] == 'flow.delete'], ['3'])

    async def test_flow_job_selection_is_node_local_and_retries_only_remaining_jobs(self):
        page = self.page
        agent = dict(id='build', name='Builder', rules=[], mode='slop')
        flow = dict(id='f', name='Delivery', stages=[[agent]])
        task = dict(id='1', flowId='f', request='Build changes', status='running')
        done = dict(id='a', flowId='f', taskId='1', agentId='build', agentName='Builder', sessionId='s1',
                    runNumber=1, parents=[], status='success', canDelete=True)
        failed = dict(done, id='b', runNumber=2, status='error', sessionId='')
        active = dict(done, id='c', runNumber=3, status='running', sessionId='s3', canDelete=False)
        state = dict(flows=[flow], tasks=[task], runs=[done, failed, active], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        await page.get_by_role('button', name='Delivery').click()
        header = page.get_by_role('group', name='Flow activity')
        select = header.get_by_role('button', name='Select', exact=True)
        trash = header.get_by_role('button', name='Delete selected jobs')
        builder = page.get_by_role('button', name='Show Builder jobs')
        first = page.get_by_role('checkbox', name='Select Builder · #1')
        await expect(select).to_have_count(0)
        await builder.click()
        await expect(select).to_be_disabled()
        await page.get_by_role('tab', name='All 3').click()
        await select.click()
        await expect(trash).to_be_disabled()
        await expect(page.get_by_role('checkbox', name='Select Builder · #3')).to_be_disabled()
        await page.get_by_text('#1 Build changes', exact=True).click()
        await expect(first).to_be_checked()
        await page.get_by_role('button', name='Input', exact=True).click()
        await builder.click()
        await page.get_by_role('tab', name='All 3').click()
        await select.click()
        await expect(first).not_to_be_checked()
        await first.check()
        await header.get_by_role('button', name='Cancel').click()
        await page.set_viewport_size(dict(width=390, height=800))
        await select.click()
        await expect(trash).to_be_disabled()
        await first.check()
        done['canDelete'] = False
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await expect(first).to_be_disabled()
        await expect(trash).to_be_disabled()
        done['canDelete'] = True
        await self.emit(dict(type='flow.state', flowRevision=3, state=state))
        await expect(first).to_be_enabled()
        await expect(first).not_to_be_checked()
        await first.check()
        await page.get_by_role('checkbox', name='Select Builder · #2').check()
        await expect(header).to_contain_text('2 selected')
        await trash.click()
        dialog = page.get_by_role('dialog', name='Delete 2 jobs?')
        await dialog.get_by_role('button', name='Cancel').click()
        self.assertFalse(any(r['type'] in ('session.attach', 'flow.delete') for r in self.requests))
        await trash.click()
        await dialog.get_by_role('button', name='Delete 2 jobs').click()
        request = await self.next_request('flow.delete')
        self.assertIn(request['runId'], ('a', 'b'))
        self.assertEqual(len([r for r in self.requests if r['type'] == 'flow.delete']), 1)
        remaining = failed if request['runId'] == 'a' else done
        state['runs'] = [remaining, active]
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=4, state=state))
        request = await self.next_request('flow.delete')
        self.assertEqual(request['runId'], remaining['id'])
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Job is in use'))
        retry = page.get_by_role('dialog', name='Delete job?')
        await expect(retry).to_contain_text('Job is in use')
        await retry.get_by_role('button', name='Delete job').click()
        request = await self.next_request('flow.delete')
        self.assertEqual(request['runId'], remaining['id'])
        state['runs'] = [active]
        await self.emit(dict(type='flow.state', requestId=request['requestId'], flowRevision=5, state=state))
        await expect(retry).to_have_count(0)
        await expect(select).to_be_disabled()
        await expect(header.get_by_role('heading')).to_have_accessible_name('Jobs 1')

    async def test_running_flow_queues_literal_text_and_recalls_shared_pending(self):
        session = self.session['id']
        run = dict(id='run', agentName='Reviewer', runNumber=3, sessionId=session, parents=[], status='running')
        state = dict(flows=[], tasks=[], runs=[run], queues=[])
        info = dict(agent_flows=True, message_queue=True)
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=info))
        draft = self.page.get_by_label('Job message', exact=True)
        queue = self.page.get_by_role('button', name='Queue message')
        await expect(self.page.get_by_role('button', name='Back to flow')).to_be_visible()
        await expect(draft).to_have_count(0)
        await self.emit(dict(type='message.accepted', sessionId=session, turnRequestId='turn',
                             info=dict(info, flow_message_queue=True, skills=[dict(name='check')], model='original', reasoning='high')))
        composer = self.page.locator('.run-composer')
        await expect(composer.locator('.run-target')).to_contain_text('Reviewer #3')
        await expect(composer.locator('.composer-toolbar-start')).to_have_text('Working')
        toolbar = composer.locator('.chat-composer-toolbar')
        await expect(toolbar.get_by_role('button', name='Cancel execution')).to_be_enabled()
        await expect(toolbar.get_by_role('group', name='Job model and thinking')).to_contain_text('original')
        await expect(toolbar.get_by_role('button')).to_have_count(2)
        await expect(self.page.get_by_role('button', name='Resume job')).to_have_count(0)
        await draft.fill('  ')
        await expect(queue).to_be_disabled()
        text = '/check this patch'
        await draft.fill(text)
        await draft.press('Enter')
        first = await self.next_request('message.queue')
        self.assertEqual(first, dict(type='message.queue', requestId=first['requestId'], sessionId=session,
                                    afterRequestId='turn', previousQueueId='', text=text, interpretCommands=False))
        await draft.fill('Keep this too')
        await self.emit(dict(type='message.queued', requestId=first['requestId'], sessionId=session))
        pending = self.page.get_by_label('Pending message', exact=True)
        await pending.get_by_role('button', name='Pending message').click()
        await expect(pending).to_contain_text(text)
        self.assertLess((await pending.bounding_box())['y'], (await composer.bounding_box())['y'])
        await expect(draft).to_have_value('Keep this too')
        await queue.click()
        edit = await self.next_request('message.queue')
        self.assertEqual(edit, dict(first, requestId=edit['requestId'], previousQueueId=first['requestId'],
                                    text=text + '\nKeep this too'))
        await self.emit(dict(type='message.queue_changed', sessionId=session, queued=dict(requestId='new', text='Shared')))
        await self.emit(dict(type='request.failed', requestId=edit['requestId'], error='The pending message has changed'))
        await expect(pending).to_contain_text('Shared')
        await pending.get_by_role('button', name='Restore pending draft').click()
        recall = await self.next_request('message.unqueue')
        self.assertEqual(recall, dict(type='message.unqueue', requestId=recall['requestId'], sessionId=session,
                                     afterRequestId='turn', previousQueueId='new'))
        await self.emit(dict(type='message.unqueued', requestId=recall['requestId'], sessionId=session))
        await expect(pending).to_have_count(0)
        await expect(draft).to_have_value('Shared\nKeep this too')
        await queue.click()
        retry = await self.next_request('message.queue')
        await self.emit(dict(type='message.queued', requestId=retry['requestId'], sessionId=session))
        await expect(draft).to_have_value('')
        await draft.fill('Local')
        await self.emit(dict(type='execution.completed', sessionId=session, queueError='The job ended before delivery.'))
        await expect(self.page.get_by_role('status').filter(has_text='Unsent draft')).to_contain_text('Shared Keep this too Local')
        run.update(status='failure', canResume=True)
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await expect(self.page.get_by_label('Resume message', exact=True)).to_have_value('Shared\nKeep this too\nLocal')
        self.assertFalse(any(r['type'] in ('message.send', 'flow.resume') for r in self.requests))

    async def test_running_flow_defers_to_prompts_and_never_resends_on_completion(self):
        session = self.session['id']
        run = dict(id='run', agentName='Builder', sessionId=session, parents=[], status='running')
        state = dict(flows=[], tasks=[], runs=[run], queues=[])
        await self.emit(dict(type='flow.state', flowRevision=1, state=state,
                             info=dict(agent_flows=True, message_queue=True, flow_message_queue=True)))
        draft = self.page.get_by_label('Job message', exact=True)
        await draft.fill('/new')
        await self.emit(dict(type='question.requested', sessionId=session, questionId='q', question='Continue?', options=[]))
        await expect(draft).to_have_count(0)
        await self.emit(dict(type='question.dismissed', questionId='q'))
        await expect(draft).to_have_value('/new')
        await self.emit(dict(type='permission.requested', permissionId='p', tool='write', permission='edit',
                             patterns=['README.md'], details={}))
        await expect(draft).to_have_count(0)
        await self.emit(dict(type='permission.dismissed', permissionId='p'))
        await draft.press('Enter')
        request = await self.next_request('message.queue')
        self.assertEqual((request['sessionId'], request['afterRequestId'], request['text'], request['interpretCommands']),
                         (session, '', '/new', False))
        await self.emit(dict(type='message.queued', sessionId=session, requestId=request['requestId']))
        await expect(draft).to_have_value('')
        await self.emit(dict(type='message.queue_changed', sessionId=session))
        await expect(self.page.get_by_label('Pending message', exact=True)).to_have_count(0)
        await self.emit(dict(type='execution.completed', sessionId=session))
        await expect(draft).to_have_count(0)
        await expect(self.page.get_by_label('Discussion draft', exact=True)).to_have_count(0)
        self.assertFalse(any(r['type'] in ('message.send', 'flow.resume', 'session.new') for r in self.requests))

    async def open_errored_run(self, *, activity=True, **flags):
        agent = dict(id='review', name='Reviewer', rules=[])
        flow = dict(id='flow', name='Delivery', stages=[[agent]])
        task = dict(id='42', flowId='flow', request='Review changes', status='error')
        session = dict(self.session, id='b' * 32)
        run = dict(id='run', flowId='flow', taskId='42', agentId='review', agentName='Reviewer', runNumber=3,
                   sessionId=session['id'], anchor='work', parents=[], status='error', output='Provider timeout', **flags)
        state = dict(flows=[flow], tasks=[task], runs=[run], queues=[])
        work = dict(id='work', role='user', content=[dict(type='text', text=task['request'])])
        records = [work]
        if activity:
            work['subsessions'] = dict(turn='work', items=[dict(id='child', name='Reader', duration_ms=20, messages=1)])
            first = dict(id='first', role='activity', content=[], count=1)
            records += [first, dict(id='note', role='assistant', content=[dict(type='text', text='Checking')]),
                        dict(first, id='last'), dict(first, id='merged'), dict(first, id='empty', count=0)]
        self.histories[session['id']] = (session, records)
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        await self.page.get_by_role('button', name='Delivery').click()
        await self.page.get_by_role('button', name='Show Reviewer jobs').click()
        await self.page.get_by_role('tab', name='All 1').click()
        await self.page.get_by_role('button', name='Reviewer · #3 Review changes · Error', exact=True).click()
        await expect(self.page.get_by_role('alert')).to_have_text(run['output'])
        return state

    async def test_flow_error_quick_resume_above_last_group_preserves_unsent_draft(self):
        state = await self.open_errored_run(canResume=True)
        page = self.page
        quick = page.get_by_role('button', name='Resume', exact=True)

        async def check_resume_position():
            await expect(page.get_by_role('alert')).to_have_text(state['runs'][0]['output'])
            await expect(page.locator('.run-heading .job-flag')).to_have_css('background-color', FLOW_FAILURE)
            await expect(page.locator('.activity-label')).to_have_count(2)
            await expect(page.locator('[data-message-id="first"] .activity-label')).to_be_visible()
            await expect(quick).to_have_count(1)
            await expect(quick).to_be_enabled()
            last = page.locator('[data-message-id="last"] > div:has(> button:text-is("Resume")) + .live-activity')
            await expect(last).to_contain_text('2 steps')

        await check_resume_position()
        # The test peer's session.attach reply only supplies discussion_id.
        await self.emit(dict(type='flow.state', flowRevision=1, state=state, info=dict(agent_flows=True)))
        await page.get_by_role('button', name='Back to flow').click()
        await page.get_by_role('button', name='Show Reviewer jobs').click()
        await page.get_by_role('tab', name='All 1').click()
        await page.get_by_role('button', name='Reviewer · #3 Review changes · Error', exact=True).click()
        await check_resume_position()
        await page.get_by_role('button', name=re.compile('^Subsessions')).click()
        read = page.get_by_role('button', name='Read', exact=True)
        style = '''button => {
          const css = getComputedStyle(button);
          return [css.font, css.color, css.backgroundColor, css.borderRadius, css.minHeight, css.padding,
                  getComputedStyle(button.parentElement).paddingBlock];
        }'''
        self.assertEqual(await quick.evaluate(style), await read.evaluate(style))
        await self.check_error_resume(state, shortcut=True)

    async def test_flow_error_custom_resume_without_activity(self):
        state = await self.open_errored_run(activity=False, canResume=True)
        await expect(self.page.get_by_role('button', name='Resume', exact=True)).to_have_count(0)
        await self.check_error_resume(state, shortcut=False)

    async def check_error_resume(self, state, *, shortcut):
        page = self.page
        run = state['runs'][0]
        draft = page.get_by_label('Resume message', exact=True)
        quick = page.get_by_role('button', name='Resume', exact=True)
        await expect(page.locator('.run-composer .run-target')).to_contain_text('Resume job')
        await expect(page.locator('.run-composer')).to_contain_text('Same job')
        original = '  /new is literal\nTry again.  '
        text = 'Resume' if shortcut else original
        await draft.fill(original)
        if shortcut:
            await quick.evaluate('button => { button.click(); button.click(); }')
        else:
            await draft.press('Enter')
        request = await self.next_request('flow.resume')
        self.assertEqual(request, dict(type='flow.resume', requestId=request['requestId'], runId='run',
                                       sessionId=run['sessionId'], text=text))
        await expect(quick).to_have_count(0)
        await expect(draft).to_have_count(0)
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='This flow job cannot be resumed'))
        await expect(page.get_by_role('alert').filter(has_text='This flow job cannot be resumed')).to_be_visible()
        await expect(draft).to_have_value(original)
        await (quick if shortcut else page.get_by_role('button', name='Resume job')).click()
        retry = await self.next_request('flow.resume')
        self.assertEqual(retry, dict(request, requestId=retry['requestId']))
        await self.emit(dict(type='message.accepted', requestId=retry['requestId'], sessionId=run['sessionId']))
        followup = dict(id='retry', role='user', content=[dict(type='text', text=text)])
        await self.emit(dict(type='harness.message_arrived', sessionId=run['sessionId'], messages=[followup]))
        run.update(status='running', canResume=False, output='')
        await self.emit(dict(type='flow.state', flowRevision=2, state=state, info=dict(flow_message_queue=True)))
        await expect(page.get_by_label('Job message', exact=True)).to_have_value(original if shortcut else '')
        await expect(page.get_by_role('button', name='Cancel execution')).to_be_enabled()
        await expect(quick).to_have_count(0)
        records = self.histories[run['sessionId']][1]
        records += [followup, dict(id='done', role='assistant', content=[dict(type='text', text='OK')], metadata=dict(flow_success=True))]
        run.update(status='success', output='OK')
        await self.emit(dict(type='flow.state', flowRevision=3, state=state))
        await self.emit(dict(type='execution.completed', sessionId=run['sessionId']))
        await expect(page.locator('[data-message-id="done"]')).to_contain_text('Success')
        await expect(page.locator('[data-message-id="retry"]')).to_contain_text(text)
        await expect(page.locator('[data-message-id="work"]')).to_contain_text('Review changes')
        await expect(page.get_by_role('heading', name='Reviewer #3')).to_be_visible()
        await expect(quick).to_have_count(0)
        await expect(draft).to_have_count(0)
        self.assertEqual([r for r in self.requests if r['type'] in ('message.send', 'message.queue', 'flow.resume')], [request, retry])

    async def test_flow_error_resume_requires_original_session_and_daemon_permission(self):
        state = await self.open_errored_run()
        run = state['runs'][0]
        draft = self.page.get_by_label('Resume message', exact=True)
        quick = self.page.get_by_role('button', name='Resume', exact=True)
        await expect(draft).to_have_count(0)
        await expect(quick).to_have_count(0)
        for revision, (status, allowed) in enumerate([('failure', True), ('error', False), ('error', True)], start=2):
            run.update(status=status, canResume=allowed)
            await self.emit(dict(type='flow.state', flowRevision=revision, state=state))
            await expect(draft).to_have_count(int(allowed))
            await expect(quick).to_have_count(int(allowed and status == 'error'))
        await self.page.get_by_role('button', name='Fork to chat').click()
        fork = await self.next_request('session.fork')
        await self.send_history(fork['requestId'], dict(self.session, id='c' * 32), self.histories[run['sessionId']][1])
        await expect(self.page.get_by_label('Discussion draft', exact=True)).to_be_visible()
        await expect(draft).to_have_count(0)
        await expect(quick).to_have_count(0)

    async def test_resume_failed_run_keeps_anchor_and_never_treats_fork_chat_as_a_result(self):
        session = self.session['id']
        task = dict(id='1', request='Review changes')
        parent = dict(id='input', agentName='Builder', taskId='1', status='success', output='Patch ready', parents=[])
        run = dict(id='run', agentName='Reviewer', taskId='1', sessionId=session, anchor='work',
                   parents=['input'], previousContext=['input'], status='failure', output='Need context')
        state = dict(flows=[], tasks=[task], runs=[parent, run], queues=[])

        def message(key, role, text):
            return dict(id=key, role=role, content=[dict(type='text', text=text)])

        self.history_records = [message('work', 'user', task['request']),
                                message('failed', 'assistant', json.dumps(dict(success=False, output=run['output'])))]
        await self.emit(dict(type='execution.completed', info=dict(agent_flows=True)))
        await self.emit(dict(type='flow.state', flowRevision=1, state=state))
        draft = self.page.get_by_label('Resume message', exact=True)
        send = self.page.get_by_role('button', name='Resume job')
        failure = self.page.locator('[data-message-id="failed"] .run-verdict strong')
        await expect(failure).to_have_text('Failure')
        await expect(draft).to_have_count(0)
        run['canResume'] = True
        await self.emit(dict(type='flow.state', flowRevision=2, state=state))
        await draft.fill('   ')
        await draft.press('Enter')
        await expect(send).to_be_disabled()
        text = '/check this patch'
        await draft.fill(text)
        await draft.press('Enter')
        request = await self.next_request('flow.resume')
        self.assertEqual(request, dict(type='flow.resume', requestId=request['requestId'], runId='run', sessionId=session, text=text))
        await expect(draft).to_have_count(0)
        await self.emit(dict(type='request.failed', requestId=request['requestId'], error='Try again'))
        await expect(draft).to_have_value(text)
        await send.click()
        request = await self.next_request('flow.resume')
        await self.emit(dict(type='message.accepted', requestId=request['requestId'], sessionId=session))
        await expect(draft).to_have_count(0)
        result = json.dumps(dict(success=True, output='Looks good'))
        self.history_records += [message('resume', 'user', text), message('passed', 'assistant', result)]
        run.update(canResume=False, status='success', output='Looks good')
        await self.emit(dict(type='sessions.changed', flowRevision=3))
        refresh = await self.next_request('flow.list')
        await self.emit(dict(type='flow.state', requestId=refresh['requestId'], flowRevision=3, state=state))
        await self.emit(dict(type='execution.completed'))
        await expect(self.page.locator('[data-message-id="passed"]')).to_contain_text('Success')
        await expect(self.page.locator('[data-message-id="resume"]')).to_contain_text(text)
        previous = self.page.get_by_role('button', name='Previous context', exact=True)
        await expect(previous).to_have_attribute('aria-expanded', 'false')
        await previous.click()
        await expect(self.page.locator('.flow-input')).to_contain_text('Patch ready')
        await expect(draft).to_have_count(0)
        self.assertEqual([r['type'] for r in self.requests if r['type'] in ('message.send', 'flow.resume')], ['flow.resume'] * 2)

        await self.page.get_by_role('button', name='Fork to chat').click()
        fork = await self.next_request('session.fork')
        self.assertEqual(fork['anchor'], 'work')
        run.update(canResume=True, status='failure', output='Need context')
        await self.emit(dict(type='flow.state', flowRevision=4, state=state))
        records = self.history_records[:2] + [message('chat', 'user', 'Repeat'), dict(self.history_records[1], id='echo'),
            dict(message('tagged', 'assistant', run['output']), metadata=dict(flow_success=False))]
        await self.send_history(fork['requestId'], dict(self.session, id='b' * 32), records)
        await expect(self.page.get_by_label('Discussion draft', exact=True)).to_be_visible()
        await expect(draft).to_have_count(0)
        await expect(previous).to_have_attribute('aria-expanded', 'false')
        await previous.click()
        await expect(self.page.locator('.flow-input')).to_contain_text('Patch ready')
        await expect(failure).to_have_text('Failure')
        await expect(failure).to_have_css('color', FLOW_FAILURE)
        await expect(self.page.locator('[data-message-id="echo"] .run-verdict')).to_have_count(0)
        await expect(self.page.locator('[data-message-id="tagged"] .run-verdict')).to_have_count(0)

    async def test_rejected_send_removes_preview_and_restores_draft(self):
        await self.emit({'type': 'execution.completed'})
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Rejected message')
        await draft.press('Enter')
        request = await self.next_request('message.send')
        sent = self.page.locator('.conversation .user-message').filter(has_text='Rejected message')
        generating = self.page.get_by_label('Assistant generating', exact=True)
        await expect(sent).to_be_visible()
        await expect(generating).to_be_visible()
        await draft.fill('Keep this too')
        await self.emit({'type': 'request.failed', 'requestId': request['requestId'], 'error': 'Send rejected'})
        await expect(sent).to_have_count(0)
        await expect(generating).to_have_count(0)
        await expect(draft).to_have_value('Rejected message\nKeep this too')

    async def test_walkthrough_updates_or_previews_selected_commit_range(self):
        await self.finish_workspace_turn('/projects/main')
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.fill('/walkthrough ')
        await draft.press('Escape')
        await draft.press('Enter')
        picker = self.page.get_by_role('dialog', name='Walkthrough', exact=True)

        async def reply(action, **fields):
            request = await self.next_request('walkthrough')
            self.assertEqual(request['action'], action)
            await self.emit(dict(type='walkthrough.result', requestId=request['requestId'], **fields))
            return request

        points = [dict(hash=c * 40, subject='Fix search ' + c * 140, date='2026-02-01', gap=0) for c in 'abcd']
        points[2]['gap'] = 117
        base, prior, end, tip = [p['hash'] for p in points]
        branch = 'topic/' + 'very-long-' * 15
        preview = dict(base=base, head=tip, end=tip, branch=branch, commits=119, files=2,
                       graph=dict(points=points, target='main'), unchanged=False, confirmation='reviewed',
                       conversations=[dict(title='Search discussion', activities=3, date=1770000000)])
        await reply('list', repository='repo', branch=branch, tip=points[-1], start=points[0],
                    entries=[dict(id=7, version=2, scope='range', base=base, head=prior, created=1770000000, compatible=True)])
        request = await reply('preview', preview=preview)
        self.assertEqual((request['id'], request['version'], request['end']), (7, 2, tip))
        await expect(picker.get_by_role('tab', name='Update walkthrough')).to_have_attribute('aria-selected', 'true')
        await expect(picker.get_by_text('Search discussion')).to_be_visible()
        await expect(picker.get_by_text('+117')).to_be_visible()
        button = picker.get_by_role('button', name='New End Commit')
        self.assertTrue(await button.evaluate('el => el.scrollWidth <= el.clientWidth'))
        await button.click()
        options = await reply('history', commits=points[2:], head=tip, more=False)
        self.assertEqual(options['after'], prior)
        await picker.get_by_role('menuitemradio', name=re.compile('ccccccc')).click()
        selected = await reply('preview', preview=dict(preview,end=end))
        self.assertEqual(selected['end'],end)
        await picker.get_by_role('tab', name='Commit range').click()
        await reply('preview', preview=preview)
        await picker.get_by_role('button', name=re.compile('bbbbbbb')).click()
        await reply('preview', preview=dict(preview,base=prior))
        await picker.get_by_role('button', name=re.compile('ccccccc')).click()
        clicked = await reply('preview', preview=dict(preview,base=prior,end=end))
        self.assertEqual((clicked['base'], clicked['end']), (prior,end))
        await picker.get_by_role('button', name='Start after').click()
        await reply('history', commits=[points[1]], head=tip, more=True)
        await picker.get_by_role('menuitem', name='Load older commits').click()
        page = await reply('history', commits=[points[0]], head=tip, more=False)
        self.assertEqual((page['offset'], page['base']), (1, tip))
        search = picker.get_by_label('Search commits')
        await search.fill('Fix search')
        await search.press('Enter')
        query = await reply('history', commits=[points[0]], head=tip, more=False)
        self.assertEqual((query['query'], query['offset']), ('Fix search', 0))
        await picker.get_by_role('menuitemradio', name=re.compile('aaaaaaa')).click()
        selected = await reply('preview', preview=preview)
        self.assertEqual(selected['base'], base)
        await expect(picker.get_by_text('119 new commits · 2 files · 3 activities')).to_be_visible()
        await picker.get_by_role('button', name='Create').click()
        confirm = await self.next_request('walkthrough')
        self.assertEqual((confirm['action'], confirm['scope'], confirm['confirmation']), ('generate', 'range', 'reviewed'))

    async def test_walkthrough_opens_inline_with_interactive_demo_and_linked_code(self):
        page = self.page
        await self.finish_workspace_turn('/projects/main')
        draft = page.get_by_label('Discussion draft', exact=True)
        await draft.fill('/walkthrough ')
        await draft.press('Escape')
        await draft.press('Enter')
        listing = await self.next_request('walkthrough')
        self.assertEqual(listing['action'], 'list')
        tip = dict(hash='def4567', date='2026-02-01', subject='Fix search', gap=0)
        await self.emit({'type': 'walkthrough.result', 'requestId': listing['requestId'], 'branch': 'main', 'tip': tip, 'entries': []})
        picker = page.get_by_role('dialog', name='Walkthrough', exact=True)
        await expect(picker.get_by_role('tab',name='Update walkthrough')).to_have_count(0)
        await picker.get_by_role('tab',name='Uncommitted changes').click()
        preview = await self.next_request('walkthrough')
        self.assertEqual(preview['action'], 'preview')
        await self.emit(dict(type='walkthrough.result',requestId=preview['requestId'],preview=dict(
            base=tip['hash'],head=tip['hash'],end=tip['hash'],branch='main',commits=0,files=1,conversations=[],
            graph=dict(target='',points=[tip]),confirmation='snapshot')))
        await expect(picker.get_by_text('Local edits')).to_be_visible()
        await picker.get_by_role('button', name='Create').click()
        request = await self.next_request('walkthrough')
        self.assertEqual((request['scope'], request['confirmation']), ('snapshot', 'snapshot'))
        document = {'version': 1, 'branch': 'feature', 'base': 'abcd123', 'head': 'def4567',
                    'files': {'file': '@@ -1 +1 @@\n-old\n+new'},
                    'content': {'title': 'Fix search', 'overview': 'Latest result wins.', 'how': 'Match IDs.',
                                'blocks': [{'kind': 'demo', 'before': 'Stale', 'after': 'Fresh'},
                                           {'kind': 'flow', 'items': ['Check ID'], 'paths': ['file']}],
                                'insights': [{'path': 'file', 'line': 1, 'text': 'Reject stale data.'}], 'decisions': []}}
        await self.emit({'type': 'walkthrough.result', 'requestId': request['requestId'], 'document': document})
        await expect(page.get_by_text('Fresh', exact=True)).to_be_visible()
        await page.set_viewport_size({'width': 320, 'height': 720})
        await picker.get_by_role('button', name='Before', exact=True).click()
        await expect(page.get_by_text('Stale', exact=True)).to_be_visible()
        await picker.get_by_role('button', name='Check ID').click()
        await expect(page.get_by_text('Reject stale data.')).to_be_visible()
        await expect(page.locator('article .focus')).to_have_text('+new')
        await page.keyboard.press('Escape')
        await picker.get_by_role('button', name='Versions').click()
        listing = await self.next_request('walkthrough')
        await self.emit({'type': 'walkthrough.result', 'requestId': listing['requestId'], 'target': 'main',
                         'entries': [dict(id=42, version=v, base='abcd123', head='def4567', scope='range',
                                          created=1770000000+v) for v in [2,1]]})
        rows = picker.get_by_role('button',name=re.compile('Commit range'))
        await expect(rows).to_have_count(2)
        await rows.last.click()
        opened = await self.next_request('walkthrough')
        self.assertEqual((opened['action'], opened['id'], opened['version']), ('open', 42, 1))
        document.update(id=42, scope='range', created=1770000001)
        document['content']['title'] = 'Archived search </script><script>window.injected=true</script>'
        await self.emit(dict(type='walkthrough.result', requestId=opened['requestId'], document=document,
                             conversations=[dict(title='Private conversation')]))
        async with page.expect_download() as downloaded:
            await picker.get_by_role('button', name='Download HTML').click()
        download = await downloaded.value
        self.assertEqual(download.suggested_filename, 'walkthrough-42-v1.html')
        path = self.directory / download.suggested_filename
        await download.save_as(path)
        self.assertNotIn('Private conversation', path.read_text(encoding='utf-8'))
        offline = await self.browser.new_page(offline=True)
        await offline.goto(path.as_uri())
        await expect(offline.get_by_role('heading', name=document['content']['title'])).to_be_visible()
        self.assertIsNone(await offline.evaluate('window.injected'))
        await offline.get_by_role('button', name='Before', exact=True).click()
        await expect(offline.get_by_text('Stale', exact=True)).to_be_visible()
        await offline.get_by_role('button', name='Check ID').click()
        await expect(offline.locator('article .focus')).to_have_text('+new')

    async def test_first_worktree_history_rejection_before_header_offers_reconnect(self):
        page = self.page
        draft = page.get_by_label('Discussion draft', exact=True)
        toggle = page.get_by_role('switch', name='Slop mode', exact=True)
        await expect(toggle).to_be_disabled()
        await self.emit({'type': 'session.reset', 'info': {}})
        await toggle.click()
        await expect(toggle).to_be_checked()
        await draft.fill('/worktree ')
        await draft.press('Escape')
        await draft.press('Enter')
        dialog = page.get_by_role('dialog', name='Worktrees', exact=True)
        await dialog.get_by_role('button', name='New worktree', exact=True).click()
        await dialog.get_by_label('Worktree name', exact=True).fill('first-worktree')
        await dialog.get_by_role('button', name='Create', exact=True).click()
        create = await self.next_request('worktree.create')
        await dialog.get_by_role('button', name='Close').click()
        await expect(dialog).to_have_count(0)
        await draft.fill('Keep draft')
        self.session = {'id': 'w' * 32, 'title': 'First worktree', 'mode': 'slop'}
        self.history_error = 'History refused before its header'
        await self.emit({'type': 'worktree.switched', 'requestId': create['requestId'], 'sessionId': self.session['id']})
        await expect(dialog).to_have_count(0)
        retry = page.get_by_role('dialog', name='Connection lost').get_by_role('button', name='Retry', exact=True)
        await expect(retry).to_be_visible()
        await expect(draft).to_have_value('Keep draft')
        await expect(draft).to_be_disabled()
        self.history_error = ''
        await retry.click()
        await expect(draft).to_be_enabled()
        await expect(draft).to_have_value('Keep draft')
        self.assertEqual(sum(item['type'] == 'worktree.create' for item in self.requests), 1)
        self.assertFalse(any(item['type'] in ('session.attach', 'message.send') for item in self.requests))

    async def test_undo_restores_slash_text_without_arming_redo(self):
        page = self.page
        record = {'id': 'undo-draft', 'role': 'user', 'content': [{'type': 'text', 'text': '/redo'}]}
        self.history_records = [record]
        await self.emit({'type': 'execution.completed'})
        undo = page.get_by_role('button', name='Undo this turn', exact=True)
        redo = page.get_by_role('button', name='Redo last turn', exact=True)
        draft = page.get_by_label('Discussion draft', exact=True)
        await expect(redo).to_have_count(0)
        await expect(undo).to_be_enabled()
        await draft.evaluate('''node => {
            const data = new DataTransfer(); data.setData('text/plain', '/redo');
            node.dispatchEvent(new ClipboardEvent('paste', {bubbles:true, cancelable:true, clipboardData:data}));
        }''')
        await draft.fill('/redo')
        await draft.press('Enter')
        first = await self.next_request('message.send')
        self.assertEqual(first['text'], '/redo')
        await self.emit({'type': 'message.accepted', 'requestId': first['requestId']})
        await self.emit({'type': 'execution.completed'})
        await undo.click()
        confirm = page.get_by_role('dialog', name='Confirm action')
        await expect(confirm).to_contain_text('Undo this turn and all later turns')
        await confirm.get_by_role('button', name='Continue', exact=True).click()
        request = await self.next_request('session.undo')
        self.assertEqual((request['sessionId'], request['anchor']), (self.session['id'], record['id']))
        await self.send_history(request['requestId'], self.session, [record], purpose='navigation', info={'can_redo': True})
        await expect(draft).to_have_value('/redo')
        await redo.click()
        await expect(confirm).to_contain_text('Replace the current draft')
        await confirm.get_by_role('button', name='Cancel', exact=True).click()
        await draft.press('Enter')
        resent = await self.next_request('message.send')
        self.assertEqual(resent['text'], '/redo')
        self.assertFalse(any(item['type'] == 'session.redo' for item in self.requests))

    async def test_accept_correction_returns_to_preparation_without_importing(self):
        review = await self.open_review()
        self.implementation.update(proposed_rework='Preserve the order of the results.')
        await self.emit({'type': 'implementation.updated', 'implementation': self.implementation})
        await expect(review.get_by_text('Accept step corrections?', exact=True)).to_be_visible()
        await review.get_by_role('button', name='Accept', exact=True).click()
        request = await self.next_request('implementation.rework')
        self.assertEqual(request['revision'], 1)
        await expect(review).not_to_be_visible()
        await expect(self.page.get_by_text('Preparing implementation…', exact=True)).to_be_visible()
        await expect(self.page.get_by_role('button', name='Version', exact=True)).to_have_text('Version 2')
        self.implementation.update(revision=2, status='running', proposed_rework='', version_count=2)
        self.implementation['steps'][0]['whole']['complete'] = False
        await self.emit({'type': 'implementation.updated', 'requestId': request['requestId'], 'implementation': self.implementation})
        await expect(self.page.get_by_role('button', name='Version', exact=True)).to_have_text('Version 2')
        await expect(self.page.locator('.step-review-toggle')).to_have_count(0)
        self.assertFalse(any(item['type'] == 'implementation.validate' for item in self.requests))

    async def test_failed_revision_acceptance_keeps_its_draft_and_explicit_retry(self):
        review = await self.open_review()
        self.implementation.update(status='revision_planning', revision_planning=True,
            proposed_rework='Revise the plan', proposed_revision={'plan': {}}, proposed_plan_markdown='Revised plan')
        await self.emit({'type': 'implementation.updated', 'implementation': self.implementation})
        await expect(review.get_by_role('button', name='Accept revised plan', exact=True)).to_be_enabled()
        await expect_validation_colors(review.get_by_role('button', name='Accept revised plan', exact=True),
                                       review.get_by_role('button', name='Decline', exact=True))
        draft = review.get_by_label('Review draft', exact=True)
        await draft.fill('Keep this revision question')
        await review.get_by_role('button', name='Accept revised plan', exact=True).click()
        await self.page.get_by_role('dialog', name='Confirm action').get_by_role('button', name='Continue', exact=True).click()
        request = await self.next_request('implementation.rework')
        self.implementation['status'] = 'revising'
        self.implementation['steps'][0]['whole']['complete'] = False
        await self.emit({'type': 'implementation.updated', 'implementation': self.implementation})
        await self.emit({'type': 'request.failed', 'requestId': request['requestId'], 'error': 'Injected revision preparation failure'})
        await expect(draft).to_have_value('Keep this revision question')
        await expect(review.get_by_role('button', name='Discuss revised plan', exact=True)).to_have_count(0)
        retry = review.get_by_role('button', name='Retry accepting revised plan', exact=True)
        await expect(retry).to_be_enabled()
        self.assertEqual(sum(item['type'] == 'implementation.rework' for item in self.requests), 1)
        await retry.click()
        await self.page.get_by_role('dialog', name='Confirm action').get_by_role('button', name='Continue', exact=True).click()
        retried = await self.next_request('implementation.rework')
        self.assertEqual(retried['revision'], request['revision'])
        self.assertNotEqual(retried['requestId'], request['requestId'])
        self.assertFalse(any(item['type'] == 'implementation.revision.open' for item in self.requests))
        await expect(review).not_to_be_visible()
        await expect(self.page.get_by_text('Preparing implementation…', exact=True)).to_be_visible()
        await self.emit({'type': 'request.failed', 'requestId': retried['requestId'], 'error': 'Still unavailable'})
        await expect(retry).to_be_enabled()
        await self.page.reload()
        await self.page.get_by_role('button', name='Toggle review', exact=True).click()
        await expect(retry).to_be_enabled()
        self.assertEqual(sum(item['type'] == 'implementation.rework' for item in self.requests), 2)

    async def test_substep_review_during_response_and_advance_only_after_confirmed_import(self):
        review = await self.open_review()
        self.implementation['plan']['steps'][0]['substeps'] = [{'title': 'First part'}, {'title': 'Second part'}]
        self.implementation['steps'][0]['substeps'] = [
            {'complete': True, 'reviewed': False, 'diffs': [{'path': 'first.txt', 'patch': '@@ -1 +1 @@\n-a\n+b'}],
             'explanation': 'First recap entry.'},
            {'complete': True, 'reviewed': False, 'diffs': [{'path': 'second.txt', 'patch': '@@ -1 +1 @@\n-c\n+d'}],
             'explanation': 'Second recap entry.'},
        ]
        self.implementation['steps'][0]['validation'] = {'started': True}
        self.implementation['plan']['steps'].append({'title': 'Next step', 'objective': 'Next summary', 'substeps': []})
        self.implementation['steps'].append({'whole': {'complete': False, 'reviewed': False}, 'substeps': []})
        await self.emit({'type': 'implementation.updated', 'implementation': self.implementation})
        await self.review_history(1, status='running')
        step = self.page.get_by_role('button', name='1. Inspect the result', exact=True)
        toggle = self.page.locator('.workspace-header .step-review-toggle')
        await expect(toggle).to_have_text('')
        location = await toggle.bounding_box()
        await step.click()
        await self.page.get_by_role('button', name='Human validation', exact=True).click()
        recap = self.page.locator('.human-validation-recap')
        await expect(recap.locator('.live-controls button')).to_have_count(1)
        self.assertEqual(await toggle.bounding_box(), location)
        await expect(recap.get_by_text('First recap entry.', exact=True)).to_be_visible()
        await expect(recap.get_by_text('Second recap entry.', exact=True)).to_be_visible()
        await expect(self.page.get_by_text('Read the preserved changes.', exact=True)).to_have_count(0)
        await expect(self.page.get_by_role('heading', name='Validating the step')).to_have_count(0)
        await expect(self.page.get_by_role('button', name='Validate step', exact=True)).to_be_disabled()
        await self.page.get_by_role('button', name='First part', exact=True).click()
        self.assertEqual(await toggle.bounding_box(), location)
        patch = self.page.get_by_label('Historical patch', exact=True)
        await expect(patch).to_contain_text('+b')
        await patch.press('ArrowRight')
        await expect(patch).to_contain_text('+b')
        mark = self.page.get_by_role('button', name='Mark reviewed', exact=True)
        await expect(mark).to_be_enabled()
        await expect(mark).to_have_css('background-color', FLOW_SUCCESS)
        await mark.click()
        request = await self.next_request('implementation.validate')
        self.assertEqual(request['substep'], 0)
        self.implementation['steps'][0]['substeps'][0]['reviewed'] = True
        await self.emit({'type': 'implementation.updated', 'requestId': request['requestId'], 'implementation': self.implementation})
        await expect(review.get_by_role('button', name='Cancel review response')).to_be_enabled()
        await self.review_history(2)
        await self.page.get_by_role('button', name='Close review', exact=True).click()
        await self.page.get_by_role('button', name='Step overview', exact=True).click()
        await expect(self.page.get_by_role('heading', name='Validating the step')).to_be_visible()
        await expect(step).to_have_attribute('aria-expanded', 'true')
        await self.page.get_by_role('button', name='Human validation', exact=True).click()
        for success in (False, True):
            await self.page.get_by_role('button', name='Validate step', exact=True).click()
            await self.page.get_by_role('dialog', name='Confirm action').get_by_role('button', name='Continue', exact=True).click()
            request = await self.next_request('implementation.validate')
            self.assertEqual(request['substep'], 2)
            await expect(step).to_have_attribute('aria-expanded', 'true')
            await expect(self.page.get_by_role('button', name='Human validation', exact=True)).to_have_attribute('aria-pressed', 'true')
            if not success:
                await self.emit({'type': 'request.failed', 'requestId': request['requestId'], 'error': 'Import conflict'})
                await expect(self.page.get_by_role('alert')).to_contain_text('Import conflict')
                await expect(step).to_have_attribute('aria-expanded', 'true')
            else:
                self.implementation.update(work_step=1, review_step=1, status='running', revision=2)
                self.implementation['steps'][0]['whole']['reviewed'] = True
                await self.emit({'type': 'implementation.updated', 'requestId': request['requestId'], 'implementation': self.implementation})
        await expect(step).to_have_attribute('aria-expanded', 'false')
        await expect(step).to_have_attribute('data-state', 'reviewed')
        await expect(step.locator('span').last).to_have_css('color', FLOW_SUCCESS)
        next_step = self.page.get_by_role('button', name='2. Next step', exact=True)
        await expect(next_step).to_have_attribute('aria-pressed', 'true')
        await expect(next_step).to_be_focused()
        await next_step.click()
        await step.click()
        await expect(step).to_have_attribute('aria-expanded', 'true')
        await expect(self.page.get_by_role('button', name='Human validation', exact=True)).to_have_count(0)
        await step.click()
        await expect(step).to_have_attribute('aria-expanded', 'false')
        self.assertFalse(any(item['type'] in ('execution.cancel', 'implementation.review.cancel') for item in self.requests))

    async def test_large_lazy_diff_renders_hunk_context_and_does_not_reload_on_progress(self):
        await self.open_review()
        await self.page.get_by_role('button', name='Close review', exact=True).click()
        lines = [f'const line{index} = {index};' for index in range(50000)]
        before = '\n'.join(lines)
        lines[24999] = 'const changed = true;'
        self.diff_details['large.ts'] = {'path': 'large.ts', 'before': before, 'after': '\n'.join(lines),
            'patch': '@@ -25000 +25000 @@\n-const line24999 = 24999;\n+const changed = true;\n'}
        step = self.implementation['steps'][0]
        step.update(generation=0, progress_boundary=0, substeps=[{'complete': True, 'reviewed': False, 'diffs': [
            {'path': 'large.ts', 'lazy': True, 'hunk_count': 1, 'added': True, 'removed': True}]}])
        self.implementation['plan']['steps'][0]['substeps'] = [{'title': 'Change one line'}]
        await self.emit({'type': 'implementation.updated', 'implementation': self.implementation})
        self.assertFalse(any(item['type'] == 'implementation.diff' for item in self.requests))
        await self.page.evaluate('''() => {
            window.syntaxRequests = 0;
            const send = Worker.prototype.postMessage;
            Worker.prototype.postMessage = function(...args) { window.syntaxRequests++; return send.apply(this, args); };
        }''')
        await self.page.get_by_role('button', name='1. Inspect the result', exact=True).click()
        await self.page.get_by_role('button', name='Change one line', exact=True).click()
        await expect(self.page.get_by_role('region', name='Historical diff')).to_be_visible()
        await self.page.get_by_role('tab', name='Side by side', exact=True).click()
        await expect(self.page.locator('.split-code-line')).to_have_count(14)
        await expect(self.page.locator('.split-code .hljs-keyword').first).to_be_visible()
        requests = await self.page.evaluate('window.syntaxRequests')
        self.implementation['plan']['steps'][0]['title'] = 'Progress received'
        await self.emit({'type': 'implementation.updated', 'implementation': self.implementation})
        await expect(self.page.get_by_role('button', name='1. Progress received', exact=True)).to_be_visible()
        self.assertEqual(await self.page.evaluate('window.syntaxRequests'), requests)
        self.assertEqual(sum(item['type'] == 'implementation.diff' for item in self.requests), 1)
        # Also exercise a fresh diff object from a full protocol-7 projection.
        step['substeps'][0]['diffs'] = [self.diff_details['large.ts']]
        self.implementation['plan']['steps'][0]['title'] = 'Equal historical contents'
        await self.emit({'type': 'implementation.updated', 'implementation': self.implementation})
        await expect(self.page.get_by_role('button', name='1. Equal historical contents', exact=True)).to_be_visible()
        self.assertEqual(await self.page.evaluate('window.syntaxRequests'), requests)
        await self.page.get_by_role('tab', name='Unified', exact=True).click()
        await expect(self.page.locator('.ds-code-line .hljs-keyword').first).to_be_visible()
        requests = await self.page.evaluate('window.syntaxRequests')
        self.implementation['plan']['steps'][0]['title'] = 'Equal patch contents'
        await self.emit({'type': 'implementation.updated', 'implementation': self.implementation})
        await expect(self.page.get_by_role('button', name='1. Equal patch contents', exact=True)).to_be_visible()
        self.assertEqual(await self.page.evaluate('window.syntaxRequests'), requests)
        await self.page.get_by_role('tab', name='Side by side', exact=True).click()
        await self.page.get_by_role('button', name='Full historical files', exact=True).click()
        await expect(self.page.locator('.split-code-line')).to_have_count(0)
        self.assertEqual(await self.page.get_by_label('Before', exact=True).text_content(), before)
        self.assertEqual(await self.page.get_by_label('After', exact=True).text_content(), '\n'.join(lines))
        self.assertLess(await self.page.locator('body *').count(), 1000)
        await self.page.reload()
        await expect(self.page.get_by_role('button', name='Toggle review', exact=True)).to_be_enabled()
        self.assertEqual(sum(item['type'] == 'implementation.state' for item in self.requests), 1)

    async def test_hunk_jump_waits_for_matching_lazy_diff_and_survives_read_error(self):
        page = self.page
        await self.open_review()
        await page.get_by_role('button', name='Close review', exact=True).click()
        self.implementation['plan']['steps'][0]['substeps'] = [{'title': 'Two files'}]
        self.implementation['steps'][0].update(generation=0, progress_boundary=0, substeps=[
            {'complete': True, 'reviewed': False, 'diffs': [
                {'path': path, 'lazy': True, 'hunk_count': count} for path, count in [('a.txt', 2), ('b.txt', 1)]]}])
        self.held_diffs.add('a.txt')
        self.diff_details['b.txt'] = {'path': 'b.txt', 'patch': '@@ -1 +1 @@\n-old B\n+new B\n'}
        await self.emit({'type': 'implementation.updated', 'implementation': self.implementation})
        await page.get_by_role('region', name='Historical Changes').locator('[data-path="b.txt"]').click()
        await self.next_request('implementation.diff')
        patch = page.get_by_label('Historical patch', exact=True)
        await expect(patch).to_contain_text('new B')
        await patch.press('ArrowLeft')
        request = await self.next_request('implementation.diff')
        self.assertEqual(request['path'], 'a.txt')
        await expect(page.get_by_text('Loading historical diff…', exact=True)).to_be_visible()
        await self.emit({'type': 'request.failed', 'requestId': request['requestId'], 'error': 'Historical detail unavailable'})
        await expect(page.get_by_text('Historical detail unavailable')).to_be_visible()
        await expect(page.locator('.connection-dialog[open]')).to_have_count(0)
        await page.get_by_role('button', name='Retry historical diff', exact=True).click()
        retried = await self.next_request('implementation.diff')
        first_hunk = '@@ -1,100 +1,100 @@\n-old A\n+new A\n' + ' context\n' * 99
        detail = {'path': 'a.txt', 'patch': first_hunk + '@@ -150 +150 @@\n-old final\n+new final\n'}
        await self.emit({'type': 'implementation.diff', 'requestId': retried['requestId'], 'diff': detail})
        await expect(patch.get_by_text('@@ -150 +150 @@', exact=True)).to_be_in_viewport()
        self.assertGreater(await patch.evaluate('node => node.scrollTop'), 0)
        await expect(page.locator('.active-hunk .split-source')).to_have_text(['old final', 'new final'])
        await page.get_by_role('button', name='Previous hunk').click()
        await expect(page.locator('.active-hunk .split-source')).to_have_text(['old A', 'new A'])
        await page.get_by_role('button', name='Next hunk').click()
        await page.get_by_role('button', name='Toggle review', exact=True).click()
        await expect(page.locator('.review-context')).to_have_text('a.txt · hunk 2')
        draft = page.get_by_label('Review draft', exact=True)
        await draft.fill('Review this second hunk')
        await draft.press('Enter')
        review = await self.next_request('implementation.review')
        self.assertEqual((review['path'], review['hunk']), ('a.txt', 1))

    async def test_enter_on_conclusion_does_not_activate_selected_human_validation(self):
        page = self.page
        await self.open_review()
        await page.get_by_role('button', name='Close review', exact=True).click()
        self.implementation['conclusion'] = 'Read the conclusion without validating.'
        await self.emit({'type': 'implementation.updated', 'implementation': self.implementation})
        await page.get_by_role('button', name='1. Inspect the result', exact=True).click()
        await page.get_by_role('button', name='Human validation', exact=True).click()
        await page.get_by_role('button', name='Conclusion', exact=True).press('Enter')
        await expect(page.get_by_text('Read the conclusion without validating.', exact=True)).to_be_visible()
        await expect(page.get_by_role('dialog', name='Confirm action')).not_to_be_visible()
        self.assertFalse(any(item['type'] == 'implementation.validate' for item in self.requests))

    async def test_tab_keeps_native_focus_navigation_when_review_cannot_open(self):
        await self.open_review()
        await self.page.get_by_role('button', name='Close review', exact=True).click()
        self.implementation['steps'][0]['whole']['reviewed'] = True
        self.implementation['review_step'] = 1
        await self.emit({'type': 'implementation.updated', 'implementation': self.implementation})
        await expect(self.page.get_by_role('button', name='Toggle review', exact=True)).to_have_count(0)
        await self.page.locator('.live-step-menu button').last.focus()
        previous = await self.page.evaluate('document.activeElement.textContent')
        await self.page.keyboard.press('Tab')
        self.assertNotEqual(await self.page.evaluate('document.activeElement.textContent'), previous)
        await expect(self.page.get_by_role('region', name='Step review', exact=True)).to_have_count(0)

    async def test_historical_version_loads_only_when_opened_and_remains_read_only(self):
        self.version_details[0] = {'revision': 0, 'status': 'archived', 'accepted_plan_markdown': 'Preserved version plan',
            'plan': {'steps': [{'title': 'Original step', 'objective': 'Read preserved work.', 'substeps': []}]},
            'steps': [{'whole': {'complete': True, 'reviewed': False}, 'substeps': []}]}
        await self.open_review()
        await self.page.get_by_role('button', name='Close review', exact=True).click()
        await expect(self.page.get_by_role('button', name='Version', exact=True)).to_be_enabled()
        self.assertFalse(any(item['type'] == 'implementation.version' for item in self.requests))
        await self.page.get_by_role('button', name='Version', exact=True).click()
        await self.page.get_by_role('option', name='Version 1 · read-only', exact=True).click()
        await expect(self.page.get_by_text('Preserved version plan', exact=True)).to_be_visible()
        self.assertEqual(sum(item['type'] == 'implementation.version' for item in self.requests), 1)
        await self.page.get_by_role('button', name='1. Original step', exact=True).click()
        await expect(self.page.get_by_role('button', name='Toggle review', exact=True)).to_have_count(0)
        await expect(self.page.get_by_role('button', name='Validate step', exact=True)).to_have_count(0)
        plan = self.page.get_by_role('button', name='Implementation plan', exact=True)
        await plan.click()
        await plan.press('ArrowUp')
        selector = self.page.get_by_role('button', name='Version', exact=True)
        await expect(selector).to_be_focused()
        await selector.press('ArrowRight')
        await expect(self.page.get_by_role('button', name='1. Inspect the result', exact=True)).to_be_visible()
        await selector.press('ArrowDown')
        await expect(plan).to_be_focused()
        await expect(plan).to_have_attribute('aria-pressed', 'true')

    async def test_failed_history_preserves_complete_view_draft_and_attachment(self):
        self.history_records = [{'id': 'preserved', 'role': 'assistant', 'content': [{'type': 'text', 'text': 'Last complete history'}]}]
        await self.emit({'type': 'execution.completed'})
        await expect(self.page.get_by_text('Last complete history', exact=True)).to_be_visible()
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Unsent recovery draft')
        await self.page.get_by_label('Choose documents', exact=True).set_input_files(
            {'name': 'keep.txt', 'mimeType': 'text/plain', 'buffer': b'Keep this attachment'})
        for purpose in ('preview', 'page'):
            identity = 'failed-' + purpose
            start = {'type': 'session.attach_started', 'requestId': identity, 'sessionId': 'b' * 32,
                'session': {'id': 'b' * 32}, 'purpose': purpose, 'messageCount': 1,
                'page': {'first': '', 'last': '', 'hasOlder': False, 'hasNewer': False}}
            await self.emit(start)
            await self.emit({'type': 'session.history_chunk', 'requestId': identity, 'sessionId': 'b' * 32,
                'messageIndex': 0, 'partIndex': 0, 'last': False, 'data': '{'})
            await self.emit({'type': 'request.failed', 'requestId': identity, 'error': 'History read failed'})
            await expect(self.page.get_by_text('Last complete history', exact=True)).to_be_visible()
            await expect(draft).to_have_value('Unsent recovery draft')
            await expect(self.page.get_by_label('Remove keep.txt', exact=True)).to_be_visible()
            if purpose == 'preview':
                await expect(self.page.get_by_role('button', name='Send', exact=True)).to_be_enabled()
            else:
                await expect(self.page.get_by_role('dialog', name='Connection lost')).to_be_visible()
                await expect(self.page.get_by_label('Send', exact=True)).to_be_disabled()
        self.assertFalse(any(item['type'] == 'message.send' for item in self.requests))

    async def test_undo_redo_buttons_and_commands_confirm_before_discarding_attachments(self):
        self.history_records = [
            {'id': 'kept-turn', 'role': 'user', 'content': [{'type': 'text', 'text': 'A retained turn'}]}
        ]
        await self.emit({'type': 'execution.completed', 'info': {'can_redo': True}})
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await expect(draft).to_be_enabled()
        await self.page.get_by_label('Choose documents', exact=True).set_input_files(
            {'name': 'keep.txt', 'mimeType': 'text/plain', 'buffer': b'Keep this attachment'})
        for direction in ('undo', 'redo'):
            for command in (False, True):
                await draft.fill('/' + direction if command else 'Keep my draft')
                if command:
                    await draft.press('Escape')
                    await draft.press('Enter')
                else:
                    await self.page.get_by_role('button', name=('Undo this turn' if direction == 'undo' else 'Redo last turn'), exact=True).click()
                dialog = self.page.get_by_role('dialog', name='Confirm action', exact=True)
                await expect(dialog).to_contain_text('draft and attachments')
                await dialog.get_by_role('button', name='Cancel', exact=True).click()
                await expect(draft).to_have_value('/' + direction if command else 'Keep my draft')
                await expect(self.page.get_by_role('button', name='Remove keep.txt', exact=True)).to_be_visible()
        self.assertFalse(any(item['type'] in ('session.undo', 'session.redo') for item in self.requests))

    async def test_validate_step_glow_follows_completion_and_motion_preferences(self):
        await self.open_review()
        page = self.page
        await page.get_by_role('button', name='Close review', exact=True).click()
        button = page.get_by_role('button', name='Validate step', exact=True)
        glow = button.locator('.implement-glow')

        async def update(complete, reviewed=False):
            self.implementation['status'] = 'waiting' if complete else 'running'
            self.implementation['steps'][0]['whole'].update(complete=complete, reviewed=reviewed)
            await self.emit({'type': 'implementation.updated', 'sessionId': self.session['id'],
                             'implementation': self.implementation})

        await update(False)
        await expect(button).to_have_count(0)
        await expect(page.locator('.implement-glow')).to_have_count(0)
        await update(True)
        await page.get_by_role('button', name='Review step for validation', exact=True).click()
        await expect(button).to_be_enabled()
        await expect(glow).to_be_visible()
        await expect(glow).to_have_attribute('aria-hidden', 'true')
        await expect(glow).to_have_css('pointer-events', 'none')
        await page.wait_for_function("() => document.querySelector('.live-controls .implement-glow')?.getAnimations().length === 1")
        timing = await glow.evaluate('node => node.getAnimations()[0].effect.getTiming()')
        self.assertEqual((timing['duration'], timing['easing']), (4000, 'linear'))
        await page.emulate_media(reduced_motion='reduce')
        await expect(glow).to_be_visible()
        await page.wait_for_function("() => !document.querySelector('.live-controls .implement-glow').getAnimations().length")
        await page.emulate_media(reduced_motion='no-preference')
        await page.wait_for_function("() => document.querySelector('.live-controls .implement-glow').getAnimations().length === 1")
        for width in (1440, 390):
            await page.set_viewport_size({'width': width, 'height': 900})
            await button.scroll_into_view_if_needed()
            await expect(glow).to_be_in_viewport()
            self.assertTrue(await page.evaluate('document.documentElement.scrollWidth <= innerWidth'))
        await update(True, reviewed=True)
        await expect(button).to_have_count(0)
        await expect(page.locator('.implement-glow')).to_have_count(0)
        self.assertFalse(any(item['type'] == 'implementation.validate' for item in self.requests))

    async def test_finish_requires_all_human_validations_and_is_absent_in_archives(self):
        await self.emit({'type': 'execution.completed'})
        page = self.page
        await expect(page).to_have_title('Bash prompt test · SOS')
        self.implementation = {'revision': 1, 'status': 'waiting', 'review_step': 1, 'work_step': 2,
            'conclusion': 'The complete implementation recap.',
            'plan': {'steps': [{'title': title, 'objective': 'Read the result.', 'substeps': []}
                               for title in ('First step', 'Last step')]},
            'steps': [{'whole': {'complete': True, 'reviewed': reviewed}, 'substeps': []} for reviewed in (True, False)]}

        async def update(archive=False):
            await self.emit({'type': 'implementation.updated', 'sessionId': self.session['id'],
                             'info': {'implementation_view': True, 'discussion_id': 'b' * 32, 'implementation_archive': archive},
                             'implementation': self.implementation})

        await update()
        await page.get_by_role('tab', name='Implement', exact=True).click()
        await page.get_by_role('button', name='Conclusion', exact=True).click()
        finish = page.get_by_role('button', name='Finish implementation', exact=True)
        await expect(page.get_by_text('The complete implementation recap.', exact=True)).to_be_visible()
        await expect(finish).to_have_count(0)
        self.implementation['status'] = 'completed'
        await update()
        await expect(finish).to_have_count(0)
        self.implementation['steps'][1]['whole']['reviewed'] = True
        await update()
        await expect(finish).to_be_enabled()
        await expect(finish.locator('.implement-glow')).to_be_visible()
        await page.wait_for_function("() => document.querySelector('.finish-implementation .implement-glow')?.getAnimations().length === 1")
        await page.emulate_media(reduced_motion='reduce')
        await page.wait_for_function("() => !document.querySelector('.finish-implementation .implement-glow').getAnimations().length")
        for width in (1440, 390):
            await page.set_viewport_size({'width': width, 'height': 900})
            await finish.scroll_into_view_if_needed()
            await expect(finish.locator('.implement-glow')).to_be_in_viewport()
            self.assertTrue(await page.evaluate('document.documentElement.scrollWidth <= innerWidth'))
        await update(archive=True)
        await expect(finish).to_have_count(0)
        self.assertFalse(any(item['type'] == 'implementation.close' for item in self.requests))

    async def test_finish_preserves_conclusion_on_failure_and_prevents_duplicate_close(self):
        await self.open_review()
        await self.emit({'type': 'execution.completed'})
        self.implementation.update(status='completed', conclusion='Keep this conclusion if closing fails.')
        self.implementation['steps'][0]['whole']['reviewed'] = True
        await self.emit({'type': 'implementation.updated', 'sessionId': self.session['id'],
                         'info': {'implementation_view': True, 'discussion_id': 'b' * 32},
                         'implementation': self.implementation})
        page = self.page
        await page.get_by_role('button', name='Conclusion', exact=True).click()
        finish = page.get_by_role('button', name='Finish implementation', exact=True)
        await expect(finish).to_be_enabled()
        await finish.evaluate('button => { button.click(); button.click(); }')
        request = await self.next_request('implementation.close')
        self.assertEqual(request['sessionId'], 'b' * 32)
        await expect(finish).to_be_disabled()
        await expect(finish.locator('.implement-glow')).to_have_count(0)
        await expect(page.get_by_role('tab', name='Discussion', exact=True)).to_be_disabled()
        self.assertEqual(sum(item['type'] == 'implementation.close' for item in self.requests), 1)
        await self.emit({'type': 'request.failed', 'requestId': request['requestId'], 'error': 'Closing is temporarily unavailable.'})
        await expect(page.get_by_text('Closing is temporarily unavailable.', exact=True)).to_be_visible()
        await expect(page.get_by_text('Keep this conclusion if closing fails.', exact=True)).to_be_visible()
        await expect(finish).to_be_enabled()
        await expect(finish.locator('.implement-glow')).to_be_visible()
        self.assertEqual(sum(item['type'] == 'implementation.close' for item in self.requests), 1)

    async def test_review_follows_only_at_bottom_and_retains_draft_and_size(self):
        review = await self.open_review()
        draft = review.get_by_label('Review draft', exact=True)
        await self.review_history(24)
        reader = review.get_by_role('region', name='Review conversation', exact=True)

        async def at_bottom():
            await self.page.wait_for_function("() => { const n = document.querySelector('.review-thread .reading-pane'); return n.scrollHeight - n.scrollTop - n.clientHeight < 2; }")

        await at_bottom()
        await self.review_history(25)
        await at_bottom()
        await reader.evaluate('node => node.scrollTop = 120')
        jump = reader.get_by_role('button', name='Jump to latest', exact=True)
        await expect(jump).to_be_in_viewport()
        top = await reader.evaluate('node => node.scrollTop')
        await self.review_history(26)
        self.assertEqual(await reader.evaluate('node => node.scrollTop'), top)
        await draft.fill('Unsent review draft')
        await review.get_by_role('button', name='Close review').click()
        await self.page.get_by_role('button', name='Toggle review', exact=True).click()
        await expect(jump).to_be_in_viewport()
        self.assertEqual(await reader.evaluate('node => node.scrollTop'), top)
        await expect(draft).to_have_value('Unsent review draft')
        # Expand/restore reuses the same viewport and composer, not a second chat.
        width = (await review.bounding_box())['width']
        await review.get_by_role('button', name='Expand review').click()
        self.assertGreater((await review.bounding_box())['width'], width)
        await expect(self.page.locator('.live-implementation-content')).not_to_be_visible()
        await expect(draft).to_have_value('Unsent review draft')
        await expect(jump).to_be_in_viewport()
        await review.get_by_role('button', name='Restore review size').click()
        self.assertEqual((await review.bounding_box())['width'], width)
        handle = self.page.get_by_role('button', name='Resize review', exact=True)
        await handle.press('ArrowLeft')
        self.assertEqual((await review.bounding_box())['width'], width + 8)
        await jump.click()
        await at_bottom()
        await self.review_history(27)
        await at_bottom()
        # Closing/reopening and tabs retain the review reading state.
        await reader.evaluate('node => node.scrollTop = 200')
        await expect(jump).to_be_visible()
        await self.page.get_by_role('tab', name='Discussion', exact=True).click()
        await self.page.get_by_role('tab', name='Implement', exact=True).click()
        await self.page.get_by_role('button', name='Toggle review', exact=True).click()
        self.assertEqual(await reader.evaluate('node => node.scrollTop'), 200)
        await expect(draft).to_have_value('Unsent review draft')
        # Phone and compact desktop layouts never put the composer below the page.
        for width, height in ((1100, 700), (390, 800), (320, 568)):
            await self.page.set_viewport_size({'width': width, 'height': height})
            await expect(review.get_by_role('button', name='Close review')).to_be_in_viewport()
            await expect(draft).to_be_in_viewport()
            await expect(review.get_by_role('button', name='Send', exact=True)).to_be_in_viewport()
            self.assertGreater((await reader.bounding_box())['height'], 80)
            self.assertTrue(await self.page.evaluate('scrollY === 0 && document.documentElement.scrollWidth <= innerWidth && document.documentElement.scrollHeight === innerHeight'))

    async def test_bash_prompt_replaces_composer_without_overwriting_draft(self):
        await self.page.set_viewport_size({'width': 360, 'height': 640})
        draft = self.page.get_by_label('Discussion draft', exact=True)
        await draft.fill('Keep this draft')
        prompt = await self.prompt()
        await expect(prompt.get_by_text('Input 1 of 2')).to_be_visible()
        await expect(prompt.get_by_label('FIRST', exact=True)).to_be_focused()
        await prompt.get_by_label('FIRST', exact=True).fill('private-test-input')
        await prompt.get_by_role('button', name='Continue').click()
        await expect(prompt.get_by_text('Input 2 of 2')).to_be_visible()
        await expect(prompt.get_by_label('SECOND', exact=True)).to_have_value('')
        await prompt.get_by_role('button', name='Cancel').click()
        self.assertNotIn('values', await self.next_request('bash_prompt.reject'))
        await expect(draft).to_have_value('Keep this draft')
        await expect(draft).to_be_focused()

    async def test_reload_restores_the_prompt_without_values_and_reply_is_not_chat(self):
        dialog = await self.prompt()
        first = dialog.get_by_label('FIRST', exact=True)
        await expect(first).to_be_focused()
        await expect(first).to_have_attribute('type', 'password')
        await first.fill('private-test-input')
        await first.press('Enter')
        second = dialog.get_by_label('SECOND', exact=True)
        await expect(second).to_be_focused()
        await expect(second).to_have_attribute('type', 'text')
        await second.fill('unsent-path')
        self.assertEqual(self.replies(), [])
        storage = await self.page.evaluate('JSON.stringify([localStorage, sessionStorage])')
        self.assertNotIn('private-test-input', storage)
        self.assertNotIn('unsent-path', storage)
        await self.page.reload()
        first = dialog.get_by_label('FIRST', exact=True)
        await expect(first).to_be_enabled()
        await expect(first).to_have_value('')
        await expect(first).to_be_focused()
        self.assertEqual(self.replies(), [])
        await first.fill('replacement-test-input')
        await first.press('Enter')
        await second.fill('file.txt')
        await second.press('Enter')
        request = await self.next_request('bash_prompt.reply')
        self.assertEqual(request['questionId'], 'prompt-1')
        self.assertEqual(request['values'], {'FIRST': 'replacement-test-input', 'SECOND': 'file.txt'})
        await expect(dialog).not_to_be_visible()
        await self.page.reload()
        await expect(self.page.get_by_label('Discussion draft', exact=True)).to_be_enabled()
        await expect(dialog).not_to_be_visible()
        self.assertEqual(len(self.replies()), 1)
        self.assertEqual(len(self.writers), 1)
        self.assertFalse(any(item['type'] in ('message.send', 'session.attach') for item in self.requests))
        self.assertNotIn('replacement-test-input', await self.page.evaluate('JSON.stringify([localStorage, sessionStorage])'))

    async def test_utf8_limit_rejected_reply_and_escape_clear_all_inputs(self):
        dialog = await self.prompt()
        first = dialog.get_by_label('FIRST', exact=True)
        await first.fill('é' * 2049)
        await first.press('Enter')
        await expect(dialog.get_by_role('alert')).to_contain_text('4 KiB')
        self.assertEqual(self.replies(), [])
        await first.fill('private-test-input')
        await first.press('Enter')
        self.reject_reply = True
        second = dialog.get_by_label('SECOND', exact=True)
        await second.fill('file.txt')
        await second.press('Enter')
        await self.next_request('bash_prompt.reply')
        await expect(dialog.get_by_role('alert')).to_contain_text('Invalid Bash prompt reply')
        await expect(first).to_have_value('')
        self.reject_reply = False
        await first.fill('discarded-test-input')
        await first.press('Enter')
        await second.fill('discarded-path')
        await second.press('Escape')
        request = await self.next_request('bash_prompt.reject')
        self.assertEqual(request['questionId'], 'prompt-1')
        self.assertNotIn('values', request)
        await expect(dialog).not_to_be_visible()
        dialog = await self.prompt('prompt-2')
        await expect(dialog.get_by_label('FIRST', exact=True)).to_have_value('')
        await self.emit({'type': 'execution.cancelled'})
        await expect(dialog).not_to_be_visible()

    async def test_lost_browser_acknowledgement_does_not_resend_the_reply(self):
        dialog = await self.prompt()
        self.hold_reply = True
        await dialog.get_by_label('FIRST', exact=True).fill('private-test-input')
        await dialog.get_by_label('FIRST', exact=True).press('Enter')
        await dialog.get_by_label('SECOND', exact=True).fill('file.txt')
        await dialog.get_by_label('SECOND', exact=True).press('Enter')
        request = await self.next_request('bash_prompt.reply')
        await expect(dialog.get_by_role('button', name='Run command')).to_be_disabled()
        # The page loses its pending request map, then the daemon acknowledges the old reply.
        await self.page.reload()
        await expect(dialog.get_by_label('FIRST', exact=True)).to_be_enabled()
        await expect(dialog.get_by_label('FIRST', exact=True)).to_have_value('')
        await self.emit({'type': 'bash_prompt.answered', 'requestId': request['requestId']})
        await expect(dialog).not_to_be_visible()
        self.assertEqual(len(self.replies()), 1)
        self.assertEqual(len(self.writers), 1)

    async def test_delete_flow_requires_a_one_time_choice_and_defaults_to_no(self):
        scope = 'Delete flow "Delivery" (ID "flow-7", etag "v1"): remove the definition, tasks, jobs, notifications and pending triggers; keep conversations.'
        details = {'arguments': {'flowId': 'flow-7', 'etag': 'v1'}, 'working_directory': '/other'}
        request = dict(type='permission.requested', permission='flow', tool='delete_flow', patterns=[scope], always=[scope])
        card = self.page.get_by_role('region', name='Permission requested')
        await self.emit(dict(request, permissionId='first', details=details))
        await expect(card).to_contain_text(scope)
        await expect(card.locator('.permission-scope')).to_have_count(0)
        await expect(card.locator('.actions button')).to_have_count(2)
        await expect(card.locator('.actions button').first).to_have_text('Deny and cancel')
        await card.get_by_role('button', name='Deny and cancel').click()
        self.assertEqual((await self.next_request('permission.reply'))['decision'], 'no')
        await expect(card).to_have_count(0)
        await self.page.set_viewport_size({'width': 390, 'height': 800})
        details.update(title='Delete flow “Delivery”?', workspace='/project',
                       consequences='This permanently deletes the flow definition, tasks, jobs, notifications and pending triggers. Conversation history is kept.')
        await self.emit(dict(request, permissionId='second', details=details))
        await expect(card.get_by_role('heading', name=details['title'])).to_be_visible()
        await expect(card.locator('.permission-directory')).to_have_text('flow-7 · /project')
        await expect(card).to_contain_text(details['consequences'])
        delete = card.get_by_role('button', name='Delete flow', exact=True)
        await expect(delete).to_be_in_viewport()
        await delete.click()
        reply = await self.next_request('permission.reply')
        self.assertEqual((reply['permissionId'], reply['decision']), ('second', 'yes'))
        await expect(card).to_have_count(0)

    async def test_file_permission_explains_scope_and_uses_the_execution_directory(self):
        permission = {'type': 'permission.requested', 'permissionId': 'edit-1', 'tool': 'write',
                      'permission': 'edit', 'always': ['*'], 'patterns': ['snake/Cargo.toml'],
                      'details': {'working_directory': '/preview/worktree', 'filepath': '/preview/worktree/snake/Cargo.toml',
                                  'exists': False, 'diff': '--- snake/Cargo.toml\n+++ snake/Cargo.toml\n+[package]\n',
                                  'arguments': {'filePath': '/preview/worktree/snake/Cargo.toml', 'content': '[package]\n',
                                                'explanation': 'Create the Snake rules library.'}}}
        await self.emit(permission)
        card = self.page.get_by_role('region', name='Permission requested')
        await expect(card.get_by_role('heading', name='Create file?')).to_be_visible()
        await expect(card.locator('.permission-path')).to_have_text('snake/Cargo.toml')
        await expect(card.locator('.permission-directory')).to_have_text('Working directory: /preview/worktree')
        await expect(card.get_by_label('Proposed changes', exact=True)).to_contain_text('+[package]')
        await expect(card.locator('.permission-scope')).to_contain_text('not just this file')
        await expect(card.get_by_label('Request details', exact=True)).to_have_count(0)
        await expect_validation_colors(card.get_by_role('button', name='Allow once'), card.get_by_role('button', name='Deny and cancel'))
        await self.page.screenshot(path=str(ROOT / 'build-ai/permission-file.png'))
        await self.page.set_viewport_size({'width': 390, 'height': 800})
        for button in await card.locator('.actions button').all():
            await expect(button).to_be_in_viewport()
        assert await self.page.evaluate('document.documentElement.scrollWidth === innerWidth && scrollY === 0')
        remember = card.get_by_role('button', name='Allow further file edits…', exact=True)
        await remember.click()
        dialog = self.page.get_by_role('dialog', name='Confirm action')
        await expect(dialog).to_contain_text('Shell commands and access outside the workspace require separate permissions.')
        await expect(dialog.get_by_role('button', name='Continue')).to_have_css('background-color', FLOW_SUCCESS)
        await expect(dialog).not_to_contain_text('["*"]')
        await dialog.get_by_role('button', name='Cancel', exact=True).click()
        self.assertFalse(any(request['type'] == 'permission.reply' for request in self.requests))
        await card.get_by_role('button', name='Allow once', exact=True).click()
        self.assertEqual((await self.next_request('permission.reply'))['decision'], 'yes')
        await expect(card).to_have_count(0)
        await self.emit(dict(permission, permissionId='edit-2'))
        await remember.click()
        await self.emit(dict(permission, permissionId='edit-3', details=dict(permission['details'], exists=True)))
        await expect(card.get_by_role('heading', name='Allow file changes?')).to_be_visible()
        await dialog.get_by_role('button', name='Continue', exact=True).click()
        await expect(dialog).not_to_be_visible()
        self.assertEqual(sum(request['type'] == 'permission.reply' for request in self.requests), 1)
        await remember.click()
        await dialog.get_by_role('button', name='Continue', exact=True).click()
        reply = await self.next_request('permission.reply')
        self.assertEqual((reply['permissionId'], reply['decision']), ('edit-3', 'always'))
        await expect(card).to_have_count(0)
        await self.emit(dict(permission, permissionId='edit-4'))
        await remember.click()
        await self.emit({'type': 'permission.dismissed', 'permissionId': 'edit-4'})
        await expect(card).to_have_count(0)
        await self.emit(dict(permission, permissionId='edit-5'))
        await expect(card).to_have_count(1)
        await dialog.get_by_role('button', name='Continue', exact=True).click()
        await expect(dialog).not_to_be_visible()
        self.assertEqual(sum(request['type'] == 'permission.reply' for request in self.requests), 2)


if __name__ == '__main__':
    unittest.main()
