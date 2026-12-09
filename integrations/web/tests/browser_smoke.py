"""Exercise the shipped launcher/assets and bundled daemon, without Node or Python on PATH."""

import argparse
import asyncio
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tarfile
import tempfile
import time

from aiohttp import ClientConnectionError, ClientSession, ClientTimeout
from playwright.async_api import async_playwright, expect
from sos_tui.client import DaemonClient
from native_transport import NativeWebServer

ROOT = Path(__file__).resolve().parents[3]


async def smoke(executable, *, native_only=False, image=None):
    executable = executable.resolve(strict=True)
    artifacts = ROOT / 'build-ai' / os.environ.get('SOS_WEB_TEST_ARTIFACTS', 'web-packaged-smoke')
    assert artifacts.resolve().is_relative_to(ROOT / 'build-ai')
    artifacts.mkdir(parents=True, exist_ok=True)
    # The host package contains the native helper, not a second copy of browser assets.
    package = executable.parent / '_internal/sos_web'
    assert (package / 'bin/sos-web-native').is_file()
    assert not (package / 'assets').exists()
    with tempfile.TemporaryDirectory(prefix='web-', dir=ROOT / 'build-ai') as temporary:
        work = Path(temporary)
        (work / 'empty-path').mkdir()
        sock = work / 's.sock'
        env = dict(HOME=str(work), PATH=str(work / 'empty-path'), LANG='en_US.UTF-8',
                   XDG_DATA_HOME=str(work / 'data'), XDG_STATE_HOME=str(work / 'state'),
                   XDG_CONFIG_HOME=str(work / 'config'), XDG_CACHE_HOME=str(work / 'cache'))
        # The one-shot update helper uses bundled Python, never a system interpreter.
        update_state = work / 'update-state'
        update_state.mkdir(mode=0o700)
        update_config = update_state / 'config.json'
        update_config.write_text(json.dumps({'version': 'dev', 'state': str(update_state)}))
        check = subprocess.run([str(executable), '_web-update', 'check', str(update_config)], env=env,
                               capture_output=True, text=True, timeout=15)
        assert check.returncode == 0, check.stderr
        assert json.loads((update_state / 'offer.json').read_text()) == {'available': '', 'offerId': ''}
        if not native_only:
            docker = shutil.which('docker')
            assert docker, 'Docker is required for the packaged container smoke; this check does not silently skip.'
            (work / 'empty-path/docker').symlink_to(docker)
            env['DOCKER_HOST'] = os.environ.get('DOCKER_HOST') or subprocess.check_output(
                [docker, 'context', 'inspect', '--format', '{{(index .Endpoints "docker").Host}}'], text=True).strip()
            if image:
                # The public installer runs this binary directly, outside PyInstaller.
                prepared = subprocess.run([str(package / 'bin/sos-web-native'), 'prepare-image', '--image', image],
                                          env=env, capture_output=True, text=True, timeout=30)
                assert prepared.returncode == 0, prepared.stderr
        with socket.socket() as reservation:
            reservation.bind(('127.0.0.1', 0))
            port = reservation.getsockname()[1]
        url = f'http://127.0.0.1:{port}'
        with (artifacts / 'server.log').open('w') as log:
            native = None
            process = None
            if native_only:
                native = NativeWebServer(work / 'native', sock, work, port=port,
                                         binary=package / 'bin/sos-web-native',
                                         daemon=executable.parent / '_internal/sos_tui/bin/sosd', env=env)
                await native.start()
            else:
                command = [str(executable), 'web', '--port', str(port), '--socket', str(sock)]
                if image:
                    command.extend(['--image', image])
                process = subprocess.Popen(command, cwd=work, env=env, stdout=log, stderr=subprocess.STDOUT)
            peer = DaemonClient(str(sock))
            try:
                async with ClientSession(timeout=ClientTimeout(total=20)) as http:
                    deadline = time.monotonic() + 25
                    while True:
                        assert (native.server.returncode if native else process.poll()) is None, (artifacts / 'server.log').read_text()
                        try:
                            async with http.get(url, timeout=ClientTimeout(total=2)) as response:
                                assert response.status == 200
                                assert 'Content-Security-Policy' in response.headers
                            break
                        except (OSError, ClientConnectionError, TimeoutError):
                            if time.monotonic() > deadline:
                                raise AssertionError('Packaged server did not start')
                            await asyncio.sleep(.05)
                    for route in ('/gallery/', '/preview/', '/native/ws', '/web-config', '/__design', '/__screens'):
                        async with http.get(url + route) as response:
                            assert response.status == 404, route
                    async with http.get(url + '/assets/design-system-licenses.txt') as response:
                        notices = await response.text()
                        assert 'SIL OPEN FONT LICENSE' in notices and 'Lucide Icons and Contributors' in notices
                    assert not sock.exists(), 'HTTP assets alone must not start a daemon'
                    errors, external, sent = [], [], []
                    async with async_playwright() as pw:
                        browser = await pw.chromium.launch(headless=True)
                        page = await browser.new_page(viewport={'width': 1440, 'height': 900})
                        page.on('pageerror', lambda error: errors.append(str(error)))
                        page.on('request', lambda request: external.append(request.url) if not request.url.startswith(url) else None)
                        page.on('websocket', lambda ws: ws.on('framesent', lambda data: sent.append(json.loads(data))))
                        await page.goto(url)
                        await expect(page.get_by_role('button', name='New chat', exact=True)).to_be_enabled(timeout=20000)
                        await expect(page.locator('.home-intro')).to_have_text('Build together, step by step.')
                        await expect(page.locator('.home-mark')).to_have_count(0)
                        for label in ('Discussion', 'Older messages', 'Newer messages', 'Latest', 'Refresh sessions'):
                            await expect(page.get_by_role('button', name=label, exact=True)).to_have_count(0)
                        assert sock.exists(), 'The packaged client must automatically start its bundled sosd'
                        assert (work / 'state/sos/sosd.log').exists()
                        await peer.connect_existing()
                        await peer.send({'type': 'session.list', 'requestId': 'list'})
                        assert (await peer.receive())['sessions'] == [], 'No synthetic sessions may be installed'
                        await expect(page.get_by_text('Fixture preview', exact=True)).to_have_count(0)
                        await page.get_by_label('Discussion draft', exact=True).fill('Keep an unsent local draft')
                        mode_selector = page.get_by_role('switch', name='Slop mode', exact=True)
                        await expect(mode_selector).not_to_be_checked()
                        await expect(mode_selector).to_have_css('background-color', 'rgb(5, 176, 125)')
                        assert not any(item['type'] == 'mode.set' for item in sent)
                        await mode_selector.click()
                        await expect(mode_selector).to_be_checked()
                        await expect(mode_selector).to_have_text('Slop')
                        await expect(mode_selector).to_have_css('background-color', 'rgb(245, 29, 83)')
                        await expect(mode_selector).to_be_focused()
                        await expect(page.locator('.home-intro')).to_have_text('Describe it. Let SOS build.')
                        await expect(page.get_by_role('menu', name='Mode', exact=True)).to_have_count(0)
                        await page.screenshot(path=str(artifacts / 'standalone-mode-toggle.png'), full_page=True)
                        await mode_selector.press('Space')
                        await expect(mode_selector).not_to_be_checked()
                        await expect(mode_selector).to_have_text('Sane')
                        await expect(mode_selector).to_be_focused()
                        assert [item['mode'] for item in sent if item['type'] == 'mode.set'] == ['slop', 'sane']
                        assert not any(item['type'] == 'message.send' for item in sent)
                        await page.get_by_role('button', name='Settings', exact=True).click()
                        await page.get_by_role('button', name='Connections', exact=True).click()
                        await page.get_by_role('button', name='Connect provider', exact=True).click()
                        await expect(page.get_by_label('API key', exact=True)).to_have_attribute('type', 'password')
                        settings = page.get_by_role('dialog', name='Settings', exact=True)
                        assert await settings.evaluate("node => node.matches(':modal')")
                        await page.get_by_role('button', name='Close settings', exact=True).click()
                        await page.get_by_role('button', name='Select model', exact=True).click()
                        menu = page.get_by_role('menu', name='Models', exact=True)
                        await expect(menu.get_by_text('No models available. Connect a provider in Settings.')).to_be_visible()
                        await menu.get_by_role('menuitem', name='Settings', exact=True).click()
                        await expect(settings).to_be_visible()
                        await page.keyboard.press('Escape')
                        await expect(page.get_by_role('button', name='Select model', exact=True)).to_be_focused()
                        await expect(page.get_by_label('Discussion draft', exact=True)).to_have_value('Keep an unsent local draft')
                        await page.screenshot(path=str(artifacts / 'standalone-discussion.png'), full_page=True)
                        await page.reload()
                        await expect(page.get_by_role('button', name='New chat', exact=True)).to_be_enabled(timeout=15000)
                        await page.get_by_role('button', name='Settings', exact=True).click()
                        await page.get_by_role('button', name='Connections', exact=True).click()
                        await page.get_by_role('button', name='Release connection').click()
                        await page.get_by_role('dialog', name='Confirm action').get_by_role('button', name='Continue', exact=True).click()
                        await expect(page.get_by_role('button', name='Reconnect')).to_be_visible()
                        await peer.send({'type': 'session.list', 'requestId': 'shared'})
                        assert (await peer.receive())['type'] == 'session.listed'
                        assert not errors, errors
                        assert not external, external
                        await browser.close()
                await peer.close()
                deadline = time.monotonic() + 10
                while sock.exists() and time.monotonic() < deadline:
                    await asyncio.sleep(.05)
                assert not sock.exists(), 'The daemon should exit after its final integration closes'
                print(('Packaged native transport smoke' if native_only else 'Packaged Docker web smoke') +
                      ' passed: real assets, no demos, bundled daemon auto-start, shared lifetime, keyboard/focus, reload, settings and release; no Node/Python on PATH.')
            finally:
                await peer.close()
                if native:
                    await native.cleanup()
                elif process:
                    launches = list((work / 'state/sos/web').glob('launch-*'))
                    process.terminate()
                    try:
                        process.wait(timeout=15)
                    except subprocess.TimeoutExpired:
                        process.kill()
                        process.wait(timeout=5)
                    assert process.returncode == 0, (artifacts / 'server.log').read_text()
                    for launch in launches:
                        name = 'sos-web-' + launch.name
                        remaining = subprocess.run([docker, 'container', 'ls', '--all', '--filter', 'name=^/' + name + '$',
                            '--format', '{{.ID}}'], env=env, capture_output=True, text=True, timeout=10)
                        assert remaining.returncode == 0 and not remaining.stdout.strip(), remaining.stderr
                        assert not launch.exists(), 'Packaged shutdown must confirm removal before deleting registration'


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    source = parser.add_mutually_exclusive_group()
    source.add_argument('--executable', type=Path)
    source.add_argument('--archive', type=Path)
    parser.add_argument('--native-only', action='store_true', help='Check bundled native binaries without claiming Docker coverage')
    parser.add_argument('--image', help='Locally built image for a real Docker smoke test')
    args = parser.parse_args()
    if args.executable:
        asyncio.run(smoke(args.executable, native_only=args.native_only, image=args.image))
    else:
        archives = [args.archive] if args.archive else list((ROOT / 'build-ai/tui/dist').glob('sos-*.tar.gz'))
        if len(archives) != 1:
            parser.error('Specify --archive when multiple platform archives are present.')
        with tempfile.TemporaryDirectory(prefix='web-bundle-', dir=ROOT / 'build-ai') as extracted:
            with tarfile.open(archives[0]) as archive:
                archive.extractall(extracted, filter='data')
            asyncio.run(smoke(Path(extracted) / 'sos/sos', native_only=args.native_only, image=args.image))
