import tempfile
import unittest
from pathlib import Path
from unittest.mock import AsyncMock, patch
from urllib.parse import unquote, urlparse

from textual.widgets import Static
from sos_tui.app import SosApp
from sos_tui.message_input import MessageInput
from sos_tui.walkthrough_screen import WalkthroughScreen, open_document


class WalkthroughTest(unittest.IsolatedAsyncioTestCase):
    async def picker(self, entries=()):
        self.app = SosApp()
        self.enterContext(patch.object(self.app, 'listen'))
        self.pilot = await self.enterAsyncContext(self.app.run_test(size=(110, 40)))
        self.app.connected = True
        self.app.client.send = AsyncMock()
        draft = self.app.query_one(MessageInput)
        draft.disabled = False
        draft.text = '/walkthrough'
        draft.focus()
        await self.pilot.press('enter')
        await self.pilot.pause()
        self.screen = self.app.screen
        self.assertIsInstance(self.screen, WalkthroughScreen)
        self.assertEqual((self.sent['action'], self.sent['scope']), ('list', 'range'))
        self.start, self.middle, self.tip = [dict(hash=c * 40, subject='Fix search ' + c * 140, date='2026-02-01')
                                             for c in 'abc']
        self.listing = dict(repository='repo', branch='topic', tip=self.tip, start=self.start, entries=entries)
        self.reply(**self.listing)

    @property
    def sent(self):
        return self.app.client.send.call_args.args[0]

    def reply(self, **fields):
        self.app.handle_event(dict(type='walkthrough.result', requestId=self.sent['requestId'], **fields))

    def preview(self, **fields):
        data = dict(head=self.tip['hash'], branch='topic', commits=2, files=1, unchanged=False,
                    conversations=[dict(title='Search discussion', date=1770000000, activities=3)], confirmation='reviewed')
        self.reply(preview={**data, **fields})

    async def test_range_defaults_browse_search_both_endpoints_and_confirm(self):
        await self.picker()
        press = self.pilot.press
        self.assertEqual([label for label, _ in self.screen.choices],
                         ['Commit range', 'Uncommitted changes', 'Saved walkthroughs'])
        await press('enter')
        self.assertEqual((self.sent['action'], self.sent['base'], self.sent['end']),
                         ('preview', self.start['hash'], self.tip['hash']))
        self.preview()
        self.assertIn('2 new commits · 1 file · 3 activities', str(self.screen.query_one('#range', Static).render()))
        self.assertIn('Search discussion', str(self.screen.sources.get_option_at_index(0).prompt))
        await press('tab', 'enter')
        self.assertEqual(self.sent['action'], 'preview')
        await press('tab', 'up', 'up', 'enter')
        self.assertEqual((self.sent['action'], self.sent['offset']), ('history', 0))
        self.assertNotIn('after', self.sent)
        self.reply(commits=[self.tip, self.middle], more=True, head=self.tip['hash'])
        self.assertEqual(len(self.screen.choices), 2)
        await press('down', 'enter')
        self.assertEqual((self.sent['offset'], self.sent['base']), (2, self.tip['hash']))
        self.reply(commits=[self.start], more=False, head=self.tip['hash'])
        await press('tab', 'f', 'i', 'x', 'enter')
        self.assertEqual((self.sent['query'], self.sent['offset']), ('fix', 0))
        self.reply(commits=[self.start], more=False, head=self.tip['hash'])
        await press('enter')
        self.assertEqual((self.sent['action'], self.sent['base']), ('preview', self.start['hash']))
        self.preview()
        await press('up', 'enter')
        self.assertEqual(self.sent['after'], self.start['hash'])
        self.reply(commits=[self.tip, self.middle], more=False, head=self.tip['hash'])
        await press('down', 'enter')
        self.assertEqual(self.sent['end'], self.middle['hash'])
        self.preview(commits=1)
        await press('enter')
        self.assertEqual((self.sent['action'], self.sent['scope'], self.sent['confirmation']), ('generate', 'range', 'reviewed'))
        self.assertEqual((self.sent['base'], self.sent['end']), (self.start['hash'], self.middle['hash']))

    async def test_update_selects_previous_and_later_end_without_rebasing(self):
        entries = [dict(id=i, version=2, scope='range', base='1'*40, head=c*40, created=1770000000, compatible=i != 3)
                   for i, c in enumerate('xyz', start=1)]
        await self.picker(entries)
        press = self.pilot.press
        self.assertEqual(self.screen.choices[0][0], 'Update walkthrough')
        await press('enter')
        self.assertEqual((self.sent['id'], self.sent['version'], self.sent['end']), (1, 2, self.tip['hash']))
        self.preview()
        await press('up', 'up', 'enter')
        self.assertEqual(len(self.screen.choices), 2)
        await press('down', 'enter')
        self.assertEqual(self.sent['id'], 2)
        self.preview()
        await press('up', 'enter')
        self.assertEqual(self.sent['after'], entries[1]['head'])
        self.reply(commits=[self.middle], more=False, head=self.tip['hash'])
        await press('enter')
        self.preview(commits=1, confirmation='extension')
        await press('enter')
        self.assertEqual((self.sent['action'], self.sent['scope'], self.sent['id'], self.sent['version']), ('update','range',2,2))
        self.assertEqual((self.sent['end'], self.sent['confirmation']), (self.middle['hash'], 'extension'))
        self.assertNotIn('base', self.sent)

    async def test_local_snapshot_requires_preview_then_opens_and_refreshes(self):
        await self.picker()
        await self.pilot.press('down', 'enter')
        self.assertEqual((self.sent['action'], self.sent['scope']), ('preview', 'snapshot'))
        self.preview(commits=0, files=0, conversations=[])
        await self.pilot.press('enter')
        self.assertEqual(self.sent['action'], 'preview')
        await self.pilot.press('escape', 'down', 'enter')
        self.preview(commits=0)
        await self.pilot.press('enter')
        self.assertEqual((self.sent['action'], self.sent['scope'], self.sent['confirmation']), ('generate','snapshot','reviewed'))
        self.assertNotIn('end', self.sent)
        with patch('sos_tui.walkthrough_screen.open_document', return_value=False) as launch:
            document = {'id': 42, 'version': 1, 'content': {'title': 'Feature'}}
            self.reply(document=document)
            await self.pilot.pause()
            launch.assert_called_once_with(document)
        self.assertEqual(self.sent['action'], 'list')
        self.reply(**self.listing)
        self.assertIn('web or mobile', str(self.screen.query_one('#walkthrough-status', Static).render()))

    async def test_saved_opens_exact_revision_directly_in_system_browser(self):
        entries = [dict(id=42, version=v, scope='range', base='1'*40, head='2'*40, created=1770000000, compatible=False)
                   for v in [2,1]]
        await self.picker(entries)
        await self.pilot.press('up', 'enter')
        self.assertIn('update', self.screen.choices[0][0])
        self.assertIn('2026-', self.screen.choices[1][0])
        await self.pilot.press('down', 'enter')
        self.assertEqual((self.sent['action'], self.sent['id'], self.sent['version']), ('open', 42, 1))
        with patch('webbrowser.open', return_value=True) as launch, patch('sos_tui.walkthrough_screen.Timer') as timer:
            self.reply(document={'id': 42, 'version': 1, 'content': {'title': 'Feature'}})
            await self.pilot.pause()
            launch.assert_called_once()
            uri = urlparse(launch.call_args.args[0])
            self.assertEqual(uri.scheme, 'file')
            path = Path(unquote(uri.path))
            self.assertIn('"version": 1', path.read_text())
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            timer.call_args.args[1]()
            self.assertFalse(path.exists())
        self.assertEqual(self.sent['action'], 'open')
        self.assertEqual(self.screen.page, 'saved')

    async def test_download_saves_selected_revision_privately_without_a_browser(self):
        entries = [dict(id=42, version=v, scope='range', base='1'*40, head='2'*40, created=1770000000, compatible=False)
                   for v in [2, 1]]
        await self.picker(entries)
        await self.pilot.press('up', 'enter', 'down')
        status = self.screen.query_one('#walkthrough-status', Static)
        self.assertIn('D Download HTML', str(status.render()))
        home = Path(self.enterContext(tempfile.TemporaryDirectory()))
        document = dict(id=42, version=1, branch='../private', content={'title': '</script><script>external()'})
        with patch.object(Path, 'home', return_value=home), patch('webbrowser.open') as launch:
            for count in (1, 2):
                await self.pilot.press('d')
                self.assertEqual((self.sent['action'], self.sent['id'], self.sent['version']), ('open', 42, 1))
                self.assertNotIn('download', self.sent)
                self.reply(document=document, conversations=[dict(title='Private conversation')])
                await self.app.workers.wait_for_complete()
                paths = list((home / 'Downloads').glob('walkthrough-42-v1-*.html'))
                self.assertEqual(len(paths), count)
                self.assertTrue(any(str(path) in str(status.render()) for path in paths))
            launch.assert_not_called()
        for path in paths:
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            html = path.read_text(encoding='utf-8')
            self.assertIn('function renderWalkthrough', html)
            self.assertIn("default-src 'none'", html)
            self.assertNotIn('</script><script>external()', html)
            self.assertNotIn('Private conversation', html)

    async def test_stale_preview_cannot_generate(self):
        await self.picker()
        await self.pilot.press('enter')
        self.preview(branch='other')
        await self.pilot.press('enter')
        self.assertEqual((self.sent['action'], self.sent['scope']), ('list', 'range'))

    def test_browser_handoff_is_offline_escaped_and_cleaned(self):
        def browser(url):
            self.path = Path(unquote(urlparse(url).path))
            self.assertEqual(self.path.parent.stat().st_mode & 0o777, 0o700)
            html = self.path.read_text()
            self.assertNotIn('</script><script>evil()', html)
            self.assertIn('function renderWalkthrough', html)
            return False
        with patch('webbrowser.open', browser):
            self.assertFalse(open_document({'title': '</script><script>evil()'}))
        self.assertFalse(self.path.exists())
