"""Bind tested host archives to one immutable, tested multiarchitecture web image.

Requires tarfile's data filter (backported to CPython 3.11.4); never extract
without it. Release CI selects Python 3.12 independently of the app's minimum.
"""

import argparse
from pathlib import Path
import re
import tarfile
import tempfile


def bind(image: str, archive: Path) -> None:
    if not re.fullmatch(r'ghcr\.io/[a-z0-9._/-]+@sha256:[a-f0-9]{64}', image):
        raise ValueError('Expected an immutable GHCR image digest')
    if not hasattr(tarfile, 'data_filter'):
        raise RuntimeError('Safe archive extraction requires tarfile.data_filter (CPython 3.11.4+). Update Python before binding a release.')
    with tempfile.TemporaryDirectory(prefix='web-binding-', dir=archive.parent) as directory:
        root = Path(directory)
        with tarfile.open(archive, 'r:gz') as source:
            source.extractall(root, filter='data')
        reference = root / 'sos/_internal/sos_web/WEB_IMAGE'
        if not reference.is_file() or reference.is_symlink():
            raise ValueError('Archive is missing its web image reference')
        if reference.read_text().strip() not in ('', image):
            raise ValueError('Refusing to replace an archive bound to another web image')
        reference.write_text(image + '\n')
        result = root / 'bound.tar.gz'
        with tarfile.open(result, 'w:gz') as destination:
            destination.add(root / 'sos', arcname='sos')
        result.replace(archive)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('image')
    parser.add_argument('archives', type=Path, nargs='+')
    args = parser.parse_args()
    try:
        for archive in args.archives:
            bind(args.image, archive)
    except RuntimeError as error:
        parser.exit(1, f'{parser.prog}: {error}\n')
