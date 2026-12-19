"""Select CI suites for a Git tree diff. Unknown inputs get the full run."""

import json
import os
import subprocess
import sys


WEB = {'web', 'live', 'docker'}
HOST = {'native', 'macos', 'tui'} | WEB
ALL = HOST | {'kubernetes'}


def checks(path):
    if path.startswith(('docs/', 'integrations/mobile/')) or path.endswith('.md'):
        return set()
    if path == '.github/workflows/mobile-ci.yml':
        return set()
    if path == 'deployment/k8s/daemon/launch.py':
        return {'native', 'kubernetes'}
    if path == 'Makefile' or path.startswith(('deployment/k8s/', '.github/actions/k8s-smoke/')):
        return {'kubernetes'}
    if path.startswith('tests/'):
        return HOST if path in ('tests/session_fixture.cpp', 'tests/CMakeLists.txt') else {'native', 'macos'}
    if path.startswith('src/web/'):
        return WEB | {'macos', 'kubernetes'}
    if path.startswith(('integrations/web/tests/browser_test_', 'integrations/web/tests/test_')):
        return {'web'}
    if path == 'scripts/bind_web_image.py':
        return {'web'}
    if path.startswith('integrations/web/tests/'):
        return WEB
    if path == 'integrations/web/frontend/src/walkthrough/viewer.js':
        return WEB | {'tui', 'macos', 'kubernetes'}
    if path.startswith(('integrations/web/frontend/', 'integrations/web/Dockerfile')):
        return WEB | {'kubernetes'}
    if path == 'integrations/web/src/sos_web/design_tokens.py':
        return WEB | {'macos', 'kubernetes'}
    if path.startswith('integrations/web/'):
        return WEB | {'macos'}
    if path.startswith('integrations/tui/tests/') or path == 'integrations/tui/run_tests.py':
        return {'tui'}
    if path.startswith('integrations/tui/src/sos_tui/'):
        module = os.path.basename(path)
        if module in ('__init__.py', 'client.py', 'daemon_startup.py', 'daemon_targets.py', 'visual_tokens.py'):
            return WEB | {'tui', 'macos', 'kubernetes'}
        if module == 'updates.py':
            return WEB | {'tui', 'macos'}
        if module in ('config.py', 'app.py'):
            return {'tui', 'macos', 'web'}
        return {'tui', 'macos'}
    if path.startswith('integrations/voice/') and path != 'integrations/voice/catalog/whisper.json':
        return {'tui', 'macos'}
    if path in ('scripts/install.sh.in', 'scripts/test_installer.py'):
        return {'tui'}
    return ALL


def select(base):
    if not base:
        return ALL
    try:
        # Include both sides of renames, even when moving code into docs/.
        diff = subprocess.check_output(['git', 'diff', '--name-only', '--no-renames', '-z', base, 'HEAD'])
    except subprocess.CalledProcessError:
        print('::warning::Cannot compare commits; running all checks', file=sys.stderr)
        return ALL
    selected = set()
    for path in os.fsdecode(diff).split('\0'):
        if path:
            selected.update(checks(path))
    return selected


if __name__ == '__main__':
    selected = select(sys.argv[1])
    suites = sorted(selected & (WEB | {'tui'}))
    print(f'linux={json.dumps(bool(suites) or "native" in selected)}')
    print(f'suites={json.dumps(suites)}')
    for job in ('native', 'macos', 'kubernetes'):
        print(f'{job}={json.dumps(job in selected)}')
