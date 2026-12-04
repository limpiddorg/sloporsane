"""One-directory distribution: shared daemon files remain available to other integrations."""

import os
from pathlib import Path

from PyInstaller.utils.hooks import collect_all

source = Path(os.environ["SOS_TUI_SOURCE"])
web_source = Path(os.environ["SOS_WEB_SOURCE"])
datas = [(str(source.parents[1] / "LICENSE"), "."),
         (os.environ["SOS_VERSION_FILE"], "sos_tui"),
         (os.environ["SOS_WEB_IMAGE_FILE"], "sos_web")]
binaries, hiddenimports = [(os.environ["SOSD_BINARY"], "sos_tui/bin"),
                          (os.environ["SOS_WEB_NATIVE_BINARY"], "sos_web/bin")], []
for package in ("textual", "pygments"):
    package_data, package_binaries, package_imports = collect_all(package)
    datas += package_data
    binaries += package_binaries
    hiddenimports += package_imports

analysis = Analysis(
    [str(Path(SPECPATH) / "entrypoint.py")],
    pathex=[str(source / "src"), str(web_source / "src")],
    binaries=binaries,
    datas=datas,
    hiddenimports=hiddenimports,
)
archive = PYZ(analysis.pure)
executable = EXE(
    archive, analysis.scripts, [],
    exclude_binaries=True, name="sos", console=True, strip=False, upx=False,
)
distribution = COLLECT(
    executable, analysis.binaries, analysis.datas,
    name="sos", strip=False, upx=False,
)
