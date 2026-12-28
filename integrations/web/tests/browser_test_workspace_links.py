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
        gif_bytes = base64.b64decode('R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==')
        (project / 'build-ai/wake.gif').write_bytes(gif_bytes)
        (project / 'diagram.svg').write_text('<svg xmlns="http://www.w3.org/2000/svg" width="40" height="20" '
                                            'onload="window.previewRan=true"><rect width="40" height="20"/></svg>')
        (project / 'linked.gif').symlink_to(project / 'build-ai/wake.gif')
        (project / 'broken.png').write_text('Not an image')
        with (project / 'large.png').open('wb') as file:
            file.truncate(10 * 1024 * 1024 + 1)
        (project / 'private').symlink_to(work)
        (project / 'linked').symlink_to(work / 'outside')
        (work / 'outside').write_text('Outside')
        (project / 'test.html').write_text('<script>window.pwned=true</script>')
        (project / 'empty').touch()
        binary = bytes(range(256)) * 4097
        (project / 'archive.dat').write_bytes(binary)
        answer = ('[Voir le sillage](build-ai/wake.gif) [Text](./notes%20%C3%A9.txt) [Empty](empty) '
                  '[File](linked) [Directory](private/outside) [HTML](test.html) [Download](archive.dat) '
                  '[Invalid](../outside.png) [Absolute](/outside.png) [Scheme](file:///outside.png) ![Another](./test%20%C3%A9.GIF) '
                  '![Remote](https://example.org/remote.png) [Symlink](linked.gif) [Broken](broken.png) [Large](large.png) '
                  '[Encoded](%2e%2e/outside) [Script](javascript:alert) [External](https://example.org/doc) '
                  '![Diagram](diagram.svg)')
        paragraph = ('A longer reply to exercise the reading position. ' * 60) + '\n\n'
        answer = paragraph + answer + '\n\n' + paragraph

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
        # A linked worktree path can exceed the platform's Unix socket limit.
        socket_dir = Path(self.enterContext(tempfile.TemporaryDirectory()))
        server = NativeWebServer(work / 'web', socket_dir / 's.sock', project, daemon=ROOT / 'build-ai/bin/sosd', env=env)
        self.addAsyncCleanup(server.cleanup)
        await server.start()
        playwright = await async_playwright().start()
        self.addAsyncCleanup(playwright.stop)
        browser = await playwright.chromium.launch()
        self.addAsyncCleanup(browser.close)
        page = await browser.new_page()
        requests = []
        previews = []
        page.on('websocket', lambda socket: socket.on('framesent', lambda data: previews.append(data) if json.loads(data)['type'] == 'workspace.image' else None))
        page.context.on('request', lambda request: requests.append(request.url) if '/workspace-file/' in request.url or request.url.endswith('remote.png') else None)
        await page.goto(server.public_url)
        draft = page.get_by_label('Discussion draft', exact=True)
        await expect(draft).to_be_enabled()
        await draft.fill('Show me the files')
        await draft.press('Enter')
        # Wait for the final reply before scrolling: its controls replace the live ones.
        await expect(page).to_have_title('Link test · SOS', timeout=10000)
        links = page.locator('.conversation .rich-content a')
        await expect(links).to_have_count(13, timeout=10000)
        external = page.get_by_role('link', name='External', exact=True)
        await expect(external).to_have_attribute('href', 'https://example.org/doc')
        await expect(external).to_have_attribute('rel', 'noopener noreferrer')
        self.assertEqual(requests, [])
        # Hover scrolls into view and re-resolves the link if the final render replaces it.
        diagram = page.get_by_role('link', name='Diagram', exact=True)
        await diagram.hover()
        await expect(page.get_by_alt_text('Diagram')).to_have_js_property('naturalWidth', 40)
        self.assertFalse(await page.evaluate('window.previewRan'))
        self.assertTrue(all(json.loads(event)['path'] in {'diagram.svg', 'linked.gif', 'test é.GIF',
                            'broken.png', 'large.png', 'build-ai/wake.gif'} for event in previews))

        async def open_link(label, modifiers=None):
            async with page.context.expect_page(timeout=5000) as popup:
                await page.get_by_role('link', name=label, exact=True).click(timeout=5000, modifiers=modifiers)
            tab = await popup.value
            await tab.wait_for_load_state()
            self.assertTrue(tab.url.startswith(server.public_url + '/workspace-file/'))
            self.assertTrue(await tab.evaluate('window.opener === null'))
            return tab

        await draft.fill('Keep this draft')
        trigger = page.get_by_role('link', name='Voir le sillage')
        await trigger.scroll_into_view_if_needed()
        await expect(trigger.locator('img')).to_have_js_property('naturalWidth', 1)
        await trigger.click()
        viewer = page.get_by_role('region', name='Image preview')
        await expect(viewer.get_by_alt_text('wake.gif')).to_be_visible()
        self.assertEqual(sum(json.loads(event)['path'] == 'build-ai/wake.gif' for event in previews), 1)
        self.assertEqual(requests, [])
        self.assertEqual(len(page.context.pages), 1)
        self.assertLess((await draft.bounding_box())['x'], (await viewer.bounding_box())['x'])
        handle = page.get_by_role('button', name='Resize image viewer')
        before = (await viewer.bounding_box())['width']
        await handle.press('ArrowLeft')
        self.assertGreater((await viewer.bounding_box())['width'], before)
        image = viewer.locator('img')
        await expect(page.get_by_role('link', name='Download image')).to_be_visible()
        await viewer.hover()
        await page.mouse.wheel(0, -100)
        await page.wait_for_function('document.querySelector(".image-dock img").style.transform.includes("scale(1.2)")')
        initial = await image.bounding_box()
        await page.mouse.down()
        await page.mouse.move(initial['x'] + initial['width'] * .6, initial['y'] + initial['height'] * .6)
        await page.mouse.up()
        self.assertNotEqual(await image.bounding_box(), initial)

        # A missing thumbnail can be retried on click; downloading keeps the displayed bytes.
        another = page.get_by_role('link', name='Another')
        await another.scroll_into_view_if_needed()
        await expect(another).to_have_attribute('data-status', 'Preview unavailable')
        second = gif_bytes + bytes(524288)
        (project / 'test é.GIF').write_bytes(second)
        await another.press('Enter')
        await expect(viewer.get_by_alt_text('test é.GIF')).to_be_visible()
        await expect(page.get_by_role('link', name='Download image')).to_be_visible()
        await expect(page.locator('.image-dock')).to_have_count(1)
        self.assertEqual((await viewer.bounding_box())['width'], before + 8)
        (project / 'test é.GIF').unlink()
        async with page.expect_download() as downloaded:
            await page.get_by_role('link', name='Download image').click()
        saved = await downloaded.value
        self.assertEqual(saved.suggested_filename, 'test é.GIF')
        self.assertEqual((await saved.path()).read_bytes(), second)
        await page.keyboard.press('Escape')
        await expect(viewer).to_have_count(0)
        await expect(another).to_be_focused()
        await expect(draft).to_have_value('Keep this draft')
        for label in ('Broken', 'Symlink', 'Large'):
            await page.get_by_role('link', name=label, exact=True).click()
            await expect(viewer.get_by_role('alert')).to_be_visible()
            await expect(page.get_by_role('link', name='Download image')).to_have_count(0)
            await page.get_by_role('button', name='Close image viewer').click()
            await expect(page.get_by_role('alert')).to_have_count(0)

        gif = await open_link('Voir le sillage', ['ControlOrMeta'])
        self.assertEqual(await gif.evaluate('document.contentType'), 'image/gif')
        self.assertEqual(await gif.locator('img').evaluate('img => img.naturalWidth'), 1)
        self.assertEqual((await page.request.get(gif.url)).status, 403)
        (project / 'notes é.txt').write_text('Created after rendering')
        await expect((await open_link('Text', ['ControlOrMeta'])).locator('body')).to_have_text('Created after rendering')
        await expect((await open_link('Empty')).locator('body')).to_have_text('')
        for label in ('File', 'Directory'):
            await expect((await open_link(label)).locator('body')).to_contain_text('File unavailable')
        html = await open_link('HTML', ['ControlOrMeta'])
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
        await expect(links).to_have_count(13)
        await expect(page.get_by_role('link', name='Voir le sillage')).not_to_have_attribute('href', gif.url.removeprefix(server.public_url))
        stale = await page.request.get(gif.url, headers={'Sec-Fetch-Site': 'same-origin', 'Sec-Fetch-Mode': 'navigate',
                                                         'Sec-Fetch-User': '?1', 'Sec-Fetch-Dest': 'document'})
        self.assertEqual(stale.status, 404)

        await diagram.hover()
        history = page.get_by_role('region', name='Conversation history')
        position = await history.evaluate('pane => pane.scrollTop')
        self.assertGreater(position, 0)
        await diagram.click()
        await expect(page.get_by_role('link', name='Download image')).to_be_visible()
        await expect(viewer.locator('img[src^="data:image/svg+xml;base64,"]')).to_be_visible()
        self.assertFalse(await page.evaluate('window.previewRan'))
        await draft.fill('Still editing')
        await draft.press('Escape')
        await expect(viewer).to_have_count(0)
        await expect(draft).to_be_focused()
        await expect(draft).to_have_value('Still editing')
        self.assertAlmostEqual(await history.evaluate('pane => pane.scrollTop'), position, delta=1)
        await draft.fill('')
        await diagram.click()
        await expect(viewer.get_by_alt_text('diagram.svg')).to_be_visible()
        await page.get_by_role('button', name='New session', exact=True).click()
        await expect(viewer).to_have_count(0)
        await expect(links).to_have_count(0)

        # Mirror the managed page's binding and route its socket to the native test worker.
        # No workspace-file route is available through the portal.
        managed = await browser.new_page(viewport={'width': 390, 'height': 820})
        await managed.add_init_script('''
          document.addEventListener('readystatechange', () => {
            document.head.insertAdjacentHTML('beforeend', '<meta name="sos-managed" content="test">');
          }, { once: true });
          window.WebSocket = class extends WebSocket {
            constructor(url) {
              const route = new URL(url);
              if (route.pathname !== '/webapp/ws' || route.searchParams.get('view') !== 'test') throw Error('Wrong portal route');
              super('/sos?client=' + route.searchParams.get('client'));
            }
          };
        ''')
        await managed.goto(server.public_url)
        await managed.get_by_label('Discussion draft', exact=True).fill('Show me the files')
        await managed.get_by_label('Discussion draft', exact=True).press('Enter')
        await managed.get_by_role('button', name='Voir le sillage').click(timeout=10000)
        dialog = managed.get_by_role('dialog', name='Image viewer')
        await expect(dialog.get_by_alt_text('wake.gif')).to_be_visible()
        await expect(dialog.get_by_role('link', name='Download image')).to_be_visible()
        await expect(dialog).to_have_css('width', '390px')
        await managed.keyboard.press('Escape')
        await expect(dialog).to_have_count(0)
        await expect(managed.locator('a[href*="/workspace-file/"]')).to_have_count(0)
