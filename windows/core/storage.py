"""Atomic JSON persistence for saved proxy profiles and application settings."""

from __future__ import annotations

import json
import os
import threading
import time
import uuid
from pathlib import Path
from typing import Any

DEFAULT_SETTINGS: dict[str, Any] = {
    "block_ipv6": True,
    "hotspot_ttl": True,
    "active_profile_id": None,
    "auto_connect": False,
    "subscription_url": "",
    "subscription_used_bytes": None,
    "subscription_total_bytes": None,
    "subscription_expire": None,
    "subscription_server_reset_day": None,
    "subscription_reset_day": None,
    "subscription_updated_at": None,
}


class ProfileStore:
    """Manages reading and writing profiles and settings in JSON files."""

    def __init__(self, data_dir: Path) -> None:
        self.data_dir = Path(data_dir)
        self.profiles_path = self.data_dir / "profiles.json"
        self.settings_path = self.data_dir / "settings.json"
        self._lock = threading.RLock()
        self._unreadable_paths: set[Path] = set()

    def _read_json(self, path: Path, expected_type: type, fallback: Any) -> Any:
        with self._lock:
            if not path.exists():
                self._unreadable_paths.discard(path)
                return fallback
            raw_text: str | None = None
            last_os_err: OSError | None = None
            for attempt in range(4):
                try:
                    raw_text = path.read_text(encoding="utf-8")
                    last_os_err = None
                    break
                except OSError as exc:
                    last_os_err = exc
                    if attempt < 3:
                        time.sleep(0.04)

            if last_os_err is not None or raw_text is None:
                # Preserve existing file on disk; block future overwrites until read succeeds.
                self._unreadable_paths.add(path)
                return fallback

            try:
                data = json.loads(raw_text)
            except json.JSONDecodeError:
                self._unreadable_paths.discard(path)
                return fallback
            if not isinstance(data, expected_type):
                self._unreadable_paths.discard(path)
                return fallback
            self._unreadable_paths.discard(path)
            return data

    def _write_json_atomic(self, path: Path, data: Any) -> None:
        with self._lock:
            if path in self._unreadable_paths and path.exists():
                raise PermissionError(
                    f"{path.name} önceki okuma kilidi nedeniyle korunuyor; veri kaybını önlemek için üzerine yazılmadı."
                )
            self.data_dir.mkdir(parents=True, exist_ok=True)
            tmp_path = path.with_name(f"{path.name}.{uuid.uuid4().hex[:8]}.tmp")
            payload = json.dumps(data, indent=2, ensure_ascii=False)
            tmp_path.write_text(payload, encoding="utf-8")
            try:
                for attempt in range(4):
                    try:
                        os.replace(tmp_path, path)
                        return
                    except PermissionError:
                        if attempt == 3:
                            raise
                        time.sleep(0.03)
            finally:
                try:
                    if tmp_path.exists():
                        tmp_path.unlink()
                except OSError:
                    pass

    def load_profiles(self) -> list[dict[str, Any]]:
        """Load saved profiles list, returning an empty list if missing or invalid."""
        raw = self._read_json(self.profiles_path, list, [])
        return [item for item in raw if isinstance(item, dict)]

    def save_profiles(self, profiles: list[dict[str, Any]]) -> None:
        """Persist profiles atomically to disk."""
        self._write_json_atomic(self.profiles_path, profiles)

    def load_settings(self) -> dict[str, Any]:
        """Load known settings merged onto DEFAULT_SETTINGS, ignoring legacy removed keys."""
        saved = self._read_json(self.settings_path, dict, {})
        merged = dict(DEFAULT_SETTINGS)
        for key, value in saved.items():
            if key in DEFAULT_SETTINGS:
                merged[key] = value
        return merged

    def save_settings(self, settings: dict[str, Any]) -> None:
        """Persist application settings atomically to disk, dropping obsolete keys."""
        merged = dict(DEFAULT_SETTINGS)
        for key, value in settings.items():
            if key in DEFAULT_SETTINGS:
                merged[key] = value
        self._write_json_atomic(self.settings_path, merged)
