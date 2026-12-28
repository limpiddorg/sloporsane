"""One-shot helpers for the native launcher's bounded update control channel."""
import json
import os
from pathlib import Path
import sys
import uuid

from sos_tui.updates import INSTALL_URL, latest_update, stable_version

# Release gate: enable only after the public installer serves protocol 1 and a
# real upgrade of the shipped web bundle has passed end to end on supported hosts.
WEB_UPDATES_VERIFIED = False

def clean_environment():
    environment = dict(os.environ)
    for name in ('LD_LIBRARY_PATH', 'DYLD_LIBRARY_PATH'):
        original = environment.pop(name + '_ORIG', None)
        environment.pop(name, None)
        if original is not None:
            environment[name] = original
    environment['PYINSTALLER_RESET_ENVIRONMENT'] = '1'
    return environment


def check(config):
    version = latest_update(config['version'])
    state = Path(config['state'])
    temporary = state / 'offer.tmp'
    temporary.write_text(json.dumps({
        'available': 'v' + version.removeprefix('v') if version else '',
        'offerId': uuid.uuid4().hex if version and WEB_UPDATES_VERIFIED else '',
    }))
    temporary.replace(state / 'offer.json')


# This process is Bash, not sos/sosd, when the installer stops applications.
# Only host-owned positional arguments reach the script, never browser commands.
HANDOFF = r'''set -eu
version=$1
url=$2
state=$3
workspace=$4
socket=$5
port=$6
launcher=$7
phase() { printf '%s\n' "$1" > "$state/phase.tmp"; mv "$state/phase.tmp" "$state/phase"; }
failed() { phase failed; printf '\nUpdate failed. Previous application files have been retained.\n' >&2; }
trap failed EXIT
trap 'exit 1' HUP INT TERM
phase downloading
curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' --connect-timeout 15 --max-time 60 "$url" --output "$state/install.sh"
grep -qx '# SOS_WEB_UPDATE_PROTOCOL=1' "$state/install.sh" || {
  printf 'This release does not support safe web updates.\n' >&2; exit 1;
}
/bin/bash "$state/install.sh" --yes --expected-version "$version" --web --status-directory "$state"
phase restarting
cd "$workspace"
export PYINSTALLER_RESET_ENVIRONMENT=1
exec "$launcher" web --port "$port" --socket "$socket" --workspace "$workspace" --update-state "$state"
'''


def install(config):
    if not WEB_UPDATES_VERIFIED:
        raise ValueError('Web updates are not enabled for this release')
    offer = json.loads((Path(config['state']) / 'offer.json').read_text())
    version = offer.get('available')
    if stable_version(version) is None or stable_version(config['version']) is None or stable_version(version) <= stable_version(config['version']):
        raise ValueError('No newer stable release was offered')
    os.execve('/bin/bash', ['bash', '-c', HANDOFF, 'sos-web-update', version, INSTALL_URL,
                          config['state'], config['workspace'], config['socket'], str(config['port']),
                          str(Path.home() / '.local/bin/sos')], clean_environment())


def main(arguments):
    if len(arguments) != 2 or arguments[0] not in ('check', 'install'):
        raise ValueError('Expected an internal update operation and private configuration')
    config = json.loads(Path(arguments[1]).read_text())
    try:
        (check if arguments[0] == 'check' else install)(config)
    except Exception:
        if arguments[0] == 'install':
            (Path(config['state']) / 'phase').write_text('failed\n')
        raise


if __name__ == '__main__':
    main(sys.argv[1:])
