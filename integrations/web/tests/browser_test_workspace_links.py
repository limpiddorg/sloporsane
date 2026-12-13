"""Exercise Markdown navigation through the real web bridge and daemon."""

import base64
import json
import os
from pathlib import Path
import tempfile
import unittest

from aiohttp import web
from aiohttp.test_utils import TestServer
from playwright.async_api import async_playwright, expect
from native_transport import NativeWebServer, ROOT


class WorkspaceLinkTest(unittest.IsolatedAsyncioTestCase):
    async def test_click_opens_current_file_only_in_its_attached_workspace(self):
        work = Path(self.enterContext(tempfile.TemporaryDirectory(dir=ROOT / 'build-ai')))
        project = work / 'project'
        project.mkdir()
        (project / 'build-ai').mkdir()
        (project / 'build-ai/wake.gif').write_bytes(base64.b64decode('R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw=='))
        (project / 'private').symlink_to(work)
        (project / 'linked').symlink_to(work / 'outside')
        (work / 'outside').write_text('Outside')
        (project / 'test.html').write_text('<script>window.pwned=true</script>')
        (project / 'empty').touch()
        binary = bytes(range(256)) * 4097
        (project / 'archive.dat').write_bytes(binary)
        answer = ('[Voir le sillage](build-ai/wake.gif) [Text](./notes%20%C3%A9.txt) [Empty](empty) '
                  '[File](linked) [Directory](private/outside) [HTML](test.html) [Download](archive.dat) '
                  '[Invalid](../outside) [Absolute](/outside) [Scheme](file:///outside) ![Hidden](build-ai/wake.gif) '
                  '[Encoded](%2e%2e/outside) [Script](javascript:alert) [External](https://example.org/doc)')

        async def generate(request):
            body = await request.json()
            text = 'Link test' if 'Generate a short session title' in str(body['messages'][0]) else answer
            return web.json_response({'choices': [{'message': {'role': 'assistant', 'content': text}, 'finish_reason': 'stop'}]})

        app = web.Application()
        app.router.add_post('/chat/completions', generate)
        provider = TestServer(app)
        await provider.start_server()
        self.addAsyncCleanup(provider.close)
        config = work / 'config/sos/config.json'
        config.parent.mkdir(parents=True)
        config.write_text(json.dumps({'provider': 'custom-test', 'model': 'mock', 'reasoning': 'none',
            'custom_providers': {'custom-test': {'name': 'Mock', 'base_url': str(provider.make_url('/')).rstrip('/')}}}))
        config.chmod(0o600)
        env = dict(os.environ, HOME=str(work), XDG_STATE_HOME=str(work / 'state'), XDG_DATA_HOME=str(work / 'data'),
                   XDG_CONFIG_HOME=str(work / 'config'), XDG_CACHE_HOME=str(work / 'cache'))
        server = NativeWebServer(work / 'web', work / 's.sock', project, daemon=ROOT / 'build-ai/bin/sosd', env=env)
        self.addAsyncCleanup(server.cleanup)
        await server.start()
        playwright = await async_playwright().start()
        self.addAsyncCleanup(playwright.stop)
        browser = await playwright.chromium.launch()
        self.addAsyncCleanup(browser.close)
        page = await browser.new_page()
        requests = []
        page.context.on('request', lambda request: requests.append(request.url) if '/workspace-file/' in request.url else None)
        await page.goto(server.public_url)
        draft = page.get_by_label('Discussion draft', exact=True)
        await expect(draft).to_be_enabled()
        await draft.fill('Show me the files')
        await draft.press('Enter')
        links = page.locator('.conversation .rich-content a')
        await expect(links).to_have_count(8, timeout=10000)
        external = page.get_by_role('link', name='External', exact=True)
        await expect(external).to_have_attribute('href', 'https://example.org/doc')
        await expect(external).to_have_attribute('rel', 'noopener noreferrer')
        self.assertEqual(requests, [])
        self.assertEqual(await page.locator('.conversation img').count(), 0)

        async def open_link(label):
            async with page.expect_popup(timeout=5000) as popup:
                await page.get_by_role('link', name=label, exact=True).click(timeout=5000)
            tab = await popup.value
            await tab.wait_for_load_state()
            self.assertTrue(tab.url.startswith(server.public_url + '/workspace-file/'))
            self.assertTrue(await tab.evaluate('window.opener === null'))
            return tab

        gif = await open_link('Voir le sillage')
        self.assertEqual(await gif.evaluate('document.contentType'), 'image/gif')
        self.assertEqual(await gif.locator('img').evaluate('img => img.naturalWidth'), 1)
        self.assertEqual((await page.request.get(gif.url)).status, 403)
        (project / 'notes é.txt').write_text('Created after rendering')
        await expect((await open_link('Text')).locator('body')).to_have_text('Created after rendering')
        await expect((await open_link('Empty')).locator('body')).to_have_text('')
        for label in ('File', 'Directory'):
            await expect((await open_link(label)).locator('body')).to_contain_text('File unavailable')
        html = await open_link('HTML')
        self.assertEqual(await html.evaluate('document.contentType'), 'text/plain')
        await expect(html.locator('body')).to_have_text('<script>window.pwned=true</script>')
        async with page.expect_download(timeout=5000) as download:
            await page.get_by_role('link', name='Download', exact=True).click()
        saved = await download.value
        self.assertEqual(saved.suggested_filename, 'archive.dat')
        self.assertEqual((await saved.path()).read_bytes(), binary)
        # A reloaded tab gets fresh links, not permanent public file URLs.
        page.on('dialog', lambda dialog: dialog.accept())
        await page.reload()
        await expect(links).to_have_count(8)
        await expect(page.get_by_role('link', name='Voir le sillage')).not_to_have_attribute('href', gif.url.removeprefix(server.public_url))
        stale = await page.request.get(gif.url, headers={'Sec-Fetch-Site': 'same-origin', 'Sec-Fetch-Mode': 'navigate',
                                                         'Sec-Fetch-User': '?1', 'Sec-Fetch-Dest': 'document'})
        self.assertEqual(stale.status, 404)
