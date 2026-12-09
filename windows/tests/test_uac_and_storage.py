import json
from pathlib import Path
from unittest.mock import MagicMock

from core import storage, uac


def test_is_admin_returns_bool_from_shell32(monkeypatch):
    mock_shell32 = MagicMock()
    mock_shell32.IsUserAnAdmin.return_value = 1
    assert uac.is_admin(shell32=mock_shell32) is True

    mock_shell32.IsUserAnAdmin.return_value = 0
    assert uac.is_admin(shell32=mock_shell32) is False


def test_is_admin_handles_exception_gracefully():
    bad_shell32 = MagicMock()
    bad_shell32.IsUserAnAdmin.side_effect = OSError("not windows")
    assert uac.is_admin(shell32=bad_shell32) is False


def test_relaunch_as_admin_uses_runas_and_quotes_paths(monkeypatch):
    mock_shell32 = MagicMock()
    mock_shell32.ShellExecuteW.return_value = 42  # > 32 means success
    ok = uac.relaunch_as_admin(
        python_exe=r"C:\My Python\python.exe",
        script_path=r"C:\My App\app.py",
        extra_args=["--minimized"],
        shell32=mock_shell32,
    )
    assert ok is True
    mock_shell32.ShellExecuteW.assert_called_once()
    call_args = mock_shell32.ShellExecuteW.call_args[0]
    assert call_args[1] == "runas"
    assert call_args[2] == r"C:\My Python\python.exe"
    assert '"C:\\My App\\app.py"' in call_args[3]
    assert "--minimized" in call_args[3]


def test_relaunch_as_admin_returns_false_when_uac_cancelled():
    mock_shell32 = MagicMock()
    mock_shell32.ShellExecuteW.return_value = 5  # <= 32 indicates error / cancelled
    ok = uac.relaunch_as_admin(
        python_exe=r"C:\Python312\python.exe",
        script_path=r"C:\app\app.py",
        shell32=mock_shell32,
        frozen=False,
    )
    assert ok is False


def test_relaunch_as_admin_frozen_exe_omits_script_arg():
    mock_shell32 = MagicMock()
    mock_shell32.ShellExecuteW.return_value = 42
    ok = uac.relaunch_as_admin(
        python_exe=r"C:\Portable\SingTun\SingTun.exe",
        extra_args=["--minimized"],
        shell32=mock_shell32,
        frozen=True,
    )
    assert ok is True
    call_args = mock_shell32.ShellExecuteW.call_args[0]
    assert call_args[1] == "runas"
    assert call_args[2] == r"C:\Portable\SingTun\SingTun.exe"
    assert call_args[3] == "--minimized"
    assert call_args[4] == r"C:\Portable\SingTun"


def test_profile_store_persists_profiles_and_settings(tmp_path: Path):
    store = storage.ProfileStore(tmp_path)
    assert store.load_profiles() == []
    default_settings = store.load_settings()
    assert default_settings["block_ipv6"] is True
    assert default_settings["active_profile_id"] is None

    profiles = [{"id": "p1", "name": "WA-TR", "protocol": "vless", "sni": "g.whatsapp.net"}]
    store.save_profiles(profiles)
    store.save_settings({"block_ipv6": False, "active_profile_id": "p1"})

    reloaded = storage.ProfileStore(tmp_path)
    assert reloaded.load_profiles() == profiles
    loaded_settings = reloaded.load_settings()
    assert loaded_settings["block_ipv6"] is False
    assert loaded_settings["active_profile_id"] == "p1"
    assert loaded_settings["auto_connect"] is False


def test_profile_store_recovers_from_corrupt_json(tmp_path: Path):
    (tmp_path / "profiles.json").write_text("{corrupt", encoding="utf-8")
    (tmp_path / "settings.json").write_text("[not-a-dict]", encoding="utf-8")
    store = storage.ProfileStore(tmp_path)
    assert store.load_profiles() == []
    assert store.load_settings()["block_ipv6"] is True


def test_profile_store_ignores_legacy_adguard_keys(tmp_path: Path):
    legacy = {
        "block_ipv6": False,
        "hotspot_ttl": True,
        "block_ads": True,
        "adguard_dns": True,
        "active_profile_id": "p1",
    }
    (tmp_path / "settings.json").write_text(json.dumps(legacy), encoding="utf-8")
    store = storage.ProfileStore(tmp_path)
    loaded = store.load_settings()
    assert loaded["block_ipv6"] is False
    assert loaded["hotspot_ttl"] is True
    assert loaded["active_profile_id"] == "p1"
    assert "block_ads" not in loaded
    assert "adguard_dns" not in loaded
    assert "block_ads" not in storage.DEFAULT_SETTINGS

    store.save_settings(loaded)
    persisted = json.loads((tmp_path / "settings.json").read_text(encoding="utf-8"))
    assert "block_ads" not in persisted
    assert "adguard_dns" not in persisted


def test_profile_store_retries_transient_lock_and_blocks_overwrite_after_read_failure(
    tmp_path: Path, monkeypatch
):
    import pytest

    existing = [{"id": "p-keep", "name": "KeepMe"}]
    profiles_file = tmp_path / "profiles.json"
    profiles_file.write_text(json.dumps(existing), encoding="utf-8")

    # 1) Transient PermissionError on first 2 attempts -> retry succeeds
    attempts = {"n": 0}
    orig_read_text = Path.read_text

    def flaky_read(self: Path, *args, **kwargs):
        if self == profiles_file and attempts["n"] < 2:
            attempts["n"] += 1
            raise PermissionError("AV lock")
        return orig_read_text(self, *args, **kwargs)

    monkeypatch.setattr(Path, "read_text", flaky_read)
    store = storage.ProfileStore(tmp_path)
    assert store.load_profiles() == existing
    assert attempts["n"] == 2

    # 2) Persistent PermissionError -> returns [] on load AND blocks overwriting existing file
    def locked_read(self: Path, *args, **kwargs):
        if self == profiles_file:
            raise PermissionError("still locked")
        return orig_read_text(self, *args, **kwargs)

    monkeypatch.setattr(Path, "read_text", locked_read)
    assert store.load_profiles() == []
    with pytest.raises(PermissionError, match="korunuyor"):
        store.save_profiles([])

    # Original file on disk must remain intact
    monkeypatch.setattr(Path, "read_text", orig_read_text)
    assert json.loads(profiles_file.read_text(encoding="utf-8")) == existing
    # Once readable again, load clears guard and saves work normally
    assert store.load_profiles() == existing
    store.save_profiles(existing)
