# -*- mode: python ; coding: utf-8 -*-
#
# PyInstaller spec for the Vamus desktop backend.
#
# Produces a self-contained copy of app.py plus a Python runtime, so an
# installed desktop build never asks the user for Python or pip. Android does
# not use this at all — Chaquopy builds its own interpreter from the same
# sources via the python {} block in app/build.gradle.
#
# Build with:   npm run backend      (from desktop/)
# Output:       desktop/dist-backend/vamus-backend/
#
# onedir, not onefile, on purpose:
#   * onefile unpacks the whole interpreter to a temp directory on every
#     launch, which adds seconds to a cold start of an app whose main selling
#     point is instant playback.
#   * onefile runs a bootloader process that re-execs the real one, so the
#     shell's child.kill() would reap the wrapper and leave the server alive,
#     holding its port.

import os
from PyInstaller.utils.hooks import collect_all

PY_DIR = os.path.abspath(os.path.join(os.getcwd(), '..', 'app', 'src', 'main', 'py'))

datas = []
binaries = []
hiddenimports = []

# yt-dlp ships a large tree of per-site extractor modules that are imported by
# name at runtime, and ytmusicapi carries JSON locale data. Neither survives
# PyInstaller's static import analysis, so both are collected wholesale.
for package in ('yt_dlp', 'ytmusicapi'):
    pkg_datas, pkg_binaries, pkg_hidden = collect_all(package)
    datas += pkg_datas
    binaries += pkg_binaries
    hiddenimports += pkg_hidden

a = Analysis(
    [os.path.join(PY_DIR, 'app.py')],
    pathex=[PY_DIR],
    binaries=binaries,
    datas=datas,
    hiddenimports=hiddenimports,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    # The frontend is shipped by electron-builder as extraResources and found
    # through VAMUS_STATIC_DIR, so the stale static/ fork next to app.py must
    # not be swept in. Same for whatever local state a dev run left behind.
    excludes=['tkinter', 'unittest', 'pydoc_data'],
    noarchive=False,
)

pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name='vamus-backend',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    console=False,       # no console window popping up behind the Electron UI
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
)

coll = COLLECT(
    exe,
    a.binaries,
    a.datas,
    strip=False,
    upx=False,
    upx_exclude=[],
    name='vamus-backend',
)
