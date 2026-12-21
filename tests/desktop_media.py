"""Exercise the Linux controller and decode both explicit exports on a fresh display."""

import base64
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time


def exercise(process, root):
    def rpc(method, **params):
        message = {'jsonrpc': '2.0', 'method': method, 'params': params}
        if method != 'notifications/initialized':
            message['id'] = 1
        process.stdin.write(json.dumps(message) + '\n')
        process.stdin.flush()
        if 'id' in message:
            return json.loads(process.stdout.readline())['result']

    def call(name, error=False, **args):
        response = rpc('tools/call', name=name, arguments=args)
        assert response.get('isError', False) == error, (name, response['content'][-1])
        if not error:
            if 'savePath' in args and name == 'screenshot':
                assert (root / args['savePath']).read_bytes() == base64.b64decode(response['content'][0]['data'])
            return response['structuredContent']

    rpc('initialize', protocolVersion='2025-11-25', capabilities={}, clientInfo={'name': 'test', 'version': '1'})
    rpc('notifications/initialized')
    tools = {item['name'] for item in rpc('tools/list')['tools']}
    assert {'screenshot', 'actions', 'key', 'wait', 'windows', 'launch', 'record', 'clipboard', 'status'} <= tools
    for _ in range(100):
        status = call('status')
        if status['activeWindow']:
            break
        time.sleep(0.1)
    terminal = status['activeWindow']
    assert terminal and not status['recording'], status
    assert 'terminal' in status['applications']
    runtime = root / 'runtime'
    display = dict(os.environ, DISPLAY=':' + (runtime / 'display').read_text().strip(), XAUTHORITY=str(runtime / 'Xauthority'))
    subprocess.run(['xrandr', '-s', '1280x960'], env=display, check=True, timeout=5)
    bounds = next(tool['inputSchema']['properties'] for tool in rpc('tools/list')['tools'] if tool['name'] == 'move')
    assert (bounds['x']['maximum'], bounds['y']['maximum']) == (1279, 959)
    assert call('move', x=1279, y=959)['pointer'] == {'x': 1279, 'y': 959}
    call('move', x=1280, y=0, error=True)
    corner = call('screenshot', region={'x': 1270, 'y': 950, 'width': 10, 'height': 10}, zoom=4, showCursor=True)
    assert (corner['width'], corner['height'], corner['imageWidth'], corner['imageHeight']) == (1280, 960, 40, 40)
    call('launch', url='file:///etc/hosts', error=True)
    call('windows', action='focus', id=1, error=True)
    call('windows', action='resize', id=terminal['id'], width=640, height=440)
    call('windows', action='move', id=terminal['id'], x=40, y=50)
    call('windows', action='focus', id=terminal['id'])
    # Window requests are asynchronous. XFWM adds decorations and the terminal
    # snaps its size to character cells, so allow for both adjustments.
    for _ in range(50):
        window = next(w for w in call('windows', action='list')['windows'] if w['id'] == terminal['id'])
        if all(abs(window[key] - target) < 40 for key, target in [('x', 40), ('y', 50), ('width', 640), ('height', 440)]):
            break
        time.sleep(0.1)
    else:
        raise AssertionError(window)

    def focused(predicate):
        for _ in range(60):
            window = call('status')['activeWindow']
            if window and predicate(window):
                return window
            time.sleep(0.1)
        raise AssertionError(window)

    call('launch', app='editor')
    editor = focused(lambda w: 'mousepad' in w['title'].lower())
    call('key', chord='Alt+Tab')
    focused(lambda w: w['id'] == terminal['id'])
    call('windows', action='focus', id=editor['id'])
    focused(lambda w: w['id'] == editor['id'])
    call('screenshot', savePath='test.png', region={'x': 0, 'y': 0, 'width': 32, 'height': 32})
    call('screenshot', savePath='test.png', error=True)
    call('record', action='cancel', error=True)
    for fmt in ('mp4', 'gif'):
        assert call('record', action='start', format=fmt)['recording']
        assert call('status')['recording']
        call('record', action='start', format=fmt, error=True)
        call('record', action='stop', savePath='../bad.' + fmt, error=True)
        call('move', x=100, y=100)
        time.sleep(0.4)
        call('move', x=250, y=100)
        path = 'recording.' + fmt
        result = call('record', action='stop', savePath=path)
        assert not result['recording'] and path in result['link']
        subprocess.run(['ffmpeg', '-v', 'error', '-xerror', '-i', root / path, '-f', 'null', '-'], check=True, timeout=10)
        count = subprocess.check_output(['ffprobe', '-v', 'error', '-select_streams', 'v', '-count_frames',
                                         '-show_entries', 'stream=nb_read_frames', '-of', 'csv=p=0', root / path])
        assert int(count) >= 2, count
    call('record', action='start', format='gif')
    assert call('record', action='cancel')['cancelled']
    assert not call('status')['recording']
    call('record', action='start', format='mp4')  # Closing with a pending recording must discard it.


def main():
    binaries = Path(sys.argv[1]).absolute()
    with tempfile.TemporaryDirectory(dir=binaries.parent) as temp:
        root = Path(temp)
        runtime = root / 'runtime'
        runtime.mkdir()
        cmd = ['dbus-run-session', '--', 'bash', binaries / 'sos-desktop.sh', runtime, binaries / 'sos-desktop-mcp']
        with subprocess.Popen(cmd, cwd=root, env={'PATH': os.environ['PATH'], 'HOME': temp, 'LANG': 'C.UTF-8'},
                              stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                              start_new_session=True, text=True, encoding='utf-8') as process:
            try:
                exercise(process, root)
            finally:
                os.killpg(process.pid, signal.SIGKILL)
        assert sorted(p.name for p in root.iterdir()) == ['recording.gif', 'recording.mp4', 'runtime', 'test.png']


if __name__ == '__main__':
    main()
