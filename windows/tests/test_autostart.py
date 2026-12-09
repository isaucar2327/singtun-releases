import threading
from types import SimpleNamespace
from unittest.mock import MagicMock

import pytest

from core import autostart


def test_build_autostart_command_for_frozen_and_script():
    cmd_frozen = autostart.build_autostart_command(
        executable=r"C:\SingTun\SingTun.exe",
        frozen=True,
    )
    assert cmd_frozen.endswith(r'SingTun.exe" --autostart')

    cmd_dev = autostart.build_autostart_command(
        executable=r"C:\SingTun\.venv\Scripts\python.exe",
        script_path=r"C:\SingTun\app.py",
        frozen=False,
    )
    assert "--autostart" in cmd_dev
    assert "app.py" in cmd_dev


def test_set_autostart_enabled_creates_and_deletes_highest_task():
    runner = MagicMock(return_value=SimpleNamespace(returncode=0, stdout="", stderr=""))

    autostart.set_autostart_enabled(
        True,
        executable=r"C:\SingTun\SingTun.exe",
        frozen=True,
        runner=runner,
    )
    create_cmd = runner.call_args.args[0]
    assert create_cmd[:3] == ["schtasks", "/Create", "/TN"]
    assert autostart.TASK_NAME in create_cmd
    assert "/SC" in create_cmd and "ONLOGON" in create_cmd
    assert "/RL" in create_cmd and "HIGHEST" in create_cmd

    runner.reset_mock()
    autostart.set_autostart_enabled(False, runner=runner)
    del_cmd = runner.call_args.args[0]
    assert del_cmd[:3] == ["schtasks", "/Delete", "/TN"]


def test_wait_for_network_ready_waits_and_stops_on_success_or_cancel():
    attempts = {"count": 0}

    def flaky_probe(_srv, _port):
        attempts["count"] += 1
        return attempts["count"] >= 3

    stop_ev = threading.Event()
    ok = autostart.wait_for_network_ready(
        server="203.0.113.10",
        port=443,
        timeout_s=5.0,
        interval_s=0.01,
        stop_event=stop_ev,
        probe=flaky_probe,
    )
    assert ok is True
    assert attempts["count"] == 3

    stop_ev.set()
    cancelled = autostart.wait_for_network_ready(
        server="203.0.113.10",
        port=443,
        timeout_s=5.0,
        interval_s=0.5,
        stop_event=stop_ev,
        probe=lambda _s, _p: False,
    )
    assert cancelled is False
