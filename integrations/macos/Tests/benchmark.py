"""Run the optimized native reader workloads without xcodebuild, a GUI or an account."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import time


MAC = Path(__file__).resolve().parents[1]
ROOT = MAC.parents[1]
BUILD = ROOT / 'build-ai/macos'
HELPERS = BUILD / 'runtime/Helpers'


class Provider(BaseHTTPRequestHandler):
    def do_POST(self):
        if self.path != '/chat/completions':
            return self.send_error(404)
        self.rfile.read(int(self.headers['Content-Length']))
        body = json.dumps({'choices': [{'message': {'role': 'assistant', 'content': 'Fixture answer'},
                                        'finish_reason': 'stop'}]}).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_):
        pass


def sessions(binary, home, env):
    with ThreadingHTTPServer(('127.0.0.1', 0), Provider) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        config = home / 'config/sos/config.json'
        config.parent.mkdir(parents=True)
        provider = {'name': 'Fixture', 'base_url': f'http://127.0.0.1:{server.server_port}'}
        config.write_text(json.dumps({'provider': 'custom-test', 'model': 'mock', 'reasoning': 'none',
                                      'custom_providers': {'custom-test': provider}}))
        config.chmod(0o600)
        with subprocess.Popen([HELPERS / 'sosd', 's'], cwd=home, env=env, stdin=subprocess.DEVNULL,
                              stdout=subprocess.DEVNULL) as daemon:
            try:
                deadline = time.monotonic() + 10
                while not (home / 's').is_socket():
                    if daemon.poll() is not None or time.monotonic() >= deadline:
                        raise RuntimeError('No benchmark daemon socket')
                    time.sleep(.01)
                subprocess.run([binary, 'sessions', str(daemon.pid)], cwd=home, env=env, check=True, timeout=90)
                if daemon.wait(timeout=10) != 0:
                    raise RuntimeError('Benchmark daemon did not exit cleanly')
            finally:
                if daemon.poll() is None:
                    daemon.kill()
                server.shutdown()


def main():
    workloads = ('sessions', 'history', 'diff', 'flows')
    selected = sys.argv[1:] or workloads
    if not set(selected).issubset(workloads):
        sys.exit('Usage: benchmark.py [sessions] [history] [diff] [flows]')

    def output(*args):
        return subprocess.check_output(args, cwd=ROOT, text=True, stderr=subprocess.STDOUT).strip()

    print(output('sysctl', 'hw.model', 'machdep.cpu.brand_string', 'hw.memsize', 'hw.ncpu'))
    print(output('sw_vers'))
    print('Revision:', output('git', 'rev-parse', '--short', 'HEAD'),
          '(dirty)' if output('git', 'status', '--porcelain') else '(clean)')
    print(output('swiftc', '--version'), flush=True)
    BUILD.mkdir(parents=True, exist_ok=True)
    # Keep the absolute Unix socket path short, even with a deep DerivedData tree.
    with tempfile.TemporaryDirectory(prefix='p', dir=BUILD.parent) as tmp:
        home = Path(tmp)
        binary = home / 'benchmark'
        sources = sorted(p for p in (MAC / 'SOS').glob('*.swift') if p.stem not in {'SOSApp', 'UpdateCommands'})
        subprocess.run(['swiftc', '-swift-version', '6', '-O', '-whole-module-optimization',
                        '-target', 'arm64-apple-macosx15.0', '-module-cache-path', BUILD / 'benchmark-modules',
                        *sources, MAC / 'Tests/benchmark.swift', '-o', binary], check=True,
                       env={**os.environ, 'TMPDIR': tmp})
        env = {'HOME': tmp, 'TMPDIR': tmp, 'PATH': f'{HELPERS}:/usr/bin:/bin:/usr/sbin:/sbin'}
        for name in ('state', 'data', 'cache', 'config'):
            env[f'XDG_{name.upper()}_HOME'] = str(home / name)
        if 'sessions' in selected:
            subprocess.run([HELPERS / 'git', 'init', '--template=', '-q', 'workspace'], cwd=home, env=env, check=True)
            sessions(binary, home, env)
        for workload in workloads[1:]:
            if workload in selected:
                subprocess.run([binary, workload], cwd=home, env=env, check=True, timeout=90)


if __name__ == '__main__':
    main()
