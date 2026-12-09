"""Windows Scheduled Task auto-start manager and --autostart network readiness waiter."""

from __future__ import annotations

import socket
import subprocess
import sys
import threading
from pathlib import Path
from typing import Any, Callable

TASK_NAME = "SingTunAutoStart"


def build_autostart_command(
    executable: str | None = None,
    script_path: str | None = None,
    frozen: bool | None = None,
) -> str:
    """Build the shell command invoked on Windows logon for --autostart."""
    is_frozen = bool(getattr(sys, "frozen", False)) if frozen is None else frozen
    exe = Path(executable or sys.executable).resolve()
    if is_frozen:
        return f'"{exe}" --autostart'

    target_script = Path(script_path or (Path(__file__).resolve().parent.parent / "app.py")).resolve()
    pythonw = exe.with_name("pythonw.exe")
    runner_exe = pythonw if pythonw.is_file() else exe
    return f'"{runner_exe}" "{target_script}" --autostart'


def set_autostart_enabled(
    enabled: bool,
    executable: str | None = None,
    script_path: str | None = None,
    frozen: bool | None = None,
    runner: Callable[..., Any] | None = None,
) -> None:
    """Create or delete the HIGHEST-privilege ONLOGON Scheduled Task for SingTun."""
    run = runner or _default_runner
    if enabled:
        tr = build_autostart_command(executable=executable, script_path=script_path, frozen=frozen)
        cmd = [
            "schtasks",
            "/Create",
            "/TN",
            TASK_NAME,
            "/TR",
            tr,
            "/SC",
            "ONLOGON",
            "/RL",
            "HIGHEST",
            "/F",
        ]
        res = run(cmd)
        if res.returncode != 0:
            detail = (getattr(res, "stderr", "") or getattr(res, "stdout", "") or "").strip()
            raise RuntimeError(
                f"Otomatik başlatma görevi oluşturulamadı: {detail or f'kod {res.returncode}'}"
            )
    else:
        cmd = ["schtasks", "/Delete", "/TN", TASK_NAME, "/F"]
        res = run(cmd)
        # Ignore missing-task exit code when disabling
        if res.returncode not in (0, 1):
            detail = (getattr(res, "stderr", "") or getattr(res, "stdout", "") or "").strip()
            raise RuntimeError(
                f"Otomatik başlatma görevi silinemedi: {detail or f'kod {res.returncode}'}"
            )


def is_autostart_enabled(runner: Callable[..., Any] | None = None) -> bool:
    """Return True if the SingTunAutoStart Windows Scheduled Task currently exists."""
    run = runner or _default_runner
    try:
        res = run(["schtasks", "/Query", "/TN", TASK_NAME])
        return int(res.returncode) == 0
    except Exception:
        return False


def _default_runner(cmd: list[str]) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        cmd,
        stdin=subprocess.DEVNULL,
        capture_output=True,
        text=True,
        errors="replace",
        timeout=8,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )


def _probe_network(server: str | None = None, port: int = 443) -> bool:
    """Check whether Windows has an active default route and (if given) reachable server."""
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
            udp.connect(("1.1.1.1", 443))
            local_ip = udp.getsockname()[0]
            if not local_ip or local_ip.startswith("127.") or local_ip.startswith("169.254."):
                return False
    except OSError:
        return False

    if server and int(port) > 0:
        try:
            with socket.create_connection((server, int(port)), timeout=2.5):
                return True
        except OSError:
            return False

    return True


def wait_for_network_ready(
    server: str | None = None,
    port: int = 443,
    timeout_s: float = 60.0,
    interval_s: float = 3.0,
    stop_event: threading.Event | None = None,
    probe: Callable[[str | None, int], bool] | None = None,
) -> bool:
    """Wait up to `timeout_s` (60s) at `interval_s` (3s) intervals for usable network."""
    check = probe or _probe_network
    attempts = max(1, int(timeout_s // max(0.5, interval_s)) + 1)
    for idx in range(attempts):
        if stop_event is not None and stop_event.is_set():
            return False
        if check(server, port):
            return True
        if idx == attempts - 1:
            break
        if stop_event is not None:
            if stop_event.wait(interval_s):
                return False
        else:
            import time

            time.sleep(interval_s)
    return False
