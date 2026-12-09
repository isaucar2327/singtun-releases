# -*- mode: python ; coding: utf-8 -*-
from pathlib import Path
from PyInstaller.utils.hooks import collect_all, collect_data_files

ROOT_DIR = Path(SPECPATH).resolve()
SINGBOX_EXE = ROOT_DIR / 'bin' / 'sing-box.exe'
WINTUN_DLL = ROOT_DIR / 'bin' / 'wintun.dll'

if not SINGBOX_EXE.is_file():
    raise FileNotFoundError(f'Missing required binary: {SINGBOX_EXE}')
if not WINTUN_DLL.is_file():
    raise FileNotFoundError(f'Missing required binary: {WINTUN_DLL}')

datas = [
    ('ui', 'ui'),
    (str(SINGBOX_EXE), 'bin'),
    (str(WINTUN_DLL), 'bin'),
]
binaries = []
hiddenimports = [
    'clr',
    'pythonnet',
    'clr_loader',
    'clr_loader.netfx',
    'clr_loader.ffi',
    'cffi',
    '_cffi_backend',
    'pycparser',
    'webview.platforms.winforms',
    'webview.platforms.edgechromium',
    'webview.platforms.mshtml',
    'webview.platforms.win32',
    'pystray._win32',
    'pystray._util.win32',
    'PIL.IcoImagePlugin',
    'PIL.PngImagePlugin',
    'PIL.BmpImagePlugin',
    'bottle',
    'proxy_tools',
    'websocket',
    'certifi',
    'charset_normalizer',
    'idna',
    'urllib3',
    'requests',
]

for pkg in ('webview', 'pythonnet', 'clr_loader'):
    pkg_datas, pkg_binaries, pkg_hidden = collect_all(pkg)
    datas += pkg_datas
    binaries += pkg_binaries
    hiddenimports += pkg_hidden

datas += collect_data_files('certifi')
hiddenimports = sorted(set(hiddenimports))


a = Analysis(
    ['app.py'],
    pathex=[],
    binaries=binaries,
    datas=datas,
    hiddenimports=hiddenimports,
    hookspath=[],
    hooksconfig={},
    runtime_hooks=[],
    excludes=['pytest', '_pytest'],
    noarchive=False,
    optimize=0,
)
pyz = PYZ(a.pure)

exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name='SingTun',
    debug=False,
    bootloader_ignore_signals=False,
    strip=False,
    upx=False,
    console=False,
    disable_windowed_traceback=False,
    argv_emulation=False,
    target_arch=None,
    codesign_identity=None,
    entitlements_file=None,
    uac_admin=True,
    icon=['ui/singtun.ico'],
)
coll = COLLECT(
    exe,
    a.binaries,
    a.datas,
    strip=False,
    upx=False,
    upx_exclude=[],
    name='SingTun',
)
