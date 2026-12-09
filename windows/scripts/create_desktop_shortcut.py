"""Create a console-free Windows Desktop shortcut (.lnk) launching SingTun via pythonw.exe."""

from __future__ import annotations

import base64
import subprocess
from dataclasses import dataclass
from pathlib import Path

from PIL import Image, ImageDraw

BASE_DIR = Path(__file__).resolve().parent.parent


@dataclass
class ShortcutSpec:
    shortcut_path: str
    target_path: str
    arguments: str
    working_dir: str
    icon_path: str
    description: str


def get_windows_desktop_dir() -> Path:
    """Resolve the active Windows Desktop folder (handles OneDrive redirection)."""
    try:
        ps = "[Environment]::GetFolderPath('Desktop')"
        out = subprocess.check_output(
            ["powershell", "-NoProfile", "-Command", ps],
            text=True,
            timeout=5,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        ).strip()
        if out:
            return Path(out)
    except Exception:
        pass
    return Path.home() / "Desktop"


def generate_app_icon(icon_path: Path) -> Path:
    """Generate a crisp multi-resolution dark shield .ico file for the shortcut."""
    icon_path.parent.mkdir(parents=True, exist_ok=True)
    size = 256
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)

    # Rounded dark navy background
    draw.rounded_rectangle((12, 12, 244, 244), radius=54, fill="#0F172A", outline="#1E3A5F", width=8)
    # Shield silhouette
    shield = [(128, 42), (204, 72), (204, 134), (128, 214), (52, 134), (52, 72)]
    draw.polygon(shield, fill="#1E3A5F", outline="#22C55E")
    # Checkmark accent
    draw.line([(92, 128), (118, 154), (168, 98)], fill="#22C55E", width=16, joint="curve")

    img.save(
        icon_path,
        format="ICO",
        sizes=[(16, 16), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)],
    )
    return icon_path


def build_shortcut_spec(
    project_dir: Path | None = None,
    desktop_dir: Path | None = None,
    prefer_exe: bool = False,
) -> ShortcutSpec:
    """Build target, arguments, working dir, and icon paths for SingTun.lnk."""
    root = Path(project_dir or BASE_DIR).resolve()
    icon_path = root / "ui" / "singtun.ico"
    desk = Path(desktop_dir) if desktop_dir is not None else get_windows_desktop_dir()

    dist_exe = root / "dist" / "SingTun" / "SingTun.exe"
    if prefer_exe and dist_exe.is_file():
        return ShortcutSpec(
            shortcut_path=str(desk / "SingTun.lnk"),
            target_path=str(dist_exe),
            arguments="",
            working_dir=str(dist_exe.parent),
            icon_path=str(icon_path if icon_path.is_file() else dist_exe),
            description="SingTun — Sızıntı Korumalı TUN İstemcisi",
        )

    pythonw = root / ".venv" / "Scripts" / "pythonw.exe"
    if not pythonw.is_file():
        raise FileNotFoundError(f"pythonw.exe bulunamadı: {pythonw}")

    app_py = root / "app.py"
    if not app_py.is_file():
        raise FileNotFoundError(f"app.py bulunamadı: {app_py}")

    return ShortcutSpec(
        shortcut_path=str(desk / "SingTun.lnk"),
        target_path=str(pythonw),
        arguments=f'"{app_py}"',
        working_dir=str(root),
        icon_path=str(icon_path),
        description="SingTun — Sızıntı Korumalı TUN İstemcisi",
    )


def create_shortcut(spec: ShortcutSpec) -> Path:
    """Create the Windows .lnk file via WScript.Shell COM."""
    if not Path(spec.icon_path).is_file() or spec.icon_path.lower().endswith(".ico"):
        generate_app_icon(Path(spec.icon_path))

    def _ps_quote(val: str) -> str:
        return "'" + val.replace("'", "''") + "'"

    ps_script = "; ".join(
        [
            "$ws = New-Object -ComObject WScript.Shell",
            f"$sc = $ws.CreateShortcut({_ps_quote(spec.shortcut_path)})",
            f"$sc.TargetPath = {_ps_quote(spec.target_path)}",
            f"$sc.Arguments = {_ps_quote(spec.arguments)}",
            f"$sc.WorkingDirectory = {_ps_quote(spec.working_dir)}",
            f"$sc.IconLocation = {_ps_quote(spec.icon_path)}",
            f"$sc.Description = {_ps_quote(spec.description)}",
            "$sc.WindowStyle = 1" if not spec.arguments else "$sc.WindowStyle = 7",
            "$sc.Save()",
        ]
    )
    ps_bytes = ps_script.encode("utf-16-le")
    encoded = base64.b64encode(ps_bytes).decode("ascii")
    subprocess.run(
        ["powershell", "-NoProfile", "-EncodedCommand", encoded],
        check=True,
        capture_output=True,
        text=True,
        errors="replace",
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    return Path(spec.shortcut_path)


def main() -> None:
    spec = build_shortcut_spec(prefer_exe=True)
    out = create_shortcut(spec)
    print(f"Masaüstü kısayolu oluşturuldu: {out}")


if __name__ == "__main__":
    main()
