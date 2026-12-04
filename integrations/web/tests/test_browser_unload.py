"""Leaving the production page asks natively, then releases its daemon integration."""

import asyncio
import json
from pathlib import Path
import tempfile
import unittest

from playwright.async_api import async_playwright, expect
from native_transport import NativeWebServer, ROOT


class BrowserUnloadTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        (ROOT / 'build-ai/tmp').mkdir(parents=True, exist_ok=True)
        directory = Path(self.enterContext(tempfile.TemporaryDirectory(dir=ROOT / 'build-ai/tmp')))
        self.received = []
        path = str(directory.relative_to(Path.cwd()) / 's.sock')
        self.daemon = await asyncio.start_unix_server(self.accept, path=path)
        self.addAsyncCleanup(self.stop_daemon)
        self.native = NativeWebServer(directory / 'native', path, directory, unload_grace_ms=300)
        self.addAsyncCleanup(self.native.cleanup)
        await self.native.start()

    async def stop_daemon(self):
        self.daemon.close()
        await self.daemon.wait_closed()

    async def accept(self, reader, writer):
        async def emit(value):
            writer.write((json.dumps(value) + '\n').encode())
            await writer.drain()
        await emit({'type': 'daemon.ready', 'protocolVersion': 7, 'info': {}})
        while line := await reader.readline():
            value = json.loads(line)
            self.received.append(value)
            if value['type'] == 'integration.close':
                break
            if value['type'] == 'integration.configure':
                await emit({'type': 'integration.configured', 'requestId': value['requestId'], 'info': {}})
            elif value['type'] == 'session.list':
                await emit({'type': 'session.listed', 'requestId': value['requestId'], 'sessions': []})
        writer.close()

    async def test_leaving_confirms_natively_and_releases_after_grace(self):
        async with async_playwright() as playwright:
            browser = await playwright.chromium.launch()
            page = await browser.new_page()
            dialogs = []

            async def answer(dialog):
                dialogs.append(dialog.type)
                await dialog.accept()
            page.on('dialog', answer)
            await page.goto(self.native.public_url)
            draft = page.get_by_label('Discussion draft', exact=True)
            await expect(draft).to_be_visible()
            await draft.click()  # Browsers ask before unload only after user activation.
            # Playwright's Chromium skips beforeunload on page.close(); navigation uses the same unload path.
            await page.goto('about:blank')
            async with asyncio.timeout(5):
                while not any(item['type'] == 'integration.close' for item in self.received):
                    await asyncio.sleep(.05)
            self.assertEqual(dialogs, ['beforeunload'])
            await browser.close()


if __name__ == '__main__':
    unittest.main()
