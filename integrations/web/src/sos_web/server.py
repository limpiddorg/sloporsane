"""Dispatch the Docker web launcher to the bundled native transport, then exit Python."""

import argparse
import os
import sys
from pathlib import Path

from sos_tui.daemon_startup import BUNDLED_DAEMON

BUNDLED_NATIVE = Path(__file__).parent / 'bin' / 'sos-web-native'
IMAGE_FILE = Path(__file__).parent / 'WEB_IMAGE'


def port_number(value):
    try:
        port = int(value)
    except ValueError:
        raise argparse.ArgumentTypeError('Port must be an integer from 1 to 65535.') from None
    if not 1 <= port <= 65535:
        raise argparse.ArgumentTypeError('Port must be an integer from 1 to 65535.')
    return port


def main(argv=None):
    parser = argparse.ArgumentParser(description='Run the SOS web container with the shared local sosd. Requires a local Docker engine.')
    parser.add_argument('--port', type=port_number, help='Require this loopback port (default: first available from 8000 to 8099)')
    parser.add_argument('--no-open', action='store_true', help='Do not open the browser automatically')
    parser.add_argument('--socket', default='/tmp/sosd.sock', help='Shared sosd Unix socket on the host')
    parser.add_argument('--workspace', type=Path, default=Path.cwd(), help='Host launch workspace')
    parser.add_argument('--image', help='Explicit image override for development; releases use their pinned GHCR digest')
    parser.add_argument('--update-state', type=Path, help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    image = args.image
    if not image:
        image = IMAGE_FILE.read_text().strip() if IMAGE_FILE.is_file() else ''
        if '@sha256:' not in image:
            parser.error('This build has no published web image. Build a local image and pass --image, or install a published release.')
    binary = Path(os.environ.get('SOS_WEB_NATIVE', BUNDLED_NATIVE)).resolve()
    if not binary.is_file() or not os.access(binary, os.X_OK):
        parser.error('The native web transport is missing. Rebuild the SOS distribution; source development can set SOS_WEB_NATIVE.')
    try:
        workspace = args.workspace.resolve(strict=True)
        if not workspace.is_dir():
            raise ValueError('Workspace must be a directory.')
    except (OSError, ValueError) as error:
        parser.error(str(error))
    command = [str(binary), 'launch', '--image', image]
    if args.port is not None:
        command.extend(['--port', str(args.port)])
    command.extend(['--socket', str(Path(args.socket).absolute()), '--workspace', str(workspace),
                    '--daemon', str(BUNDLED_DAEMON.resolve())])
    if not args.no_open and not args.update_state and sys.stdin.isatty() and sys.stdout.isatty():
        command.extend(['--open-browser', 'true'])
    from sos_tui.updates import VERSION, stable_version
    from sos_web.updates import WEB_UPDATES_VERIFIED
    if getattr(sys, 'frozen', False) and stable_version(VERSION) is not None and not args.image:
        command.extend(['--version', 'v' + VERSION.removeprefix('v')])
        # Discovery is read-only. The release gate still controls installation and restart.
        command.extend(['--update-helper', sys.executable])
        if args.update_state and WEB_UPDATES_VERIFIED:
            command.extend(['--update-state', str(args.update_state.resolve(strict=True))])
    os.execv(str(binary), command)
