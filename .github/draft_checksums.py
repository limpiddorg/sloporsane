"""Check the exact draft contents and hash the final, image-bound downloads."""

import argparse
import hashlib
from pathlib import Path


def checksums(directory, tag, mac_app):
    assets = ['sos-linux-x86_64.tar.gz', 'sos-macos-arm64.tar.gz', 'sos-android.apk', 'install.sh.in']
    if mac_app:
        assets.append('sos-macos-arm64.dmg')
        if '-' not in tag:
            assets.append('sos-macos-appcast.xml')
    expected = {*assets, 'distribution.md'}
    actual = {file.name for file in directory.iterdir()}
    if actual != expected:
        raise ValueError(f'Unexpected or missing draft assets: {sorted(expected ^ actual)}')
    lines = []
    for name in assets:
        path = directory / name
        if path.is_symlink() or not path.is_file() or not path.stat().st_size:
            raise ValueError(f'Not a nonempty file: {name}')
        with path.open('rb') as stream:
            digest = hashlib.file_digest(stream, 'sha256').hexdigest()
        lines.append(f'{digest}  {name}\n')
    (directory / 'SHA256SUMS').write_text(''.join(lines))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('directory', type=Path)
    parser.add_argument('tag')
    parser.add_argument('--mac-app', action='store_true')
    args = parser.parse_args()
    checksums(args.directory, args.tag, args.mac_app)
