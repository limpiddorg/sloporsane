"""Release image binding changes only the reference, not the tested native binaries."""

import importlib.util
import io
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[3]
spec = importlib.util.spec_from_file_location('bind_web_image', ROOT / 'scripts/bind_web_image.py')
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


class ImageBindingTest(unittest.TestCase):
    def test_missing_data_filter_fails_before_opening_or_modifying_the_archive(self):
        with tempfile.TemporaryDirectory(dir=ROOT / 'build-ai') as temporary:
            archive = Path(temporary) / 'sos-test.tar.gz'
            archive.write_bytes(b'unchanged archive')
            with patch.dict(vars(tarfile)), patch.object(tarfile, 'open') as open_archive:
                del tarfile.data_filter
                with self.assertRaisesRegex(RuntimeError, r'CPython 3\.11\.4\+'):
                    module.bind('ghcr.io/limpiddorg/sos-web@sha256:' + 'a' * 64, archive)
                open_archive.assert_not_called()
            self.assertEqual(archive.read_bytes(), b'unchanged archive')
            self.assertEqual(list(archive.parent.iterdir()), [archive])

    def test_unsafe_members_are_rejected_without_replacing_the_archive(self):
        with tempfile.TemporaryDirectory(dir=ROOT / 'build-ai') as temporary:
            root = Path(temporary)
            archive = root / 'sos-test.tar.gz'
            for kind in (tarfile.REGTYPE, tarfile.SYMTYPE, tarfile.LNKTYPE):
                with self.subTest(kind=kind):
                    member = tarfile.TarInfo('../escape' if kind == tarfile.REGTYPE else 'sos/link')
                    member.type = kind
                    member.linkname = '../../escape'
                    member.size = 1 if kind == tarfile.REGTYPE else 0
                    with tarfile.open(archive, 'w:gz') as output:
                        output.addfile(member, io.BytesIO(b'x'))
                    before = archive.read_bytes()
                    with self.assertRaises(tarfile.FilterError):
                        module.bind('ghcr.io/limpiddorg/sos-web@sha256:' + 'a' * 64, archive)
                    self.assertEqual(archive.read_bytes(), before)
                    self.assertEqual(list(root.iterdir()), [archive])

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
