import subprocess
import unittest
from unittest.mock import patch

import ci


class ChecksTest(unittest.TestCase):
    def test_isolated_changes(self):
        for path, expected in (
            ('docs/images/banner.svg', set()),
            ('README.md', set()),
            ('integrations/mobile/build.gradle.kts', set()),
            ('integrations/tui/tests/test_chat.py', {'tui'}),
            ('integrations/tui/src/sos_tui/chat.py', {'tui', 'macos'}),
            ('integrations/web/tests/browser_live.py', ci.WEB),
            ('integrations/web/tests/browser_test_protocol.py', {'web'}),
            ('integrations/web/frontend/src/App.svelte', ci.WEB),
            ('deployment/k8s/chart/Chart.yaml', set()),
            ('deployment/k8s/daemon/launch.py', {'native'}),
            ('.github/actions/k8s-smoke/action.yml', set()),
            ('Makefile', set()),
            ('tests/transport_test.cpp', {'native', 'macos'}),
        ):
            with self.subTest(path=path):
                self.assertEqual(ci.checks(path), expected)

    def test_shared_inputs(self):
        for path in ('src/daemon/main.cpp', 'CMakeLists.txt', '.github/workflows/ci.yml', 'unknown'):
            self.assertEqual(ci.checks(path), ci.ALL)
        for path in ('integrations/tui/src/sos_tui/client.py', 'integrations/tui/src/sos_tui/visual_tokens.py',
                     'integrations/web/frontend/src/walkthrough/viewer.js'):
            self.assertEqual(ci.checks(path), ci.WEB | {'tui', 'macos'})
        self.assertEqual(ci.checks('tests/session_fixture.cpp'), ci.ALL)

    @patch('ci.subprocess.check_output')
    def test_combines_changes_including_renames(self, diff):
        diff.return_value = b'integrations/tui/tests/old name.py\0docs/new name.md\0tests/transport_test.cpp\0'
        self.assertEqual(ci.select('base'), {'tui', 'native', 'macos'})
        self.assertIn('--no-renames', diff.call_args.args[0])

    @patch('ci.subprocess.check_output')
    def test_missing_base_or_failed_diff_runs_everything(self, diff):
        self.assertEqual(ci.select(''), ci.ALL)
        diff.side_effect = subprocess.CalledProcessError(1, 'git diff')
        with patch('sys.stderr'):
            self.assertEqual(ci.select('missing'), ci.ALL)
