from pathlib import Path

from scripts import create_desktop_shortcut


def test_build_shortcut_spec_uses_pythonw_and_app_py(tmp_path: Path):
    proj = tmp_path / "singtun"
    pythonw = proj / ".venv" / "Scripts" / "pythonw.exe"
    app_py = proj / "app.py"
    pythonw.parent.mkdir(parents=True)
    pythonw.write_bytes(b"MZ")
    app_py.write_text("# app", encoding="utf-8")

    desktop = tmp_path / "Desktop"
    desktop.mkdir()

    spec = create_desktop_shortcut.build_shortcut_spec(project_dir=proj, desktop_dir=desktop)
    assert spec.target_path == str(pythonw)
    assert spec.arguments == f'"{app_py}"'
    assert spec.working_dir == str(proj)
    assert spec.shortcut_path == str(desktop / "SingTun.lnk")
    assert spec.icon_path.endswith("singtun.ico")


def test_build_shortcut_spec_prefers_dist_exe_when_requested(tmp_path: Path):
    proj = tmp_path / "singtun"
    dist_exe = proj / "dist" / "SingTun" / "SingTun.exe"
    icon_file = proj / "ui" / "singtun.ico"
    dist_exe.parent.mkdir(parents=True)
    icon_file.parent.mkdir(parents=True)
    dist_exe.write_bytes(b"MZ")
    icon_file.write_bytes(b"\x00\x00\x01\x00")

    desktop = tmp_path / "Desktop"
    desktop.mkdir()

    spec = create_desktop_shortcut.build_shortcut_spec(
        project_dir=proj,
        desktop_dir=desktop,
        prefer_exe=True,
    )
    assert spec.target_path == str(dist_exe)
    assert spec.arguments == ""
    assert spec.working_dir == str(dist_exe.parent)
    assert spec.icon_path == str(icon_file)
