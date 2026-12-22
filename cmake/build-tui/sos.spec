"""One-directory distribution: shared daemon files remain available to other integrations."""

import os
from pathlib import Path

from PyInstaller.utils.hooks import collect_all, copy_metadata

source = Path(os.environ["SOS_TUI_SOURCE"])
web_source = Path(os.environ["SOS_WEB_SOURCE"])
datas = [(str(source.parents[1] / "LICENSE"), "."),
         (str(web_source / "frontend/src/walkthrough/viewer.js"), "sos_tui"),
         (os.environ["SOS_WHISPER_LICENSE"], "licenses/whisper.cpp"),
         (os.environ["SOS_TREE_SITTER_NOTICES"], "licenses"),
         (str(source.parent / "voice/catalog/whisper.json"), "sos_tui"),
         (os.environ["SOS_VERSION_FILE"], "sos_tui"),
         (os.environ["SOS_WEB_IMAGE_FILE"], "sos_web")] + copy_metadata("miniaudio")
# The native miniaudio extension imports the CFFI backend at runtime.
binaries, hiddenimports = [(os.environ["SOSD_BINARY"], "sos_tui/bin"),
                          (os.environ["SOS_VOICE_BINARY"], "sos_tui/bin"),
                          (os.environ["SOS_WEB_NATIVE_BINARY"], "sos_web/bin")], ["_cffi_backend"]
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
