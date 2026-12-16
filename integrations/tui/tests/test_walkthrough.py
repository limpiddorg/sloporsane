import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch
from urllib.parse import unquote, urlparse

from textual.widgets import Input, Static
from sos_tui.app import SosApp
from sos_tui.message_input import MessageInput
from sos_tui.walkthrough_screen import WalkthroughScreen, open_document


class WalkthroughTest(unittest.IsolatedAsyncioTestCase):
    async def test_resume_first_and_browse_search_preview_confirm(self):
        app = SosApp()
        self.enterContext(patch.object(app, 'listen'))
        pilot = await self.enterAsyncContext(app.run_test(size=(110, 40)))
        app.client.send = AsyncMock()
        screen = WalkthroughScreen()
        await app.push_screen(screen)
        await pilot.pause()

        def sent():
            return app.client.send.call_args.args[0]

        def reply(**fields):
            app.handle_event(dict(type='walkthrough.result', requestId=sent()['requestId'], **fields))

        commit = dict(hash='a' * 40, subject='Fix search', date='2026-02-01')
        preview = dict(base=commit['hash'], subject=commit['subject'], commits=4, files=2, added=9, removed=1,
                       unchanged=False, confirmation='reviewed')
        reply(target='main', branch='topic', entries=[], resume=dict(id=7, version=2, title='Search', base=commit['hash']))
        await pilot.press('enter')
        self.assertEqual((sent()['action'], sent()['id'], sent()['version']), ('preview', 7, 2))
        self.assertNotIn('base', sent())
        reply(preview=preview)
        await pilot.press('escape', 'down', 'down', 'enter')
        self.assertEqual((sent()['action'], sent()['offset']), ('history', 0))
        reply(commits=[commit], more=True, head='head')
        await pilot.press('down', 'enter')
        self.assertEqual((sent()['offset'], sent()['base']), (1, 'head'))
        reply(commits=[dict(commit, hash='b' * 40)], more=False, head='head')
        await pilot.press('tab', 'f', 'i', 'x', 'enter')
        self.assertEqual((sent()['query'], sent()['offset']), ('fix', 0))
        reply(commits=[commit], more=False, head='head')
        await pilot.press('enter')
        self.assertEqual((sent()['action'], sent()['base']), ('preview', commit['hash']))
        reply(preview=preview)
        self.assertIn('+9 −1', str(screen.query_one('#range', Static).render()))
        await pilot.press('enter')
        self.assertEqual((sent()['action'], sent()['scope'], sent()['confirmation']), ('generate', 'since', 'reviewed'))

    async def test_picker_requests_changes_and_opens_local_browser(self):
        app = SosApp()
        self.enterContext(patch.object(app, 'listen'))
        pilot = await self.enterAsyncContext(app.run_test(size=(110, 40)))
        app.connected = True
        app.client.send = AsyncMock()
        entry = app.query_one(MessageInput)
        entry.disabled = False
        entry.text = '/walkthrough'
        entry.focus()
        await pilot.press('enter')
        await pilot.pause()
        screen = app.screen
        self.assertIsInstance(screen, WalkthroughScreen)
        request = app.client.send.call_args.args[0]
        self.assertEqual(request['action'], 'list')
        app.handle_event({'type': 'walkthrough.result', 'requestId': request['requestId'], 'target': 'main', 'entries': []})
        await pilot.press('enter')
        self.assertEqual(screen.query_one(Input).value, 'main')
        await pilot.press('escape', 'down', 'down', 'enter')
        request = app.client.send.call_args.args[0]
        self.assertEqual(request['scope'], 'local')
        with patch('sos_tui.walkthrough_screen.open_document', return_value=False) as launch:
            document = {'id': 42, 'version': 1, 'content': {'title': 'Feature'}}
            app.handle_event({'type': 'walkthrough.result', 'requestId': request['requestId'], 'document': document})
            await pilot.pause()
            launch.assert_called_once_with(document)
        self.assertIn('web or mobile', str(screen.query_one('#walkthrough-status', Static).render()))
        await pilot.press('up', 'enter', 'enter')
        reopened = app.client.send.call_args.args[0]
        self.assertEqual((reopened['action'], reopened['id'], reopened['version']), ('open', 42, 1))
        await pilot.press('escape')
        self.assertNotEqual(app.screen, screen)

    def test_browser_handoff_is_offline_escaped_and_cleaned(self):
        def browser(url):
            self.path = Path(unquote(urlparse(url).path))
            self.assertEqual(self.path.parent.stat().st_mode & 0o077, 0)
            html = self.path.read_text()
            self.assertNotIn('</script><script>evil()', html)
            self.assertIn('function renderWalkthrough', html)
            return False
        with patch('webbrowser.open', browser):
            self.assertFalse(open_document({'title': '</script><script>evil()'}))
        self.assertFalse(self.path.exists())
