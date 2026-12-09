from pathlib import Path
from unittest.mock import MagicMock

import pytest

from core import ttl_manager


SAMPLE_SHOW_OUTPUT = """
Querying active state...

General Global Parameters
---------------------------------------------
Default Hop Limit                   : 128 hops
Neighbor Cache Limit                : 256 entries per interface
"""


def test_parse_hop_limit_extracts_integer():
    assert ttl_manager.parse_hop_limit(SAMPLE_SHOW_OUTPUT) == 128
    assert ttl_manager.parse_hop_limit("Default Hop Limit : 65 hops\n") == 65
    assert ttl_manager.parse_hop_limit("Varsayılan Atlama Sınırı : 65\n") == 65
    assert ttl_manager.parse_hop_limit("no match") is None


def test_set_hop_limits_runs_ipv4_and_ipv6_netsh_in_active_store():
    calls = []

    def fake_run(cmd, **kwargs):
        calls.append(cmd)
        res = MagicMock()
        res.returncode = 0
        res.stdout = "Ok."
        res.stderr = ""
        return res

    ttl_manager.set_hop_limits(65, runner=fake_run)
    assert calls == [
        ["netsh", "int", "ipv4", "set", "glob", "defaultcurhoplimit=65", "store=active"],
        ["netsh", "int", "ipv6", "set", "glob", "defaultcurhoplimit=65", "store=active"],
    ]


def test_set_hop_limits_validates_range_and_raises_on_failure():
    with pytest.raises(ValueError):
        ttl_manager.set_hop_limits(0)
    with pytest.raises(ValueError):
        ttl_manager.set_hop_limits(256)

    def failing_run(cmd, **kwargs):
        res = MagicMock()
        res.returncode = 1
        res.stdout = ""
        res.stderr = "The requested operation requires elevation."
        return res

    with pytest.raises(RuntimeError):
        ttl_manager.set_hop_limits(65, runner=failing_run)


def _extract_kv(cmd: list[str], prefix: str) -> str:
    for arg in cmd:
        if arg.startswith(prefix):
            return arg.split("=", 1)[1]
    raise AssertionError(f"Missing {prefix} in {cmd}")


def test_ttl_manager_apply_and_restore_cycle_uses_active_and_cleans_legacy_persistent(tmp_path: Path):
    applied_cmds = []
    active_ttl = {"ipv4": 128, "ipv6": 128}
    persistent_ttl = {"ipv4": 65, "ipv6": 128}  # simulate legacy persistent 65 on ipv4

    def fake_run(cmd, **kwargs):
        family = cmd[2]
        val = int(_extract_kv(cmd, "defaultcurhoplimit="))
        store = _extract_kv(cmd, "store=")
        if store == "persistent":
            persistent_ttl[family] = val
        else:
            active_ttl[family] = val
        applied_cmds.append(cmd)
        res = MagicMock()
        res.returncode = 0
        res.stdout = "Ok."
        res.stderr = ""
        return res

    def fake_check_output(cmd, **kwargs):
        family = cmd[2]
        is_pers = "store=persistent" in cmd
        src = persistent_ttl if is_pers else active_ttl
        return f"Default Hop Limit : {src[family]} hops\n"

    mgr = ttl_manager.TtlManager(
        backup_path=tmp_path / "ttl_backup.json",
        output_reader=fake_check_output,
        cmd_runner=fake_run,
    )
    mgr.apply_hotspot_ttl(65)
    assert applied_cmds == [
        ["netsh", "int", "ipv4", "set", "glob", "defaultcurhoplimit=65", "store=active"],
        ["netsh", "int", "ipv6", "set", "glob", "defaultcurhoplimit=65", "store=active"],
    ]
    assert (tmp_path / "ttl_backup.json").exists()

    # Re-applying while already at 65 must skip redundant netsh set calls
    mgr.apply_hotspot_ttl(65)
    assert len(applied_cmds) == 2

    applied_cmds.clear()
    mgr.restore_default_ttl()
    # Active ipv4+ipv6 restored to 128, AND legacy persistent ipv4=65 cleaned to 128 (ipv6 skipped)
    assert applied_cmds == [
        ["netsh", "int", "ipv4", "set", "glob", "defaultcurhoplimit=128", "store=active"],
        ["netsh", "int", "ipv6", "set", "glob", "defaultcurhoplimit=128", "store=active"],
        ["netsh", "int", "ipv4", "set", "glob", "defaultcurhoplimit=128", "store=persistent"],
    ]
    assert persistent_ttl == {"ipv4": 128, "ipv6": 128}
    assert not (tmp_path / "ttl_backup.json").exists()


def test_ttl_manager_ensure_skips_redundant_netsh_and_restores_independently(tmp_path: Path):
    calls = []
    active_ttl = {"ipv4": 128, "ipv6": 128}
    persistent_ttl = {"ipv4": 128, "ipv6": 128}

    def fake_run(cmd, **kwargs):
        family = cmd[2]
        val = int(_extract_kv(cmd, "defaultcurhoplimit="))
        if "store=persistent" in cmd:
            persistent_ttl[family] = val
        else:
            active_ttl[family] = val
        calls.append(cmd)
        res = MagicMock()
        res.returncode = 0
        res.stdout = "Ok."
        res.stderr = ""
        return res

    mgr = ttl_manager.TtlManager(
        backup_path=tmp_path / "ttl_backup.json",
        output_reader=lambda cmd: f"Default Hop Limit : {(persistent_ttl if 'store=persistent' in cmd else active_ttl)[cmd[2]]} hops\n",
        cmd_runner=fake_run,
    )
    mgr.ensure_hotspot_ttl(65)
    assert len(calls) == 2
    mgr.ensure_hotspot_ttl(65)
    assert len(calls) == 2  # skipped redundant netsh on tunnel restart

    mgr.restore_default_ttl()
    assert len(calls) == 4  # persistent already 128 -> only 2 active restore calls
    assert not (tmp_path / "ttl_backup.json").exists()


def test_ttl_manager_skips_set_when_already_at_target_for_single_or_both_families(tmp_path: Path):
    calls = []
    active_ttl = {"ipv4": 65, "ipv6": 128}
    persistent_ttl = {"ipv4": 128, "ipv6": 128}

    def fake_run(cmd, **kwargs):
        family = cmd[2]
        val = int(_extract_kv(cmd, "defaultcurhoplimit="))
        if "store=persistent" in cmd:
            persistent_ttl[family] = val
        else:
            active_ttl[family] = val
        calls.append(cmd)
        res = MagicMock()
        res.returncode = 0
        res.stdout = "Ok."
        res.stderr = ""
        return res

    mgr = ttl_manager.TtlManager(
        backup_path=tmp_path / "ttl_backup.json",
        output_reader=lambda cmd: f"Default Hop Limit : {(persistent_ttl if 'store=persistent' in cmd else active_ttl)[cmd[2]]} hops\n",
        cmd_runner=fake_run,
    )
    # ipv4 already 65 -> only ipv6 needs netsh set (active store)
    mgr.apply_hotspot_ttl(65)
    assert calls == [["netsh", "int", "ipv6", "set", "glob", "defaultcurhoplimit=65", "store=active"]]

    # Restore back to saved (ipv4=65, ipv6=128) -> only ipv6 needs netsh set
    calls.clear()
    mgr.restore_default_ttl()
    assert calls == [["netsh", "int", "ipv6", "set", "glob", "defaultcurhoplimit=128", "store=active"]]

    # When both are already 128, force restore skips all netsh set calls
    calls.clear()
    active_ttl["ipv4"] = 128
    mgr.restore_default_ttl(force=True)
    assert calls == []


def test_parallel_netsh_execution_when_no_mock_injected(tmp_path: Path, monkeypatch):
    import threading

    show_barrier = threading.Barrier(2, timeout=1.5)
    set_barrier = threading.Barrier(2, timeout=1.5)
    seen = []

    def fake_show(family, output_reader=None, store=None):
        seen.append(("show", family, store))
        show_barrier.wait()
        return SAMPLE_SHOW_OUTPUT

    def fake_set(family, ttl, runner=None, store="active"):
        seen.append(("set", family, ttl, store))
        set_barrier.wait()

    monkeypatch.setattr(ttl_manager, "_run_netsh_show", fake_show)
    monkeypatch.setattr(ttl_manager, "_run_netsh_set", fake_set)

    mgr = ttl_manager.TtlManager(backup_path=tmp_path / "ttl_backup.json")
    mgr.apply_hotspot_ttl(65)
    assert ("show", "ipv4", None) in seen and ("show", "ipv6", None) in seen
    assert ("set", "ipv4", 65, "active") in seen and ("set", "ipv6", 65, "active") in seen
