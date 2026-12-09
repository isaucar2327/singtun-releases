"""SingTun desktop application entry point."""

from __future__ import annotations

import ctypes
import os
import signal
import sys
import time


def _handle_signal_break_cli(argv: list[str]) -> None:
    """Fast isolated child mode: deliver CTRL_BREAK_EVENT to sing-box without touching GUI handles."""
    if "--signal-break" not in argv:
        return
    try:
        idx = argv.index("--signal-break")
        pid = int(argv[idx + 1])
    except (ValueError, IndexError):
        os._exit(2)
    if pid <= 0:
        os._exit(2)

    if os.name == "nt":
        from ctypes import wintypes

        for sig_name in ("SIGBREAK", "SIGINT"):
            sig = getattr(signal, sig_name, None)
            if sig is not None:
                try:
                    signal.signal(sig, signal.SIG_IGN)
                except Exception:
                    pass

        k32 = ctypes.WinDLL("kernel32", use_last_error=True)
        k32.FreeConsole.argtypes = []
        k32.FreeConsole.restype = wintypes.BOOL
        k32.AttachConsole.argtypes = [wintypes.DWORD]
        k32.AttachConsole.restype = wintypes.BOOL
        k32.SetConsoleCtrlHandler.argtypes = [ctypes.c_void_p, wintypes.BOOL]
        k32.SetConsoleCtrlHandler.restype = wintypes.BOOL
        k32.GenerateConsoleCtrlEvent.argtypes = [wintypes.DWORD, wintypes.DWORD]
        k32.GenerateConsoleCtrlEvent.restype = wintypes.BOOL

        handler_type = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.DWORD)

        @handler_type
        def _ignore_ctrl(_ctrl_type: int) -> bool:
            return True

        k32.FreeConsole()
        if not k32.AttachConsole(pid):
            err = ctypes.get_last_error()
            sys.stderr.write(f"AttachConsole failed (WinError {err})\n")
            os._exit(3)
        k32.SetConsoleCtrlHandler(None, True)
        k32.SetConsoleCtrlHandler(_ignore_ctrl, True)
        sent = bool(k32.GenerateConsoleCtrlEvent(1, 0))
        if not sent:
            sent = bool(k32.GenerateConsoleCtrlEvent(1, pid))
        if not sent:
            err = ctypes.get_last_error()
            sys.stderr.write(f"GenerateConsoleCtrlEvent failed (WinError {err})\n")
            os._exit(4)
        time.sleep(0.05)
    os._exit(0)


if __name__ == "__main__":
    _handle_signal_break_cli(sys.argv[1:])

import atexit
from ctypes import wintypes
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import socket
import threading
from pathlib import Path

import webview

from core.api import BridgeApi
from core.autostart import wait_for_network_ready
from core.binary_manager import BinaryManager
from core.process_manager import SingBoxProcessManager
from core.storage import ProfileStore
from core.tray import TrayManager
from core.ttl_manager import TtlManager
from core.uac import is_admin, relaunch_as_admin

APP_USER_MODEL_ID = "SingTun.Desktop.App"
SINGLE_INSTANCE_MUTEX_NAME = "Local\\SingTunDesktopSingleInstanceMutex"
WINDOW_WIDTH = 440
WINDOW_HEIGHT = 740
WINDOW_MIN_SIZE = (400, 600)
_BASE_SRC_DIR = Path(__file__).resolve().parent


class _LocalUIRequestHandler(SimpleHTTPRequestHandler):
    """Serve static UI assets from 127.0.0.1 with no-cache headers and silent logging."""

    timeout = 5.0
    extensions_map = {
        **SimpleHTTPRequestHandler.extensions_map,
        ".html": "text/html; charset=utf-8",
        ".css": "text/css; charset=utf-8",
        ".js": "application/javascript; charset=utf-8",
        ".json": "application/json; charset=utf-8",
        ".svg": "image/svg+xml",
        ".ico": "image/x-icon",
    }

    def end_headers(self) -> None:
        self.send_header("Cache-Control", "no-cache, no-store, must-revalidate")
        self.send_header("Pragma", "no-cache")
        self.send_header("Expires", "0")
        super().end_headers()

    def log_message(self, format: str, *args: object) -> None:
        return


class _LocalUIHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def wait_for_local_http_ready(
    host: str,
    port: int,
    path: str = "/index.html",
    timeout_s: float = 3.0,
) -> bool:
    """Verify `host:port` accepts TCP connections and answers an HTTP HEAD request."""
    deadline = time.monotonic() + max(0.2, float(timeout_s))
    req = f"HEAD {path} HTTP/1.1\r\nHost: {host}:{port}\r\nConnection: close\r\n\r\n".encode("ascii")
    while time.monotonic() < deadline:
        try:
            with socket.create_connection((host, int(port)), timeout=0.4) as sock:
                sock.settimeout(0.5)
                sock.sendall(req)
                head = sock.recv(64)
                if head.startswith(b"HTTP/1."):
                    return True
        except OSError:
            time.sleep(0.02)
    return False


def start_local_ui_server(
    ui_index: Path,
    ready_timeout_s: float = 3.0,
) -> tuple[_LocalUIHTTPServer, str]:
    """Bind, start, and verify a local 127.0.0.1 HTTP server before WebView2 opens."""
    index_path = Path(ui_index).resolve()
    ui_dir = index_path.parent
    index_name = index_path.name
    handler_cls = partial(_LocalUIRequestHandler, directory=str(ui_dir))
    server = _LocalUIHTTPServer(("127.0.0.1", 0), handler_cls)
    port = int(server.server_address[1])
    thread = threading.Thread(
        target=server.serve_forever,
        kwargs={"poll_interval": 0.2},
        daemon=True,
        name="singtun-ui-http",
    )
    thread.start()
    if not wait_for_local_http_ready(
        "127.0.0.1",
        port,
        path=f"/{index_name}",
        timeout_s=ready_timeout_s,
    ):
        try:
            server.shutdown()
            server.server_close()
        except Exception:
            pass
        raise RuntimeError(f"Yerel UI sunucusu 127.0.0.1:{port} üzerinde hazır hale gelmedi.")
    return server, f"http://127.0.0.1:{port}/{index_name}"


def enable_windows_dpi_awareness() -> None:
    """Enable Windows system DPI awareness early so work-area and window coordinates match."""
    if os.name != "nt":
        return
    try:
        ctypes.windll.user32.SetProcessDPIAware()
    except Exception:
        pass


def get_primary_work_area_and_dpi() -> tuple[tuple[int, int, int, int], float] | None:
    """Return primary monitor work area (left, top, right, bottom) in physical px and DPI scale."""
    if os.name != "nt":
        return None
    try:
        user32 = ctypes.windll.user32
        rect = wintypes.RECT()
        spi_getworkarea = 0x0030
        if not user32.SystemParametersInfoW(spi_getworkarea, 0, ctypes.byref(rect), 0):
            return None
        dpi = 96
        if hasattr(user32, "GetDpiForSystem"):
            try:
                val = int(user32.GetDpiForSystem())
                if val >= 48:
                    dpi = val
            except Exception:
                dpi = 96
        if dpi == 96:
            try:
                hdc = user32.GetDC(0)
                if hdc:
                    try:
                        val = int(ctypes.windll.gdi32.GetDeviceCaps(hdc, 88))  # LOGPIXELSX
                        if val >= 48:
                            dpi = val
                    finally:
                        user32.ReleaseDC(0, hdc)
            except Exception:
                pass
        scale = max(1.0, dpi / 96.0)
        return (int(rect.left), int(rect.top), int(rect.right), int(rect.bottom)), scale
    except Exception:
        return None


def compute_centered_window_position(
    logical_width: int,
    logical_height: int,
    work_area: tuple[int, int, int, int],
    dpi_scale: float = 1.0,
) -> tuple[int, int]:
    """Compute logical (x, y) coordinates that center a DPI-scaled window in `work_area`."""
    scale = max(0.5, float(dpi_scale or 1.0))
    left, top, right, bottom = work_area
    work_w = max(1, int(right) - int(left))
    work_h = max(1, int(bottom) - int(top))
    phys_w = max(1, int(round(float(logical_width) * scale)))
    phys_h = max(1, int(round(float(logical_height) * scale)))
    phys_x = int(left) + max(0, (work_w - phys_w) // 2)
    phys_y = int(top) + max(0, (work_h - phys_h) // 2)
    return int(round(phys_x / scale)), int(round(phys_y / scale))


def center_window_on_primary_work_area(window: object, title: str = "SingTun") -> bool:
    """Place the realized Win32 window dead-center inside the primary monitor work area."""
    if os.name != "nt":
        return False
    try:
        hwnd = _resolve_window_hwnd(window, title=title)
        if not hwnd:
            return False
        info = get_primary_work_area_and_dpi()
        if info is None:
            return False
        (left, top, right, bottom), _scale = info
        user32 = ctypes.windll.user32
        win_rect = wintypes.RECT()
        if not user32.GetWindowRect(wintypes.HWND(hwnd), ctypes.byref(win_rect)):
            return False
        win_w = int(win_rect.right) - int(win_rect.left)
        win_h = int(win_rect.bottom) - int(win_rect.top)
        if win_w <= 0 or win_h <= 0:
            return False
        target_x = left + max(0, (right - left - win_w) // 2)
        target_y = top + max(0, (bottom - top - win_h) // 2)
        swp_flags = 0x0001 | 0x0004 | 0x0010  # SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE
        return bool(user32.SetWindowPos(wintypes.HWND(hwnd), 0, target_x, target_y, 0, 0, swp_flags))
    except Exception:
        return False


def _is_dir_writable(path: Path) -> bool:
    """Return True if `path` exists or can be created and accepts a probe write."""
    try:
        path.mkdir(parents=True, exist_ok=True)
        probe = path / ".write_probe.tmp"
        probe.write_text("ok", encoding="utf-8")
        probe.unlink(missing_ok=True)
        return True
    except OSError:
        return False


def resolve_runtime_paths(
    frozen: bool | None = None,
    executable: str | None = None,
    meipass: str | None = None,
    local_app_data: str | None = None,
    writability_checker: callable | None = None,
) -> dict[str, Path]:
    """Resolve portable resource, binary, and writable data/runtime directories."""
    is_frozen = bool(getattr(sys, "frozen", False)) if frozen is None else frozen
    exe_str = executable or sys.executable
    meipass_str = meipass if meipass is not None else getattr(sys, "_MEIPASS", None)

    if is_frozen:
        app_dir = Path(exe_str).resolve().parent
        resource_dir = Path(meipass_str).resolve() if meipass_str else app_dir
    else:
        app_dir = _BASE_SRC_DIR
        resource_dir = _BASE_SRC_DIR

    check_writable = writability_checker or _is_dir_writable
    if check_writable(app_dir / "data") and check_writable(app_dir / "runtime"):
        storage_root = app_dir
    else:
        fallback_base = local_app_data or os.environ.get("LOCALAPPDATA") or str(Path.home())
        storage_root = Path(fallback_base) / "SingTun"

    app_bin = app_dir / "bin"
    res_bin = resource_dir / "bin"
    if (app_bin / "sing-box.exe").is_file() or (app_bin / "wintun.dll").is_file() or not res_bin.is_dir():
        bin_dir = app_bin
    else:
        bin_dir = res_bin

    return {
        "app_dir": app_dir,
        "resource_dir": resource_dir,
        "storage_root": storage_root,
        "bin_dir": bin_dir,
        "data_dir": storage_root / "data",
        "runtime_dir": storage_root / "runtime",
        "ui_index": resource_dir / "ui" / "index.html",
        "icon_path": resource_dir / "ui" / "singtun.ico",
    }


def set_windows_app_user_model_id(app_id: str = APP_USER_MODEL_ID, shell32: object | None = None) -> bool:
    """Detach taskbar/Alt+Tab grouping from generic python/pythonw processes."""
    try:
        api = shell32 if shell32 is not None else ctypes.windll.shell32
        fn = getattr(api, "SetCurrentProcessExplicitAppUserModelID", None)
        if fn is None:
            return False
        fn.argtypes = [wintypes.LPCWSTR]
        fn.restype = ctypes.c_long
        return int(fn(app_id)) == 0
    except Exception:
        return False


def _focus_existing_window(title: str = "SingTun") -> None:
    """Bring an existing SingTun window forward, or notify if hidden/inaccessible."""
    try:
        user32 = ctypes.windll.user32
        user32.FindWindowW.argtypes = [wintypes.LPCWSTR, wintypes.LPCWSTR]
        user32.FindWindowW.restype = wintypes.HWND
        user32.IsWindowVisible.argtypes = [wintypes.HWND]
        user32.IsWindowVisible.restype = wintypes.BOOL
        allow_fg = getattr(user32, "AllowSetForegroundWindow", None)
        if allow_fg is not None:
            allow_fg(-1)
        hwnd = user32.FindWindowW(None, title) or user32.FindWindowW(None, "SingTun — TUN Koruma")
        if hwnd:
            user32.ShowWindow(hwnd, 9)  # SW_RESTORE
            user32.ShowWindow(hwnd, 5)  # SW_SHOW
            if user32.IsWindowVisible(hwnd):
                user32.SetForegroundWindow(hwnd)
                return
        user32.MessageBoxW(
            None,
            "SingTun zaten çalışıyor. Sağ alttaki sistem tepsisini kontrol edin.",
            "SingTun",
            0x40,  # MB_ICONINFORMATION
        )
    except Exception:
        pass


def acquire_single_instance_mutex(
    mutex_name: str = SINGLE_INSTANCE_MUTEX_NAME,
    kernel32: object | None = None,
    notify_duplicate: bool = True,
    wait_timeout_s: float = 0.0,
) -> int | None:
    """Acquire a named Windows mutex so only one SingTun instance owns Wintun/routes."""
    try:
        api = kernel32 if kernel32 is not None else ctypes.windll.kernel32
        api.CreateMutexW.argtypes = [ctypes.c_void_p, wintypes.BOOL, wintypes.LPCWSTR]
        api.CreateMutexW.restype = wintypes.HANDLE
        api.GetLastError.restype = wintypes.DWORD
        api.CloseHandle.argtypes = [wintypes.HANDLE]
        api.CloseHandle.restype = wintypes.BOOL

        deadline = time.monotonic() + max(0.0, float(wait_timeout_s))
        while True:
            handle = api.CreateMutexW(None, False, mutex_name)
            if not handle:
                return None
            last_error = int(api.GetLastError())
            if last_error == 183:  # ERROR_ALREADY_EXISTS
                api.CloseHandle(handle)
                if time.monotonic() < deadline:
                    time.sleep(0.05)
                    continue
                if notify_duplicate:
                    _focus_existing_window("SingTun")
                return None
            return int(handle)
    except Exception:
        return -1


def release_single_instance_mutex(handle: int | None, kernel32: object | None = None) -> None:
    if handle is None or handle <= 0:
        return
    try:
        api = kernel32 if kernel32 is not None else ctypes.windll.kernel32
        api.CloseHandle.argtypes = [wintypes.HANDLE]
        api.CloseHandle.restype = wintypes.BOOL
        api.CloseHandle(wintypes.HANDLE(handle))
    except Exception:
        pass


def _resolve_window_hwnd(window: object, title: str = "SingTun") -> int:
    """Resolve native HWND from pywebview WinForms Form or FindWindowW fallback."""
    try:
        native = getattr(window, "native", None)
        handle = getattr(native, "Handle", None)
        if handle is not None:
            to_int64 = getattr(handle, "ToInt64", None)
            if callable(to_int64):
                hwnd = int(to_int64())
                if hwnd:
                    return hwnd
    except Exception:
        pass
    try:
        user32 = ctypes.windll.user32
        user32.FindWindowW.argtypes = [wintypes.LPCWSTR, wintypes.LPCWSTR]
        user32.FindWindowW.restype = wintypes.HWND
        hwnd = user32.FindWindowW(None, title)
        return int(hwnd) if hwnd else 0
    except Exception:
        return 0


def apply_win32_window_icon(
    window: object,
    icon_path: Path,
    icon_refs: list[int] | None = None,
) -> bool:
    """Apply crisp 16x16 (title bar) and large (taskbar/Alt+Tab) HICONs to HWND."""
    if not Path(icon_path).is_file():
        return False
    hwnd = _resolve_window_hwnd(window, title=str(getattr(window, "title", "SingTun")))
    if not hwnd:
        return False
    try:
        user32 = ctypes.windll.user32
        user32.LoadImageW.argtypes = [
            wintypes.HINSTANCE,
            wintypes.LPCWSTR,
            wintypes.UINT,
            ctypes.c_int,
            ctypes.c_int,
            wintypes.UINT,
        ]
        user32.LoadImageW.restype = ctypes.c_void_p
        user32.SendMessageW.argtypes = [
            wintypes.HWND,
            wintypes.UINT,
            wintypes.WPARAM,
            wintypes.LPARAM,
        ]
        user32.SendMessageW.restype = ctypes.c_ssize_t

        if icon_refs is not None and len(icon_refs) >= 2:
            h_small, h_big = icon_refs[0], icon_refs[1]
        else:
            h_small = user32.LoadImageW(None, str(icon_path), 1, 16, 16, 0x0010)
            h_big = user32.LoadImageW(None, str(icon_path), 1, 0, 0, 0x0010 | 0x0040)
            if icon_refs is not None:
                if h_small:
                    icon_refs.append(int(h_small))
                if h_big:
                    icon_refs.append(int(h_big))

        if h_small:
            user32.SendMessageW(hwnd, 0x0080, 0, int(h_small))  # WM_SETICON, ICON_SMALL
        if h_big:
            user32.SendMessageW(hwnd, 0x0080, 1, int(h_big))    # WM_SETICON, ICON_BIG

        set_class_ptr = getattr(user32, "SetClassLongPtrW", None)
        if set_class_ptr is not None:
            set_class_ptr.argtypes = [wintypes.HWND, ctypes.c_int, ctypes.c_void_p]
            set_class_ptr.restype = ctypes.c_void_p
            if h_big:
                set_class_ptr(hwnd, -14, ctypes.c_void_p(int(h_big)))     # GCLP_HICON
            if h_small:
                set_class_ptr(hwnd, -34, ctypes.c_void_p(int(h_small)))   # GCLP_HICONSM

        return bool(h_small or h_big)
    except Exception:
        return False


def _destroy_icon_handles(icon_refs: list[int]) -> None:
    if not icon_refs:
        return
    try:
        user32 = ctypes.windll.user32
        user32.DestroyIcon.argtypes = [wintypes.HANDLE]
        user32.DestroyIcon.restype = wintypes.BOOL
        for handle in icon_refs:
            if handle:
                user32.DestroyIcon(wintypes.HANDLE(handle))
    except Exception:
        pass
    finally:
        icon_refs.clear()


def _install_console_ctrl_handler(on_close: callable) -> object | None:
    """Register Win32 console control handler so closing terminal cleans routes."""
    try:
        handler_type = ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_uint)

        @handler_type
        def _handler(_ctrl_type: int) -> bool:
            try:
                on_close()
            except Exception:
                pass
            return False

        k32 = ctypes.windll.kernel32
        k32.SetConsoleCtrlHandler.argtypes = [handler_type, wintypes.BOOL]
        k32.SetConsoleCtrlHandler.restype = wintypes.BOOL
        k32.SetConsoleCtrlHandler(_handler, True)
        return _handler
    except Exception:
        return None


def _ensure_std_streams() -> None:
    """Provide devnull streams when launched via pythonw.exe or --noconsole .exe."""
    if sys.stdout is None:
        sys.stdout = open(os.devnull, "w", encoding="utf-8")
    if sys.stderr is None:
        sys.stderr = open(os.devnull, "w", encoding="utf-8")


def main() -> None:
    _ensure_std_streams()
    is_relaunch = "--relaunch" in sys.argv
    mutex_handle = acquire_single_instance_mutex(
        wait_timeout_s=3.0 if is_relaunch else 0.0,
    )
    if mutex_handle is None:
        return

    mutex_lock = threading.Lock()

    def _release_mutex_once() -> None:
        nonlocal mutex_handle
        with mutex_lock:
            h = mutex_handle
            mutex_handle = None
        release_single_instance_mutex(h)

    enable_windows_dpi_awareness()
    set_windows_app_user_model_id()
    paths = resolve_runtime_paths()
    bin_dir = paths["bin_dir"]
    data_dir = paths["data_dir"]
    runtime_dir = paths["runtime_dir"]
    ui_index = paths["ui_index"]
    icon_path = paths["icon_path"]

    store = ProfileStore(data_dir)
    bin_mgr = BinaryManager(bin_dir)
    proc_mgr = SingBoxProcessManager(bin_dir=bin_dir, runtime_dir=runtime_dir)
    proc_mgr.cleanup_orphans()
    ttl_mgr = TtlManager(runtime_dir / "ttl_backup.json")
    if is_admin():
        ttl_mgr.restore_if_stale()

    window_holder: list[webview.Window] = []
    tray_holder: list[TrayManager] = []
    icon_handles: list[int] = []
    quitting = threading.Event()
    quit_lock = threading.Lock()
    quit_started = False
    shutdown_lock = threading.Lock()
    shutdown_done = False

    def _shutdown_once() -> None:
        nonlocal shutdown_done
        with shutdown_lock:
            if shutdown_done:
                return
            shutdown_done = True
        bridge.shutdown()

    def _request_quit(destroy_window: bool = True) -> None:
        nonlocal quit_started
        quitting.set()
        with quit_lock:
            if quit_started:
                return
            quit_started = True
        _release_mutex_once()
        try:
            _shutdown_once()
        finally:
            if tray_holder:
                tray_holder[0].stop()
            if destroy_window and window_holder:
                try:
                    window_holder[0].destroy()
                except Exception:
                    pass

    def _show_window() -> None:
        if window_holder and not quitting.is_set():
            try:
                window_holder[0].show()
                window_holder[0].restore()
                apply_win32_window_icon(window_holder[0], icon_path, icon_handles)
                hwnd = _resolve_window_hwnd(window_holder[0], title="SingTun")
                if hwnd:
                    ctypes.windll.user32.SetForegroundWindow(hwnd)
            except Exception:
                pass

    def _relaunch_with_handoff() -> bool:
        ok = relaunch_as_admin(extra_args=["--relaunch"])
        if ok:
            _release_mutex_once()
        return ok

    bridge = BridgeApi(
        store=store,
        binary_mgr=bin_mgr,
        process_mgr=proc_mgr,
        ttl_mgr=ttl_mgr,
        admin_relauncher=_relaunch_with_handoff,
        on_state_change=lambda st: tray_holder[0].set_state(st) if tray_holder else None,
        on_request_quit=_request_quit,
    )
    proc_mgr._on_unexpected_exit = bridge.handle_unexpected_exit

    tray = TrayManager(
        on_show=_show_window,
        on_toggle_connect=lambda: threading.Thread(
            target=bridge.toggle_connection, daemon=True
        ).start(),
        on_quit=_request_quit,
        icon_path=icon_path,
    )
    tray_holder.append(tray)

    atexit.register(_shutdown_once)
    _ctrl_ref = _install_console_ctrl_handler(_shutdown_once)
    for sig_name in ("SIGINT", "SIGTERM"):
        sig = getattr(signal, sig_name, None)
        if sig is not None:
            try:
                signal.signal(sig, lambda _s, _f: _request_quit())
            except Exception:
                pass

    ui_server, ui_url = start_local_ui_server(ui_index)
    win_x: int | None = None
    win_y: int | None = None
    display_info = get_primary_work_area_and_dpi()
    if display_info is not None:
        work_area, dpi_scale = display_info
        win_x, win_y = compute_centered_window_position(
            WINDOW_WIDTH,
            WINDOW_HEIGHT,
            work_area,
            dpi_scale=dpi_scale,
        )

    is_autostart = "--autostart" in sys.argv
    window = webview.create_window(
        title="SingTun",
        url=ui_url,
        js_api=bridge,
        width=WINDOW_WIDTH,
        height=WINDOW_HEIGHT,
        x=win_x,
        y=win_y,
        min_size=WINDOW_MIN_SIZE,
        resizable=True,
        hidden=is_autostart,
        background_color="#0F172A",
    )
    window_holder.append(window)

    session_ending_hooked: list[object] = []
    centered_on_show = False

    def _on_before_show() -> None:
        if quitting.is_set():
            return
        center_window_on_primary_work_area(window, title="SingTun")

    def _on_shown() -> None:
        nonlocal centered_on_show
        if quitting.is_set():
            return
        if not centered_on_show:
            centered_on_show = True
            center_window_on_primary_work_area(window, title="SingTun")
        apply_win32_window_icon(window, icon_path, icon_handles)
        threading.Timer(
            0.15,
            lambda: None if quitting.is_set() else apply_win32_window_icon(window, icon_path, icon_handles),
        ).start()
        if not session_ending_hooked:
            try:
                from Microsoft.Win32 import SystemEvents

                def _on_session_ending(_sender: object, _args: object) -> None:
                    _request_quit()

                SystemEvents.SessionEnding += _on_session_ending
                session_ending_hooked.append(_on_session_ending)
            except Exception:
                pass
            try:
                native = getattr(window, "native", None)
                if native is not None and hasattr(native, "FormClosing"):
                    def _on_native_closing(_sender: object, args: object) -> None:
                        reason = str(getattr(args, "CloseReason", ""))
                        if reason in ("WindowsShutDown", "TaskManagerClosing", "ApplicationExitCall"):
                            quitting.set()
                            if hasattr(args, "Cancel"):
                                args.Cancel = False
                            _request_quit(destroy_window=False)

                    native.FormClosing += _on_native_closing
            except Exception:
                pass

    def _on_closing() -> bool:
        if quitting.is_set():
            return True
        threading.Timer(0.05, lambda: None if quitting.is_set() else window.hide()).start()
        return False

    if hasattr(window.events, "before_show"):
        window.events.before_show += _on_before_show
    window.events.shown += _on_shown
    window.events.closing += _on_closing

    tray.start()
    if is_autostart:
        def _autostart_worker() -> None:
            if quitting.is_set() or not is_admin() or not bin_mgr.check_status().ready:
                return
            endpoint = bridge.get_active_endpoint()
            if endpoint is None:
                return
            server, port = endpoint
            ready = wait_for_network_ready(
                server=server,
                port=port,
                timeout_s=60.0,
                interval_s=3.0,
                stop_event=quitting,
            )
            if not ready or quitting.is_set():
                return
            if not bridge.process_mgr.is_running():
                bridge.connect()

        threading.Thread(target=_autostart_worker, daemon=True, name="singtun-autostart").start()
    try:
        start_kwargs: dict[str, object] = {"debug": "--debug" in sys.argv}
        if icon_path.is_file():
            start_kwargs["icon"] = str(icon_path)
        webview.start(**start_kwargs)
    finally:
        quitting.set()
        if session_ending_hooked:
            try:
                from Microsoft.Win32 import SystemEvents

                SystemEvents.SessionEnding -= session_ending_hooked[0]
            except Exception:
                pass
        _shutdown_once()
        tray.stop()
        try:
            ui_server.shutdown()
            ui_server.server_close()
        except Exception:
            pass
        _destroy_icon_handles(icon_handles)
        _release_mutex_once()
        _ = _ctrl_ref


if __name__ == "__main__":
    main()
