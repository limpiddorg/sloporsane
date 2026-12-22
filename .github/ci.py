"""Select CI suites for a Git tree diff. Unknown inputs get the full run."""

import json
import os
import subprocess
import sys


WEB = {'web', 'live', 'docker'}
ALL = {'native', 'macos', 'mac_app', 'tui'} | WEB
MAC_RESOURCES = {
    'integrations/mobile/src/androidMain/res/drawable-nodpi/sos_buoy.png',
    'integrations/mobile/src/commonMain/composeResources/font/dm_sans.ttf',
    'integrations/mobile/src/commonMain/composeResources/font/dm_sans_italic.ttf',
    'integrations/mobile/src/commonMain/composeResources/files/dm-sans-OFL.txt',
}


def checks(path):
    if path in MAC_RESOURCES:
        return {'mac_app'}
    if path.startswith(('docs/', 'integrations/mobile/')) or path.endswith('.md'):
        return set()
    if path.startswith(('integrations/macos/', '.github/actions/mac-app/')):
        return {'mac_app'}
    if path == '.github/workflows/mobile-ci.yml':
        return set()
    if path == 'deployment/k8s/daemon/launch.py':
        return {'native'}
    if path == 'Makefile' or path.startswith(('deployment/k8s/', '.github/actions/k8s-smoke/')):
        return set()
    if path == 'tests/fixtures/mcp_stdio.py':
        return {'native', 'macos', 'mac_app'}
    if path.startswith('tests/'):
        return ALL if path in ('tests/session_fixture.cpp', 'tests/CMakeLists.txt') else {'native', 'macos'}
    if path.startswith('src/web/'):
        return WEB | {'macos'}
    if path.startswith(('integrations/web/tests/browser_test_', 'integrations/web/tests/test_')):
        return {'web'}
    if path == 'scripts/bind_web_image.py':
        return {'web'}
    if path.startswith('integrations/web/tests/'):
        return WEB
    if path == 'integrations/web/frontend/src/walkthrough/viewer.js':
        return WEB | {'tui', 'macos', 'mac_app'}
    if path.startswith('integrations/web/frontend/src/assets/'):
        return WEB | {'mac_app'}
    if path.startswith(('integrations/web/frontend/', 'integrations/web/Dockerfile')):
        return WEB
    if path.startswith('integrations/web/'):
        return WEB | {'macos'}
    if path.startswith('integrations/tui/tests/') or path == 'integrations/tui/run_tests.py':
        return {'tui'}
    if path.startswith('integrations/tui/src/sos_tui/'):
        module = os.path.basename(path)
        if module == 'daemon_startup.py':
            return WEB | {'tui', 'macos', 'mac_app'}
        if module in ('__init__.py', 'client.py', 'daemon_targets.py', 'visual_tokens.py', 'updates.py'):
            return WEB | {'tui', 'macos'}
        if module in ('config.py', 'app.py'):
            return {'tui', 'macos', 'web'}
        return {'tui', 'macos'}
    if path.startswith('integrations/voice/') and path != 'integrations/voice/catalog/whisper.json':
        return {'tui', 'macos', 'mac_app'}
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


def integration_jobs(selected):
    jobs = [{'suite': suite} for suite in sorted(selected & WEB)]
    for check, suite, count in (('web', 'browser', 3), ('tui', 'tui', 3)):
        if check in selected:
            jobs.extend({'suite': suite, 'shard': f'{i}/{count}'} for i in range(1, count + 1))
    return jobs


def release_suites():
    # Both hosts run the full suite. Only the separate Docker job needs an image.
    return integration_jobs(ALL - {'docker'})


if __name__ == '__main__':
    if sys.argv[1] == '--release':
        print(f'suites={json.dumps(release_suites())}')
        sys.exit(0)
    selected = select(sys.argv[1])
    suites = integration_jobs(selected)
    print(f'linux={json.dumps(bool(suites) or "native" in selected)}')
    print(f'suites={json.dumps(suites)}')
    print(f'design={json.dumps("live" in selected)}')
    for job in ('native', 'macos', 'mac_app'):
        print(f'{job}={json.dumps(job in selected)}')
