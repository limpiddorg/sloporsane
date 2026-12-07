"""Production browser and native bridge against protocol-7 Bash prompt events."""

import asyncio
import json
from pathlib import Path
import tempfile
import unittest

from playwright.async_api import async_playwright, expect
from native_transport import NativeWebServer, ROOT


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
        self.session = {'id': 'a' * 32, 'title': 'Bash prompt test', 'mode': 'sane'}
        self.daemon = await asyncio.start_unix_server(self.accept, path=path)
        self.addAsyncCleanup(self.stop_daemon)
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
            await self.emit({'type': 'daemon.ready', 'protocolVersion': 7, 'info': {}}, writer)
            while line := await reader.readline():
                request = json.loads(line)
                self.requests.append(request)
                await self.events.put(request)
                kind, request_id = request['type'], request.get('requestId')
                if kind == 'integration.close':
                    break
                if kind == 'integration.configure':
                    await self.emit({'type': 'integration.configured', 'requestId': request_id, 'info': {}}, writer)
                elif kind == 'session.list':
                    await self.emit({'type': 'session.listed', 'requestId': request_id, 'sessions': [self.session]}, writer)
                elif kind == 'btw.list':
                    await self.emit({'type': 'btw.listed', 'requestId': request_id, 'branches': []}, writer)
                elif kind == 'session.history':
                    header = {'requestId': request_id, 'sessionId': self.session['id'], 'messageCount': 0}
                    await self.emit(dict(header, type='session.attach_started', session=self.session, purpose='page',
                                         page={'first': '', 'last': '', 'hasOlder': False, 'hasNewer': False}), writer)
                    await self.emit(dict(header, type='session.attached'), writer)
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

    async def prompt(self, identity='prompt-1'):
        command = 'grep -F -e "$FIRST" -- "$SECOND"'
        await self.emit({'type': 'bash_prompt.requested', 'sessionId': self.session['id'], 'questionId': identity,
                         'command': command, 'workdir': str(self.directory), 'fields': {'FIRST': True, 'SECOND': False}})
        dialog = self.page.get_by_role('dialog', name='Bash prompt', exact=True)
        await expect(dialog).to_be_visible()
        await expect(dialog.get_by_label('Command template')).to_have_text(command)
        await expect(dialog.get_by_label('Working directory')).to_have_text(str(self.directory))
        return dialog

    def replies(self):
        return [item for item in self.requests if item['type'] in ('bash_prompt.reply', 'bash_prompt.reject')]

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


if __name__ == '__main__':
    unittest.main()
