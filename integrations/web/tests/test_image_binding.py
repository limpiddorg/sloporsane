"""Release image binding changes only the reference, not the tested native binaries."""

import importlib.util
from pathlib import Path
import tarfile
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[3]
spec = importlib.util.spec_from_file_location('bind_web_image', ROOT / 'scripts/bind_web_image.py')
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class ImageBindingTest(unittest.TestCase):
    def test_digest_binding_preserves_executable_and_rejects_reassignment(self):
        with tempfile.TemporaryDirectory(dir=ROOT / 'build-ai') as temporary:
            root = Path(temporary)
            reference = root / 'sos/_internal/sos_web/WEB_IMAGE'
            reference.parent.mkdir(parents=True)
            reference.write_text('\n')
            binary = root / 'sos/sos'
            binary.write_bytes(b'tested executable')
            binary.chmod(0o755)
            archive = root / 'sos-test.tar.gz'
            with tarfile.open(archive, 'w:gz') as output:
                output.add(root / 'sos', arcname='sos')
            digest = 'ghcr.io/limpiddorg/sos-web@sha256:' + 'a' * 64
            module.bind(digest, archive)
            with tarfile.open(archive) as output:
                self.assertEqual(output.extractfile('sos/_internal/sos_web/WEB_IMAGE').read().decode().strip(), digest)
                self.assertEqual(output.extractfile('sos/sos').read(), b'tested executable')
                self.assertEqual(output.getmember('sos/sos').mode, 0o755)
            before = archive.read_bytes()
            for invalid in ('ghcr.io/limpiddorg/sos-web:latest', digest.replace('a' * 64, 'b' * 64)):
                with self.assertRaises(ValueError):
                    module.bind(invalid, archive)
                self.assertEqual(archive.read_bytes(), before)
