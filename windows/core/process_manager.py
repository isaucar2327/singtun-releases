"""sing-box subprocess lifecycle, Windows Job Object guard, and route-safe cleanup."""

from __future__ import annotations

import csv
import ctypes
import io
import json
import os
import re
import subprocess
import sys
import threading
import time
from collections import deque
from ctypes import wintypes
from pathlib import Path
from typing import Any, Callable

ANSI_ESCAPE_RE = re.compile(r"\x1b\[[0-9;?]*[ -/]*[@-~]|\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)")


def strip_ansi(text: str) -> str:
    """Remove ANSI/VT color and control escape sequences from log lines."""
    return ANSI_ESCAPE_RE.sub("", text)

JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x00002000
JOB_OBJECT_EXTENDED_LIMIT_INFORMATION_CLASS = 9


class _JOBOBJECT_BASIC_LIMIT_INFORMATION(ctypes.Structure):
    _fields_ = [
        ("PerProcessUserTimeLimit", ctypes.c_int64),
        ("PerJobUserTimeLimit", ctypes.c_int64),
        ("LimitFlags", wintypes.DWORD),
        ("MinimumWorkingSetSize", ctypes.c_size_t),
        ("MaximumWorkingSetSize", ctypes.c_size_t),
        ("ActiveProcessLimit", wintypes.DWORD),
        ("Affinity", ctypes.c_size_t),
        ("PriorityClass", wintypes.DWORD),
        ("SchedulingClass", wintypes.DWORD),
    ]


class _IO_COUNTERS(ctypes.Structure):
    _fields_ = [
        ("ReadOperationCount", ctypes.c_uint64),
        ("WriteOperationCount", ctypes.c_uint64),
        ("OtherOperationCount", ctypes.c_uint64),
        ("ReadTransferCount", ctypes.c_uint64),
        ("WriteTransferCount", ctypes.c_uint64),
        ("OtherTransferCount", ctypes.c_uint64),
    ]


class _JOBOBJECT_EXTENDED_LIMIT_INFORMATION(ctypes.Structure):
    _fields_ = [
        ("BasicLimitInformation", _JOBOBJECT_BASIC_LIMIT_INFORMATION),
        ("IoInfo", _IO_COUNTERS),
        ("ProcessMemoryLimit", ctypes.c_size_t),
        ("JobMemoryLimit", ctypes.c_size_t),
        ("PeakProcessMemoryUsed", ctypes.c_size_t),
        ("PeakJobMemoryUsed", ctypes.c_size_t),
    ]


def _configure_kernel32_job_api(kernel32: Any) -> None:
    """Declare 64-bit safe ctypes signatures for Win32 Job Object and handle APIs."""
    kernel32.CreateJobObjectW.argtypes = [ctypes.c_void_p, wintypes.LPCWSTR]
    kernel32.CreateJobObjectW.restype = wintypes.HANDLE
    kernel32.SetInformationJobObject.argtypes = [
        wintypes.HANDLE,
        ctypes.c_int,
        ctypes.c_void_p,
        wintypes.DWORD,
    ]
    kernel32.SetInformationJobObject.restype = wintypes.BOOL
    kernel32.AssignProcessToJobObject.argtypes = [wintypes.HANDLE, wintypes.HANDLE]
    kernel32.AssignProcessToJobObject.restype = wintypes.BOOL
    kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
    kernel32.CloseHandle.restype = wintypes.BOOL


def _has_attached_console() -> bool:
    """Return True if the current process owns or is attached to a Windows console (incl. ConPTY)."""
    try:
        k32 = ctypes.windll.kernel32
        k32.GetConsoleWindow.argtypes = []
        k32.GetConsoleWindow.restype = wintypes.HWND
        k32.GetConsoleCP.argtypes = []
        k32.GetConsoleCP.restype = wintypes.UINT
        k32.GetConsoleOutputCP.argtypes = []
        k32.GetConsoleOutputCP.restype = wintypes.UINT
        return bool(k32.GetConsoleWindow() or k32.GetConsoleCP() or k32.GetConsoleOutputCP())
    except Exception:
        return False


def _attach_to_kill_on_close_job(proc_handle: int) -> int | None:
    """Bind child process to a Windows Job Object so OS kills it if Python crashes."""
    try:
        kernel32 = ctypes.windll.kernel32
        _configure_kernel32_job_api(kernel32)
        job_handle = kernel32.CreateJobObjectW(None, None)
        if not job_handle:
            return None
        info = _JOBOBJECT_EXTENDED_LIMIT_INFORMATION()
        info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        ok = kernel32.SetInformationJobObject(
            job_handle,
            JOB_OBJECT_EXTENDED_LIMIT_INFORMATION_CLASS,
            ctypes.byref(info),
            ctypes.sizeof(info),
        )
        if not ok:
            kernel32.CloseHandle(job_handle)
            return None
        if not kernel32.AssignProcessToJobObject(job_handle, wintypes.HANDLE(int(proc_handle))):
            kernel32.CloseHandle(job_handle)
            return None
        return int(job_handle)
    except (AttributeError, OSError):
        return None


def _close_handle(handle: int | None) -> None:
    if handle is None or int(handle) <= 0:
        return
    try:
        kernel32 = ctypes.windll.kernel32
        kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
        kernel32.CloseHandle.restype = wintypes.BOOL
        kernel32.CloseHandle(wintypes.HANDLE(int(handle)))
    except (AttributeError, OSError):
        pass


def _query_tasklist_rows(pid: int, timeout: float = 3.0) -> list[list[str]]:
    out = subprocess.check_output(
        ["tasklist", "/FI", f"PID eq {pid}", "/FO", "CSV", "/NH"],
        text=True,
        stdin=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        timeout=max(0.5, float(timeout)),
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    return list(csv.reader(io.StringIO(out)))


def _is_pid_running(pid: int) -> bool:
    try:
        target = str(int(pid))
        for row in _query_tasklist_rows(int(pid)):
            if len(row) >= 2 and row[1].strip() == target:
                return True
        return False
    except Exception:
        return False


def _is_singbox_pid(pid: int) -> bool:
    try:
        target = str(int(pid))
        for row in _query_tasklist_rows(int(pid)):
            if (
                len(row) >= 2
                and row[0].strip().lower() == "sing-box.exe"
                and row[1].strip() == target
            ):
                return True
        return False
    except Exception:
        return False


class _PROCESSENTRY32W(ctypes.Structure):
    _fields_ = [
        ("dwSize", wintypes.DWORD),
        ("cntUsage", wintypes.DWORD),
        ("th32ProcessID", wintypes.DWORD),
        ("th32DefaultHeapID", ctypes.c_void_p),
        ("th32ModuleID", wintypes.DWORD),
        ("cntThreads", wintypes.DWORD),
        ("th32ParentProcessID", wintypes.DWORD),
        ("pcPriClassBase", ctypes.c_long),
        ("dwFlags", wintypes.DWORD),
        ("szExeFile", wintypes.WCHAR * 260),
    ]


def _find_matching_singbox_pids(exe_path: Path) -> list[int]:
    """Return PIDs of running sing-box.exe processes matching `exe_path`."""
    if os.name != "nt" or not exe_path.is_file():
        return []
    target_norm = os.path.normcase(os.path.normpath(str(exe_path.resolve())))
    pids: list[int] = []
    try:
        k32 = ctypes.windll.kernel32
        k32.CreateToolhelp32Snapshot.argtypes = [wintypes.DWORD, wintypes.DWORD]
        k32.CreateToolhelp32Snapshot.restype = wintypes.HANDLE
        k32.Process32FirstW.argtypes = [wintypes.HANDLE, ctypes.POINTER(_PROCESSENTRY32W)]
        k32.Process32FirstW.restype = wintypes.BOOL
        k32.Process32NextW.argtypes = [wintypes.HANDLE, ctypes.POINTER(_PROCESSENTRY32W)]
        k32.Process32NextW.restype = wintypes.BOOL
        k32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
        k32.OpenProcess.restype = wintypes.HANDLE
        k32.QueryFullProcessImageNameW.argtypes = [
            wintypes.HANDLE,
            wintypes.DWORD,
            wintypes.LPWSTR,
            ctypes.POINTER(wintypes.DWORD),
        ]
        k32.QueryFullProcessImageNameW.restype = wintypes.BOOL
        k32.CloseHandle.argtypes = [wintypes.HANDLE]
        k32.CloseHandle.restype = wintypes.BOOL

        invalid_handle = wintypes.HANDLE(-1).value
        snap = k32.CreateToolhelp32Snapshot(0x00000002, 0)  # TH32CS_SNAPPROCESS
        if not snap or snap == invalid_handle:
            return []
        try:
            entry = _PROCESSENTRY32W()
            entry.dwSize = ctypes.sizeof(_PROCESSENTRY32W)
            ok = k32.Process32FirstW(snap, ctypes.byref(entry))
            while ok:
                if entry.szExeFile.lower() == "sing-box.exe" and entry.th32ProcessID > 0:
                    proc_h = k32.OpenProcess(0x1000, False, entry.th32ProcessID)  # PROCESS_QUERY_LIMITED_INFORMATION
                    if proc_h:
                        try:
                            buf = ctypes.create_unicode_buffer(1024)
                            size = wintypes.DWORD(len(buf))
                            if k32.QueryFullProcessImageNameW(proc_h, 0, buf, ctypes.byref(size)):
                                proc_norm = os.path.normcase(os.path.normpath(buf.value))
                                if proc_norm == target_norm:
                                    pids.append(int(entry.th32ProcessID))
                        finally:
                            k32.CloseHandle(proc_h)
                ok = k32.Process32NextW(snap, ctypes.byref(entry))
        finally:
            k32.CloseHandle(snap)
    except Exception:
        return []
    return pids


def _build_signal_break_command(pid: int) -> list[str]:
    """Build command to invoke the isolated --signal-break helper."""
    if getattr(sys, "frozen", False):
        return [sys.executable, "--signal-break", str(int(pid))]
    app_py = Path(__file__).resolve().parent.parent / "app.py"
    return [sys.executable, str(app_py), "--signal-break", str(int(pid))]


def _send_signal_break_helper(pid: int, timeout: float = 1.2) -> tuple[bool, str]:
    """Spawn an isolated short-lived --signal-break helper so GUI std handles stay untouched."""
    cmd = _build_signal_break_command(pid)
    try:
        res = subprocess.run(
            cmd,
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            errors="replace",
            timeout=max(0.2, float(timeout)),
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if res.returncode == 0:
            return True, ""
        detail = (res.stderr or res.stdout or "").strip()
        return False, detail or f"signal-break rc={res.returncode}"
    except Exception as exc:
        return False, str(exc)


def _force_kill_pid_tree(pid: int, timeout: float = 0.7) -> None:
    """Force-kill a stuck process tree silently via taskkill /F /PID /T."""
    try:
        subprocess.run(
            ["taskkill", "/F", "/PID", str(int(pid)), "/T"],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=max(0.2, float(timeout)),
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
    except Exception:
        pass


def _terminate_pid_gracefully(pid: int) -> None:
    try:
        subprocess.run(
            ["taskkill", "/PID", str(pid), "/T"],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=3,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
    except Exception:
        pass
    if _is_pid_running(pid):
        try:
            subprocess.run(
                ["taskkill", "/PID", str(pid), "/T", "/F"],
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=3,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
        except Exception:
            pass


class SingBoxProcessManager:
    """Starts, monitors, and cleanly stops the background sing-box TUN process."""

    def __init__(
        self,
        bin_dir: Path,
        runtime_dir: Path,
        on_log: Callable[[str], None] | None = None,
        on_unexpected_exit: Callable[[int], None] | None = None,
    ) -> None:
        self.bin_dir = Path(bin_dir).resolve()
        self.runtime_dir = Path(runtime_dir).resolve()
        self.singbox_exe = self.bin_dir / "sing-box.exe"
        self.wintun_dll = self.bin_dir / "wintun.dll"
        self.config_path = self.runtime_dir / "config.json"
        self.pid_path = self.runtime_dir / "singbox.pid"

        self._on_log = on_log
        self._on_unexpected_exit = on_unexpected_exit
        self._lock = threading.RLock()
        self._proc: subprocess.Popen[str] | None = None
        self._reader_thread: threading.Thread | None = None
        self._job_handle: int | None = None
        self._stopping = False
        self._logs: deque[str] = deque(maxlen=400)
        self._log_version = 0
        self._last_stop_info: dict[str, Any] = {
            "clean_exit": True,
            "stop_method": "none",
            "stop_rc": None,
            "ctrl_break_err": "",
        }

    @property
    def last_stop_info(self) -> dict[str, Any]:
        """Return diagnostic metadata from the most recent stop() invocation."""
        with self._lock:
            return dict(self._last_stop_info)

    def cleanup_orphans(self) -> bool:
        """Terminate any leftover sing-box process from an unclean exit and clean files."""
        cleaned = False
        handled_pids: set[int] = set()
        active_pid = self._proc.pid if self.is_running() and self._proc is not None else None
        if self.pid_path.exists():
            try:
                pid = int(self.pid_path.read_text(encoding="utf-8").strip())
                if pid > 0 and pid != active_pid and _is_singbox_pid(pid):
                    _terminate_pid_gracefully(pid)
                    handled_pids.add(pid)
                    cleaned = True
            except (OSError, ValueError):
                pass
            self._remove_runtime_files()
        elif self.config_path.exists():
            self._remove_runtime_files()

        for orphan_pid in _find_matching_singbox_pids(self.singbox_exe):
            if orphan_pid != active_pid and orphan_pid not in handled_pids:
                _terminate_pid_gracefully(orphan_pid)
                cleaned = True
        return cleaned

    def is_running(self) -> bool:
        with self._lock:
            return self._proc is not None and self._proc.poll() is None

    def get_logs(self) -> list[str]:
        with self._lock:
            return list(self._logs)

    def get_log_version(self) -> int:
        """Return monotonic counter incremented whenever logs change."""
        with self._lock:
            return self._log_version

    def wait_logs_flush(self, timeout: float = 0.5) -> None:
        """Briefly wait for the stdout reader thread to flush trailing lines on early exit."""
        with self._lock:
            reader = self._reader_thread
        if reader is not None and reader.is_alive():
            reader.join(timeout=timeout)

    def clear_logs(self) -> None:
        with self._lock:
            self._logs.clear()
            self._log_version += 1

    def start(self, config: dict[str, Any]) -> None:
        """Write config.json and launch sing-box.exe inside a kill-on-close Job Object."""
        with self._lock:
            if self.is_running():
                raise RuntimeError("sing-box zaten çalışıyor.")
            if not self.singbox_exe.is_file() or not self.wintun_dll.is_file():
                raise FileNotFoundError(
                    "bin/ içinde sing-box.exe veya wintun.dll eksik."
                )

            self.cleanup_orphans()
            self.runtime_dir.mkdir(parents=True, exist_ok=True)
            self.config_path.write_text(
                json.dumps(config, indent=2, ensure_ascii=False),
                encoding="utf-8",
            )

            self._stopping = False
            creationflags = getattr(subprocess, "CREATE_NEW_CONSOLE", 0) | getattr(
                subprocess, "CREATE_NEW_PROCESS_GROUP", 0
            )
            popen_kwargs: dict[str, Any] = {
                "cwd": str(self.bin_dir),
                "stdin": subprocess.DEVNULL,
                "stdout": subprocess.PIPE,
                "stderr": subprocess.STDOUT,
                "text": True,
                "encoding": "utf-8",
                "errors": "replace",
                "creationflags": creationflags,
            }
            startupinfo_cls = getattr(subprocess, "STARTUPINFO", None)
            if startupinfo_cls is not None:
                si = startupinfo_cls()
                si.dwFlags |= getattr(subprocess, "STARTF_USESHOWWINDOW", 0)
                si.wShowWindow = getattr(subprocess, "SW_HIDE", 0)
                popen_kwargs["startupinfo"] = si

            self._proc = subprocess.Popen(
                [
                    str(self.singbox_exe),
                    "run",
                    "--disable-color",
                    "-c",
                    str(self.config_path),
                    "-D",
                    str(self.runtime_dir),
                ],
                **popen_kwargs,
            )
            try:
                self.pid_path.write_text(str(self._proc.pid), encoding="utf-8")
                proc_handle = getattr(self._proc, "_handle", None)
                if proc_handle:
                    self._job_handle = _attach_to_kill_on_close_job(int(proc_handle))

                reader = threading.Thread(
                    target=self._consume_output,
                    args=(self._proc,),
                    daemon=True,
                    name="singbox-log-reader",
                )
                self._reader_thread = reader
                reader.start()
            except Exception:
                proc = self._proc
                self._proc = None
                try:
                    proc.kill()
                except Exception:
                    pass
                _close_handle(self._job_handle)
                self._job_handle = None
                self._remove_runtime_files()
                raise

    def stop(self, timeout: float = 2.5) -> bool:
        """Close sing-box cleanly via isolated CTRL_BREAK_EVENT helper, force-killing after timeout.

        Waits at most `timeout` seconds (default 2.5s) for a graceful rc=0 exit; if still alive,
        immediately force-kills the process (with silent taskkill /F fallback), closes pipes, and
        keeps reader-thread cleanup non-blocking so worst-case stop stays <= ~3.5s.
        """
        with self._lock:
            proc = self._proc
            reader = self._reader_thread
            if proc is None:
                self._remove_runtime_files()
                self._last_stop_info = {
                    "clean_exit": True,
                    "stop_method": "not_running",
                    "stop_rc": None,
                    "ctrl_break_err": "",
                }
                return True
            self._stopping = True
            pid = proc.pid

        graceful_budget = max(0.2, float(timeout))
        deadline = time.monotonic() + graceful_budget
        forced = False
        stop_method = "already_exited"
        ctrl_break_err = ""
        if proc.poll() is None:
            sent, err_msg = _send_signal_break_helper(pid)
            if sent:
                stop_method = "isolated_signal_break"
                remaining = deadline - time.monotonic()
                if remaining > 0.0:
                    try:
                        proc.wait(timeout=remaining)
                    except subprocess.TimeoutExpired:
                        pass
            else:
                ctrl_break_err = err_msg

            if proc.poll() is None:
                forced = True
                stop_method = (
                    "kill_no_signal"
                    if not sent
                    else f"{stop_method}+kill"
                )
                try:
                    proc.kill()
                except Exception:
                    pass
                try:
                    proc.wait(timeout=0.35)
                except subprocess.TimeoutExpired:
                    pass
                if proc.poll() is None:
                    stop_method = f"{stop_method}+taskkill"
                    _force_kill_pid_tree(pid, timeout=0.7)
                    try:
                        proc.wait(timeout=0.25)
                    except subprocess.TimeoutExpired:
                        pass

        stop_rc = proc.poll()
        clean_exit = (not forced) and (stop_rc == 0)

        # Never call stdout.close() cross-thread while reader is actively reading (CPython reentrant error);
        # once the process exits/is killed, EOF lets the reader thread close stdout in its own finally block.
        if reader is not None and reader.is_alive():
            reader.join(timeout=0.15 if forced else 0.25)

        if reader is None or not reader.is_alive():
            stdout = getattr(proc, "stdout", None)
            if stdout is not None:
                try:
                    stdout.close()
                except Exception:
                    pass

        with self._lock:
            _close_handle(self._job_handle)
            self._job_handle = None
            self._proc = None
            self._reader_thread = None
            self._remove_runtime_files()
            self._last_stop_info = {
                "clean_exit": clean_exit,
                "stop_method": stop_method,
                "stop_rc": stop_rc,
                "ctrl_break_err": ctrl_break_err,
            }
        return clean_exit

    def _consume_output(self, proc: subprocess.Popen[str]) -> None:
        stdout = proc.stdout
        if stdout is not None:
            try:
                for raw_line in stdout:
                    line = strip_ansi(raw_line.rstrip("\r\n"))
                    if not line:
                        continue
                    with self._lock:
                        self._logs.append(line)
                        self._log_version += 1
                    if self._on_log is not None:
                        try:
                            self._on_log(line)
                        except Exception:
                            pass
            except Exception:
                pass
            finally:
                try:
                    stdout.close()
                except Exception:
                    pass

        code = proc.poll()
        if code is None:
            try:
                code = proc.wait(timeout=1.0)
            except Exception:
                code = -1

        unexpected = False
        with self._lock:
            if not self._stopping and self._proc is proc:
                unexpected = True
                _close_handle(self._job_handle)
                self._job_handle = None
                self._proc = None
                self._remove_runtime_files()

        if unexpected and self._on_unexpected_exit is not None:
            try:
                self._on_unexpected_exit(int(code))
            except Exception:
                pass

    def _remove_runtime_files(self) -> None:
        for path in (self.pid_path, self.config_path):
            try:
                if path.exists():
                    path.unlink()
            except OSError:
                pass
