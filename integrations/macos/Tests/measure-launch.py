"""Measure a Release SOS.app built with SWIFT_ACTIVE_COMPILATION_CONDITIONS=SOS_MEASURE
and PRODUCT_BUNDLE_IDENTIFIER=org.limpidd.sos.mac.measure. Run in a logged-in Mac
session and leave the test window in front. Warm launches reuse the same stores
and OS caches, not a running daemon. The first run does not flush system caches.
"""

import argparse
import ctypes as c
import os
from pathlib import Path
import plistlib
import select
import signal
import statistics
import subprocess
import tempfile
import time


BUILD = Path(__file__).resolve().parents[3] / 'build-ai'
PROC = c.CDLL('/usr/lib/libproc.dylib', use_errno=True)


class Usage(c.Structure):
    # Darwin <sys/resource.h>, rusage_info_v0. CPU times are Mach ticks, not ns.
    _fields_ = [('uuid', c.c_uint8 * 16)] + [(key, c.c_uint64) for key in (
        'user', 'system', 'package_idle', 'interrupts', 'pageins', 'wired',
        'resident', 'footprint', 'start', 'exit')]


def usage(pid):
    result = Usage()
    if PROC.proc_pid_rusage(pid, 0, c.byref(result)) != 0:
        raise OSError(c.get_errno(), f'Cannot sample PID {pid}')
    return result


def daemon_pid(parent, helper):
    # Look only at this launch's children, never at process names or an existing SOS.
    children = (c.c_int * 16)()
    count = PROC.proc_listchildpids(parent, children, c.sizeof(children))
    path = c.create_string_buffer(4096)
    for pid in children[:max(0, count)]:
        if PROC.proc_pidpath(pid, path, len(path)) > 0 and os.fsdecode(path.value) == str(helper):
            return pid
    raise RuntimeError('No bundled sosd child for this launch')


def expect(app, event):
    if not select.select([app.stdout], [], [], 20)[0] or os.read(app.stdout.fileno(), 4096).strip() != event:
        raise RuntimeError(f'Missing {event.decode()} from SOS. Check the SOS_MEASURE build and window visibility.')


def report(processes, before, elapsed):
    after = [usage(pid) for _, pid in processes]
    numer_denom = (c.c_uint32 * 2)()
    if PROC.mach_timebase_info(numer_denom) != 0:
        raise RuntimeError('Cannot read the Mach clock rate')
    numer, denom = numer_denom
    for (name, _), a, b in zip(processes, before, after):
        if a.start and a.start != b.start:
            raise RuntimeError(f'{name} restarted while idle')
        cpu = (b.user + b.system - a.user - a.system) * numer / denom / 1e9
        print(f'  {name:4} RSS={b.resident / 2**20:.2f}MiB footprint={b.footprint / 2**20:.2f}MiB '
              f'CPU={100 * cpu / elapsed:.3f}% ({cpu * 1000:.2f}ms) '
              f'interruptWakeups={b.interrupts - a.interrupts} packageIdleWakeups={b.package_idle - a.package_idle}',
              flush=True)


def idle(label, processes, seconds):
    time.sleep(2)  # Exclude window transitions and initial catalog updates.
    before = [usage(pid) for _, pid in processes]
    start = time.monotonic()
    time.sleep(seconds)
    elapsed = time.monotonic() - start
    print(f'{label} idle ({elapsed:.2f}s):')
    report(processes, before, elapsed)


def launch(contents, home, env, label, seconds):
    socket = home / 's'
    command = [contents / 'MacOS/SOS', '-ApplePersistenceIgnoreState', 'YES', '--socket', socket]
    start = time.monotonic()
    with subprocess.Popen(command, cwd=home, env=env, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE) as app:
        try:
            expect(app, b'READY')
            elapsed = time.monotonic() - start
            daemon = daemon_pid(app.pid, contents / 'Helpers/sosd')
            if not socket.is_socket():
                raise RuntimeError('Missing isolated daemon socket')
            print(f'{label}: ready={elapsed * 1000:.2f}ms SOS={app.pid} sosd={daemon}')
            processes = [('SOS', app.pid), ('sosd', daemon)]
            report(processes, [Usage(), Usage()], elapsed)
            if seconds:
                idle('Window', processes, seconds)
                app.send_signal(signal.SIGUSR1)
                expect(app, b'MENU')
                idle('Menu only', processes, seconds)
        finally:
            app.terminate()
            try:
                app.wait(timeout=5)
            except subprocess.TimeoutExpired:
                app.kill()
            # sosd owns its exit on last disconnect. Never signal an unrelated daemon.
            deadline = time.monotonic() + 10
            while socket.exists():
                if time.monotonic() >= deadline:
                    raise RuntimeError('Isolated sosd did not remove its socket')
                time.sleep(.02)
    return elapsed * 1000


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('app', type=Path, help='path to the Release SOS.app')
    parser.add_argument('--warm', type=int, default=5, help='warm launches (default: 5)')
    parser.add_argument('--idle', type=int, default=30, help='seconds per idle state (default: 30)')
    args = parser.parse_args()
    if min(args.warm, args.idle) < 1:
        parser.error('--warm and --idle must be positive')
    contents = args.app.resolve() / 'Contents'
    with (contents / 'Info.plist').open('rb') as file:
        if plistlib.load(file)['CFBundleIdentifier'] != 'org.limpidd.sos.mac.measure':
            parser.error('Use the separate org.limpidd.sos.mac.measure bundle to isolate macOS preferences')
    with tempfile.TemporaryDirectory(prefix='m', dir=BUILD) as tmp:
        home = Path(tmp)
        if len(os.fsencode(home / 's')) >= 104:
            parser.error('Checkout path too long for a private macOS Unix socket under build-ai/')
        folder = home / 'workspace'
        folder.mkdir()
        env = {'HOME': tmp, 'CFFIXED_USER_HOME': tmp, 'TMPDIR': tmp, 'PATH': '/usr/bin:/bin:/usr/sbin:/sbin',
               'GIT_CEILING_DIRECTORIES': tmp, 'SOS_MEASURE_FOLDER': str(folder)}
        for name in ('state', 'data', 'cache', 'config'):
            env[f'XDG_{name.upper()}_HOME'] = str(home / name)
        launch(contents, home, env, 'First', 0)
        warm = [launch(contents, home, env, f'Warm {n}', args.idle if n == args.warm else 0)
                for n in range(1, args.warm + 1)]
        print(f'Warm median: {statistics.median(warm):.2f}ms')


if __name__ == '__main__':
    main()
