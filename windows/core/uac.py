"""Windows UAC privilege detection and elevation helpers."""

from __future__ import annotations

import ctypes
import subprocess
import sys
from pathlib import Path
from typing import Any


def is_admin(shell32: Any | None = None) -> bool:
    """Return True if the current process has Windows administrator privileges."""
    try:
        api = shell32 if shell32 is not None else ctypes.windll.shell32
        return bool(api.IsUserAnAdmin())
    except (AttributeError, OSError):
        return False


def relaunch_as_admin(
    python_exe: str | None = None,
    script_path: str | None = None,
    extra_args: list[str] | None = None,
    shell32: Any | None = None,
    frozen: bool | None = None,
) -> bool:
    """Prompt Windows UAC to relaunch the application with elevated privileges.

    Returns True when ShellExecuteW reports success (> 32), False otherwise.
    """
    is_frozen = bool(getattr(sys, "frozen", False)) if frozen is None else frozen
    exe = python_exe or sys.executable
    if is_frozen:
        args = list(extra_args or [])
        params = subprocess.list2cmdline(args)
        work_dir = str(Path(exe).resolve().parent)
    else:
        target_script = script_path or str(Path(sys.argv[0]).resolve())
        args = [target_script, *(extra_args or [])]
        params = subprocess.list2cmdline(args)
        work_dir = str(Path(target_script).parent)

    try:
        api = shell32 if shell32 is not None else ctypes.windll.shell32
        result = int(api.ShellExecuteW(None, "runas", exe, params, work_dir, 1))
        return result > 32
    except (AttributeError, OSError, ValueError):
        return False
