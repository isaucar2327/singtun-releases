"""Clean, reproducible Windows release builder and verifier for SingTun."""

from __future__ import annotations

import argparse
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

REQUIRED_PACKAGE_FILES: tuple[str, ...] = (
    "SingTun.exe",
    "Kur-Baslat.bat",
    "_internal/pythonnet/runtime/Python.Runtime.dll",
    "_internal/pythonnet/runtime/Python.Runtime.deps.json",
    "_internal/clr_loader/ffi/dlls/amd64/ClrLoader.dll",
    "_internal/clr_loader/ffi/dlls/x86/ClrLoader.dll",
    "_internal/webview/lib/Microsoft.Web.WebView2.Core.dll",
    "_internal/webview/lib/Microsoft.Web.WebView2.WinForms.dll",
    "_internal/webview/lib/WebBrowserInterop.x64.dll",
    "_internal/webview/lib/runtimes/win-x64/native/WebView2Loader.dll",
    "_internal/bin/sing-box.exe",
    "_internal/bin/wintun.dll",
    "_internal/ui/index.html",
    "_internal/ui/app.js",
    "_internal/ui/styles.css",
    "_internal/ui/singtun.ico",
    "_internal/certifi/cacert.pem",
    "_internal/VCRUNTIME140.dll",
    "_internal/VCRUNTIME140_1.dll",
    "_internal/python312.dll",
)

FORBIDDEN_FILENAMES: frozenset[str] = frozenset(
    {
        "profiles.json",
        "settings.json",
        "ttl_backup.json",
        "singbox.log",
        "config.json",
    }
)

FORBIDDEN_TOP_DIRS: frozenset[str] = frozenset({"data", "runtime"})


def verify_zip_package(zip_path: Path) -> list[tuple[str, int]]:
    """Verify required files exist and no personal/runtime files leaked into the ZIP."""
    if not zip_path.is_file():
        raise FileNotFoundError(f"ZIP package not found: {zip_path}")

    with zipfile.ZipFile(zip_path, "r") as zf:
        entries = {info.filename: info.file_size for info in zf.infolist() if not info.is_dir()}

    missing: list[str] = []
    verified: list[tuple[str, int]] = []
    for rel in REQUIRED_PACKAGE_FILES:
        size = entries.get(rel)
        if size is None or size <= 0:
            missing.append(rel)
        else:
            verified.append((rel, size))

    if missing:
        raise RuntimeError("Missing or empty required files in ZIP:\n  - " + "\n  - ".join(missing))

    leaked: list[str] = []
    for name in sorted(entries):
        parts = name.split("/")
        lower_name = parts[-1].lower()
        if parts[0].lower() in FORBIDDEN_TOP_DIRS:
            leaked.append(name)
        elif lower_name in FORBIDDEN_FILENAMES:
            leaked.append(name)
        elif lower_name.endswith((".log", ".tmp", ".jks")):
            leaked.append(name)
        elif "bin/runtime" in name.lower():
            leaked.append(name)

    if leaked:
        raise RuntimeError("Forbidden or personal files detected in ZIP:\n  - " + "\n  - ".join(leaked))

    return verified


def build_release(
    root_dir: Path,
    output_zip: Path,
    staging_root: Path,
) -> Path:
    """Run a clean PyInstaller build from SingTun.spec and package a verified release ZIP."""
    spec_path = root_dir / "SingTun.spec"
    launcher_bat = root_dir / "Kur-Baslat.bat"

    if not spec_path.is_file():
        raise FileNotFoundError(f"Spec file not found: {spec_path}")
    if not launcher_bat.is_file():
        raise FileNotFoundError(f"Launcher script not found: {launcher_bat}")

    dist_dir = staging_root / "dist"
    work_dir = staging_root / "work"
    if staging_root.exists():
        shutil.rmtree(staging_root)
    dist_dir.mkdir(parents=True, exist_ok=True)
    work_dir.mkdir(parents=True, exist_ok=True)

    cmd = [
        sys.executable,
        "-m",
        "PyInstaller",
        "--clean",
        "--noconfirm",
        "--distpath",
        str(dist_dir),
        "--workpath",
        str(work_dir),
        str(spec_path),
    ]
    print("Running:", " ".join(cmd))
    subprocess.run(cmd, cwd=str(root_dir), check=True)

    app_bundle_dir = dist_dir / "SingTun"
    if not (app_bundle_dir / "SingTun.exe").is_file():
        raise RuntimeError(f"PyInstaller did not produce {app_bundle_dir / 'SingTun.exe'}")

    launcher_text = launcher_bat.read_text(encoding="utf-8").replace("\r\n", "\n").replace("\n", "\r\n")
    (app_bundle_dir / "Kur-Baslat.bat").write_bytes(launcher_text.encode("utf-8"))

    output_zip.parent.mkdir(parents=True, exist_ok=True)
    if output_zip.exists():
        output_zip.unlink()

    file_count = 0
    with zipfile.ZipFile(output_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
        for file_path in sorted(app_bundle_dir.rglob("*")):
            if file_path.is_file():
                arcname = file_path.relative_to(app_bundle_dir).as_posix()
                zf.write(file_path, arcname=arcname)
                file_count += 1

    verified = verify_zip_package(output_zip)
    print(f"\nRelease ZIP created: {output_zip} ({output_zip.stat().st_size:,} bytes, {file_count} files)")
    print("Verified critical files:")
    for rel, size in verified:
        print(f"  [OK] {rel} ({size:,} bytes)")
    return output_zip


def main() -> int:
    root_dir = Path(__file__).resolve().parent.parent
    parser = argparse.ArgumentParser(description="Build and verify SingTun Windows release ZIP.")
    parser.add_argument(
        "--output",
        type=Path,
        default=root_dir / "release_output" / "SingTun-v2.0-win-x64.zip",
        help="Destination path for the generated ZIP archive.",
    )
    parser.add_argument(
        "--staging",
        type=Path,
        default=root_dir / "build_release_tmp",
        help="Isolated temporary directory for PyInstaller dist/work outputs.",
    )
    args = parser.parse_args()
    build_release(root_dir=root_dir, output_zip=args.output.resolve(), staging_root=args.staging.resolve())
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
