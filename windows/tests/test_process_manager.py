import json
import queue
from pathlib import Path
from unittest.mock import MagicMock

import pytest

from core import process_manager


def _prepare_bins(bin_dir: Path) -> None:
    bin_dir.mkdir(parents=True, exist_ok=True)
    (bin_dir / "sing-box.exe").write_bytes(b"MZ" + b"\x00" * 64)
    (bin_dir / "wintun.dll").write_bytes(b"MZ" + b"\x00" * 64)


class _FakeStdout:
    def __init__(self, initial_lines: list[str]) -> None:
        self._q: queue.Queue[str | None] = queue.Queue()
        for line in initial_lines:
            self._q.put(line)

    def push_eof(self) -> None:
        self._q.put(None)

    def __iter__(self):
        return self

    def __next__(self) -> str:
        item = self._q.get()
        if item is None:
            raise StopIteration
        return item


def test_start_writes_runtime_config_pid_and_streams_logs(tmp_path: Path, monkeypatch):
    bin_dir = tmp_path / "bin"
    runtime_dir = tmp_path / "runtime"
    _prepare_bins(bin_dir)

    fake_stdout = _FakeStdout(["INFO started tun-in\n", "INFO clash api listening\n"])
    fake_proc = MagicMock()
    fake_proc.pid = 43210
    fake_proc.poll.return_value = None
    fake_proc.stdout = fake_stdout

    signal_calls = []

    def fake_signal_helper(pid):
        signal_calls.append(pid)
        fake_proc.poll.return_value = 0
        fake_stdout.push_eof()
        return True, ""

    fake_proc.wait.return_value = 0

    popen_mock = MagicMock(return_value=fake_proc)
    monkeypatch.setattr(process_manager.subprocess, "Popen", popen_mock)
    monkeypatch.setattr(process_manager, "_attach_to_kill_on_close_job", MagicMock(return_value=123))
    monkeypatch.setattr(process_manager, "_close_handle", MagicMock())
    monkeypatch.setattr(process_manager, "_is_pid_running", MagicMock(return_value=False))
    monkeypatch.setattr(process_manager, "_send_signal_break_helper", fake_signal_helper)

    mgr = process_manager.SingBoxProcessManager(bin_dir=bin_dir, runtime_dir=runtime_dir)
    mgr.start({"log": {"level": "info"}})

    assert mgr.is_running() is True
    assert (runtime_dir / "singbox.pid").read_text(encoding="utf-8").strip() == "43210"
    assert json.loads((runtime_dir / "config.json").read_text(encoding="utf-8")) == {
        "log": {"level": "info"}
    }
    si = popen_mock.call_args.kwargs.get("startupinfo")
    assert si is not None and si.wShowWindow == 0

    clean = mgr.stop()
    assert clean is True
    assert signal_calls == [43210]
    assert mgr.last_stop_info["clean_exit"] is True
    assert mgr.last_stop_info["stop_method"] == "isolated_signal_break"
    assert mgr.last_stop_info["stop_rc"] == 0
    assert mgr.last_stop_info["ctrl_break_err"] == ""
    assert mgr.is_running() is False
    assert not (runtime_dir / "singbox.pid").exists()
    assert not (runtime_dir / "config.json").exists()
    assert any("started tun-in" in line for line in mgr.get_logs())


def test_start_requires_binaries(tmp_path: Path):
    mgr = process_manager.SingBoxProcessManager(
        bin_dir=tmp_path / "bin",
        runtime_dir=tmp_path / "runtime",
    )
    with pytest.raises(FileNotFoundError):
        mgr.start({"inbounds": []})


def test_cleanup_orphans_terminates_stale_singbox_pid(tmp_path: Path, monkeypatch):
    bin_dir = tmp_path / "bin"
    runtime_dir = tmp_path / "runtime"
    _prepare_bins(bin_dir)
    runtime_dir.mkdir(parents=True, exist_ok=True)
    (runtime_dir / "singbox.pid").write_text("98765", encoding="utf-8")
    (runtime_dir / "config.json").write_text("{}", encoding="utf-8")

    terminated = []
    monkeypatch.setattr(process_manager, "_is_singbox_pid", lambda pid: pid == 98765)
    monkeypatch.setattr(process_manager, "_terminate_pid_gracefully", lambda pid: terminated.append(pid))

    mgr = process_manager.SingBoxProcessManager(bin_dir=bin_dir, runtime_dir=runtime_dir)
    cleaned = mgr.cleanup_orphans()

    assert cleaned is True
    assert terminated == [98765]
    assert not (runtime_dir / "singbox.pid").exists()
    assert not (runtime_dir / "config.json").exists()


def test_start_disables_color_cli_and_strips_ansi_from_logs(tmp_path: Path, monkeypatch):
    bin_dir = tmp_path / "bin"
    runtime_dir = tmp_path / "runtime"
    _prepare_bins(bin_dir)

    fake_stdout = _FakeStdout([
        "\x1b[36mINFO\x1b[0m[0000] inbound/tun[tun-in]: started\n",
        "\x1b[33mWARN\x1b[0m[0001] dns: fallback\n",
    ])
    fake_proc = MagicMock()
    fake_proc.pid = 55112
    fake_proc.poll.return_value = None
    fake_proc.stdout = fake_stdout
    fake_proc.wait.return_value = 0

    def fake_signal_helper(_pid):
        fake_proc.poll.return_value = 0
        fake_stdout.push_eof()
        return True, ""

    popen_mock = MagicMock(return_value=fake_proc)
    monkeypatch.setattr(process_manager.subprocess, "Popen", popen_mock)
    monkeypatch.setattr(process_manager, "_attach_to_kill_on_close_job", MagicMock(return_value=123))
    monkeypatch.setattr(process_manager, "_close_handle", MagicMock())
    monkeypatch.setattr(process_manager, "_is_pid_running", MagicMock(return_value=False))
    monkeypatch.setattr(process_manager, "_send_signal_break_helper", fake_signal_helper)

    emitted: list[str] = []
    mgr = process_manager.SingBoxProcessManager(
        bin_dir=bin_dir,
        runtime_dir=runtime_dir,
        on_log=emitted.append,
    )
    mgr.start({"log": {"level": "info"}})
    mgr.stop()

    cmd = popen_mock.call_args.args[0]
    assert "--disable-color" in cmd
    logs = mgr.get_logs()
    assert logs == [
        "INFO[0000] inbound/tun[tun-in]: started",
        "WARN[0001] dns: fallback",
    ]
    assert emitted == logs


def test_stop_marks_clean_exit_false_when_nonzero_rc_without_terminate(tmp_path: Path, monkeypatch):
    bin_dir = tmp_path / "bin"
    runtime_dir = tmp_path / "runtime"
    _prepare_bins(bin_dir)

    fake_stdout = _FakeStdout(["FATAL did not close\n"])
    fake_proc = MagicMock()
    fake_proc.pid = 77889
    fake_proc.poll.return_value = None
    fake_proc.stdout = fake_stdout

    def fake_signal_helper(_pid):
        fake_proc.poll.return_value = 1
        fake_stdout.push_eof()
        return True, ""

    fake_proc.wait.return_value = 1
    monkeypatch.setattr(process_manager.subprocess, "Popen", MagicMock(return_value=fake_proc))
    monkeypatch.setattr(process_manager, "_attach_to_kill_on_close_job", MagicMock(return_value=123))
    monkeypatch.setattr(process_manager, "_close_handle", MagicMock())
    monkeypatch.setattr(process_manager, "_is_pid_running", MagicMock(return_value=False))
    monkeypatch.setattr(process_manager, "_send_signal_break_helper", fake_signal_helper)

    mgr = process_manager.SingBoxProcessManager(bin_dir=bin_dir, runtime_dir=runtime_dir)
    mgr.start({"log": {"level": "warn"}})
    clean = mgr.stop()

    assert clean is False
    fake_proc.terminate.assert_not_called()
    assert mgr.last_stop_info["clean_exit"] is False
    assert mgr.last_stop_info["stop_method"] == "isolated_signal_break"
    assert mgr.last_stop_info["stop_rc"] == 1
    assert mgr.last_stop_info["ctrl_break_err"] == ""


def test_stop_falls_back_to_kill_on_timeout_and_records_diagnostics(tmp_path: Path, monkeypatch):
    import inspect
    import subprocess as sp

    assert inspect.signature(process_manager.SingBoxProcessManager.stop).parameters["timeout"].default == 2.5

    bin_dir = tmp_path / "bin"
    runtime_dir = tmp_path / "runtime"
    _prepare_bins(bin_dir)

    fake_stdout = _FakeStdout(["INFO running\n"])
    fake_proc = MagicMock()
    fake_proc.pid = 88990
    fake_proc.stdout = fake_stdout

    state = {"rc": None}

    def fake_poll():
        return state["rc"]

    def fake_wait(timeout=None):
        if state["rc"] is None:
            raise sp.TimeoutExpired(cmd="sing-box", timeout=timeout or 0)
        return state["rc"]

    def fake_kill():
        state["rc"] = 1
        fake_stdout.push_eof()

    fake_proc.poll.side_effect = fake_poll
    fake_proc.wait.side_effect = fake_wait
    fake_proc.kill.side_effect = fake_kill

    monkeypatch.setattr(process_manager.subprocess, "Popen", MagicMock(return_value=fake_proc))
    monkeypatch.setattr(process_manager, "_attach_to_kill_on_close_job", MagicMock(return_value=123))
    monkeypatch.setattr(process_manager, "_close_handle", MagicMock())
    monkeypatch.setattr(process_manager, "_is_pid_running", MagicMock(return_value=False))
    monkeypatch.setattr(process_manager, "_send_signal_break_helper", MagicMock(return_value=(True, "")))

    mgr = process_manager.SingBoxProcessManager(bin_dir=bin_dir, runtime_dir=runtime_dir)
    mgr.start({"log": {"level": "warn"}})
    clean = mgr.stop(timeout=0.3)

    assert clean is False
    fake_proc.kill.assert_called_once()
    fake_proc.terminate.assert_not_called()
    info = mgr.last_stop_info
    assert info["clean_exit"] is False
    assert info["stop_method"] == "isolated_signal_break+kill"
    assert info["stop_rc"] == 1
    assert info["ctrl_break_err"] == ""


def test_stop_uses_taskkill_fallback_and_unblocks_stuck_stdout_quickly(tmp_path: Path, monkeypatch):
    import subprocess as sp
    import time

    bin_dir = tmp_path / "bin"
    runtime_dir = tmp_path / "runtime"
    _prepare_bins(bin_dir)

    fake_stdout = _FakeStdout(["FATAL sing-box did not close!\n"])
    fake_proc = MagicMock()
    fake_proc.pid = 99123
    fake_proc.stdout = fake_stdout

    state = {"rc": None}
    taskkill_calls: list[int] = []

    def fake_poll():
        return state["rc"]

    def fake_wait(timeout=None):
        if state["rc"] is None:
            raise sp.TimeoutExpired(cmd="sing-box", timeout=timeout or 0)
        return state["rc"]

    def fake_taskkill(pid: int, timeout: float = 0.7):
        taskkill_calls.append(pid)
        state["rc"] = 1

    fake_proc.poll.side_effect = fake_poll
    fake_proc.wait.side_effect = fake_wait
    fake_proc.kill.side_effect = lambda: None  # simulate kill not immediately reaping proc

    monkeypatch.setattr(process_manager.subprocess, "Popen", MagicMock(return_value=fake_proc))
    monkeypatch.setattr(process_manager, "_attach_to_kill_on_close_job", MagicMock(return_value=123))
    monkeypatch.setattr(process_manager, "_close_handle", MagicMock())
    monkeypatch.setattr(process_manager, "_is_pid_running", MagicMock(return_value=False))
    monkeypatch.setattr(process_manager, "_send_signal_break_helper", MagicMock(return_value=(True, "")))
    monkeypatch.setattr(process_manager, "_force_kill_pid_tree", fake_taskkill)

    mgr = process_manager.SingBoxProcessManager(bin_dir=bin_dir, runtime_dir=runtime_dir)
    mgr.start({"log": {"level": "warn"}})

    t0 = time.monotonic()
    clean = mgr.stop(timeout=0.25)
    elapsed = time.monotonic() - t0

    assert clean is False
    assert taskkill_calls == [99123]
    assert elapsed < 1.2
    info = mgr.last_stop_info
    assert info["clean_exit"] is False
    assert info["stop_method"] == "isolated_signal_break+kill+taskkill"
    assert info["stop_rc"] == 1


def test_build_signal_break_command_frozen_vs_script(monkeypatch):
    monkeypatch.setattr(process_manager.sys, "frozen", True, raising=False)
    monkeypatch.setattr(process_manager.sys, "executable", r"C:\App\SingTun.exe")
    assert process_manager._build_signal_break_command(4242) == [
        r"C:\App\SingTun.exe",
        "--signal-break",
        "4242",
    ]

    monkeypatch.setattr(process_manager.sys, "frozen", False, raising=False)
    monkeypatch.setattr(process_manager.sys, "executable", r"C:\Python\python.exe")
    cmd = process_manager._build_signal_break_command(4242)
    assert cmd[0] == r"C:\Python\python.exe"
    assert cmd[1].endswith("app.py")
    assert cmd[2:] == ["--signal-break", "4242"]


def test_process_manager_resolves_relative_paths_and_strict_csv_pid_match(tmp_path: Path, monkeypatch):
    monkeypatch.chdir(tmp_path)
    mgr = process_manager.SingBoxProcessManager(Path("bin"), Path("runtime"))
    assert mgr.bin_dir.is_absolute()
    assert mgr.runtime_dir.is_absolute()

    monkeypatch.setattr(
        process_manager.subprocess,
        "check_output",
        lambda *_a, **_kw: '"not-sing-box.exe","123","Console","1","1,000 K"\n"sing-box.exe","1234","Console","1","20,000 K"\n',
    )
    assert process_manager._is_singbox_pid(123) is False
    assert process_manager._is_singbox_pid(1234) is True


def test_cleanup_orphans_terminates_matching_exe_even_without_pid_file(tmp_path: Path, monkeypatch):
    bin_dir = tmp_path / "bin"
    runtime_dir = tmp_path / "runtime"
    _prepare_bins(bin_dir)

    terminated = []
    monkeypatch.setattr(process_manager, "_find_matching_singbox_pids", lambda exe: [65432])
    monkeypatch.setattr(process_manager, "_terminate_pid_gracefully", lambda pid: terminated.append(pid))

    mgr = process_manager.SingBoxProcessManager(bin_dir=bin_dir, runtime_dir=runtime_dir)
    assert mgr.cleanup_orphans() is True
    assert terminated == [65432]


def test_query_tasklist_rows_passes_explicit_timeout(monkeypatch):
    seen_kwargs = {}

    def fake_check_output(cmd, **kwargs):
        seen_kwargs.update(kwargs)
        return '"sing-box.exe","1234","Console","1","10,000 K"\n'

    monkeypatch.setattr(process_manager.subprocess, "check_output", fake_check_output)
    rows = process_manager._query_tasklist_rows(1234)
    assert rows and rows[0][1] == "1234"
    assert seen_kwargs.get("timeout") == 3.0


def test_stop_does_not_close_stdout_from_main_thread_while_reader_active(tmp_path: Path, monkeypatch):
    import subprocess as sp
    import threading

    bin_dir = tmp_path / "bin"
    runtime_dir = tmp_path / "runtime"
    _prepare_bins(bin_dir)

    close_threads: list[int] = []

    class _TrackingStdout(_FakeStdout):
        def close(self) -> None:
            close_threads.append(threading.get_ident())
            super().close()

    fake_stdout = _TrackingStdout(["INFO running\n"])
    fake_proc = MagicMock()
    fake_proc.pid = 77711
    fake_proc.stdout = fake_stdout

    state = {"rc": None}
    fake_proc.poll.side_effect = lambda: state["rc"]
    fake_proc.wait.side_effect = lambda timeout=None: (
        state["rc"] if state["rc"] is not None else (_ for _ in ()).throw(sp.TimeoutExpired("sb", timeout or 0))
    )

    def fake_kill():
        state["rc"] = 1
        # Simulate OS closing pipe write-end after kill so reader exits and closes stdout itself
        fake_stdout.push_eof()

    fake_proc.kill.side_effect = fake_kill

    monkeypatch.setattr(process_manager.subprocess, "Popen", MagicMock(return_value=fake_proc))
    monkeypatch.setattr(process_manager, "_attach_to_kill_on_close_job", MagicMock(return_value=123))
    monkeypatch.setattr(process_manager, "_close_handle", MagicMock())
    monkeypatch.setattr(process_manager, "_is_pid_running", MagicMock(return_value=False))
    monkeypatch.setattr(process_manager, "_send_signal_break_helper", MagicMock(return_value=(True, "")))

    mgr = process_manager.SingBoxProcessManager(bin_dir=bin_dir, runtime_dir=runtime_dir)
    mgr.start({"log": {"level": "warn"}})
    reader_tid = mgr._reader_thread.ident
    mgr.stop(timeout=0.2)

    assert reader_tid in close_threads
    assert mgr.get_log_version() >= 1
