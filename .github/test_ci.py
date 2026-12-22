import hashlib
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

import ci
from draft_checksums import checksums
from run_shard import shard


class DraftAssetsTest(unittest.TestCase):
    def setUp(self):
        build = Path('build-ai')
        build.mkdir(exist_ok=True)
        directory = tempfile.TemporaryDirectory(dir=build)
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.assets = ['sos-linux-x86_64.tar.gz', 'sos-macos-arm64.tar.gz', 'sos-android.apk', 'install.sh.in']
        for name in [*self.assets, 'distribution.md']:
            (self.root / name).write_bytes(name.encode())

    def verify(self, tag, mac_app):
        checksums(self.root, tag, mac_app)
        lines = (self.root / 'SHA256SUMS').read_text().splitlines()
        self.assertEqual(lines, [f'{hashlib.sha256(name.encode()).hexdigest()}  {name}' for name in self.assets])

    def test_without_signing_does_not_replace_the_cli_or_accept_an_unsigned_dmg(self):
        unsigned = self.root / 'sos-macos-arm64-unsigned.dmg'
        unsigned.touch()
        with self.assertRaises(ValueError):
            checksums(self.root, 'v1.0.0', False)
        unsigned.unlink()
        self.verify('v1.0.0', False)

    def test_stable_release_requires_both_dmg_and_appcast(self):
        for name in ['sos-macos-arm64.dmg', 'sos-macos-appcast.xml']:
            with self.assertRaises(ValueError):
                checksums(self.root, 'v1.0.0', True)
            self.assets.append(name)
            (self.root / name).write_bytes(name.encode())
        self.verify('v1.0.0', True)

    def test_prerelease_has_no_stable_update_feed(self):
        self.assets.append('sos-macos-arm64.dmg')
        (self.root / self.assets[-1]).write_bytes(self.assets[-1].encode())
        self.verify('v1.0.0-beta.1', True)


class ChecksTest(unittest.TestCase):
    def test_isolated_changes(self):
        for path, expected in (
            ('docs/images/banner.svg', set()),
            ('README.md', set()),
            ('integrations/mobile/build.gradle.kts', set()),
            ('integrations/macos/README.md', set()),
            ('integrations/macos/SOS/SOSApp.swift', {'mac_app'}),
            ('integrations/macos/SOS.xcodeproj/project.pbxproj', {'mac_app'}),
            ('integrations/macos/build-runtime.sh', {'mac_app'}),
            ('integrations/macos/package.sh', {'mac_app'}),
            ('integrations/web/frontend/src/assets/ascii-waves.webp', ci.WEB | {'mac_app'}),
            ('.github/actions/mac-app/action.yml', {'mac_app'}),
            ('integrations/mobile/src/commonMain/composeResources/font/dm_sans.ttf', {'mac_app'}),
            ('integrations/mobile/src/androidMain/res/drawable-nodpi/sos_buoy.png', {'mac_app'}),
            ('integrations/voice/terminal.cpp', {'tui', 'macos', 'mac_app'}),
            ('tests/fixtures/mcp_stdio.py', {'native', 'macos', 'mac_app'}),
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
        for path in ('integrations/tui/src/sos_tui/client.py', 'integrations/tui/src/sos_tui/visual_tokens.py'):
            self.assertEqual(ci.checks(path), ci.WEB | {'tui', 'macos'})
        for path in ('integrations/tui/src/sos_tui/daemon_startup.py', 'integrations/web/frontend/src/walkthrough/viewer.js'):
            self.assertEqual(ci.checks(path), ci.WEB | {'tui', 'macos', 'mac_app'})
        self.assertEqual(ci.checks('integrations/voice/catalog/whisper.json'), ci.ALL)
        self.assertEqual(ci.checks('tests/session_fixture.cpp'), ci.ALL)

    def test_integration_matrix_respects_path_selection(self):
        self.assertEqual(ci.integration_jobs({'native', 'macos', 'mac_app'}), [])
        for selected, expected in (({'tui'}, {'tui'}), ({'web'}, {'web', 'browser'}),
                                   (ci.ALL, {'web', 'browser', 'live', 'docker', 'tui'})):
            jobs = ci.integration_jobs(selected)
            self.assertEqual({job['suite'] for job in jobs}, expected)
            self.assertCountEqual([job['suite'] for job in jobs if 'shard' not in job], selected & ci.WEB)

    def test_release_hosts_run_every_shard_except_the_separate_docker_job(self):
        self.assertCountEqual(ci.release_suites() + [{'suite': 'docker'}], ci.integration_jobs(ci.ALL))

    def test_matrix_shards_cover_each_case_once_across_discovery_orders(self):
        tests = list(unittest.TestLoader().loadTestsFromTestCase(ChecksTest))
        for suite in ('tui', 'browser'):
            parts = [job['shard'] for job in ci.integration_jobs(ci.ALL) if job['suite'] == suite]
            self.assertGreater(len(parts), 1)
            combined = []
            for part in parts:
                tests.reverse()
                combined.extend(shard(unittest.TestSuite([unittest.TestSuite(tests)]), part))
            self.assertCountEqual(combined, tests)

    def test_invalid_or_empty_shards_fail(self):
        for part in ('0/3', '4/3', '2/3', ''):
            with self.subTest(part=part), self.assertRaises(ValueError):
                shard(unittest.TestSuite([self]), part)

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
