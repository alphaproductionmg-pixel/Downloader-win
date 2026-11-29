# -*- mode: python ; coding: utf-8 -*-
"""PyInstaller — 1DM Win (application Windows autonome)."""

from pathlib import Path

root = Path(SPECPATH).parent.parent          # racine du dépôt
app_name = "1DMWin"

a = Analysis(
    [str(root / "run.py")],
    pathex=[str(root)],
    binaries=[],
    datas=[
        (str(root / "downloader_win" / "static"),
         str(Path("downloader_win") / "static")),
    ],
    hiddenimports=[
        "flask",
        "requests",
        "urllib3",
        "werkzeug.serving",
    ],
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=["tkinter", "unittest", "pydoc"],
    noarchive=False,
)

pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name=app_name,
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    console=False,                 # pas de fenêtre console
    disable_windowed_traceback=False,
    icon=str(root / "build" / "windows" / "icon.ico"),
)

coll = COLLECT(
    exe,
    a.binaries,
    a.datas,
    strip=False,
    upx=False,
    name=app_name,
)
