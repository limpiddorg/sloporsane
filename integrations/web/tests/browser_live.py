"""Chromium smoke against a real shared sosd, with isolated storage and no credentials."""

import asyncio
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile

from aiohttp import web
from playwright.async_api import async_playwright, expect
from sos_tui.client import DaemonClient
from native_transport import DockerWebServer, NativeWebServer
from local_provider import LocalProvider
from browser_navigation import check_worktrees, check_turn_navigation, check_flow_navigation
from browser_parity import check_parity

ROOT = Path(__file__).resolve().parents[3]


async def check_wave_position(page):
    # Compare live geometry after the composer's resize animation, not a stale
    # clientHeight captured while the canvas resize observer is still pending.
    await page.wait_for_function('''() => {
        const canvas = document.querySelector('.workspace-waves canvas');
        const composer = document.querySelector('.chat-composer-host .ds-resize');
        return canvas && !composer?.getAnimations().length && composer.offsetHeight === composer.firstElementChild.offsetHeight
            && canvas.height === Math.min(400, canvas.clientHeight);
    }''', timeout=5000)
    waves = await page.locator('.workspace-waves').bounding_box()
    composer = await page.locator('.chat-composer').bounding_box()
    workspace = await page.locator('.native-workspace').bounding_box()
    assert -143 <= waves['y'] - composer['y'] <= -141, (waves, composer)
    help_height = (await page.locator('.keyboard-help').bounding_box())['height']
    assert abs(waves['y'] + waves['height'] + help_height - workspace['y'] - workspace['height']) < 1


async def check_wave_motion(page):
    canvas = page.locator('.workspace-waves canvas')
    await expect(canvas).to_have_attribute('width', '1180')
    await check_wave_position(page)
    await expect(page.locator('.workspace-waves')).to_have_attribute('aria-hidden', 'true')
    await expect(page.locator('.workspace-waves')).to_have_css('pointer-events', 'none')
    await expect(page.locator('.workspace-waves')).to_have_css('opacity', '0.28')

    async def moving():
        assert await canvas.evaluate('''async node => {
            const before = node.toDataURL();
            for (let attempt = 0; attempt < 20; attempt++) {
                await new Promise(resolve => setTimeout(resolve, 100));
                if (before !== node.toDataURL()) return true;
            }
            return false;
        }'''), 'Visible waves did not animate'

    async def frozen():
        # Let media/visibility/intersection observers run before sampling the frame.
        await page.evaluate('() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))')
        assert await canvas.evaluate('''async node => {
            const before = node.toDataURL();
            await new Promise(resolve => setTimeout(resolve, 350));
            return before === node.toDataURL();
        }'''), 'Paused waves continued repainting'

    await moving()
    await page.emulate_media(reduced_motion='reduce')
    await frozen()
    await page.emulate_media(reduced_motion='no-preference')
    await moving()
    for token in ('motion-enabled', 'motion-loop-enabled', 'workspace-waves-enabled'):
        await page.evaluate('name => document.documentElement.style.setProperty("--" + name, "0")', token)
        await frozen()
        await page.evaluate('name => document.documentElement.style.removeProperty("--" + name)', token)
        await moving()
    await page.locator('.workspace-waves').evaluate("node => { node.style.transform = 'translateY(2000px)'; }")
    await expect(canvas).not_to_be_in_viewport()
    await frozen()
    await page.locator('.workspace-waves').evaluate("node => { node.style.transform = ''; }")
    await moving()
    # Exercise the shared visibility notification without depending on headless tab activation.
    await page.evaluate("Object.defineProperty(document, 'hidden', { configurable: true, value: true }); document.dispatchEvent(new Event('visibilitychange'))")
    await frozen()
    await page.evaluate("delete document.hidden; document.dispatchEvent(new Event('visibilitychange'))")
    await moving()
    await page.set_viewport_size({'width': 3840, 'height': 2160})
    await expect(canvas).to_have_attribute('width', '1600')
    await check_wave_position(page)
    await moving()
    await page.set_viewport_size({'width': 1440, 'height': 900})
    await expect(canvas).to_have_attribute('width', '1180')


async def check_large_diff(page, project, provider, sent, frame_bytes):
    # A long context line makes the patch plus both exact snapshots exceed 16 MiB.
    path = project / 'large-diff.txt'
    baseline = 'Before marker\n' + 'é' * (3 * 1024 * 1024) + '\n'
    path.write_text(baseline, encoding='utf-8')
    subprocess.run(['git', '-C', str(project), 'add', path.name], check=True)
    subprocess.run(['git', '-C', str(project), '-c', 'user.name=Browser test', '-c', 'user.email=browser@example.invalid',
                    '-c', 'commit.gpgsign=false', 'commit', '-qm', 'Large historical context'], check=True)
    provider.large_diff = True
    provider.objective = provider.plan = False
    provider.construction = 0
    await page.get_by_role('button', name='New session', exact=True).click()
    await expect(page.locator('.home-intro')).to_be_visible()
    await expect(page.get_by_role('button', name='New session', exact=True)).to_be_enabled()
    draft = page.get_by_label('Discussion draft', exact=True)
    await expect(draft).to_be_enabled()
    await draft.fill('Change the short marker next to the large historical context.')
    await draft.press('Enter')
    await page.locator('.live-objective > button').click(timeout=15000)
    await page.get_by_role('button', name='Implementation settings').click()
    launch = page.get_by_role('dialog', name='Implementation settings')
    # Preferences from the previous implementation survive reload and a new conversation.
    for selected in ('Review plan first', 'Step by step'):
        await expect(launch.get_by_role('radio', name=selected)).to_be_checked()
    await launch.get_by_text('Auto plan', exact=True).click()
    await launch.get_by_text('Everything', exact=True).click()
    await launch.get_by_role('button', name='Save').click()
    await page.get_by_role('button', name='Implement', exact=True).click()
    await page.get_by_role('button', name='Allow once', exact=True).click(timeout=15000)
    assert next(item for item in reversed(sent) if item['type'] == 'implementation.auto_plan')['pace'] == 'everything'
    # The daemon must capture and validate both multi-MiB snapshots before review.
    await expect(page.get_by_role('button', name='Review step for validation', exact=True)).to_be_enabled(timeout=60000)
    await page.get_by_role('region', name='Historical Changes').locator('[data-path="large-diff.txt"]').click()
    large_patch = page.get_by_label('Historical patch', exact=True)
    await expect(large_patch).to_contain_text('+After marker', timeout=20000)
    assert await large_patch.evaluate("node => new TextEncoder().encode(node.textContent).length") > 6 * 1024 * 1024
    await page.get_by_role('tab', name='Side by side', exact=True).click()
    for label, marker in [('Before', 'Before marker'), ('After', 'After marker')]:
        pane = page.get_by_label(label, exact=True)
        assert await pane.evaluate('''(node, marker) => {
            const source = [...node.querySelectorAll('.split-source')].map(line => line.textContent);
            return source[0] === marker && source[1] === 'é'.repeat(3 * 1024 * 1024);
        }''', marker), label
    assert {item.get('field') for item in sent if item['type'] == 'implementation.diff' and item['path'] == path.name} == {None, 'patch', 'before', 'after'}
    assert max(frame_bytes.values()) < 16 * 1024 * 1024, frame_bytes
    await expect(page.get_by_role('button', name='Reconnect', exact=True)).to_have_count(0)
    assert path.read_text(encoding='utf-8') == baseline
    print('Large historical diff passed through real sosd and native bridge:', frame_bytes, flush=True)


async def smoke(packaged=False, docker_image=None):
    artifacts = ROOT / 'build-ai' / os.environ.get('SOS_WEB_TEST_ARTIFACTS', 'web-live-smoke')
    assert artifacts.resolve().is_relative_to(ROOT / 'build-ai')
    artifacts.mkdir(parents=True, exist_ok=True)
    (ROOT / 'build-ai/tmp').mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=ROOT / 'build-ai/tmp') as temporary:
        work = Path(temporary)
        project = work / 'project'
        project.mkdir()
        subprocess.run(['git', 'init', '-q', str(project)], check=True)
        subprocess.run(['git', '-C', str(project), '-c', 'user.name=Browser test', '-c', 'user.email=browser@example.invalid',
                        '-c', 'commit.gpgsign=false', 'commit', '-q', '--allow-empty', '-m', 'Test baseline'], check=True)
        relative = work.relative_to(ROOT)
        sock = str(relative / 'daemon.sock')
        sessions = work / 'sessions'
        session_id = 'a' * 32
        session_dir = sessions / session_id
        session_dir.mkdir(parents=True)
        seed = work / 'seed.json'
        messages = [{'id': f'm{index}', 'role': 'user' if index % 2 == 0 else 'assistant',
                     'content': [{'type': 'text', 'text': f'Saved message {index}'}]} for index in range(50)]
        messages[44]['metadata'] = {'mode': 'sane'}
        messages[46]['metadata'] = {'mode': 'slop'}
        messages[-1]['content'][0]['text'] += '\n\n<script>window.pwned = true</script>'
        image = {'mime': 'image/png', 'name': 'screenshot.png', 'origin': 'file',
                 'data': 'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII='}
        image['id'] = 'img_' + hashlib.sha256(base64.b64decode(image['data'])).hexdigest()
        messages[-4].update(content=[], images=[image])
        messages[-3]['images'] = [dict(image, id='img-audit-html', name='<img src=https://invalid.example/audit>')]
        seed.write_text(json.dumps({'id': session_id, 'title': 'Shared browser smoke', 'workspace': str(project), 'messages': messages}))
        subprocess.run([str(ROOT / 'build-ai/bin/session-fixture'), str(session_dir), str(seed)], check=True, timeout=5)
        env = dict(os.environ, XDG_DATA_HOME=str(work / 'data'), XDG_STATE_HOME=str(work / 'state'),
                   XDG_CONFIG_HOME=str(work / 'config'), XDG_CACHE_HOME=str(work / 'cache'))
        with (artifacts / 'daemon.log').open('w') as log:
            daemon = subprocess.Popen([str(ROOT / 'build-ai/bin/sosd'), sock, str(sessions)], cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT)
            runner = None
            provider_runner = None
            peer = DaemonClient(sock)
            try:
                for _ in range(100):
                    if (ROOT / sock).exists():
                        break
                    assert daemon.poll() is None
                    await asyncio.sleep(.05)
                else:
                    raise AssertionError('Daemon startup timed out')
                # A separate integration proves web release does not shut down a shared daemon.
                await peer.connect_existing()
                await peer.send({'type': 'integration.configure', 'requestId': 'peer', 'workspace': str(project), 'mode': 'sane'})
                assert (await peer.receive())['type'] == 'integration.configured'
                with socket.socket() as reservation:
                    reservation.bind(('127.0.0.1', 0))
                    port = reservation.getsockname()[1]
                server = (DockerWebServer(work / 'native', sock, project, port=port, image=docker_image, env=env)
                          if docker_image else NativeWebServer(work / 'native', sock, project, port=port, env=env))
                if packaged:
                    raise ValueError('Use browser_smoke.py for the packaged native transport and Docker launcher.')
                runner = server
                await server.start()
                errors, sent = [], []
                frame_bytes = {}
                def measure(data):
                    event = json.loads(data)
                    kind = event['type']
                    if kind in ('implementation.updated', 'implementation.diff'):
                        frame_bytes[kind] = max(frame_bytes.get(kind, 0), len(data.encode('utf-8')))
                async with async_playwright() as pw:
                    browser = await pw.chromium.launch(headless=True)
                    page = await browser.new_page(viewport={'width': 1440, 'height': 900})
                    page.on('pageerror', lambda error: errors.append(str(error)))
                    page.on('dialog', lambda dialog: dialog.accept() if dialog.type == 'beforeunload' else dialog.dismiss())
                    page.on('websocket', lambda ws: ws.on('framesent', lambda data: sent.append(json.loads(data))))
                    page.on('websocket', lambda ws: ws.on('framereceived', measure))
                    await page.goto(server.public_url)
                    await expect(page.get_by_role('button', name='New session', exact=True)).to_be_enabled()
                    await expect(page.locator('.home-intro img')).to_have_css('opacity', '0.17')
                    await expect(page.locator('.home-mark')).to_have_count(0)
                    await expect(page.get_by_role('heading', name='Sessions', exact=True)).to_be_visible()
                    await expect(page.locator('.session-sidebar').get_by_role('searchbox')).to_have_count(0)
                    await expect(page.locator('button.sessions-more')).to_have_text('More')
                    for label in ('Discussion', 'Older messages', 'Newer messages', 'Latest', 'Refresh sessions'):
                        await expect(page.get_by_role('button', name=label, exact=True)).to_have_count(0)
                    assert await page.locator('.recent-session').evaluate_all("rows => rows.every(row => getComputedStyle(row).whiteSpace === 'nowrap' && row.clientHeight < 48)")
                    await page.evaluate('document.fonts.ready')
                    # Measure all three in one frame during the initial composer resize.
                    gaps = await page.evaluate('''() => {
                        const [box, path, help] = ['.chat-composer', '.chat-workspace', '.keyboard-help']
                            .map(selector => document.querySelector(selector).getBoundingClientRect());
                        return [path.top - box.bottom, help.top - path.bottom];
                    }''')
                    assert 6 <= gaps[0] <= 8 and 12 <= gaps[1] <= 32, gaps
                    await expect(page.locator('.chat-composer')).to_have_css('border-radius', '10px')
                    await expect(page.get_by_role('switch', name='Slop mode', exact=True)).to_have_css('border-radius', '10px')
                    await expect(page.locator('.sidebar-brand img')).to_have_css('width', '52px')
                    await expect(page.locator('.session-sidebar')).to_have_css('background-color', 'rgb(24, 27, 27)')
                    await expect(page.locator('.session-sidebar')).to_have_css('background-image', 'none')
                    assert await page.locator('.native-workspace').evaluate("node => getComputedStyle(node).backgroundImage.startsWith('linear-gradient(')")
                    await check_wave_motion(page)
                    # The static fallback is not fetched when 2D canvas is available.
                    assert not await page.evaluate("performance.getEntriesByType('resource').some(entry => entry.name.includes('ascii-waves'))")
                    assert await page.locator('canvas').count() == 1
                    await page.screenshot(path=str(artifacts / 'live-home.png'), full_page=True)
                    await page.set_viewport_size({'width': 1100, 'height': 720})
                    assert await page.evaluate('document.documentElement.scrollWidth <= innerWidth')
                    compact_box = await page.locator('.chat-workspace').first.bounding_box()
                    help_box = await page.locator('.keyboard-help').bounding_box()
                    assert 12 <= help_box['y'] - compact_box['y'] - compact_box['height'] <= 32, compact_box
                    await page.screenshot(path=str(artifacts / 'live-home-compact.png'), full_page=True)
                    await page.set_viewport_size({'width': 1440, 'height': 900})
                    await page.get_by_role('button', name='Collapse sidebar', exact=True).click()
                    await expect(page.locator('.session-sidebar')).to_have_css('width', '48px')
                    await page.get_by_role('button', name='Expand sidebar', exact=True).click()
                    await expect(page.locator('.session-sidebar')).to_have_css('width', '260px')
                    await page.set_viewport_size({'width': 390, 'height': 700})
                    await page.get_by_role('button', name='Saved sessions', exact=True).click()
                    await expect(page.get_by_role('button', name='New session', exact=True)).to_be_visible()
                    await page.get_by_role('button', name='Close sessions', exact=True).click()
                    await expect(page.get_by_role('button', name='New session', exact=True)).not_to_be_visible()
                    toggle = page.get_by_role('switch', name='Slop mode', exact=True)
                    await expect(toggle).not_to_be_checked()
                    await page.get_by_label('Discussion draft', exact=True).fill('Keep my mode draft')
                    await toggle.press('Enter')
                    await expect(toggle).to_be_checked()
                    await expect(toggle).to_be_focused()
                    await expect(toggle).to_have_css('background-color', 'rgb(245, 29, 83)')
                    await expect(toggle).to_have_text('Slop')
                    await expect(toggle.locator('*')).to_have_count(0)
                    await expect(page.locator('.home-intro img')).to_be_visible()
                    await expect(page.get_by_role('menu', name='Mode', exact=True)).to_have_count(0)
                    await page.screenshot(path=str(artifacts / 'live-home-slop-mobile.png'), full_page=True)
                    await toggle.press('Space')
                    await expect(toggle).not_to_be_checked()
                    await expect(toggle).to_be_focused()
                    await expect(toggle).to_have_css('background-color', 'rgb(5, 176, 125)')
                    await expect(toggle).to_have_text('Sane')
                    await expect(toggle.locator('*')).to_have_count(0)
                    await expect(page.locator('.home-intro img')).to_be_visible()
                    await expect(page.get_by_label('Discussion draft', exact=True)).to_have_value('Keep my mode draft')
                    assert [item['mode'] for item in sent if item['type'] == 'mode.set'] == ['slop', 'sane']
                    await page.get_by_label('Discussion draft', exact=True).fill('')
                    await check_wave_position(page)
                    assert await page.evaluate('document.documentElement.scrollWidth <= innerWidth')
                    await page.screenshot(path=str(artifacts / 'live-home-mobile.png'), full_page=True)
                    # The wave boundary follows the input when a short screen's draft grows.
                    await page.set_viewport_size({'width': 390, 'height': 420})
                    await page.get_by_label('Discussion draft', exact=True).fill('\n'.join(['Unsent line'] * 12))
                    await page.wait_for_function("!document.querySelector('.chat-composer-host .ds-resize').getAnimations().length")
                    short_box = await page.locator('.chat-composer').bounding_box()
                    assert short_box['y'] >= 0 and short_box['y'] + short_box['height'] <= 420, short_box
                    await check_wave_position(page)
                    assert await page.evaluate('document.documentElement.scrollWidth <= innerWidth')
                    await page.get_by_label('Discussion draft', exact=True).fill('')
                    await page.set_viewport_size({'width': 1440, 'height': 900})
                    # Both Settings entry points use one modal, without disturbing the composer.
                    settings = page.get_by_role('dialog', name='Settings', exact=True)
                    sidebar_settings = page.locator('.session-sidebar').get_by_role('button', name='Settings', exact=True)
                    model_selector = page.get_by_role('button', name='Select model', exact=True)
                    chooser = page.get_by_role('button', name='Change model', exact=True)
                    provider_settings = page.get_by_role('button', name='Provider settings', exact=True)
                    menu = page.get_by_role('menu', name='Models', exact=True)
                    await page.get_by_label('Discussion draft', exact=True).fill('Keep my settings draft')
                    # Measure after the short-viewport resize has settled, not mid-collapse.
                    # The observer first schedules a throttled measurement; an empty
                    # animation list alone does not mean that measurement has run.
                    await page.locator('.chat-composer-host .ds-resize').evaluate("""async node => {
                        await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
                        const token = getComputedStyle(node).getPropertyValue('--resize-stream-throttle').trim();
                        const throttle = parseFloat(token) * (token.endsWith('ms') ? 1 : 1000);
                        await new Promise(resolve => setTimeout(resolve, throttle));
                    }""")
                    await page.wait_for_function("""() => {
                        const wrapper = document.querySelector('.chat-composer-host .ds-resize');
                        return !wrapper.getAnimations().length && wrapper.offsetHeight === wrapper.firstElementChild.offsetHeight;
                    }""")
                    before_modal = await page.locator('.chat-composer').bounding_box()
                    await sidebar_settings.click()
                    await expect(settings).to_be_visible()
                    assert await settings.evaluate("node => node.matches(':modal')")
                    after_modal = await page.locator('.chat-composer').bounding_box()
                    assert after_modal == before_modal, (before_modal, after_modal)
                    # Categorized settings keep navigation and native keyboard semantics.
                    await expect(settings.get_by_role('button', name='General', exact=True)).to_have_attribute('aria-current', 'page')
                    await expect(settings.get_by_label('API key', exact=True)).to_have_count(0)
                    await expect(settings).to_have_css('opacity', '1')
                    await page.screenshot(path=str(artifacts / 'live-settings-minimal.png'), full_page=True)
                    await settings.get_by_role('button', name='Providers', exact=True).click()
                    openai = settings.get_by_role('button', name='OpenAI OpenAI API and ChatGPT', exact=False)
                    await openai.click()
                    await expect(settings.get_by_label('API key', exact=True)).to_have_attribute('type', 'password')
                    await expect(openai).to_have_attribute('aria-expanded', 'true')
                    await expect(settings.get_by_role('button', name='Release connection', exact=True)).to_have_count(0)
                    for _ in range(14):
                        await page.keyboard.press('Tab')
                        # Native dialogs may tab through browser chrome, but never into the inert page.
                        assert await settings.evaluate('node => node.contains(document.activeElement) || document.activeElement === document.body')
                    await settings.get_by_label('API key', exact=True).fill('unsent-test-value')
                    await page.keyboard.press('Escape')
                    await expect(settings).not_to_be_visible()
                    await expect(sidebar_settings).to_be_focused()
                    await expect(page.get_by_label('Discussion draft', exact=True)).to_have_value('Keep my settings draft')
                    await model_selector.click()
                    await chooser.click()
                    await expect(menu.get_by_role('menuitemradio')).to_have_count(0)
                    await expect(menu.get_by_text('No models available. Connect a provider in Settings.')).to_be_visible()
                    await provider_settings.click()
                    await expect(settings).to_be_visible()
                    await expect(settings.get_by_label('API key', exact=True)).to_have_count(0)
                    await expect(settings.get_by_role('button', name='Providers', exact=True)).to_have_attribute('aria-current', 'page')
                    await openai.click()
                    await expect(settings.get_by_label('API key', exact=True)).to_have_value('')
                    await expect(settings).to_have_css('opacity', '1')
                    await page.screenshot(path=str(artifacts / 'live-settings.png'), full_page=True)
                    await page.set_viewport_size({'width': 390, 'height': 700})
                    bounds = await settings.bounding_box()
                    assert bounds['x'] >= 0 and bounds['x'] + bounds['width'] <= 390 and bounds['y'] >= 0
                    assert await settings.locator('.settings-body').evaluate('node => node.scrollWidth <= node.clientWidth')
                    await page.screenshot(path=str(artifacts / 'live-settings-compact.png'), full_page=True)
                    await page.set_viewport_size({'width': 1440, 'height': 900})
                    await page.mouse.click(10, 10)
                    await expect(settings).not_to_be_visible()
                    await expect(model_selector).to_be_focused()
                    assert not any(item['type'].startswith('auth.') or item['type'] == 'model.select' for item in sent)
                    await page.get_by_label('Discussion draft', exact=True).fill('')
                    await page.locator('button.sessions-more').click()
                    picker = page.locator('dialog.sessions-dialog')
                    await picker.locator('.session-search').fill('shrd brwsr')
                    await picker.get_by_role('button', name='Shared browser smoke', exact=True).click()
                    await expect(picker).to_be_hidden()
                    await expect(page.get_by_text('Saved message 48', exact=True)).to_be_visible()
                    image_only = page.locator('[data-message-id="m46"]')
                    await expect(image_only.get_by_role('list', name='Image attachments')).to_contain_text('screenshot.png')
                    await expect(image_only).to_contain_text('You')
                    for index, recorded_mode in ((44, 'Sane'), (46, 'Slop')):
                        for message in (index, index + 1):
                            await expect(page.locator(f'[data-message-id="m{message}"] > .conversation-message > strong')
                                         .get_by_role('img', name=recorded_mode, exact=True)).to_have_count(1)
                    await expect(page.locator('[data-message-id="m48"] .mode-glyph')).to_have_count(0)
                    await expect(page.locator('[data-message-id="m49"] .mode-glyph')).to_have_count(0)
                    await expect(page.locator('[data-message-id="m47"]')).to_contain_text('<img src=https://invalid.example/audit>')
                    await expect(image_only.get_by_alt_text('screenshot.png')).to_have_js_property('naturalWidth', 1)
                    await expect(page.locator('.conversation-record img')).to_have_count(1)
                    assert not await page.evaluate('window.pwned === true')
                    history = page.get_by_role('region', name='Conversation history', exact=True)
                    # A reader away from the latest message stays put when content grows.
                    await history.evaluate('node => { node.scrollTop = 100; }')
                    await page.wait_for_function("document.querySelector('.reading-pane').scrollTop === 100")
                    await page.evaluate("""() => {
                      const probe = document.createElement('p'); probe.id = 'scroll-probe'; probe.style.height = '300px';
                      document.querySelector('.reading-body').append(probe);
                    }""")
                    await page.evaluate('() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))')
                    assert await history.evaluate('node => node.scrollTop') == 100
                    await page.evaluate("document.getElementById('scroll-probe').remove()")
                    # Let each input reach the boundary. Setting scrollTop there first
                    # can load a page before Home or the wheel lands on the next one.
                    await history.hover()
                    await page.mouse.wheel(0, -900)
                    await expect(page.get_by_text('Saved message 20', exact=True)).to_be_attached()
                    await expect(history).to_have_attribute('aria-busy', 'false')
                    for target in ('Saved message 10', 'Saved message 0'):
                        await history.press('Home')
                        await expect(page.get_by_text(target, exact=True)).to_be_attached()
                        await expect(history).to_have_attribute('aria-busy', 'false')
                    for target in ('Saved message 29', 'Saved message 39', 'Saved message 48'):
                        await history.hover()
                        await page.mouse.wheel(0, await history.evaluate('node => node.scrollHeight'))
                        await expect(page.get_by_text(target, exact=True)).to_be_attached()
                        await expect(history).to_have_attribute('aria-busy', 'false')
                    await history.evaluate('node => { node.scrollTop = node.scrollHeight; }')
                    await expect(page.get_by_text('Saved message 48', exact=True)).to_be_visible()
                    await page.get_by_role('button', name='Add to conversation', exact=True).click()
                    async with page.expect_file_chooser() as picker:
                        await page.get_by_role('menuitem', name='Attach file', exact=True).click()
                    await (await picker.value).set_files([{'name': 'notes.md', 'mimeType': 'text/markdown', 'buffer': b'Attachment content, sent only on submit.'}])
                    await expect(page.get_by_role('button', name='Remove notes.md', exact=True)).to_be_visible()
                    assert not any(item['type'] == 'message.send' for item in sent)
                    await page.get_by_label('Discussion draft', exact=True).fill('Keep this rejected draft')
                    await page.get_by_label('Discussion draft', exact=True).press('Shift+Enter')
                    await expect(page.get_by_label('Discussion draft', exact=True)).to_have_value('Keep this rejected draft\n')
                    await page.get_by_label('Discussion draft', exact=True).fill('Keep this rejected draft')
                    await page.get_by_role('button', name='Send', exact=True).click()
                    await expect(page.get_by_label('Discussion draft', exact=True)).to_have_value('Keep this rejected draft')
                    await expect(page.locator('[role="alert"]')).to_be_visible()
                    await expect(page.get_by_role('button', name='Remove notes.md', exact=True)).to_be_visible()
                    assert 'Attached document "notes.md":' in next(item['text'] for item in sent if item['type'] == 'message.send')
                    await page.reload()
                    await expect(page.get_by_text('Saved message 48', exact=True)).to_be_visible()
                    await expect(image_only.get_by_role('list', name='Image attachments')).to_contain_text('screenshot.png')
                    await expect(page.locator('[role="alert"]')).to_have_count(0)
                    await image_only.scroll_into_view_if_needed()
                    await expect(image_only.get_by_alt_text('screenshot.png')).to_have_js_property('naturalWidth', 1)
                    await image_only.get_by_role('button', name='screenshot.png').click()
                    await expect(page.locator('.viewer img')).to_have_attribute('src', f"data:image/png;base64,{image['data']}")
                    await page.keyboard.press('Escape')
                    await page.screenshot(path=str(artifacts / 'live-image-history.png'), full_page=True)
                    assert len([item for item in sent if item['type'] == 'message.send']) == 1
                    assert len([item for item in sent if item['type'] == 'session.attach']) == 1
                    await page.screenshot(path=str(artifacts / 'live-discussion.png'), full_page=True)
                    async def command(kind, **fields):
                        await peer.send({'type': kind, 'requestId': kind, **fields})
                        async with asyncio.timeout(10):
                            while True:
                                response = await peer.receive()
                                if response.get('requestId') != kind:
                                    continue
                                assert response['type'] != 'request.failed', response
                                if response['type'] not in ('session.attach_started', 'session.history_chunk'):
                                    return response

                    # A second integration can join the same session and outlive the browser.
                    attached = await command('session.attach', sessionId=session_id)
                    assert attached['type'] == 'session.attached' and attached['sessionId'] == session_id
                    await page.keyboard.press('Control+q')
                    await page.get_by_role('dialog', name='Confirm action').get_by_role('button', name='Continue', exact=True).click()
                    await expect(page.get_by_role('button', name='Reconnect')).to_be_visible()
                    assert daemon.poll() is None
                    assert (await command('session.list'))['type'] == 'session.listed'
                    # Exercise accepted execution and human validation without external APIs.
                    provider = LocalProvider()
                    provider_runner = web.AppRunner(provider.app())
                    await provider_runner.setup()
                    site = web.TCPSite(provider_runner, '127.0.0.1', 0)
                    await site.start()
                    provider_port = site._server.sockets[0].getsockname()[1]
                    created = await command('provider.create', name='Browser test', base_url=f'http://127.0.0.1:{provider_port}/v1')
                    await command('provider.select', provider=created['created_provider'])
                    await command('model.list')
                    await command('model.select', provider=created['created_provider'], model='browser-test-model', context_limit=65536)
                    await page.get_by_role('button', name='Reconnect').click()
                    await expect(page.get_by_role('button', name='New session', exact=True)).to_be_enabled()
                    await check_worktrees(page, project, sent)
                    # The quick picker uses the full ordered catalog and waits for selection acknowledgement.
                    provider.catalog_ready = asyncio.Event()
                    await model_selector.click()
                    await chooser.click()
                    await expect(menu.get_by_role('menuitemradio')).to_have_count(len(provider.catalog))
                    refresh = page.get_by_role('button', name='Refresh models')
                    await refresh.click()
                    await expect(refresh).to_be_disabled()
                    await expect(menu.get_by_role('menuitemradio').first).to_be_enabled()
                    provider.catalog_ready.set()
                    await expect(refresh).to_be_enabled()
                    await expect(menu.get_by_role('menuitemradio')).to_have_count(len(provider.catalog))
                    assert [text.strip() for text in await menu.get_by_role('menuitemradio').all_text_contents()] == provider.catalog
                    await expect(menu.get_by_role('menuitemradio', name='browser-test-model', exact=True)).to_have_attribute('aria-checked', 'true')
                    await page.screenshot(path=str(artifacts / 'live-model-menu.png'), full_page=True)
                    await page.keyboard.press('ArrowDown')
                    await page.keyboard.press('End')
                    await expect(menu.get_by_role('menuitemradio', name='browser-older-model', exact=True)).to_be_focused()
                    await page.keyboard.press('ArrowUp')
                    await expect(menu.get_by_role('menuitemradio', name='browser-third-model', exact=True)).to_be_focused()
                    await page.keyboard.press('Escape')
                    await expect(menu).to_have_count(0)
                    await expect(chooser).to_be_focused()
                    await page.keyboard.press('Escape')
                    await expect(model_selector).to_be_focused()
                    await model_selector.press('ArrowDown')
                    await chooser.press('Enter')
                    await expect(menu.get_by_role('menuitemradio')).to_have_count(len(provider.catalog))
                    await menu.get_by_role('menuitemradio', name='browser-second-model', exact=True).click()
                    context_dialog = page.get_by_role('dialog', name='Set context limit')
                    await context_dialog.get_by_role('button', name='Select model').click()
                    await expect(menu).to_have_count(0)
                    await expect(chooser).to_have_text('browser-second-model')
                    selected = [item for item in sent if item['type'] == 'model.select']
                    assert len(selected) == 1 and selected[0]['provider'] == created['created_provider'] and selected[0]['model'] == 'browser-second-model'
                    await chooser.click()
                    await expect(menu.get_by_role('menuitemradio', name='browser-second-model', exact=True)).to_have_attribute('aria-checked', 'true')
                    await menu.get_by_role('menuitemradio', name='browser-second-model', exact=True).click()
                    await context_dialog.get_by_role('button', name='Cancel').click()
                    await page.keyboard.press('Escape')
                    assert len([item for item in sent if item['type'] == 'model.select']) == 1, 'Current selection must not reset its context override'
                    provider.catalog_error = True
                    await chooser.click()
                    await refresh.click()
                    await expect(menu.get_by_role('alert')).to_be_visible(timeout=15000)
                    await expect(menu.get_by_role('menuitemradio')).to_have_count(len(provider.catalog))
                    await provider_settings.click()
                    await expect(settings).to_be_visible()
                    await settings.get_by_role('button', name='Close settings').click()
                    provider.catalog_error = False
                    provider.catalog = provider.catalog[:1]
                    await model_selector.click()
                    await chooser.click()
                    await refresh.click()
                    await expect(menu.get_by_role('menuitemradio')).to_have_count(1)
                    await menu.get_by_role('menuitemradio', name='browser-test-model', exact=True).click()
                    await context_dialog.get_by_role('button', name='Select model').click()
                    await expect(chooser).to_have_text('browser-test-model')
                    await chooser.click()
                    await expect(menu.get_by_role('menuitemradio')).to_have_count(1)
                    await page.get_by_label('Discussion draft', exact=True).click(position={'x': 12, 'y': 12})
                    await expect(menu).to_have_count(0)
                    await page.get_by_role('button', name='New session', exact=True).click()
                    await expect(page.get_by_role('button', name='New session', exact=True)).to_be_enabled()
                    await check_turn_navigation(page, project, provider, sent)
                    # The fixture peer may have timed out while only the browser was active.
                    await peer.close()
                    await peer.connect_existing()
                    await command('integration.configure', workspace=str(project), mode='sane')
                    await check_flow_navigation(page, project, command)
                    await check_parity(page, project, provider, provider_port, sent)
                    await page.get_by_label('Discussion draft', exact=True).fill('Create a text fixture through Sane implementation.')
                    await page.get_by_label('Discussion draft', exact=True).press('Enter')
                    await expect(page.locator('.live-objective > button')).to_be_visible(timeout=15000)
                    await page.locator('.live-objective > button').click()
                    await page.get_by_role('button', name='Implementation settings').click()
                    launch = page.get_by_role('dialog', name='Implementation settings')
                    await launch.get_by_text('Review plan first', exact=True).click()
                    await launch.get_by_text('Step by step', exact=True).click()
                    await launch.get_by_role('button', name='Save').click()
                    start_requests = sum(item['type'] == 'implementation.start' for item in sent)
                    await page.get_by_role('button', name='Implement', exact=True).click()
                    plan = page.get_by_role('region', name='Conversation history').locator('.live-plan')
                    toggle = plan.get_by_role('button', name='Implementation plan', exact=True)
                    await expect(toggle).to_have_attribute('aria-expanded', 'false', timeout=15000)
                    await expect(plan.locator('.planning-actions')).to_have_count(0)
                    await expect(page.get_by_text('The implementation plan is ready.', exact=True)).to_be_visible()
                    await expect(page.get_by_text('Create the fixture', exact=False)).to_have_count(0)
                    await toggle.click()
                    await expect(plan.locator('.rich-content')).to_contain_text('Create the fixture')
                    await expect(page.get_by_role('switch', name='Slop mode', exact=True)).to_be_disabled()
                    await expect(page.get_by_role('menu', name='Mode', exact=True)).to_have_count(0)
                    await expect(plan.locator('.implement-glow')).to_be_visible()
                    pace = plan.locator('.pace-picker')
                    await expect(pace.get_by_role('radio', name='Step by step', exact=True)).to_be_checked()
                    await pace.get_by_text('Everything', exact=True).click()
                    await toggle.click()
                    await expect(pace).to_have_count(0)
                    await toggle.click()
                    await expect(pace.get_by_role('radio', name='Everything', exact=True)).to_be_checked()
                    await pace.get_by_role('radio', name='Everything', exact=True).press('ArrowLeft')
                    await expect(pace.get_by_role('radio', name='Step by step', exact=True)).to_be_checked()
                    assert sum(item['type'] == 'implementation.start' for item in sent) == start_requests
                    await plan.get_by_role('button', name='Implement', exact=True).click()
                    await expect(page.get_by_role('region', name='Permission requested')).to_be_visible(timeout=15000)
                    assert sum(item['type'] == 'implementation.start' for item in sent) == start_requests + 1
                    await expect(page.locator('.live-plan')).to_have_count(0)
                    assert next(item for item in reversed(sent) if item['type'] == 'implementation.start')['pace'] == 'step_by_step'
                    await expect(page.locator('.implement-glow')).to_have_count(0)
                    assert not (project / 'feature.txt').exists()
                    await page.reload()
                    await expect(page.get_by_role('region', name='Permission requested')).to_be_visible(timeout=15000)
                    await expect(page.get_by_role('button', name='Deny and cancel', exact=True)).to_be_enabled()
                    await expect(page.get_by_role('button', name='Allow once', exact=True)).to_be_enabled()
                    await page.get_by_role('button', name='Deny and cancel', exact=True).focus()
                    await expect(page.get_by_role('button', name='Deny and cancel', exact=True)).to_be_focused()
                    await page.keyboard.press('ArrowLeft')
                    await expect(page.get_by_role('button', name='Allow once', exact=True)).to_be_focused()
                    await page.keyboard.press('Enter')
                    await page.get_by_role('button', name='Review step for validation', exact=True).click(timeout=15000)
                    assert not (project / 'feature.txt').exists(), 'Technical completion must not import before human validation'
                    tree = page.get_by_role('region', name='Historical Changes', exact=True)
                    await expect(page.get_by_role('heading', name='Changes', exact=True)).to_be_in_viewport()
                    await expect(tree.locator('[data-path="feature.txt"]')).to_be_visible()
                    assert await tree.evaluate("node => getComputedStyle(node).fontFamily.includes('monospace')")
                    assert any(item['type'] == 'implementation.directory' and item['path'] == '' and item['tree'] for item in sent)
                    await expect(page.get_by_role('button', name='Load saved versions', exact=True)).to_have_count(0)
                    await expect(page.get_by_role('button', name='Version', exact=True)).to_have_text('Version 1')
                    assert any(item['type'] == 'implementation.history' for item in sent)
                    version_reads = sum(item['type'] == 'implementation.history' for item in sent)
                    await page.locator('.live-step-menu .live-step').first.focus()
                    await page.keyboard.press('Tab')
                    await expect(page.locator('.live-review')).to_be_visible()
                    await expect(page.locator('.review-dock')).to_have_css('position', 'relative')
                    await expect(page.locator('.live-review .mode-label')).to_have_text('Sane')
                    await expect(page.get_by_text('Review is read-only. Corrections require explicit acceptance.', exact=True)).to_have_count(0)
                    provider.review_ready = asyncio.Event()
                    await page.get_by_label('Review draft', exact=True).fill('Review the whole step before import.')
                    await page.get_by_label('Review draft', exact=True).press('Enter')
                    await expect(page.get_by_role('button', name='Reviewing…', exact=True)).to_be_disabled()
                    await expect(page.get_by_role('button', name='Validate step', exact=True)).to_be_disabled()
                    await page.get_by_label('Review draft', exact=True).fill('Keep the next question while answering.')
                    review_count = sum(item['type'] == 'implementation.review' for item in sent)
                    await page.get_by_label('Review draft', exact=True).press('Enter')
                    await page.get_by_role('tab', name='Discussion', exact=True).click()
                    await page.get_by_role('tab', name='Implement', exact=True).click()
                    await page.get_by_role('button', name='Toggle review', exact=True).click()
                    await expect(page.get_by_label('Review draft', exact=True)).to_have_value('Keep the next question while answering.')
                    await expect(page.get_by_role('button', name='Reviewing…', exact=True)).to_be_disabled()
                    assert sum(item['type'] == 'implementation.review' for item in sent) == review_count
                    provider.review_ready.set()
                    await expect(page.get_by_text('Review found no further changes necessary.', exact=True)).to_be_visible(timeout=15000)
                    await expect(page.get_by_role('region', name='Step review').get_by_role('button', name='Send', exact=True)).to_be_enabled()
                    await expect(page.get_by_label('Review draft', exact=True)).to_have_value('Keep the next question while answering.')
                    version_reads = sum(item['type'] == 'implementation.history' for item in sent)
                    step_request = next(item for item in reversed(sent) if item['type'] == 'implementation.review')
                    assert step_request['step'] == 0 and step_request['substep'] == 1 and 'path' not in step_request, step_request
                    assert not (project / 'feature.txt').exists()
                    await page.screenshot(path=str(artifacts / 'live-step-review.png'), full_page=True)
                    await page.get_by_role('button', name='Close review', exact=True).click()
                    await expect(page.get_by_role('button', name='Toggle review', exact=True)).to_be_focused()
                    await tree.locator('[data-path="feature.txt"]').click()
                    await expect(page.get_by_role('region', name='Historical diff')).to_be_visible()
                    await expect(page.locator('pre[aria-label="Historical patch"]')).to_contain_text('+Created in an isolated implementation.')
                    requests_before_explanation = len(sent)
                    await page.get_by_role('button', name='Expand explanation', exact=True).click()
                    await expect(page.locator('.full-explanation')).to_contain_text('fixture')
                    await page.keyboard.press('e')
                    await expect(page.locator('.full-explanation')).to_be_visible()
                    await page.get_by_role('button', name='Collapse explanation', exact=True).click()
                    await expect(page.locator('.full-explanation')).to_have_count(0)
                    await page.keyboard.press('E')
                    await expect(page.get_by_label('Diff description', exact=True)).to_be_visible()
                    await expect(page.locator('.diff-explanation-toggle')).to_have_attribute('aria-expanded', 'false')
                    assert not any(item['type'].startswith('implementation.') for item in sent[requests_before_explanation:]), 'Expanding the explanation uses only preserved text'
                    requests_before_layout = len(sent)
                    await page.get_by_role('tab', name='Side by side', exact=True).click()
                    await expect(page.locator('pre[aria-label="Before"]')).to_be_visible()
                    await expect(page.locator('pre[aria-label="After"] .split-code-line.added')).to_contain_text('Created in an isolated implementation.')
                    assert not any(item['type'].startswith('implementation.') for item in sent[requests_before_layout:]), 'Layout changes use existing historical text without daemon requests'
                    assert not (project / 'feature.txt').exists()
                    await page.get_by_role('button', name='Toggle review', exact=True).click()
                    await page.get_by_label('Review draft', exact=True).fill('Is the fixed fixture correct?')
                    await page.get_by_role('region', name='Step review').get_by_role('button', name='Send', exact=True).click()
                    await expect(page.get_by_text('Review found no further changes necessary.', exact=True)).to_have_count(2, timeout=15000)
                    review_request = next(item for item in reversed(sent) if item['type'] == 'implementation.review')
                    assert review_request['path'] == 'feature.txt' and review_request['substep'] == 0 and review_request['hunk'] == 0, review_request
                    await page.get_by_label('Review draft', exact=True).fill('Keep this unsent review draft.')
                    await expect(page.get_by_role('button', name='Cancel review response', exact=True)).to_have_count(0)
                    before_cancel = len(sent)
                    await page.get_by_label('Review draft', exact=True).press('Escape')
                    assert not any(item['type'] == 'implementation.review.cancel' for item in sent[before_cancel:])
                    assert not any(item['type'] == 'implementation.review' for item in sent[before_cancel:]), 'The secondary composer action must not submit the draft'
                    await expect(page.get_by_label('Review draft', exact=True)).to_have_value('Keep this unsent review draft.')
                    await page.screenshot(path=str(artifacts / 'live-implementation.png'), full_page=True)
                    await page.get_by_role('button', name='Close review', exact=True).click()
                    await page.get_by_role('button', name='Step overview', exact=True).click()
                    assert sum(item['type'] == 'implementation.history' for item in sent) == version_reads, 'Inspection must not repeatedly fetch whole versions'
                    # A real provider failure is a review-branch error, not execution.failed.
                    await page.get_by_role('button', name='Toggle review', exact=True).click()
                    provider.review_error = True
                    await page.get_by_label('Review draft', exact=True).fill('Exercise a rejected review.')
                    await page.get_by_label('Review draft', exact=True).press('Enter')
                    await expect(page.get_by_role('region', name='Step review').get_by_role('alert')).to_contain_text('Browser test API error: invalid_request_error', timeout=15000)
                    await page.get_by_role('region', name='Step review').get_by_role('alert').scroll_into_view_if_needed()
                    await page.screenshot(path=str(artifacts / 'live-review-error.png'), full_page=True)
                    provider.review_error = False
                    provider.propose_revision = True
                    await page.get_by_label('Review draft', exact=True).fill('Propose a revised plan.')
                    await page.get_by_label('Review draft', exact=True).press('Enter')
                    await expect(page.get_by_role('button', name='Discuss revised plan', exact=True)).to_be_enabled(timeout=15000)
                    await expect(page.get_by_role('region', name='Step review').get_by_role('alert')).to_have_count(0)
                    await page.get_by_role('button', name='Discuss revised plan', exact=True).click()
                    await page.get_by_role('dialog', name='Confirm action').get_by_role('button', name='Continue', exact=True).click()
                    await expect(page.get_by_role('button', name='Accept revised plan', exact=True)).to_be_enabled()
                    provider.review_reply = 'The revised plan discussion remains visible.'
                    await page.get_by_label('Review draft', exact=True).fill('Explain the revised plan.')
                    await page.get_by_label('Review draft', exact=True).press('Enter')
                    await expect(page.get_by_text(provider.review_reply, exact=True)).to_be_visible(timeout=15000)
                    await expect(page.get_by_text('Review found no further changes necessary.', exact=True)).to_have_count(0)
                    await expect(page.get_by_role('button', name='Accept revised plan', exact=True)).to_be_enabled()
                    provider.propose_revision = True
                    provider.review_reply = 'The updated candidate keeps its discussion history.'
                    await page.get_by_label('Review draft', exact=True).fill('Publish the clarified candidate.')
                    await page.get_by_label('Review draft', exact=True).press('Enter')
                    await expect(page.get_by_text(provider.review_reply, exact=True)).to_be_visible(timeout=15000)
                    await expect(page.get_by_text('The revised plan discussion remains visible.', exact=True)).to_be_visible()
                    await expect(page.get_by_role('button', name='Accept revised plan', exact=True)).to_be_enabled()
                    await page.reload()
                    await page.get_by_role('button', name='Toggle review', exact=True).click()
                    await expect(page.get_by_text(provider.review_reply, exact=True)).to_be_visible(timeout=15000)
                    assert provider.construction == 1, 'Revision discussion and reload must not restart construction'
                    await page.screenshot(path=str(artifacts / 'live-revised-plan-review.png'), full_page=True)
                    await page.get_by_role('button', name='Decline', exact=True).click()
                    await page.get_by_role('dialog', name='Confirm action').get_by_role('button', name='Continue', exact=True).click()
                    await expect(page.get_by_role('button', name='Decline', exact=True)).to_have_count(0)
                    await expect(page.get_by_text(provider.review_reply, exact=True)).to_have_count(0)
                    await expect(page.get_by_text('Review found no further changes necessary.', exact=True)).to_have_count(3)
                    await page.get_by_role('button', name='Close review', exact=True).click()
                    await page.locator('.live-step-menu .live-step').first.focus()
                    if await page.locator('.live-step-menu .live-step').first.get_attribute('aria-expanded') == 'false':
                        await page.keyboard.press('Enter')
                    await page.keyboard.press('ArrowDown')
                    await page.keyboard.press('Enter')
                    await expect(page.locator('.live-part').first).to_have_attribute('data-state', 'reviewed')
                    assert not (project / 'feature.txt').exists(), 'A substep indicator is not an import'
                    await page.keyboard.press('ArrowDown')
                    await expect(page.get_by_role('button', name='Human validation', exact=True)).to_be_focused()
                    await page.keyboard.press('Enter')
                    await expect(page.get_by_role('dialog', name='Confirm action')).to_be_visible()
                    await page.keyboard.press('Escape')
                    await expect(page.get_by_role('dialog', name='Confirm action')).not_to_be_visible()
                    await expect(page.get_by_role('button', name='Human validation', exact=True)).to_be_focused()
                    assert not (project / 'feature.txt').exists(), 'Dismissing keyboard confirmation must not import'
                    await page.keyboard.press('Enter')
                    await expect(page.get_by_role('dialog', name='Confirm action')).to_be_visible()
                    await expect(page.get_by_role('dialog', name='Confirm action').get_by_role('button', name='Cancel', exact=True)).to_be_focused()
                    await page.keyboard.press('ArrowRight')
                    await expect(page.get_by_role('dialog', name='Confirm action').get_by_role('button', name='Continue', exact=True)).to_be_focused()
                    await page.keyboard.press('Enter')
                    try:
                        # The button changes its label while import is pending. Wait for the daemon-confirmed transition.
                        await expect(page.get_by_role('button', name='Finish implementation', exact=True)).to_be_enabled(timeout=15000)
                    except AssertionError:
                        print('Validation diagnostics:', json.dumps({
                            'requests': [item for item in sent if item['type'] in ('implementation.validate', 'implementation.unvalidate')],
                            'alerts': await page.get_by_role('alert').all_text_contents(),
                            'confirmationOpen': await page.get_by_role('dialog', name='Confirm action').is_visible(),
                        }))
                        await page.screenshot(path=str(artifacts / 'validation-failure.png'), full_page=True)
                        raise
                    assert (project / 'feature.txt').read_text() == 'Created in an isolated implementation.\n'
                    finish = page.get_by_role('button', name='Finish implementation', exact=True)
                    await expect(page.get_by_role('button', name='Conclusion', exact=True)).to_have_attribute('aria-pressed', 'true')
                    await expect(finish).to_be_enabled()
                    await expect(finish).to_be_focused()
                    await expect(finish.locator('.implement-glow')).to_have_count(1)
                    implementation_id = next(item['sessionId'] for item in reversed(sent) if item['type'] == 'implementation.validate')
                    checkout = work / 'data/sos/worktrees' / implementation_id
                    assert checkout.is_dir()
                    closes = sum(item['type'] == 'implementation.close' for item in sent)
                    await finish.press('Enter')
                    await expect(page.get_by_label('Discussion draft', exact=True)).to_be_enabled(timeout=15000)
                    assert sum(item['type'] == 'implementation.close' for item in sent) == closes + 1
                    assert not checkout.exists(), 'Finish must close the isolated checkout after human validation'
                    assert (project / 'feature.txt').read_text() == 'Created in an isolated implementation.\n'
                    assert provider.construction == 1, 'Refresh must never restart accepted construction'
                    await check_large_diff(page, project, provider, sent, frame_bytes)
                    assert not errors, errors
                    await browser.close()
                print(('Docker' if docker_image else 'Native') + ' real sosd browser smoke passed: settings, keyboard/focus, models, sessions/history, worktree lifecycle, undo/redo file conflicts and no replay, safe image metadata, rejected drafts, refresh without replay, ownership, isolated construction, permissions, review lifecycle/errors, drafts across tabs, revised-plan discussion restoration, human import and return to Discussion.')
            finally:
                await peer.close()
                if runner:
                    await runner.cleanup()
                if provider_runner:
                    await provider_runner.cleanup()
                if daemon.poll() is None:
                    daemon.terminate()
                try:
                    daemon.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    daemon.kill()
                    daemon.wait(timeout=5)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--packaged', action='store_true')
    parser.add_argument('--image', help='Exercise the full workflow through a real Docker image')
    args = parser.parse_args()
    asyncio.run(smoke(args.packaged, args.image))
