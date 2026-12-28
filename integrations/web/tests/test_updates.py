"""Offline host handoff tests; downloads and restarts never leave build-ai."""
import json
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch

from sos_web import updates

ROOT = Path(__file__).resolve().parents[3]


class WebUpdatesTest(unittest.TestCase):
    def setUp(self):
        self.folder = Path(self.enterContext(tempfile.TemporaryDirectory(dir=ROOT / 'build-ai')))
        self.config = {'version': 'v1.0.0', 'state': str(self.folder), 'workspace': str(self.folder), 'port': 9876, 'socket': 'socket with spaces'}

    def test_dev_does_not_discover_and_offer_has_host_identity(self):
        with patch('sos_tui.updates.build_opener') as opener:
            updates.check(dict(self.config, version='dev'))
            opener.assert_not_called()
        self.assertEqual(json.loads((self.folder / 'offer.json').read_text())['available'], '')
        with patch.object(updates, 'WEB_UPDATES_VERIFIED', True), patch.object(updates, 'latest_update', return_value='1.0.1'):
            updates.check(self.config)
        offer = json.loads((self.folder / 'offer.json').read_text())
        self.assertEqual(offer['available'], 'v1.0.1')
        self.assertEqual(len(offer['offerId']), 32)

    def test_install_uses_fixed_url_and_host_owned_arguments(self):
        (self.folder / 'offer.json').write_text(json.dumps({'available': 'v1.0.1'}))
        with patch.object(updates, 'WEB_UPDATES_VERIFIED', True), patch.object(updates.os, 'execve') as execute, patch.dict(os.environ, LD_LIBRARY_PATH='/old', LD_LIBRARY_PATH_ORIG='/system'):
            updates.install(self.config)
        binary, args, environment = execute.call_args.args
        self.assertEqual(binary, '/bin/bash')
        self.assertEqual(args[4:10], ['v1.0.1', updates.INSTALL_URL, str(self.folder), str(self.folder), 'socket with spaces', '9876'])
        self.assertEqual(environment['LD_LIBRARY_PATH'], '/system')
        self.assertEqual(environment['PYINSTALLER_RESET_ENVIRONMENT'], '1')
        (self.folder / 'offer.json').write_text(json.dumps({'available': 'v0.9.9'}))
        with self.assertRaises(ValueError):
            updates.install(self.config)

    def test_unverified_installer_can_report_a_release_but_never_offer_installation(self):
        (self.folder / 'offer.json').write_text(json.dumps({'available': 'v1.0.1', 'offerId': 'stale'}))
        with patch.object(updates, 'latest_update', return_value='v1.0.2') as discover, patch.object(updates.os, 'execve') as execute:
            updates.check(self.config)
            discover.assert_called_once_with('v1.0.0')
            self.assertEqual(json.loads((self.folder / 'offer.json').read_text()), {'available': 'v1.0.2', 'offerId': ''})
            with self.assertRaisesRegex(ValueError, 'not enabled'):
                updates.install(self.config)
            execute.assert_not_called()

    def test_successful_handoff_and_failed_or_legacy_installer(self):
        for status, legacy in [(0, False), (7, False), (1, True)]:
            with self.subTest(status=status, legacy=legacy):
                source = self.folder / 'source.sh'
                source.write_text('#!/bin/bash\n' + ('' if legacy else '# SOS_WEB_UPDATE_PROTOCOL=1\n') + f'exit {status}\n')
                curl = self.folder / 'curl'
                curl.write_text('#!/bin/bash\nwhile [[ "$#" -gt 0 ]]; do\nif [[ "$1" == --output ]]; then cp "$TEST_INSTALLER" "$2"; exit; fi\nshift\ndone\nexit 8\n')
                curl.chmod(0o700)
                launcher = self.folder / 'new sos'
                launcher.write_text('#!/bin/bash\nprintf "%s\\n" "$PWD" "$@" "$PYINSTALLER_RESET_ENVIRONMENT" > "$TEST_RESULT"\n')
                launcher.chmod(0o700)
                result = self.folder / 'result'
                result.unlink(missing_ok=True)
                env = dict(os.environ, PATH=f'{self.folder}:/usr/bin:/bin', TEST_INSTALLER=str(source), TEST_RESULT=str(result))
                command = ['/bin/bash', '-c', updates.HANDOFF, 'sos-web-update', 'v1.0.1', updates.INSTALL_URL,
                           str(self.folder), str(self.folder), 'socket with spaces', '9876', str(launcher)]
                process = subprocess.run(command, env=env, capture_output=True, text=True, timeout=10)
                self.assertEqual(process.returncode, status, process.stderr)
                if status == 0:
                    self.assertEqual(result.read_text().splitlines(), [str(self.folder), 'web', '--port', '9876', '--socket', 'socket with spaces',
                                                                      '--workspace', str(self.folder), '--update-state', str(self.folder), '1'])
                    self.assertEqual((self.folder / 'phase').read_text().strip(), 'restarting')
                else:
                    self.assertFalse(result.exists())
                    self.assertEqual((self.folder / 'phase').read_text().strip(), 'failed')
