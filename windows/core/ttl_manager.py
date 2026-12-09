"""Windows IPv4/IPv6 DefaultHopLimit (TTL) manager for hotspot tethering privacy."""

from __future__ import annotations

import concurrent.futures
import json
import os
import re
import subprocess
import threading
import uuid
from pathlib import Path
from typing import Any, Callable


DEFAULT_WINDOWS_TTL = 128
HOTSPOT_TARGET_TTL = 65


def parse_hop_limit(output: str) -> int | None:
    """Extract the Default Hop Limit integer from `netsh int ipv4/ipv6 show glob`."""
    for line in output.splitlines():
        lowered = line.lower()
        if "hop limit" in lowered or "atlama" in lowered:
            match = re.search(r":\s*(\d+)", line)
            if match:
                return int(match.group(1))
    return None


def _run_netsh_show(
    family: str,
    output_reader: Callable[..., str] | None = None,
    store: str | None = None,
) -> str:
    cmd = ["netsh", "int", family, "show", "glob"]
    if store:
        cmd.append(f"store={store}")
    if output_reader is not None:
        return output_reader(cmd)
    return subprocess.check_output(
        cmd,
        stdin=subprocess.DEVNULL,
        stderr=subprocess.STDOUT,
        text=True,
        errors="replace",
        timeout=2.0,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )


def _run_netsh_set(
    family: str,
    ttl: int,
    runner: Callable[..., Any] | None = None,
    store: str = "active",
) -> None:
    cmd = ["netsh", "int", family, "set", "glob", f"defaultcurhoplimit={ttl}", f"store={store}"]
    if runner is not None:
        res = runner(cmd)
    else:
        res = subprocess.run(
            cmd,
            stdin=subprocess.DEVNULL,
            capture_output=True,
            text=True,
            errors="replace",
            timeout=2.0,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
    if res.returncode != 0:
        detail = (res.stderr or res.stdout or "").strip()
        raise RuntimeError(
            f"netsh {family} TTL={ttl} ({store}) ayarlanamadı: {detail or f'kod {res.returncode}'}"
        )


def set_hop_limits(
    ttl: int,
    runner: Callable[..., Any] | None = None,
    store: str = "active",
) -> None:
    """Set Windows global IPv4 and IPv6 DefaultCurHopLimit to `ttl` (default: active store)."""
    val = int(ttl)
    if not (1 <= val <= 255):
        raise ValueError(f"TTL değeri 1 ile 255 arasında olmalıdır: {ttl}")
    if runner is not None:
        _run_netsh_set("ipv4", val, runner=runner, store=store)
        _run_netsh_set("ipv6", val, runner=runner, store=store)
        return
    with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
        f4 = pool.submit(_run_netsh_set, "ipv4", val, None, store)
        f6 = pool.submit(_run_netsh_set, "ipv6", val, None, store)
        f4.result()
        f6.result()


class TtlManager:
    """Safely applies Hotspot TTL=65 while active and restores Windows default (128)."""

    def __init__(
        self,
        backup_path: Path,
        output_reader: Callable[..., str] | None = None,
        cmd_runner: Callable[..., Any] | None = None,
    ) -> None:
        self.backup_path = Path(backup_path)
        self._output_reader = output_reader
        self._cmd_runner = cmd_runner
        self._lock = threading.RLock()
        self._applied_ttl: int | None = None

    def _read_family_ttl_strict(self, family: str, store: str | None = None) -> int | None:
        try:
            parsed = parse_hop_limit(_run_netsh_show(family, self._output_reader, store=store))
            if parsed is not None and 1 <= parsed <= 255:
                return parsed
        except Exception:
            pass
        return None

    def _read_family_ttl(self, family: str) -> int:
        val = self._read_family_ttl_strict(family)
        return val if val is not None else DEFAULT_WINDOWS_TTL

    def _read_current_ttls_strict(self, store: str | None = None) -> tuple[int | None, int | None]:
        if self._output_reader is not None:
            return (
                self._read_family_ttl_strict("ipv4", store=store),
                self._read_family_ttl_strict("ipv6", store=store),
            )
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            f4 = pool.submit(self._read_family_ttl_strict, "ipv4", store)
            f6 = pool.submit(self._read_family_ttl_strict, "ipv6", store)
            return f4.result(), f6.result()

    def _read_current_ttls(self) -> tuple[int, int]:
        v4, v6 = self._read_current_ttls_strict()
        return (
            v4 if v4 is not None else DEFAULT_WINDOWS_TTL,
            v6 if v6 is not None else DEFAULT_WINDOWS_TTL,
        )

    def _apply_family_targets(
        self,
        target_v4: int,
        target_v6: int,
        store: str = "active",
        only_if_current_equals: int | None = None,
    ) -> None:
        val_v4 = int(target_v4)
        val_v6 = int(target_v6)
        if not (1 <= val_v4 <= 255) or not (1 <= val_v6 <= 255):
            raise ValueError(f"TTL değeri 1 ile 255 arasında olmalıdır: {val_v4}, {val_v6}")

        query_store = "persistent" if store == "persistent" else None
        cur_v4, cur_v6 = self._read_current_ttls_strict(store=query_store)
        if only_if_current_equals is not None:
            need_v4 = cur_v4 == only_if_current_equals and cur_v4 != val_v4
            need_v6 = cur_v6 == only_if_current_equals and cur_v6 != val_v6
        else:
            need_v4 = cur_v4 != val_v4
            need_v6 = cur_v6 != val_v6
        if not need_v4 and not need_v6:
            return

        err_v4: Exception | None = None
        err_v6: Exception | None = None
        if need_v4 and need_v6 and self._cmd_runner is None:
            with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
                f4 = pool.submit(_run_netsh_set, "ipv4", val_v4, None, store)
                f6 = pool.submit(_run_netsh_set, "ipv6", val_v6, None, store)
                try:
                    f4.result()
                except Exception as exc:
                    err_v4 = exc
                try:
                    f6.result()
                except Exception as exc:
                    err_v6 = exc
        else:
            if need_v4:
                try:
                    _run_netsh_set("ipv4", val_v4, runner=self._cmd_runner, store=store)
                except Exception as exc:
                    err_v4 = exc
            if need_v6:
                try:
                    _run_netsh_set("ipv6", val_v6, runner=self._cmd_runner, store=store)
                except Exception as exc:
                    err_v6 = exc

        if err_v4 is not None or err_v6 is not None:
            raise err_v4 or err_v6  # type: ignore[misc]

    def _write_backup_atomic(self, v4: int, v6: int) -> None:
        self.backup_path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.backup_path.with_name(f"{self.backup_path.name}.{uuid.uuid4().hex[:8]}.tmp")
        tmp.write_text(json.dumps({"ipv4": v4, "ipv6": v6}), encoding="utf-8")
        try:
            os.replace(tmp, self.backup_path)
        finally:
            try:
                if tmp.exists():
                    tmp.unlink()
            except OSError:
                pass

    def apply_hotspot_ttl(self, target_ttl: int = HOTSPOT_TARGET_TTL) -> None:
        """Save current Windows TTL (if not already backed up) and apply target TTL when needed."""
        val = int(target_ttl)
        if not (1 <= val <= 255):
            raise ValueError(f"TTL değeri 1 ile 255 arasında olmalıdır: {target_ttl}")
        with self._lock:
            cur_v4, cur_v6 = self._read_current_ttls_strict()
            if not self.backup_path.exists():
                self._write_backup_atomic(
                    cur_v4 if cur_v4 is not None else DEFAULT_WINDOWS_TTL,
                    cur_v6 if cur_v6 is not None else DEFAULT_WINDOWS_TTL,
                )
            if cur_v4 != val or cur_v6 != val:
                need_v4 = cur_v4 != val
                need_v6 = cur_v6 != val
                if need_v4 and need_v6 and self._cmd_runner is None:
                    set_hop_limits(val, runner=None, store="active")
                else:
                    if need_v4:
                        _run_netsh_set("ipv4", val, runner=self._cmd_runner, store="active")
                    if need_v6:
                        _run_netsh_set("ipv6", val, runner=self._cmd_runner, store="active")
            self._applied_ttl = val

    def ensure_hotspot_ttl(self, target_ttl: int = HOTSPOT_TARGET_TTL) -> None:
        """Apply target TTL only if not already active in this session (skips redundant netsh)."""
        with self._lock:
            if self._applied_ttl == int(target_ttl) and self.backup_path.exists():
                return
            self.apply_hotspot_ttl(target_ttl)

    def restore_default_ttl(self, force: bool = False) -> None:
        """Restore saved Windows TTL (or 128 fallback) when needed and remove backup marker."""
        with self._lock:
            if not force and not self.backup_path.exists():
                self._applied_ttl = None
                return

            v4 = DEFAULT_WINDOWS_TTL
            v6 = DEFAULT_WINDOWS_TTL
            if self.backup_path.exists():
                try:
                    saved = json.loads(self.backup_path.read_text(encoding="utf-8"))
                    v4 = int(saved.get("ipv4", DEFAULT_WINDOWS_TTL))
                    v6 = int(saved.get("ipv6", DEFAULT_WINDOWS_TTL))
                except Exception:
                    pass

            self._apply_family_targets(v4, v6, store="active")
            # Also clear any legacy persistent TTL=65 left over from older versions
            try:
                self._apply_family_targets(
                    v4,
                    v6,
                    store="persistent",
                    only_if_current_equals=HOTSPOT_TARGET_TTL,
                )
            except Exception:
                pass

            self._applied_ttl = None
            try:
                if self.backup_path.exists():
                    self.backup_path.unlink()
            except OSError:
                pass

    def restore_if_stale(self) -> bool:
        """Restore TTL on startup if a previous session exited without cleanup."""
        with self._lock:
            if not self.backup_path.exists():
                return False
            try:
                self.restore_default_ttl()
                return True
            except Exception:
                return False
