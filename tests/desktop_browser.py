"""Run with the directory containing sos-desktop.sh and sos-desktop-mcp as argv[1]."""

import base64
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import select
import signal
import subprocess
import sys
import tempfile
import threading
import time


# Observe what Firefox actually received, independently of the MCP injection reports.
PAGE = b'''<!doctype html><meta charset="utf-8"><title>SOS input fixture</title>
<style>
body { margin: 0; display: grid; grid-template-columns: 1fr 1fr; height: 100vh }
textarea { grid-row: span 2; resize: none; caret-color: transparent }
#pad { background: teal; user-select: none }
button { font-size: 24px }
</style>
<textarea id="edit" spellcheck="false"></textarea>
<div style="position:fixed;left:1em;bottom:1em" onchange="report(event.target.id, event.target.value)">
  <input id="box" type="checkbox"><input id="radio" type="radio">
  <select id="choice"><option>A</option><option>B</option></select>
  <input id="slider" type="range" value="10">
</div>
<div id="pad" tabindex="0">Drag, scroll or double click</div>
<button onclick="picker.click()">Choose a file</button><input id="picker" type="file" hidden>
<script>
function report(name, value) { fetch('/' + name, {method: 'POST', body: String(value)}) }
edit.oninput = () => report('text', edit.value);
picker.oncancel = () => report('picker', 'cancel');
picker.onchange = () => report('picker', 'changed');
pad.onmouseenter = () => report('hover', 'pad');
pad.oncontextmenu = e => e.preventDefault();
pad.onauxclick = e => { e.preventDefault(); report('button', e.button) };
pad.onwheel = e => report('wheel', Math.sign(e.deltaY));
let start, timer, tick = 0;
pad.onmousedown = e => { start = e.screenX; if (e.button) e.preventDefault() };
pad.onmouseup = e => report('drag', e.screenX - start);
pad.ondblclick = () => {
    timer = setInterval(() => pad.style.background = ++tick % 2 ? 'blue' : 'red', 90);
    report('animation', 'started');
};
onkeydown = e => { if (e.key == 'Escape') clearInterval(timer) };
</script>'''


class Page(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        self.send_response(200)
        self.send_header('Content-Type', 'text/html; charset=utf-8')
        self.end_headers()
        self.wfile.write(b'<title>SOS second tab</title>' if self.path == '/second' else PAGE)

    def do_POST(self):
        self.server.observed[self.path] = self.rfile.read(int(self.headers['Content-Length'])).decode()
        self.send_response(204)
        self.end_headers()


def until(read, expected, timeout=6):
    deadline = time.monotonic() + timeout
    while True:
        value = read()
        if expected(value):
            return value
        if time.monotonic() >= deadline:
            raise AssertionError(f'Last observation: {value!r}')
        time.sleep(0.08)


def exercise(process, runtime, server, width, height):
    def rpc(method, **params):
        message = {'jsonrpc': '2.0', 'method': method, 'params': params}
        if method != 'notifications/initialized':
            message['id'] = 1
        process.stdin.write(json.dumps(message) + '\n')
        process.stdin.flush()
        if 'id' in message:
            assert select.select([process.stdout], [], [], 15)[0], message
            return json.loads(process.stdout.readline())['result']

    def call(name, error=False, **args):
        response = rpc('tools/call', name=name, arguments=args)
        result = response.get('structuredContent')
        assert result is not None and (error is None or response['isError'] == error), (name, result or response['content'][-1])
        if args.get('screenshot') or name == 'screenshot':
            image = response['content'][0]
            assert image['type'] == 'image' and base64.b64decode(image['data']).startswith(b'\x89PNG\r\n\x1a\n')
        return result

    def observed(key, expected):
        until(lambda: server.observed.copy(), lambda values: values.get('/' + key) == str(expected))

    def active():
        return call('status')['activeWindow'] or {}

    def titled(title):
        return until(active, lambda window: title in window.get('title', ''), 25)

    def geometry(window):
        # wmctrl and xdotool add the window frame offsets twice under XFWM.
        result = subprocess.check_output(['xwininfo', '-id', str(window['id'])],
                                         env=dict(env, LC_ALL='C'), text=True, timeout=3)
        actual = tuple(int(re.search(key + r':\s+(-?\d+)', result)[1]) for key in
                       ('Absolute upper-left X', 'Absolute upper-left Y', 'Width', 'Height'))
        reported = active()
        assert actual == tuple(reported[key] for key in ('x', 'y', 'width', 'height')), (reported, actual)
        return actual

    rpc('initialize', protocolVersion='2025-11-25', capabilities={}, clientInfo={'name': 'test', 'version': '1'})
    rpc('notifications/initialized')
    env = dict(os.environ, DISPLAY=':' + (runtime / 'display').read_text().strip(), XAUTHORITY=str(runtime / 'Xauthority'))
    url = f'http://127.0.0.1:{server.server_port}'
    until(active, bool, 12)  # Wait for the window manager and startup terminal before launching Firefox.
    status = call('launch', url=url + '/')
    assert (status['width'], status['height']) == (width, height)
    browser = titled('SOS input fixture')
    call('wait', condition='stable', stableMs=300, timeoutMs=12000, screenshot=True)
    x, y, w, h = geometry(browser)
    edit = dict(x=x + w // 4, y=y + h // 2)
    pad = dict(x=x + 3 * w // 4, y=y + 2 * h // 5)
    choose = dict(x=pad['x'], y=y + 4 * h // 5)
    click = dict(button=1, count=1)
    previous = 'déjà copié'
    text = 'Où est l’été ? « À Paris ! »\nCrème brûlée, cœur, 42 €\nΚαλημέρα 世界\n' * 10
    result = call('actions', actions=[{'move': edit}, {'click': {**edit, **click}},
                  {'clipboard': {'action': 'set', 'text': previous}}, {'type': 'Un café'}], screenshot=True)
    assert len(result['steps']) == 4 and result['click'] == edit and result['applicationSuccess'] == 'unknown'
    observed('text', 'Un café')
    call('actions', actions=[{'key': 'Ctrl+a'}, {'type': text}])
    observed('text', text)
    call('clipboard', action='paste')
    observed('text', text + previous)
    call('actions', actions=[{'key': 'Ctrl+a'}, {'clipboard': {'action': 'copy'}},
                             {'key': 'Ctrl+End'}, {'clipboard': {'action': 'paste'}}])
    observed('text', (text + previous) * 2)
    call('clipboard', action='clear')
    call('actions', actions=[{'key': key} for key in
         ('Tab', 'space', 'Tab', 'space', 'Tab', 'Down', 'Tab', 'Right')], waitForStableScreen=True, screenshot=True)
    for field, value in [('box', 'on'), ('radio', 'on'), ('choice', 'B'), ('slider', '11')]:
        observed(field, value)
    server.observed.clear()
    failed = call('actions', error=True, actions=[{'move': pad}, {'key': 'InvalidKey'}, {'type': 'unreachable'}])
    assert failed['failedStep'] == 2 and len(failed['steps']) == 1 and call('status')['pointer'] == pad
    observed('hover', 'pad')
    call('drag', **pad, toX=pad['x'] + 100, toY=pad['y'])
    observed('drag', 100)
    for steps in (-1, 1):
        call('scroll', **pad, steps=steps)
        observed('wheel', steps)
    for button in (2, 3):
        call('click', **pad, button=button, count=1)
        observed('button', button - 1)
    call('click', **pad, button=1, count=2)
    observed('animation', 'started')
    assert call('wait', condition='change', timeoutMs=3000)['visualChanged']
    assert 'Timed out' in call('wait', error=True, condition='stable', stableMs=500, timeoutMs=800)['error']
    assert call('key', chord='Escape', waitForStableScreen=True)['wait'] == 'stable'
    # The panel clock can advance during a quiet interval.
    until(lambda: call('wait', error=None, condition='change', timeoutMs=150),
          lambda reply: 'Timed out' in reply.get('error', ''))
    call('key', chord='Ctrl+t')
    until(active, lambda item: item.get('id') == browser['id'] and item['title'] != browser['title'])
    call('actions', actions=[{'key': 'Ctrl+l'}, {'type': url + '/second'}, {'key': 'Return'}])
    titled('SOS second tab')
    call('key', chord='Ctrl+w')
    titled('SOS input fixture')

    # Check the whole native dialog, including its Cancel/Open action area, not just its title bar.
    call('click', **choose, **click)
    dialog = until(active, lambda item: item and item['id'] != browser['id'] and
                   ('Upload' in item['title'] or 'Open' in item['title']))
    call('wait', condition='stable', stableMs=200, screenshot=True)
    left, top, dw, dh = geometry(dialog)
    desktop = subprocess.check_output(['wmctrl', '-d'], env=env, text=True, timeout=3)
    area = next(line for line in desktop.splitlines() if '*' in line).split('WA:')[1].split()
    ax, ay = map(int, area[0].split(','))
    aw, ah = map(int, area[1].split('x'))
    assert ax <= left < left + dw <= ax + aw and ay <= top < top + dh <= ay + ah, (dialog, area)
    # Cancel sits immediately to the left of Open in this GTK theme.
    call('click', x=left + dw - 140, y=top + dh - 23, waitForStableScreen=True, **click)
    observed('picker', 'cancel')
    until(active, lambda item: item.get('id') == browser['id'])


def main():
    binaries = Path(sys.argv[1]).absolute()
    for width, height in ((1440, 900), (1280, 960)):
        with tempfile.TemporaryDirectory(dir=binaries.parent) as temp, ThreadingHTTPServer(('127.0.0.1', 0), Page) as server:
            runtime = Path(temp)
            server.observed = {}
            threading.Thread(target=server.serve_forever, daemon=True).start()
            cmd = ['dbus-run-session', '--', 'bash', binaries / 'sos-desktop.sh', runtime, binaries / 'sos-desktop-mcp']
            if width != 1440:
                cmd.append(f'{width}x{height}')
            env = {'PATH': os.environ['PATH'], 'HOME': temp, 'LANG': 'C.UTF-8'}
            with subprocess.Popen(cmd, cwd=runtime, env=env,
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                                  start_new_session=True, text=True, encoding='utf-8') as process:
                try:
                    exercise(process, runtime, server, width, height)
                finally:
                    os.killpg(process.pid, signal.SIGKILL)
                    server.shutdown()


if __name__ == '__main__':
    main()
