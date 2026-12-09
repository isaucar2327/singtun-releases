from pathlib import Path
from unittest.mock import MagicMock

import app as desktop_app
from core.tray import _create_tray_image
from scripts.create_desktop_shortcut import generate_app_icon


def test_resolve_runtime_paths_frozen_portable(tmp_path: Path):
    exe_dir = tmp_path / "dist" / "SingTun"
    meipass = exe_dir / "_internal"
    (meipass / "bin").mkdir(parents=True)
    (meipass / "ui").mkdir(parents=True)
    (exe_dir / "SingTun.exe").write_bytes(b"MZ")

    paths = desktop_app.resolve_runtime_paths(
        frozen=True,
        executable=str(exe_dir / "SingTun.exe"),
        meipass=str(meipass),
        writability_checker=lambda _p: True,
    )
    assert paths["app_dir"] == exe_dir.resolve()
    assert paths["data_dir"] == exe_dir.resolve() / "data"
    assert paths["runtime_dir"] == exe_dir.resolve() / "runtime"
    assert paths["bin_dir"] == (meipass / "bin").resolve()
    assert paths["ui_index"] == (meipass / "ui" / "index.html").resolve()
    assert paths["icon_path"] == (meipass / "ui" / "singtun.ico").resolve()


def test_resolve_runtime_paths_frozen_readonly_falls_back_to_localappdata(tmp_path: Path):
    exe_dir = tmp_path / "ProgramFiles" / "SingTun"
    meipass = exe_dir / "_internal"
    exe_dir.mkdir(parents=True)
    meipass.mkdir(parents=True)
    local_app = tmp_path / "LocalAppData"

    paths = desktop_app.resolve_runtime_paths(
        frozen=True,
        executable=str(exe_dir / "SingTun.exe"),
        meipass=str(meipass),
        local_app_data=str(local_app),
        writability_checker=lambda _p: False,
    )
    assert paths["data_dir"] == local_app / "SingTun" / "data"
    assert paths["runtime_dir"] == local_app / "SingTun" / "runtime"


def test_single_instance_mutex_rejects_duplicate():
    kernel32 = MagicMock()
    kernel32.CreateMutexW.return_value = 999
    kernel32.GetLastError.return_value = 183  # ERROR_ALREADY_EXISTS

    handle = desktop_app.acquire_single_instance_mutex(
        kernel32=kernel32,
        notify_duplicate=False,
    )
    assert handle is None
    kernel32.CloseHandle.assert_called_once_with(999)


def test_tray_image_renders_with_shield_ico(tmp_path: Path):
    ico = generate_app_icon(tmp_path / "singtun.ico")
    img = _create_tray_image("connected", icon_path=ico)
    assert img.size == (64, 64)
    assert img.mode == "RGBA"


def test_single_instance_mutex_waits_for_relaunch_handoff():
    kernel32 = MagicMock()
    # First 2 attempts report ERROR_ALREADY_EXISTS (183), third succeeds with handle 555
    kernel32.CreateMutexW.side_effect = [111, 222, 555]
    kernel32.GetLastError.side_effect = [183, 183, 0]

    handle = desktop_app.acquire_single_instance_mutex(
        kernel32=kernel32,
        notify_duplicate=False,
        wait_timeout_s=1.0,
    )
    assert handle == 555
    assert kernel32.CloseHandle.call_count == 2


def test_apply_win32_window_icon_caches_handles_without_leaking(tmp_path: Path, monkeypatch):
    ico = generate_app_icon(tmp_path / "singtun.ico")
    fake_user32 = MagicMock()
    fake_user32.FindWindowW.return_value = 9001
    fake_user32.LoadImageW.side_effect = [101, 202]
    monkeypatch.setattr(desktop_app.ctypes, "windll", MagicMock(user32=fake_user32), raising=False)

    refs = []
    win = MagicMock(title="SingTun", native=None)
    assert desktop_app.apply_win32_window_icon(win, ico, icon_refs=refs) is True
    assert desktop_app.apply_win32_window_icon(win, ico, icon_refs=refs) is True
    # LoadImageW called only once per size (2 total), reused on second call
    assert fake_user32.LoadImageW.call_count == 2
    assert refs == [101, 202]

    desktop_app._destroy_icon_handles(refs)
    assert refs == []
    assert fake_user32.DestroyIcon.call_count == 2


def test_local_ui_server_starts_ready_and_serves_assets_without_cache(tmp_path: Path):
    import urllib.request

    ui_dir = tmp_path / "ui"
    ui_dir.mkdir()
    index_file = ui_dir / "index.html"
    index_file.write_text("<!doctype html><html><body>SingTun UI</body></html>", encoding="utf-8")
    (ui_dir / "app.js").write_text("console.log('ok');", encoding="utf-8")

    server, url = desktop_app.start_local_ui_server(index_file, ready_timeout_s=2.0)
    try:
        assert url.startswith("http://127.0.0.1:")
        assert url.endswith("/index.html")
        with urllib.request.urlopen(url, timeout=2.0) as resp:
            assert resp.status == 200
            assert "no-cache" in resp.headers.get("Cache-Control", "").lower()
            assert "SingTun UI" in resp.read().decode("utf-8")

        js_url = url.replace("/index.html", "/app.js")
        with urllib.request.urlopen(js_url, timeout=2.0) as resp:
            assert resp.status == 200
            assert "javascript" in resp.headers.get("Content-Type", "").lower()
    finally:
        server.shutdown()
        server.server_close()


def test_compute_centered_window_position_across_dpi_scales():
    # 100% DPI on 1920x1080 with 60px bottom taskbar -> work area (0, 0, 1920, 1020)
    assert desktop_app.compute_centered_window_position(440, 740, (0, 0, 1920, 1020), dpi_scale=1.0) == (
        740,
        140,
    )

    # 125% DPI on 1920x1080 (work area 1920x1020): phys window = 550x925 -> phys center (685, 47) -> logical (548, 38)
    x125, y125 = desktop_app.compute_centered_window_position(440, 740, (0, 0, 1920, 1020), dpi_scale=1.25)
    assert (x125, y125) == (548, 38)
    assert int(x125 * 1.25) == 685

    # 150% DPI on 2560x1440 (work area 2560x1380): phys window = 660x1110 -> phys center (950, 135) -> logical (633, 90)
    x150, y150 = desktop_app.compute_centered_window_position(440, 740, (0, 0, 2560, 1380), dpi_scale=1.5)
    assert (x150, y150) == (633, 90)

    # 150% DPI on 1920x1080 where phys height (1110) > work height (1020): clamp y to top edge (0)
    x_small, y_small = desktop_app.compute_centered_window_position(
        440, 740, (0, 0, 1920, 1020), dpi_scale=1.5
    )
    assert x_small == 420
    assert y_small == 0

    # Offset work area (left/top taskbar)
    assert desktop_app.compute_centered_window_position(440, 740, (80, 40, 1920, 1080), dpi_scale=1.0) == (
        780,
        190,
    )


def test_local_ui_request_handler_has_socket_timeout():
    assert desktop_app._LocalUIRequestHandler.timeout == 5.0
