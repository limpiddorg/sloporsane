"""Exercise production UI primitives through the development-only playground."""
import asyncio
import os
from pathlib import Path
import signal
import socket
import subprocess

from aiohttp import ClientSession
from playwright.async_api import async_playwright, expect
from browser_screens import check_screens

ROOT = Path(__file__).resolve().parents[3]
ARTIFACTS = ROOT / 'build-ai/design-system-smoke'


async def check_touch_attachments(page, url):
    await page.emulate_media(reduced_motion='reduce')
    await page.goto(url + '/__screens?screen=home')
    draft = page.get_by_label('Discussion draft', exact=True)
    await draft.fill('Keep this draft')

    async def choose(label):
        await page.get_by_role('button', name='Add to conversation').tap()
        menu = page.get_by_role('menu', name='Add to conversation')
        await expect(menu.get_by_role('menuitem')).to_have_text(['Attach image', 'Attach file'])
        async with page.expect_file_chooser() as picker:
            await menu.get_by_role('menuitem', name=label).tap()
        await expect(menu).to_have_count(0)
        return await picker.value

    document = await choose('Attach file')
    accept = await document.element.get_attribute('accept')
    assert '.md' in accept and 'image' not in accept
    await document.set_files({'name': 'notes.md', 'mimeType': 'text/markdown', 'buffer': b'Some notes'})
    await expect(page.get_by_label('Remove notes.md')).to_be_enabled()
    image = await choose('Attach image')
    assert await image.element.get_attribute('accept') == 'image/*'
    assert await image.element.get_attribute('capture') is None
    await image.set_files([])
    await expect(page.get_by_role('alert')).to_have_count(0)
    await (await choose('Attach image')).set_files({'name': 'photo.heic', 'mimeType': 'image/heic', 'buffer': b'unsupported'})
    await expect(page.get_by_role('alert')).to_contain_text('PNG, JPEG or WebP')
    photo = {'name': 'photo.png', 'mimeType': 'image/png', 'buffer': b'pixels'}
    await (await choose('Attach image')).set_files(photo)
    await expect(page.get_by_role('alert')).to_have_count(0)
    await page.get_by_label('Remove photo.png').tap()
    await (await choose('Attach image')).set_files(photo)
    await expect(page.get_by_label('Remove photo.png')).to_be_enabled()
    await expect(page.get_by_label('Remove notes.md')).to_be_enabled()
    await expect(draft).to_have_value('Keep this draft')
    await page.get_by_role('button', name='Send', exact=True).tap()
    await expect(page.get_by_role('alert')).to_contain_text('Preview only')
    await expect(draft).to_have_value('Keep this draft')
    await expect(page.get_by_label('Remove photo.png')).to_be_enabled()
    await expect(page.get_by_label('Remove notes.md')).to_be_enabled()
    await page.get_by_label('Remove notes.md').tap()
    await expect(page.get_by_label('Remove notes.md')).to_have_count(0)
    await expect(page.get_by_label('Remove photo.png')).to_be_enabled()
    await page.emulate_media(reduced_motion='no-preference')


async def smoke():
    ARTIFACTS.mkdir(parents=True, exist_ok=True)
    with socket.socket() as reservation:
        reservation.bind(('127.0.0.1', 0))
        port = reservation.getsockname()[1]
    url = f'http://127.0.0.1:{port}'
    with (ARTIFACTS / 'vite.log').open('w') as log:
        # A warm optimizer cache can hide dependency discovery that reloads the UI.
        process = subprocess.Popen(['node', 'integrations/web/frontend/tasks.mjs', 'dev', '--force', '--port', str(port)],
                                   cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
        try:
            async with ClientSession() as http:
                for _ in range(120):
                    assert process.poll() is None, 'Vite exited; inspect build-ai/design-system-smoke/vite.log'
                    try:
                        async with http.get(url) as response:
                            if response.status == 200:
                                break
                    except OSError:
                        pass
                    await asyncio.sleep(.1)
                else:
                    raise AssertionError('Vite startup timed out')
            async with async_playwright() as pw:
                browser = await pw.chromium.launch(headless=True)
                page = await browser.new_page(viewport={'width': 1440, 'height': 1000})
                errors, daemon_connections, external_requests = [], [], []
                page.on('pageerror', lambda error: errors.append(str(error)))
                page.on('websocket', lambda ws: daemon_connections.append(ws.url) if '/sos?' in ws.url else None)
                page.on('request', lambda request: external_requests.append(request.url) if request.url.startswith(('http:', 'https:')) and not request.url.startswith(url + '/') else None)
                await page.goto(url + '/__design')
                await expect(page.get_by_role('heading', name='Design system', exact=True)).to_be_visible(timeout=20000)
                await page.evaluate('document.fonts.ready')
                assert await page.evaluate("document.fonts.check('14px \"DM Sans Variable\"')")
                # Check the resolved web roles, not only the terminal compatibility map.
                contrasts = await page.evaluate("""() => {
                  const style = getComputedStyle(document.documentElement);
                  const canvas = document.createElement('canvas'); canvas.width = canvas.height = 1;
                  const ctx = canvas.getContext('2d');
                  function rgb(name) { ctx.clearRect(0, 0, 1, 1); ctx.fillStyle = style.getPropertyValue('--' + name); ctx.fillRect(0, 0, 1, 1); return [...ctx.getImageData(0, 0, 1, 1).data].slice(0, 3); }
                  function luminance(name) { return rgb(name).map(v => { const c = v / 255; return c <= .04045 ? c / 12.92 : ((c + .055) / 1.055) ** 2.4; }).reduce((sum, c, i) => sum + c * [.2126, .7152, .0722][i], 0); }
                  const surfaces = ['color-background', 'color-workspace-bottom', 'color-surface', 'color-control', 'color-code', 'color-hover', 'color-selected', 'color-pressed'];
                  const pairs = ['color-text-primary', 'color-text-secondary', 'color-link', 'color-info', 'color-skill', 'color-attention', 'color-danger'].flatMap(fg => surfaces.map(bg => [fg, bg]));
                  // Slop red requires an ink backing for small text, including refusals.
                  for (const role of ['color-error', 'color-failure', 'color-refused']) pairs.push([role, 'color-on-accent']);
                  const statusSurfaces = ['color-background', 'color-workspace-bottom', 'color-surface', 'color-code', 'color-hover', 'color-inspection', 'color-step-selected'];
                  pairs.push(...statusSurfaces.map(bg => ['color-success', bg]));
                  pairs.push(['color-on-accent', 'color-sane'], ['color-on-accent', 'color-slop'], ['color-added', 'color-added-surface'], ['color-removed', 'color-removed-surface']);
                  return pairs.map(([fg, bg]) => { const [a, b] = [luminance(fg), luminance(bg)].sort((a, b) => a - b); return [fg, bg, (b + .05) / (a + .05)]; });
                }""")
                assert all(ratio >= 4.5 for _, _, ratio in contrasts), contrasts
                mode = page.get_by_role('switch', name='Slop mode', exact=True)
                await expect(mode).not_to_be_checked()
                await mode.press('Enter')
                await expect(mode).to_be_checked()
                await expect(mode).to_be_focused()
                await mode.press('Space')
                await expect(mode).not_to_be_checked()
                await expect(mode).to_be_focused()
                await expect(page.get_by_role('menu', name='Mode', exact=True)).to_have_count(0)
                select = page.get_by_role('button', name='Select example', exact=True)
                await select.click()
                await page.keyboard.press('End')
                await page.keyboard.press('Enter')
                await expect(select).to_have_text('Third option')
                await expect(select).to_be_focused()
                await select.press('ArrowDown')
                await page.keyboard.press('f')
                await expect(page.get_by_role('option', name='First option')).to_be_focused()
                await page.keyboard.press('Escape')
                await expect(select).to_be_focused()
                modal_trigger = page.get_by_role('button', name='Open modal')
                await modal_trigger.click()
                dialog = page.get_by_role('dialog', name='Confirm action')
                await expect(dialog).to_be_visible()
                await expect(dialog).to_have_css('opacity', '1')
                assert await page.evaluate("document.body.style.overflow === 'hidden'")
                await expect(dialog.get_by_role('button', name='Cancel', exact=True)).to_be_focused()
                await page.screenshot(path=str(ARTIFACTS / 'modal.png'))
                await page.keyboard.press('Escape')
                await expect(modal_trigger).to_be_focused()
                assert await page.evaluate("document.body.style.overflow !== 'hidden'")
                await expect(page.get_by_text('Cancelled', exact=True)).to_be_visible()
                await modal_trigger.click()
                await expect(dialog).to_be_visible()
                # HTMLDialogElement queues close events. A previous dismissal can
                # arrive after the next confirmation has already opened.
                await dialog.evaluate("node => node.dispatchEvent(new Event('close'))")
                await expect(dialog).to_contain_text('This preview performs no operation.')
                await dialog.get_by_role('button', name='Continue', exact=True).click()
                await expect(page.get_by_text('Confirmed', exact=True)).to_be_visible()
                await expect(modal_trigger).to_be_focused()
                # A genuine external close must still reject the pending action.
                await modal_trigger.click()
                await expect(dialog).to_be_visible()
                await dialog.evaluate('node => node.close()')
                await expect(page.get_by_text('Cancelled', exact=True)).to_be_visible()
                await expect(modal_trigger).to_be_focused()
                await page.get_by_role('tab', name='Motion', exact=True).click()
                await page.wait_for_function("document.getAnimations().some(a => a.effect.getTiming().iterations === Infinity)")
                await page.locator('.ds-agent').evaluate("node => node.style.transform = 'translateY(3000px)'")
                await page.wait_for_function("!document.getAnimations().some(a => a.effect.getTiming().iterations === Infinity)")
                await page.locator('.ds-agent').evaluate("node => node.style.transform = ''")
                await page.wait_for_function("document.getAnimations().some(a => a.effect.getTiming().iterations === Infinity)")
                await page.get_by_role('switch', name='Agent active', exact=True).uncheck()
                await page.wait_for_function("!document.getAnimations().some(a => a.effect.getTiming().iterations === Infinity)")
                await page.get_by_role('switch', name='Agent active', exact=True).check()
                await page.emulate_media(reduced_motion='reduce')
                await page.wait_for_function("!document.getAnimations().some(a => a.effect.getTiming().iterations === Infinity)")
                await page.emulate_media(reduced_motion='no-preference')
                await page.wait_for_function("document.getAnimations().some(a => a.effect.getTiming().iterations === Infinity)")
                await page.get_by_role('switch', name='Motion enabled', exact=True).uncheck()
                await page.wait_for_function("!document.getAnimations().length")
                disclosure = page.get_by_role('button', name='Expandable content', exact=True)
                await disclosure.click()
                await expect(disclosure).to_have_attribute('aria-expanded', 'true')
                await page.get_by_role('switch', name='Motion enabled', exact=True).check()
                # Reversal and rapid intrinsic-size updates must settle without fixed heights.
                await page.get_by_role('button', name='Change content height').click()
                await page.get_by_role('button', name='Change content height').click()
                await page.get_by_role('button', name='Change content height').click()
                await page.wait_for_function("[...document.querySelectorAll('.ds-resize')].every(n => !n.getAnimations().length && !n.style.height)")
                await disclosure.click()
                await disclosure.click()
                await expect(disclosure).to_have_attribute('aria-expanded', 'true')
                handle = page.get_by_role('button', name='Resize preview panel')
                before = await page.locator('.ds-resizable').bounding_box()
                await handle.focus()
                await page.keyboard.press('ArrowRight')
                after = await page.locator('.ds-resizable').bounding_box()
                assert after['width'] == before['width'] + 8
                await page.get_by_label('Filter tokens', exact=True).fill('reveal-enter-duration')
                await page.get_by_label('--reveal-enter-duration', exact=True).fill('350ms')
                assert await page.evaluate("getComputedStyle(document.documentElement).getPropertyValue('--reveal-enter-duration').trim() === '350ms'")
                await page.get_by_role('button', name='Export CSS', exact=True).click()
                await expect(page.locator('.ds-code pre')).to_contain_text('--reveal-enter-duration: 350ms;')
                await page.get_by_role('button', name='Reset --reveal-enter-duration', exact=True).click()
                await expect(page.get_by_label('--reveal-enter-duration', exact=True)).to_have_value('180ms')
                await page.get_by_role('button', name='Reset all', exact=True).click()
                await page.screenshot(path=str(ARTIFACTS / 'motion.png'), full_page=True)
                await page.get_by_role('tab', name='Content', exact=True).click()
                await page.screenshot(path=str(ARTIFACTS / 'content.png'), full_page=True)
                await page.get_by_role('tab', name='Controls', exact=True).click()
                await page.set_viewport_size({'width': 390, 'height': 700})
                context = page.get_by_role('button', name='Context menu', exact=True)
                await context.click(button='right')
                menu = page.get_by_role('menu', name='Context menu', exact=True)
                await expect(menu).to_be_visible()
                await expect(menu).to_have_css('opacity', '1')
                box = await menu.bounding_box()
                assert box['x'] >= 0 and box['x'] + box['width'] <= 391 and box['y'] >= 0 and box['y'] + box['height'] <= 701, box
                await page.keyboard.press('Escape')
                await expect(context).to_be_focused()
                assert await page.evaluate('document.documentElement.scrollWidth <= innerWidth')
                await page.screenshot(path=str(ARTIFACTS / 'mobile.png'), full_page=True)
                await page.set_viewport_size({'width': 1440, 'height': 1000})
                await check_screens(page, url, ARTIFACTS)
                assert not daemon_connections, daemon_connections
                assert not external_requests, external_requests
                assert not errors, errors
                touch = await browser.new_page(viewport={'width': 390, 'height': 800}, has_touch=True)
                touch.on('pageerror', lambda error: errors.append(str(error)))
                await check_touch_attachments(touch, url)
                await touch.goto(url + '/__screens?screen=sane-planning')
                await touch.get_by_role('button', name='Implementation plan', exact=True).tap(timeout=20000)
                implement = touch.locator('.planning-actions > button')
                await expect(implement).to_be_enabled(timeout=20000)
                await implement.scroll_into_view_if_needed()
                assert await touch.evaluate("matchMedia('(pointer: coarse)').matches")
                heights = await touch.locator('.planning-actions').evaluate("node => [...node.querySelectorAll('.pace-picker, .pace-choice, button')].map(control => control.getBoundingClientRect().height)")
                assert heights == [48, 48, 48, 48], heights
                await touch.locator('.live-plan .pace-picker').get_by_text('Step by step', exact=True).tap()
                await expect(touch.get_by_role('radio', name='Step by step', exact=True)).to_be_checked()
                assert await touch.evaluate('document.documentElement.scrollWidth <= innerWidth')
                await touch.screenshot(path=str(ARTIFACTS / 'planning-controls-touch.png'))
                # Check both toolbar rows and the external workspace on narrow screens.
                for width in (390, 320):
                    await touch.set_viewport_size({'width': width, 'height': 800})
                    for scene in ('slop-long', 'retry'):
                        await touch.goto(url + '/__screens?screen=' + scene)
                        await expect(touch.get_by_label('Context usage', exact=True)).to_be_visible()
                        assert await touch.evaluate('document.documentElement.scrollWidth <= innerWidth')
                        boxes = await touch.locator('.chat-composer-toolbar').evaluate('''node => [
                            node.querySelector('.attach-control'), node.querySelector('.mode-toggle'), node.querySelector('.composer-model'),
                            ...node.querySelectorAll('.composer-toolbar-end > button')
                        ].map(control => control.getBoundingClientRect().toJSON())''')
                        assert all(left['right'] <= right['left'] or left['bottom'] <= right['top']
                                   for left, right in zip(boxes, boxes[1:])), boxes
                        assert boxes[2]['width'] > 0 and abs(boxes[0]['bottom'] - boxes[1]['bottom']) < 1
                        context = await touch.locator('.chat-context-usage').bounding_box()
                        composer = await touch.locator('.chat-composer').bounding_box()
                        path = await touch.locator('.chat-workspace').first.bounding_box()
                        assert abs(context['x'] + context['width']/2 - composer['x'] - composer['width']/2) < 1
                        assert path['y'] >= composer['y'] + composer['height']
                        assert composer['y'] + composer['height'] - boxes[0]['bottom'] <= 8
                        if scene == 'slop-long':
                            await touch.locator('.chat-context-usage strong').tap()
                            budget = touch.get_by_role('dialog', name='Set context limit')
                            await expect(budget.get_by_role('spinbutton')).to_have_value('280000')
                            await budget.get_by_role('button', name='Cancel').tap()
                        await touch.locator('.composer-model').tap()
                        await touch.get_by_role('button', name='Change model').tap()
                        await expect(touch.get_by_role('searchbox', name='Search models')).to_be_visible()
                        await expect(touch.get_by_role('button', name='Provider settings')).to_be_hidden()
                        await expect(touch.get_by_role('button', name='Back to thinking')).to_have_count(0)
                        await touch.get_by_role('menuitemradio').first.tap()
                        await touch.get_by_role('dialog', name='Set context limit').get_by_role('button', name='Select model').tap()
                        await expect(touch.get_by_role('button', name='Provider settings')).to_be_visible()
                        await touch.keyboard.press('Escape')
                        for label in ('Undo this turn', 'Fork from this turn'):
                            control = touch.get_by_role('button', name=label, exact=True).first
                            bounds = await control.bounding_box()
                            assert bounds['width'] >= 44 and bounds['height'] >= 44, bounds
                            if scene == 'retry':
                                await expect(control).to_be_disabled()
                        await touch.screenshot(path=str(ARTIFACTS / f'composer-{scene}-touch-{width}.png'))
                await touch.goto(url + '/__screens?screen=activity')
                await touch.get_by_role('button', name='Activity · 6 steps', exact=True).tap()
                assert (await touch.get_by_role('button', name='Activity · 6 steps', exact=True).bounding_box())['height'] >= 44
                assert 24 <= (await touch.locator('.activity-read').bounding_box())['height'] <= 26
                nested = touch.locator('.live-activity .ds-disclosure-body .ds-disclosure-toggle').first
                assert 36 <= (await nested.bounding_box())['height'] < 44
                await touch.close()
                assert not errors, errors
                await browser.close()
            # The production build must contain neither the route nor its examples.
            for path in (ROOT / 'build-ai/web-dist/assets').glob('*.js'):
                text = path.read_text()
                assert all(marker not in text for marker in ('/__design', '/__screens', 'Screen gallery', 'Synthetic snapshots', 'Token editor', 'Preview notification', 'Development only.', 'authorization.example.invalid', 'preview-mcp-server', 'Pasted search notes'))
            print('Design system smoke passed: real primitives, keyboard, collision, modal focus/lock, local fonts, motion/reduced motion, interruption, resize, token editing/export, mobile, production exclusion.')
        finally:
            os.killpg(process.pid, signal.SIGTERM)
            process.wait(timeout=10)


if __name__ == '__main__':
    asyncio.run(smoke())
