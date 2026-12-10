"""The web command execs native code; plain sos keeps its existing Textual dispatch."""

import argparse
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

from sos_web.server import main, port_number

ROOT = Path(__file__).resolve().parents[3]


class LauncherTest(unittest.TestCase):
    def test_unified_web_dispatch_does_not_load_textual(self):
        from sos_web.cli import main as launch
        with patch('sos_web.server.main') as serve:
            launch(['web', '--port', '9000'])
            serve.assert_called_once_with(['--port', '9000'])

    def test_port_validation(self):
        for value in ('0', '-1', '65536', 'abc', '8000.5'):
            with self.assertRaises(argparse.ArgumentTypeError):
                port_number(value)
        self.assertEqual(port_number('65535'), 65535)

    def test_web_exec_preserves_workspace_socket_and_selects_one_image(self):
        with tempfile.TemporaryDirectory(dir=ROOT / 'build-ai') as temporary:
            binary = Path(temporary) / 'native'
            binary.touch(mode=0o700)
            with patch.dict(os.environ, SOS_WEB_NATIVE=str(binary)), patch('os.execv') as execute:
                main(['--port', '8765', '--socket', '/tmp/test-sosd.sock', '--image', 'sos-web:test'])
            path, command = execute.call_args.args
            self.assertEqual(path, str(binary))
            self.assertEqual(command[:8], [str(binary), 'launch', '--image', 'sos-web:test', '--port', '8765', '--socket', '/tmp/test-sosd.sock'])
            self.assertEqual(command[8:10], ['--workspace', str(Path.cwd())])
            self.assertEqual(command[10], '--daemon')
            self.assertTrue(command[11].endswith('/sos_tui/bin/sosd'))

    def test_browser_opens_only_for_interactive_launches_without_opt_out(self):
        with tempfile.TemporaryDirectory(dir=ROOT / 'build-ai') as temporary:
            binary = Path(temporary) / 'native'
            binary.touch(mode=0o700)
            for stdin, stdout, extra, opens in ((True, True, [], True), (False, True, [], False),
                                                (True, False, [], False), (True, True, ['--no-open'], False),
                                                (True, True, ['--update-state', temporary], False)):
                with patch.dict(os.environ, SOS_WEB_NATIVE=str(binary)), patch('os.execv') as execute, \
                     patch('sys.stdin.isatty', return_value=stdin), patch('sys.stdout.isatty', return_value=stdout):
                    main(['--image', 'sos-web:test', *extra])
                command = execute.call_args.args[1]
                self.assertEqual('--open-browser' in command, opens)
                self.assertNotIn('--port', command)

    def test_missing_release_image_is_explicit_not_a_floating_latest(self):
        with patch('sos_web.server.IMAGE_FILE', ROOT / 'build-ai/nonexistent-image-reference'), patch('sys.stderr'):
            with self.assertRaises(SystemExit):
                main([])

    def test_published_digest_is_used_without_a_source_lookup(self):
        with tempfile.TemporaryDirectory(dir=ROOT / 'build-ai') as temporary:
            binary = Path(temporary) / 'native'
            binary.touch(mode=0o700)
            image = Path(temporary) / 'WEB_IMAGE'
            reference = 'ghcr.io/limpiddorg/sos-web@sha256:' + 'a' * 64
            image.write_text(reference + '\n')
            with patch('sos_web.server.IMAGE_FILE', image), patch.dict(os.environ, SOS_WEB_NATIVE=str(binary)), patch('os.execv') as execute:
                main([])
            self.assertEqual(execute.call_args.args[1][3], reference)

    def test_no_public_server_or_prototype_flags(self):
        for args in (['--preview'], ['--host', '0.0.0.0'], ['--public'], ['--command', 'run'], ['--port', '0']):
            with patch('sys.stderr'), self.assertRaises(SystemExit):
                main(args)

    def test_web_updates_remain_disabled_even_in_stable_packaged_releases(self):
        with tempfile.TemporaryDirectory(dir=ROOT / 'build-ai') as temporary:
            folder = Path(temporary)
            binary, image = folder / 'native', folder / 'WEB_IMAGE'
            binary.touch(mode=0o700)
            image.write_text('ghcr.io/limpiddorg/sos-web@sha256:' + 'a' * 64)
            for version, frozen, override, enabled in [('1.2.3', True, [], False), ('dev', True, [], False),
                                                     ('v1.2.3', False, [], False), ('v1.2.3', True, ['--image', 'sos-web:test'], False)]:
                with patch('sos_web.server.IMAGE_FILE', image), patch.dict(os.environ, SOS_WEB_NATIVE=str(binary)), \
                     patch('sys.frozen', frozen, create=True), patch('sos_tui.updates.VERSION', version), patch('os.execv') as execute:
                    main(override)
                command = execute.call_args.args[1]
                self.assertEqual('--update-helper' in command, enabled)
                if enabled:
                    self.assertEqual(command[command.index('--version') + 1], 'v1.2.3')

    def test_launcher_does_not_import_a_python_server_or_terminal_ui(self):
        code = '''import importlib.abc, sys
class Guard(importlib.abc.MetaPathFinder):
    def find_spec(self, fullname, *args):
        if fullname.split('.')[0] in ('textual', 'aiohttp', 'rich', 'preview') or fullname == 'sos_tui.app':
            raise AssertionError('Unexpected runtime import: ' + fullname)
sys.meta_path.insert(0, Guard())
from sos_web.server import main
main(['--help'])'''
        result = subprocess.run([sys.executable, '-B', '-c', code], check=True, capture_output=True, text=True, timeout=15)
        self.assertIn('Docker', result.stdout)
