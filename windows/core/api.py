"""pywebview JS-Python bridge orchestrating profiles, UAC, binaries, TUN, and telemetry."""

from __future__ import annotations

import ctypes
import json
import os
import secrets
import threading
import time
from ctypes import wintypes
from datetime import datetime
from pathlib import Path
from typing import Any, Callable

from core.autostart import set_autostart_enabled
from core.binary_manager import BinaryManager
from core.clash_client import ClashClient, find_free_loopback_port
from core.config_builder import build_singbox_config
from core.parser import ParseError, ProxyProfile, extract_sni_display, parse_share_link
from core.process_manager import SingBoxProcessManager
from core.storage import ProfileStore
from core.subscription import (
    SubscriptionError,
    compute_renewal_status,
    fetch_subscription,
    format_bytes,
    is_subscription_url,
)
from core.ttl_manager import HOTSPOT_TARGET_TTL, TtlManager
from core.uac import is_admin, relaunch_as_admin


def _flush_dns_cache_inproc() -> None:
    """Clear Windows Dnscache in-process without spawning ipconfig.exe (used only after forced kill)."""
    if os.name != "nt":
        return
    try:
        dnsapi = ctypes.WinDLL("dnsapi")
        dnsapi.DnsFlushResolverCache()
    except Exception:
        pass


def read_windows_clipboard() -> str:
    """Read UTF-16 text from the Windows clipboard safely on 64-bit Python."""
    cf_unicode_text = 13
    user32 = ctypes.windll.user32
    kernel32 = ctypes.windll.kernel32

    user32.OpenClipboard.argtypes = [wintypes.HWND]
    user32.OpenClipboard.restype = wintypes.BOOL
    user32.CloseClipboard.argtypes = []
    user32.CloseClipboard.restype = wintypes.BOOL
    user32.IsClipboardFormatAvailable.argtypes = [wintypes.UINT]
    user32.IsClipboardFormatAvailable.restype = wintypes.BOOL
    user32.GetClipboardData.argtypes = [wintypes.UINT]
    user32.GetClipboardData.restype = ctypes.c_void_p
    kernel32.GlobalLock.argtypes = [ctypes.c_void_p]
    kernel32.GlobalLock.restype = ctypes.c_void_p
    kernel32.GlobalUnlock.argtypes = [ctypes.c_void_p]
    kernel32.GlobalUnlock.restype = wintypes.BOOL

    opened = False
    for _ in range(5):
        if user32.OpenClipboard(0):
            opened = True
            break
        time.sleep(0.03)
    if not opened:
        return ""

    try:
        if not user32.IsClipboardFormatAvailable(cf_unicode_text):
            return ""
        handle = user32.GetClipboardData(cf_unicode_text)
        if not handle:
            return ""
        ptr = kernel32.GlobalLock(handle)
        if not ptr:
            return ""
        try:
            return ctypes.wstring_at(ptr) or ""
        finally:
            kernel32.GlobalUnlock(handle)
    finally:
        user32.CloseClipboard()


class BridgeApi:
    """Public methods exposed to the pywebview frontend via window.pywebview.api."""

    def __init__(
        self,
        store: ProfileStore,
        binary_mgr: BinaryManager,
        process_mgr: SingBoxProcessManager,
        ttl_mgr: TtlManager | None = None,
        admin_checker: Callable[[], bool] = is_admin,
        admin_relauncher: Callable[[], bool] = relaunch_as_admin,
        clipboard_reader: Callable[[], str] = read_windows_clipboard,
        subscription_fetcher: Callable[[str], Any] = fetch_subscription,
        autostart_setter: Callable[[bool], None] = set_autostart_enabled,
        on_state_change: Callable[[str], None] | None = None,
        on_request_quit: Callable[[], None] | None = None,
    ) -> None:
        self.store = store
        self.binary_mgr = binary_mgr
        self.process_mgr = process_mgr
        self.ttl_mgr = ttl_mgr
        self._is_admin = admin_checker
        self._relaunch_admin = admin_relauncher
        self._read_clipboard = clipboard_reader
        self._fetch_subscription = subscription_fetcher
        self._set_autostart = autostart_setter
        self._on_state_change = on_state_change
        self._on_request_quit = on_request_quit

        self._lock = threading.RLock()
        self._op_lock = threading.RLock()
        self._connect_cancel = threading.Event()
        self._conn_generation = 0
        self._pending_stop_ms = 0.0
        self._pending_stop_at = 0.0
        self._pending_stop_info: dict[str, Any] = {}
        self._pending_stop_logs: list[str] = []
        self._state = "disconnected"
        self._last_error = ""
        self._disconnecting_count = 0
        self._sub_version = 0
        self._download_status = ""
        self._downloading = False
        self._sub_refreshing = False
        self._session_sub_refreshed = False
        self._up_bps = 0
        self._down_bps = 0
        self._ping_ms: int | None = None

        self._clash_client: ClashClient | None = None
        self._traffic_stop: threading.Event | None = None
        self._traffic_thread: threading.Thread | None = None

        self._profiles: list[dict[str, Any]] = self.store.load_profiles()
        self._settings: dict[str, Any] = self.store.load_settings()
        if (
            self._settings.get("active_profile_id") is None
            and self._profiles
        ):
            self._settings["active_profile_id"] = self._profiles[0]["id"]
            self.store.save_settings(self._settings)

    def _set_state(self, state: str, error: str = "") -> None:
        with self._lock:
            self._state = state
            self._last_error = error
        if self._on_state_change is not None:
            try:
                self._on_state_change(state)
            except Exception:
                pass

    def handle_unexpected_exit(self, code: int | None = None) -> None:
        """Reset telemetry, close ClashClient, restore TTL, and report unexpected sing-box exit."""
        with self._lock:
            if self._disconnecting_count > 0 or self._state in ("connecting", "disconnected"):
                return
        with self._op_lock:
            with self._lock:
                if (
                    self._disconnecting_count > 0
                    or self._state != "connected"
                    or self.process_mgr.is_running()
                ):
                    return
                self._conn_generation += 1
                self._session_sub_refreshed = False
                self._up_bps = 0
                self._down_bps = 0
                self._ping_ms = None
                client = self._clash_client
                self._clash_client = None
            self._stop_telemetry()
            if client is not None:
                close_fn = getattr(client, "close", None)
                if callable(close_fn):
                    try:
                        close_fn()
                    except Exception:
                        pass
            self._restore_ttl_safe()
            detail = (
                f"sing-box beklenmedik şekilde kapandı (kod {code})."
                if code is not None
                else "sing-box beklenmedik şekilde kapandı."
            )
            self._set_state("error", detail)

    def get_active_endpoint(self) -> tuple[str, int] | None:
        """Return (server, port) of the currently selected profile if available."""
        with self._lock:
            active = self._active_profile_dict()
            if not active:
                return None
            prof = ProxyProfile.from_dict(active)
            if not prof.server or prof.port <= 0:
                return None
            return prof.server, prof.port

    def _restore_ttl_safe(self) -> None:
        if self.ttl_mgr is None:
            return
        try:
            self.ttl_mgr.restore_default_ttl()
        except Exception:
            pass

    def _timing_file_path(self) -> Path:
        rt_dir = getattr(self.process_mgr, "runtime_dir", None)
        if isinstance(rt_dir, (str, Path)):
            return Path(rt_dir) / "last_connect_timing.json"
        return self.store.data_dir.parent / "runtime" / "last_connect_timing.json"

    def _stop_start_log_path(self) -> Path:
        return self._timing_file_path().with_name("last_singbox_stop_start.log")

    def _safe_logs_tail(self, limit: int = 15) -> list[str]:
        getter = getattr(self.process_mgr, "get_logs", None)
        if not callable(getter):
            return []
        try:
            raw = getter()
            if isinstance(raw, list):
                return [str(x) for x in raw[-limit:]]
        except Exception:
            pass
        return []

    def _record_connect_timing(self, payload: dict[str, Any]) -> None:
        path = self._timing_file_path()
        try:
            path.parent.mkdir(parents=True, exist_ok=True)
            tmp = path.with_name(f"{path.name}.{secrets.token_hex(4)}.tmp")
            tmp.write_text(
                json.dumps(payload, indent=2, ensure_ascii=False),
                encoding="utf-8",
            )
            try:
                os.replace(tmp, path)
            finally:
                if tmp.exists():
                    tmp.unlink()

            log_path = self._stop_start_log_path()
            tmp_log = log_path.with_name(f"{log_path.name}.{secrets.token_hex(4)}.tmp")
            lines = [
                f"[{datetime.now().strftime('%Y-%m-%d %H:%M:%S')}] mode={payload.get('mode')} tun={payload.get('tun_interface')} "
                f"a_stop_ms={payload.get('a_stop_ms')} b_ttl_ms={payload.get('b_ttl_ms')} "
                f"c_start_ms={payload.get('c_start_ms')} d_clash_ready_ms={payload.get('d_clash_ready_ms')} "
                f"total_ms={payload.get('total_ms')} clean_exit={payload.get('clean_exit')} "
                f"stop_method={payload.get('stop_method')} stop_rc={payload.get('stop_rc')} "
                f"ctrl_break_err={payload.get('ctrl_break_err')!r}",
                "--- STOP LOGS (last 15) ---",
                *(payload.get("stop_logs_tail") or ["<none>"]),
                "--- START LOGS (last 15) ---",
                *(payload.get("start_logs_tail") or ["<none>"]),
            ]
            tmp_log.write_text("\n".join(lines) + "\n", encoding="utf-8")
            try:
                os.replace(tmp_log, log_path)
            finally:
                if tmp_log.exists():
                    tmp_log.unlink()
        except OSError:
            pass

    def _active_profile_dict(self) -> dict[str, Any] | None:
        active_id = self._settings.get("active_profile_id")
        for item in self._profiles:
            if item.get("id") == active_id:
                return item
        return None

    def _serialize_profile(self, item: dict[str, Any]) -> dict[str, Any]:
        prof = ProxyProfile.from_dict(item)
        return {
            "id": prof.id,
            "name": prof.name,
            "protocol": prof.protocol,
            "server": prof.server,
            "port": prof.port,
            "network": prof.network,
            "security": prof.security,
            "sni_display": extract_sni_display(prof),
            "from_subscription": bool(prof.subscription_url),
        }

    def _build_subscription_snapshot(self) -> dict[str, Any]:
        sub_url = str(self._settings.get("subscription_url") or "")
        used = self._settings.get("subscription_used_bytes")
        total = self._settings.get("subscription_total_bytes")
        expire = self._settings.get("subscription_expire")
        manual_day = self._settings.get("subscription_reset_day")
        server_day = self._settings.get("subscription_server_reset_day")
        updated_at = self._settings.get("subscription_updated_at")
        renewal = compute_renewal_status(expire_ts=expire, manual_reset_day=manual_day)
        updated_label = ""
        if updated_at:
            try:
                updated_label = datetime.fromtimestamp(int(updated_at)).strftime("%d.%m %H:%M")
            except (OSError, OverflowError, ValueError):
                updated_label = ""
        return {
            "url": sub_url,
            "configured": bool(sub_url),
            "refreshing": self._sub_refreshing,
            "used_bytes": used,
            "used_formatted": format_bytes(used),
            "total_bytes": total,
            "expire": expire,
            "reset_day": manual_day,
            "server_reset_day": server_day,
            "effective_day": renewal["effective_day"],
            "days_left": renewal["days_left"],
            "renewal_source": renewal["source"],
            "renewal_label": renewal["label"],
            "updated_at": updated_at,
            "updated_label": updated_label,
        }

    def get_state(self, last_log_version: int | None = None) -> dict[str, Any]:
        """Return full UI state snapshot for polling or initial render."""
        unexpected_dead = False
        with self._lock:
            if (
                self._state == "connected"
                and self._disconnecting_count == 0
                and not self.process_mgr.is_running()
            ):
                unexpected_dead = True
        if unexpected_dead:
            self.handle_unexpected_exit(None)

        with self._lock:
            bin_status = self.binary_mgr.check_status()
            active = self._active_profile_dict()
            get_ver = getattr(self.process_mgr, "get_log_version", None)
            log_version: int | None = None
            if callable(get_ver):
                try:
                    raw_ver = get_ver()
                    if isinstance(raw_ver, int):
                        log_version = raw_ver
                except Exception:
                    log_version = None

            logs_unchanged = (
                last_log_version is not None
                and log_version is not None
                and int(last_log_version) == log_version
            )
            logs_payload = None if logs_unchanged else self.process_mgr.get_logs()[-150:]
            return {
                "is_admin": self._is_admin(),
                "binaries": bin_status.to_dict(),
                "downloading": self._downloading,
                "download_status": self._download_status,
                "state": self._state,
                "last_error": self._last_error,
                "block_ipv6": bool(self._settings.get("block_ipv6", True)),
                "hotspot_ttl": bool(self._settings.get("hotspot_ttl", True)),
                "auto_connect": bool(self._settings.get("auto_connect", False)),
                "subscription": self._build_subscription_snapshot(),
                "active_profile_id": active["id"] if active else None,
                "active_profile": self._serialize_profile(active) if active else None,
                "profiles": [self._serialize_profile(p) for p in self._profiles],
                "up_bps": self._up_bps,
                "down_bps": self._down_bps,
                "ping_ms": self._ping_ms,
                "log_version": log_version,
                "logs_unchanged": logs_unchanged,
                "logs": logs_payload,
            }

    def import_from_clipboard(self) -> dict[str, Any]:
        """Read clipboard text via Win32 API and import link or subscription URL."""
        try:
            raw = (self._read_clipboard() or "").strip()
        except Exception as exc:
            return {"ok": False, "error": f"Pano okunamadı: {exc}"}
        if not raw:
            return {"ok": False, "error": "Pano boş veya geçerli metin içermiyor."}

        candidate = raw
        if not raw.lower().startswith(("vless://", "vmess://", "http://", "https://")):
            for line in raw.splitlines():
                stripped = line.strip()
                if stripped.lower().startswith(("vless://", "vmess://", "http://", "https://")):
                    candidate = stripped
                    break
        return self.import_uri(candidate)

    def import_uri(self, uri: str) -> dict[str, Any]:
        """Parse and save a single share link or fetch a http(s) subscription URL."""
        cleaned = (uri or "").strip()
        if is_subscription_url(cleaned):
            return self.import_subscription(cleaned)

        try:
            profile = parse_share_link(cleaned)
        except ParseError as exc:
            return {"ok": False, "error": str(exc)}

        data = profile.to_dict()
        with self._lock:
            self._profiles.append(data)
            self._settings["active_profile_id"] = profile.id
            self.store.save_profiles(self._profiles)
            self.store.save_settings(self._settings)
        return {"ok": True, "profile": self._serialize_profile(data)}

    def import_subscription(self, url: str) -> dict[str, Any]:
        """Fetch and store a 3x-ui subscription URL, preserving manual profiles."""
        return self._apply_subscription_fetch(url=url, auto=False, reload_if_changed=True)

    def refresh_subscription(self, auto: bool = False) -> dict[str, Any]:
        """Refresh the saved subscription URL; auto-refresh runs only while connected."""
        with self._lock:
            sub_url = str(self._settings.get("subscription_url") or "").strip()
            if not sub_url:
                return {"ok": False, "error": "Kayıtlı abonelik bağlantısı yok."}
            if auto and not (self._state == "connected" and self.process_mgr.is_running()):
                return {"ok": False, "skipped": True}
            expected_gen = self._conn_generation if auto else None
        return self._apply_subscription_fetch(
            url=sub_url,
            auto=auto,
            reload_if_changed=not auto,
            expected_gen=expected_gen,
        )

    def _apply_subscription_fetch(
        self,
        url: str,
        auto: bool,
        reload_if_changed: bool,
        expected_gen: int | None = None,
    ) -> dict[str, Any]:
        with self._lock:
            if self._sub_refreshing:
                return {"ok": False, "error": "Abonelik güncellemesi zaten devam ediyor."}
            self._sub_refreshing = True
            start_sub_version = self._sub_version

        try:
            result = self._fetch_subscription(url)
        except SubscriptionError as exc:
            return {"ok": False, "error": str(exc)}
        except Exception as exc:
            return {"ok": False, "error": f"Abonelik güncellenemedi: {exc}"}
        finally:
            with self._lock:
                self._sub_refreshing = False

        tunnel_changed = False
        was_connected = False
        with self._lock:
            if self._sub_version != start_sub_version:
                return {"ok": False, "skipped": True}
            if auto and (
                not (self._state == "connected" and self.process_mgr.is_running())
                or (expected_gen is not None and self._conn_generation != expected_gen)
            ):
                return {"ok": False, "skipped": True}
            was_connected = self._state == "connected" and self.process_mgr.is_running()
            prev_active = self._active_profile_dict()
            prev_key = self._profile_match_key(prev_active) if prev_active else None
            prev_sig = self._tunnel_signature(prev_active) if prev_active else None

            manual_profiles = [p for p in self._profiles if not p.get("subscription_url")]
            fetched_dicts: list[dict[str, Any]] = []
            matched_new_id: str | None = None
            matched_new_sig: tuple[Any, ...] | None = None

            for prof in result.profiles:
                d = prof.to_dict()
                d["subscription_url"] = result.url
                if prev_active and prev_active.get("subscription_url") and prev_key == self._profile_match_key(d):
                    d["id"] = prev_active["id"]
                    matched_new_id = d["id"]
                    matched_new_sig = self._tunnel_signature(d)
                fetched_dicts.append(d)

            self._profiles = manual_profiles + fetched_dicts
            if prev_active and not prev_active.get("subscription_url"):
                next_active_id = prev_active["id"]
            elif matched_new_id:
                next_active_id = matched_new_id
                tunnel_changed = prev_sig != matched_new_sig
            else:
                next_active_id = fetched_dicts[0]["id"] if fetched_dicts else (manual_profiles[0]["id"] if manual_profiles else None)
                if prev_active and prev_active.get("subscription_url"):
                    tunnel_changed = True

            self._settings["active_profile_id"] = next_active_id
            self._settings["subscription_url"] = result.url
            if result.used_bytes is not None:
                self._settings["subscription_used_bytes"] = result.used_bytes
            if result.total_bytes is not None:
                self._settings["subscription_total_bytes"] = result.total_bytes
            self._settings["subscription_expire"] = result.expire_ts
            self._settings["subscription_server_reset_day"] = result.server_reset_day
            self._settings["subscription_updated_at"] = result.updated_at
            self._sub_version += 1

            self.store.save_profiles(self._profiles)
            self.store.save_settings(self._settings)
            sub_snap = self._build_subscription_snapshot()
            first_serialized = self._serialize_profile(fetched_dicts[0]) if fetched_dicts else None

        if was_connected and reload_if_changed and tunnel_changed:
            self._restart_tunnel_if_connected()

        return {
            "ok": True,
            "is_subscription": True,
            "count": len(fetched_dicts),
            "skipped": result.skipped_count,
            "profile": first_serialized,
            "subscription": sub_snap,
        }

    @staticmethod
    def _profile_match_key(item: dict[str, Any] | None) -> tuple[Any, ...] | None:
        if not item:
            return None
        return (
            item.get("protocol"),
            item.get("server"),
            item.get("port"),
            item.get("uuid"),
        )

    @staticmethod
    def _tunnel_signature(item: dict[str, Any] | None) -> tuple[Any, ...] | None:
        """Compare effective sing-box fields; ignores rotating 3x-ui Reality short_id/spx/remark."""
        if not item:
            return None
        return (
            item.get("protocol"),
            item.get("server"),
            item.get("port"),
            item.get("uuid"),
            item.get("network"),
            item.get("security"),
            item.get("sni"),
            item.get("host"),
            item.get("ws_path"),
            item.get("service_name"),
            item.get("fingerprint"),
            tuple(item.get("alpn") or ()),
            bool(item.get("allow_insecure", False)),
            item.get("public_key"),
            item.get("flow"),
            item.get("alter_id"),
            item.get("cipher"),
            item.get("max_early_data"),
            item.get("early_data_header_name"),
        )

    def remove_subscription(self) -> dict[str, Any]:
        """Clear saved subscription URL/metadata and remove subscription-sourced profiles."""
        with self._lock:
            active = self._active_profile_dict()
            was_active_sub = bool(active and active.get("subscription_url"))
            was_active = self._state in ("connected", "connecting") or self.process_mgr.is_running()
        if was_active_sub and was_active:
            self.disconnect()

        with self._lock:
            self._sub_version += 1
            self._profiles = [p for p in self._profiles if not p.get("subscription_url")]
            self._settings["subscription_url"] = ""
            self._settings["subscription_used_bytes"] = None
            self._settings["subscription_total_bytes"] = None
            self._settings["subscription_expire"] = None
            self._settings["subscription_server_reset_day"] = None
            self._settings["subscription_updated_at"] = None
            if was_active_sub or not any(
                p.get("id") == self._settings.get("active_profile_id") for p in self._profiles
            ):
                self._settings["active_profile_id"] = (
                    self._profiles[0]["id"] if self._profiles else None
                )
            self.store.save_profiles(self._profiles)
            self.store.save_settings(self._settings)
        return {"ok": True}

    def set_subscription_reset_day(self, day: Any) -> dict[str, Any]:
        """Set manual monthly renewal day (1..31) or None/auto to follow server expire."""
        if day in (None, "", "auto"):
            parsed: int | None = None
        else:
            try:
                val = int(day)
            except (TypeError, ValueError):
                return {"ok": False, "error": "Yenileme günü 1 ile 31 arasında olmalıdır."}
            if not (1 <= val <= 31):
                return {"ok": False, "error": "Yenileme günü 1 ile 31 arasında olmalıdır."}
            parsed = val

        with self._lock:
            self._settings["subscription_reset_day"] = parsed
            self.store.save_settings(self._settings)
            snap = self._build_subscription_snapshot()
        return {"ok": True, "subscription": snap}

    def _close_clash_before_stop(self) -> None:
        """Close telemetry WS and active Clash tunnel sockets quickly before stopping sing-box."""
        self._stop_telemetry()
        with self._lock:
            client = self._clash_client
            self._clash_client = None
        if client is not None:
            close_conns = getattr(client, "close_all_connections", None)
            if callable(close_conns):
                try:
                    close_conns(timeout=0.25)
                except Exception:
                    pass
            close_fn = getattr(client, "close", None)
            if callable(close_fn):
                try:
                    close_fn()
                except Exception:
                    pass

    def _restart_tunnel_if_connected(self, force_connect: bool = False) -> dict[str, Any]:
        """Restart sing-box cleanly while keeping Hotspot TTL=65 uninterrupted."""
        with self._op_lock:
            with self._lock:
                was_active = force_connect or self._state in ("connected", "connecting") or self.process_mgr.is_running()
            if not was_active:
                return {"ok": True}

            self._set_state("connecting")
            t_stop0 = time.perf_counter()
            self._close_clash_before_stop()
            clean_exit = self.process_mgr.stop()
            with self._lock:
                self._up_bps = 0
                self._down_bps = 0
                self._ping_ms = None
            if not clean_exit:
                # Forced termination releases Wintun handles asynchronously in kernel.
                time.sleep(0.05)
            stop_ms = (time.perf_counter() - t_stop0) * 1000.0
            stop_info = self._read_stop_info()
            stop_logs = self._safe_logs_tail(15)
            with self._lock:
                self._pending_stop_info = stop_info
                self._pending_stop_logs = stop_logs
            return self._connect_locked(
                preserve_ttl=True,
                a_stop_ms=stop_ms,
                mode="restart",
            )

    def _read_stop_info(self) -> dict[str, Any]:
        raw = getattr(self.process_mgr, "last_stop_info", None)
        if isinstance(raw, dict):
            return {
                "clean_exit": raw.get("clean_exit"),
                "stop_method": raw.get("stop_method"),
                "stop_rc": raw.get("stop_rc"),
                "ctrl_break_err": raw.get("ctrl_break_err"),
            }
        return {
            "clean_exit": None,
            "stop_method": None,
            "stop_rc": None,
            "ctrl_break_err": "",
        }

    def select_profile(self, profile_id: str) -> dict[str, Any]:
        """Switch active profile; restarts tunnel if currently connected."""
        with self._lock:
            if not any(p.get("id") == profile_id for p in self._profiles):
                return {"ok": False, "error": "Profil bulunamadı."}
            self._settings["active_profile_id"] = profile_id
            self.store.save_settings(self._settings)
            was_active = self._state in ("connected", "connecting") or self.process_mgr.is_running()

        if was_active:
            self._connect_cancel.set()
            with self._op_lock:
                return self._restart_tunnel_if_connected(force_connect=True)
        return {"ok": True}

    def delete_profile(self, profile_id: str) -> dict[str, Any]:
        """Delete a profile; disconnects first if deleting the active connected one."""
        with self._lock:
            was_active = self._settings.get("active_profile_id") == profile_id
            tunnel_active = self._state in ("connected", "connecting") or self.process_mgr.is_running()
        if was_active and tunnel_active:
            self.disconnect()

        with self._lock:
            self._profiles = [p for p in self._profiles if p.get("id") != profile_id]
            if self._settings.get("active_profile_id") == profile_id:
                self._settings["active_profile_id"] = (
                    self._profiles[0]["id"] if self._profiles else None
                )
            self.store.save_profiles(self._profiles)
            self.store.save_settings(self._settings)
        return {"ok": True}

    def set_block_ipv6(self, enabled: bool) -> dict[str, Any]:
        """Persist IPv6 leak-blocking toggle; restarts tunnel if active."""
        with self._lock:
            self._settings["block_ipv6"] = bool(enabled)
            self.store.save_settings(self._settings)
            was_active = self._state in ("connected", "connecting") or self.process_mgr.is_running()

        if was_active:
            self._connect_cancel.set()
            with self._op_lock:
                return self._restart_tunnel_if_connected(force_connect=True)
        return {"ok": True, "block_ipv6": bool(enabled)}

    def set_hotspot_ttl(self, enabled: bool) -> dict[str, Any]:
        """Persist Hotspot TTL=65 toggle and apply or restore immediately if connected."""
        with self._lock:
            self._settings["hotspot_ttl"] = bool(enabled)
            self.store.save_settings(self._settings)

        with self._op_lock:
            with self._lock:
                is_conn = self._state in ("connected", "connecting") or self.process_mgr.is_running()
            if is_conn and self.ttl_mgr is not None:
                try:
                    if enabled:
                        self.ttl_mgr.apply_hotspot_ttl(HOTSPOT_TARGET_TTL)
                    else:
                        self.ttl_mgr.restore_default_ttl()
                except Exception as exc:
                    return {"ok": False, "error": str(exc)}
        return {"ok": True, "hotspot_ttl": bool(enabled)}

    def set_auto_connect(self, enabled: bool) -> dict[str, Any]:
        """Register or remove Windows ONLOGON Scheduled Task for silent startup connect."""
        target = bool(enabled)
        if target and not self._is_admin():
            return {
                "ok": False,
                "error": "Otomatik başlatma görevini kaydetmek için Yönetici yetkisi gereklidir.",
            }
        try:
            self._set_autostart(target)
        except Exception as exc:
            return {"ok": False, "error": str(exc)}

        with self._lock:
            self._settings["auto_connect"] = target
            self.store.save_settings(self._settings)
        return {"ok": True, "auto_connect": target}

    def download_binaries(self) -> dict[str, Any]:
        """Download missing sing-box.exe and/or wintun.dll into bin/."""
        with self._lock:
            if self._downloading:
                return {"ok": False, "error": "İndirme zaten devam ediyor."}
            self._downloading = True
            self._download_status = "İndirme başlatılıyor..."

        def _progress(msg: str) -> None:
            with self._lock:
                self._download_status = msg

        try:
            status = self.binary_mgr.ensure_binaries(progress_cb=_progress)
            return {"ok": status.ready, "binaries": status.to_dict()}
        except Exception as exc:
            with self._lock:
                self._download_status = f"Hata: {exc}"
            return {"ok": False, "error": str(exc)}
        finally:
            with self._lock:
                self._downloading = False

    def request_admin_relaunch(self) -> dict[str, Any]:
        """Prompt UAC elevation and exit current unprivileged instance on approval."""
        ok = self._relaunch_admin()
        if not ok:
            return {
                "ok": False,
                "error": "Yönetici izni reddedildi veya başlatılamadı.",
            }
        if self._on_request_quit is not None:
            threading.Timer(0.25, self._on_request_quit).start()
        return {"ok": True}

    def connect(self) -> dict[str, Any]:
        """Start strict TUN mode for the selected profile."""
        with self._op_lock:
            return self._connect_locked(preserve_ttl=False)

    def _connect_locked(
        self,
        preserve_ttl: bool = False,
        a_stop_ms: float | None = None,
        mode: str = "connect",
    ) -> dict[str, Any]:
        if not self._is_admin():
            return {
                "ok": False,
                "error": "TUN sanal ağ kartı için Yönetici yetkisi gereklidir.",
            }
        if not self.binary_mgr.check_status().ready:
            return {
                "ok": False,
                "error": "bin/ içinde sing-box.exe veya wintun.dll eksik. Önce çekirdeği indirin.",
            }

        with self._lock:
            active_dict = self._active_profile_dict()
            if active_dict is None:
                return {"ok": False, "error": "Önce bir vless:// veya vmess:// profili ekleyin."}
            if self.process_mgr.is_running():
                return {"ok": True}
            block_ipv6 = bool(self._settings.get("block_ipv6", True))
            use_ttl = bool(self._settings.get("hotspot_ttl", True))
            if a_stop_ms is not None:
                eff_stop_ms = max(0.0, float(a_stop_ms))
                eff_mode = mode
                eff_stop_info = dict(self._pending_stop_info)
                eff_stop_logs = list(self._pending_stop_logs)
                self._pending_stop_ms = 0.0
                self._pending_stop_info = {}
                self._pending_stop_logs = []
            elif self._pending_stop_ms > 0.0 and (time.monotonic() - self._pending_stop_at) <= 60.0:
                eff_stop_ms = self._pending_stop_ms
                eff_mode = "disconnect_connect"
                eff_stop_info = dict(self._pending_stop_info)
                eff_stop_logs = list(self._pending_stop_logs)
                self._pending_stop_ms = 0.0
                self._pending_stop_info = {}
                self._pending_stop_logs = []
            else:
                eff_stop_ms = 0.0
                eff_mode = mode
                eff_stop_info = {}
                eff_stop_logs = []
                self._pending_stop_ms = 0.0
                self._pending_stop_info = {}
                self._pending_stop_logs = []
            tun_iface_name = "SingTun"
            self._connect_cancel.clear()
            self._conn_generation += 1
            my_gen = self._conn_generation

        t_conn0 = time.perf_counter()
        self._set_state("connecting")
        ttl_ms = 0.0
        client: ClashClient | None = None

        try:
            if use_ttl and self.ttl_mgr is not None:
                t_b0 = time.perf_counter()
                try:
                    if preserve_ttl and callable(getattr(self.ttl_mgr, "ensure_hotspot_ttl", None)):
                        self.ttl_mgr.ensure_hotspot_ttl(HOTSPOT_TARGET_TTL)
                    else:
                        self.ttl_mgr.apply_hotspot_ttl(HOTSPOT_TARGET_TTL)
                finally:
                    ttl_ms = (time.perf_counter() - t_b0) * 1000.0

            if self._connect_cancel.is_set():
                if not preserve_ttl:
                    self._restore_ttl_safe()
                self._set_state("disconnected")
                return {"ok": False, "cancelled": True, "error": "Bağlantı iptal edildi."}

            t_c0 = time.perf_counter()
            profile = ProxyProfile.from_dict(active_dict)
            clash_port = find_free_loopback_port()
            clash_secret = secrets.token_hex(16)
            cfg = build_singbox_config(
                profile=profile,
                block_ipv6=block_ipv6,
                clash_port=clash_port,
                clash_secret=clash_secret,
                tun_interface_name=tun_iface_name,
            )
            self.process_mgr.clear_logs()
            self.process_mgr.start(cfg)
            c_start_ms = (time.perf_counter() - t_c0) * 1000.0

            t_d0 = time.perf_counter()
            client = ClashClient("127.0.0.1", clash_port, clash_secret)
            ready = False
            deadline = time.monotonic() + 20.0
            while time.monotonic() < deadline:
                if self._connect_cancel.is_set():
                    break
                if not self.process_mgr.is_running():
                    break
                if client.is_alive(timeout=0.25):
                    ready = True
                    break
                self._connect_cancel.wait(0.02)
            d_clash_ready_ms = (time.perf_counter() - t_d0) * 1000.0

            if self._connect_cancel.is_set():
                client.close()
                self.process_mgr.stop()
                if not preserve_ttl:
                    self._restore_ttl_safe()
                self._set_state("disconnected")
                return {"ok": False, "cancelled": True, "error": "Bağlantı iptal edildi."}

            if not self.process_mgr.is_running():
                client.close()
                wait_flush = getattr(self.process_mgr, "wait_logs_flush", None)
                if callable(wait_flush):
                    wait_flush(timeout=0.5)
                tail = " | ".join(self.process_mgr.get_logs()[-5:])
                msg = tail or "sing-box başlatılamadı."
                self._restore_ttl_safe()
                self._set_state("error", msg)
                return {"ok": False, "error": msg}

            if not ready:
                client.close()
                self.process_mgr.stop()
                tail = " | ".join(self.process_mgr.get_logs()[-5:])
                msg = tail or "sing-box TUN/API zamanında hazır olmadı."
                self._restore_ttl_safe()
                self._set_state("error", msg)
                return {"ok": False, "error": msg}

            with self._lock:
                self._clash_client = client
                should_auto_sub = (
                    bool(self._settings.get("subscription_url"))
                    and not self._session_sub_refreshed
                )
                if should_auto_sub:
                    self._session_sub_refreshed = True
            self._start_telemetry(client)
            self._set_state("connected")
            connect_ms = (time.perf_counter() - t_conn0) * 1000.0
            self._record_connect_timing(
                {
                    "mode": eff_mode,
                    "tun_interface": tun_iface_name,
                    "a_stop_ms": round(eff_stop_ms, 2),
                    "b_ttl_ms": round(float(ttl_ms), 2),
                    "c_start_ms": round(c_start_ms, 2),
                    "d_clash_ready_ms": round(d_clash_ready_ms, 2),
                    "connect_ms": round(connect_ms, 2),
                    "total_ms": round(eff_stop_ms + connect_ms, 2),
                    "ttl_parallel": False,
                    "block_ipv6": block_ipv6,
                    "clean_exit": eff_stop_info.get("clean_exit"),
                    "stop_method": eff_stop_info.get("stop_method"),
                    "stop_rc": eff_stop_info.get("stop_rc"),
                    "ctrl_break_err": eff_stop_info.get("ctrl_break_err"),
                    "stop_logs_tail": eff_stop_logs,
                    "start_logs_tail": self._safe_logs_tail(15),
                    "recorded_at": int(time.time()),
                }
            )
            threading.Thread(target=self.measure_ping, daemon=True).start()
            if should_auto_sub:
                threading.Thread(
                    target=self._auto_refresh_if_gen,
                    args=(my_gen,),
                    daemon=True,
                ).start()
            return {"ok": True}
        except Exception as exc:
            self._stop_telemetry()
            if client is not None:
                client.close()
            self.process_mgr.stop()
            self._restore_ttl_safe()
            self._set_state("error", str(exc))
            return {"ok": False, "error": str(exc)}

    def _auto_refresh_if_gen(self, expected_gen: int) -> None:
        with self._lock:
            if (
                self._conn_generation != expected_gen
                or self._state != "connected"
                or not self.process_mgr.is_running()
            ):
                return
        self.refresh_subscription(auto=True)

    def disconnect(self) -> dict[str, Any]:
        """Stop telemetry, tear down sing-box TUN quickly, and restore default TTL."""
        self._connect_cancel.set()
        with self._lock:
            self._disconnecting_count += 1
            self._last_error = ""
        try:
            with self._op_lock:
                was_running = self.process_mgr.is_running()
                t_stop0 = time.perf_counter()
                with self._lock:
                    self._conn_generation += 1
                    self._session_sub_refreshed = False
                    self._up_bps = 0
                    self._down_bps = 0
                    self._ping_ms = None
                self._close_clash_before_stop()
                clean_exit = bool(self.process_mgr.stop())
                if was_running and not clean_exit:
                    time.sleep(0.05)
                stop_info = self._read_stop_info()
                stop_logs = self._safe_logs_tail(15)
                self._restore_ttl_safe()
                stop_ms = (time.perf_counter() - t_stop0) * 1000.0
                if was_running and not clean_exit:
                    threading.Thread(
                        target=_flush_dns_cache_inproc,
                        daemon=True,
                        name="singtun-dns-flush",
                    ).start()
                with self._lock:
                    if was_running:
                        self._pending_stop_ms = stop_ms
                        self._pending_stop_at = time.monotonic()
                        self._pending_stop_info = stop_info
                        self._pending_stop_logs = stop_logs
                self._set_state("disconnected", "")
                return {"ok": True}
        finally:
            with self._lock:
                self._disconnecting_count = max(0, self._disconnecting_count - 1)

    def toggle_connection(self) -> dict[str, Any]:
        """Toggle between connected and disconnected states (used by tray & hotkey)."""
        with self._lock:
            active = self._state in ("connected", "connecting") or self.process_mgr.is_running()
        return self.disconnect() if active else self.connect()

    def measure_ping(self) -> dict[str, Any]:
        """Measure true tunneled RTT via Clash API /proxies/proxy/delay."""
        with self._lock:
            client = self._clash_client
        if client is None or not self.process_mgr.is_running():
            return {"ok": False, "error": "Tünel bağlı değil."}
        delay = client.measure_delay(proxy_tag="proxy", timeout_ms=5000)
        with self._lock:
            if self._clash_client is client:
                self._ping_ms = delay
        if delay is None:
            return {"ok": False, "error": "Gecikme ölçümü zaman aşımına uğradı."}
        return {"ok": True, "delay": delay}

    def clear_logs(self) -> dict[str, Any]:
        self.process_mgr.clear_logs()
        return {"ok": True}

    def shutdown(self) -> None:
        """Idempotent full cleanup on application exit."""
        self._connect_cancel.set()
        with self._op_lock:
            with self._lock:
                self._conn_generation += 1
            self._close_clash_before_stop()
            self.process_mgr.stop()
            self._restore_ttl_safe()

    def _start_telemetry(self, client: ClashClient) -> None:
        self._stop_telemetry()
        stop_ev = threading.Event()
        self._traffic_stop = stop_ev

        def _on_traffic(up: int, down: int) -> None:
            with self._lock:
                self._up_bps = up
                self._down_bps = down

        t = threading.Thread(
            target=client.stream_traffic,
            args=(_on_traffic, stop_ev),
            daemon=True,
            name="clash-traffic-stream",
        )
        self._traffic_thread = t
        t.start()

    def _stop_telemetry(self) -> None:
        stop_ev = self._traffic_stop
        t = self._traffic_thread
        self._traffic_stop = None
        self._traffic_thread = None
        if stop_ev is not None:
            stop_ev.set()
        if t is not None and t.is_alive() and t is not threading.current_thread():
            t.join(timeout=0.2)
