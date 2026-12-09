from pathlib import Path
from unittest.mock import MagicMock

from core import api, binary_manager, parser, storage
from core.subscription import SubscriptionFetchResult


def _make_bridge(tmp_path: Path, is_admin_val: bool = True, binaries_ready: bool = True):
    bin_dir = tmp_path / "bin"
    data_dir = tmp_path / "data"
    runtime_dir = tmp_path / "runtime"
    bin_dir.mkdir(parents=True, exist_ok=True)
    if binaries_ready:
        (bin_dir / "sing-box.exe").write_bytes(b"MZ" + b"\x00" * 64)
        (bin_dir / "wintun.dll").write_bytes(b"MZ" + b"\x00" * 64)

    store = storage.ProfileStore(data_dir)
    bin_mgr = binary_manager.BinaryManager(bin_dir)
    proc_mgr = MagicMock()
    proc_mgr.is_running.return_value = False
    proc_mgr.get_logs.return_value = []
    ttl_mgr = MagicMock()
    autostart_setter = MagicMock()
    sub_fetcher = MagicMock()

    bridge = api.BridgeApi(
        store=store,
        binary_mgr=bin_mgr,
        process_mgr=proc_mgr,
        ttl_mgr=ttl_mgr,
        admin_checker=lambda: is_admin_val,
        admin_relauncher=MagicMock(return_value=True),
        clipboard_reader=lambda: (
            "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443"
            "?type=tcp&security=reality&pbk=PUBKEY&fp=chrome&sni=g.whatsapp.net"
            "&sid=1234&flow=xtls-rprx-vision#WA-VDS"
        ),
        subscription_fetcher=sub_fetcher,
        autostart_setter=autostart_setter,
    )
    return bridge, proc_mgr


def test_import_from_clipboard_and_select_profile(tmp_path: Path):
    bridge, _ = _make_bridge(tmp_path)
    res = bridge.import_from_clipboard()
    assert res["ok"] is True
    assert res["profile"]["sni_display"] == "g.whatsapp.net"
    assert res["profile"]["name"] == "WA-VDS"

    state = bridge.get_state()
    assert len(state["profiles"]) == 1
    assert state["active_profile_id"] == res["profile"]["id"]


def test_connect_blocks_when_not_admin_and_returns_clear_error(tmp_path: Path):
    bridge, proc_mgr = _make_bridge(tmp_path, is_admin_val=False, binaries_ready=True)
    bridge.import_from_clipboard()
    res = bridge.connect()
    assert res["ok"] is False
    assert "yönetici" in res["error"].lower()
    proc_mgr.start.assert_not_called()


def test_connect_blocks_when_binaries_missing(tmp_path: Path):
    bridge, proc_mgr = _make_bridge(tmp_path, is_admin_val=True, binaries_ready=False)
    bridge.import_from_clipboard()
    res = bridge.connect()
    assert res["ok"] is False
    assert "sing-box" in res["error"].lower() or "çekirdek" in res["error"].lower()
    proc_mgr.start.assert_not_called()


def test_connect_and_disconnect_lifecycle_starts_tun_and_cleans_up(tmp_path: Path, monkeypatch):
    bridge, proc_mgr = _make_bridge(tmp_path, is_admin_val=True, binaries_ready=True)
    bridge.import_from_clipboard()

    fake_clash = MagicMock()
    fake_clash.is_alive.return_value = True
    fake_clash.measure_delay.return_value = 68
    monkeypatch.setattr(api, "ClashClient", MagicMock(return_value=fake_clash))

    running = {"val": False}
    proc_mgr.is_running.side_effect = lambda: running["val"]
    proc_mgr.start.side_effect = lambda _cfg: running.__setitem__("val", True)
    proc_mgr.stop.side_effect = lambda: running.__setitem__("val", False)

    res = bridge.connect()
    assert res["ok"] is True
    proc_mgr.start.assert_called_once()
    started_cfg = proc_mgr.start.call_args.args[0]
    assert started_cfg["inbounds"][0]["type"] == "tun"
    assert started_cfg["inbounds"][0]["strict_route"] is False

    ping_res = bridge.measure_ping()
    assert ping_res == {"ok": True, "delay": 68}

    disc_res = bridge.disconnect()
    assert disc_res["ok"] is True
    proc_mgr.stop.assert_called_once()


def test_toggle_ipv6_block_persists_setting(tmp_path: Path):
    bridge, _ = _make_bridge(tmp_path)
    assert bridge.get_state()["block_ipv6"] is True
    res = bridge.set_block_ipv6(False)
    assert res["ok"] is True
    assert bridge.get_state()["block_ipv6"] is False


def test_read_windows_clipboard_handles_64bit_handles_and_retries(monkeypatch):
    # Pointer above 32-bit signed max (0x7FFFFFFF) that would truncate without restype=c_void_p
    high_handle = 0x000001A2B3C4D5E0
    calls = {"open": 0}

    fake_user32 = MagicMock()
    fake_kernel32 = MagicMock()

    def open_clipboard(_hwnd):
        calls["open"] += 1
        return calls["open"] >= 2  # Fail once, succeed on retry

    fake_user32.OpenClipboard.side_effect = open_clipboard
    fake_user32.IsClipboardFormatAvailable.return_value = 1
    fake_user32.GetClipboardData.return_value = high_handle
    fake_kernel32.GlobalLock.return_value = high_handle

    monkeypatch.setattr(api.ctypes, "windll", MagicMock(user32=fake_user32, kernel32=fake_kernel32), raising=False)
    monkeypatch.setattr(api.ctypes, "wstring_at", lambda ptr: "vless://test@1.2.3.4:443" if ptr == high_handle else "")

    text = api.read_windows_clipboard()
    assert text == "vless://test@1.2.3.4:443"
    assert fake_user32.GetClipboardData.restype == api.ctypes.c_void_p
    assert fake_kernel32.GlobalLock.restype == api.ctypes.c_void_p
    fake_user32.CloseClipboard.assert_called_once()


def test_import_from_clipboard_returns_clear_error_on_empty_or_invalid(tmp_path: Path):
    bridge, _ = _make_bridge(tmp_path)
    bridge._read_clipboard = lambda: "   "
    res_empty = bridge.import_from_clipboard()
    assert res_empty["ok"] is False
    assert "boş" in res_empty["error"].lower()

    bridge._read_clipboard = lambda: "not a proxy link"
    res_bad = bridge.import_from_clipboard()
    assert res_bad["ok"] is False
    assert "vless://" in res_bad["error"].lower() or "desteklen" in res_bad["error"].lower()


def test_hotspot_ttl_applies_65_on_connect_and_restores_on_disconnect(tmp_path: Path, monkeypatch):
    bridge, proc_mgr = _make_bridge(tmp_path, is_admin_val=True, binaries_ready=True)
    bridge.import_from_clipboard()
    assert bridge.get_state()["hotspot_ttl"] is True

    fake_clash = MagicMock()
    fake_clash.is_alive.return_value = True
    monkeypatch.setattr(api, "ClashClient", MagicMock(return_value=fake_clash))

    running = {"val": False}
    proc_mgr.is_running.side_effect = lambda: running["val"]
    proc_mgr.start.side_effect = lambda _cfg: running.__setitem__("val", True)
    proc_mgr.stop.side_effect = lambda: running.__setitem__("val", False)

    res = bridge.connect()
    assert res["ok"] is True
    bridge.ttl_mgr.apply_hotspot_ttl.assert_called_once_with(65)

    bridge.disconnect()
    bridge.ttl_mgr.restore_default_ttl.assert_called_once()

    res2 = bridge.set_hotspot_ttl(False)
    assert res2["ok"] is True
    assert bridge.get_state()["hotspot_ttl"] is False


def test_subscription_preserves_manual_profiles_and_auto_refreshes_only_when_connected(tmp_path: Path, monkeypatch):
    bridge, proc_mgr = _make_bridge(tmp_path)
    bridge.import_from_clipboard()  # Manual profile

    sub_prof = parser.ProxyProfile(
        id="temp",
        name="3xui-Sub-1",
        protocol="vless",
        server="198.51.100.20",
        port=443,
        uuid="aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
        security="reality",
        sni="g.whatsapp.net",
        fingerprint="chrome",
        public_key="PUBKEY_SUB",
        short_id="ab12cd34",
        flow="xtls-rprx-vision",
    )
    bridge._fetch_subscription.return_value = SubscriptionFetchResult(
        url="http://198.51.100.20:2096/sub/token",
        profiles=[sub_prof],
        skipped_count=0,
        used_bytes=5 * (1024**3),
        expire_ts=0,
        server_reset_day=None,
        updated_at=1798000000,
    )

    # Manual import fetches immediately while preserving manual profile
    res = bridge.import_uri("http://198.51.100.20:2096/sub/token")
    assert res["ok"] is True
    assert res["is_subscription"] is True
    state = bridge.get_state()
    assert len(state["profiles"]) == 2
    assert state["subscription"]["used_formatted"] == "5.00 GB"
    assert bridge.set_subscription_reset_day(27)["ok"] is True
    assert bridge.get_state()["subscription"]["effective_day"] == 27

    # Disconnected state must never auto-refresh even when subscription_url is configured
    bridge._fetch_subscription.reset_mock()
    skipped = bridge.refresh_subscription(auto=True)
    assert skipped.get("skipped") is True
    bridge._fetch_subscription.assert_not_called()

    # Auto-refresh triggers once on connect and updates usage cleanly
    fake_clash = MagicMock()
    fake_clash.is_alive.return_value = True
    monkeypatch.setattr(api, "ClashClient", MagicMock(return_value=fake_clash))
    running = {"val": False}
    proc_mgr.is_running.side_effect = lambda: running["val"]
    proc_mgr.start.side_effect = lambda _cfg: running.__setitem__("val", True)
    proc_mgr.stop.side_effect = lambda: running.__setitem__("val", False)

    bridge._fetch_subscription.reset_mock()
    assert bridge.connect()["ok"] is True
    for _ in range(20):
        if bridge._fetch_subscription.call_count >= 1:
            break
        import time
        time.sleep(0.05)
    assert bridge._fetch_subscription.call_count == 1

    # Manual refresh when only raw_uri cosmetic spx/#remark or rotating Reality short_id changed must NOT drop/reconnect tunnel
    sub_prof_cosmetic = parser.ProxyProfile(
        id="temp2",
        name="3xui-Sub-1 (180GB)",
        protocol="vless",
        server="198.51.100.20",
        port=443,
        uuid="aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
        security="reality",
        sni="g.whatsapp.net",
        fingerprint="chrome",
        public_key="PUBKEY_SUB",
        short_id="ef56ab78",
        flow="xtls-rprx-vision",
        raw_uri="vless://changed-only-spx-and-remark#3xui-Sub-1%20(180GB)",
    )
    bridge._fetch_subscription.return_value = SubscriptionFetchResult(
        url="http://198.51.100.20:2096/sub/token",
        profiles=[sub_prof_cosmetic],
        skipped_count=0,
        used_bytes=6 * (1024**3),
        expire_ts=0,
        server_reset_day=None,
        updated_at=1798000500,
    )
    proc_mgr.stop.reset_mock()
    proc_mgr.start.reset_mock()
    bridge.select_profile(bridge.get_state()["profiles"][1]["id"])
    proc_mgr.stop.reset_mock()
    proc_mgr.start.reset_mock()
    manual_res = bridge.refresh_subscription(auto=False)
    assert manual_res["ok"] is True
    assert manual_res["subscription"]["used_formatted"] == "6.00 GB"
    proc_mgr.stop.assert_not_called()
    proc_mgr.start.assert_not_called()
    bridge.disconnect()


def test_autostart_toggle_and_no_adguard_api(tmp_path: Path):
    bridge, _ = _make_bridge(tmp_path, is_admin_val=True)
    state = bridge.get_state()
    assert "block_ads" not in state
    assert not hasattr(bridge, "set_block_ads")
    assert bridge.set_auto_connect(True)["ok"] is True
    bridge._set_autostart.assert_called_once_with(True)
    assert bridge.get_state()["auto_connect"] is True


def test_connect_records_timing_json_and_runs_ttl_before_wintun_start(tmp_path: Path, monkeypatch):
    import json

    bridge, proc_mgr = _make_bridge(tmp_path, is_admin_val=True, binaries_ready=True)
    bridge.import_from_clipboard()

    running = {"val": False}
    order = []

    def fake_apply_ttl(_ttl):
        order.append("ttl")

    def fake_start(_cfg):
        order.append("start")
        running["val"] = True

    bridge.ttl_mgr.apply_hotspot_ttl.side_effect = fake_apply_ttl
    proc_mgr.is_running.side_effect = lambda: running["val"]
    proc_mgr.start.side_effect = fake_start
    proc_mgr.stop.side_effect = lambda: running.__setitem__("val", False) or True

    fake_clash = MagicMock()
    fake_clash.is_alive.return_value = True
    monkeypatch.setattr(api, "ClashClient", MagicMock(return_value=fake_clash))

    assert bridge.connect()["ok"] is True
    assert order == ["ttl", "start"]

    timing_path = tmp_path / "runtime" / "last_connect_timing.json"
    assert timing_path.is_file()
    t1 = json.loads(timing_path.read_text(encoding="utf-8"))
    for key in ("a_stop_ms", "b_ttl_ms", "c_start_ms", "d_clash_ready_ms", "total_ms"):
        assert key in t1
    assert t1["mode"] == "connect"
    assert t1["ttl_parallel"] is False

    # Disconnect -> Connect records disconnect_connect mode & a_stop_ms
    assert bridge.disconnect()["ok"] is True
    assert bridge.connect()["ok"] is True
    t2 = json.loads(timing_path.read_text(encoding="utf-8"))
    assert t2["mode"] == "disconnect_connect"
    assert t2["a_stop_ms"] >= 0.0

    # Failure in TTL restores state cleanly before starting Wintun
    assert bridge.disconnect()["ok"] is True
    proc_mgr.start.reset_mock()
    bridge.ttl_mgr.apply_hotspot_ttl.side_effect = RuntimeError("ttl boom")
    fail_res = bridge.connect()
    assert fail_res["ok"] is False
    assert "ttl boom" in fail_res["error"]
    assert bridge.get_state()["state"] == "error"
    proc_mgr.start.assert_not_called()
    bridge.ttl_mgr.restore_default_ttl.assert_called()


def test_disconnect_cancels_in_flight_connect_without_error_state(tmp_path: Path, monkeypatch):
    import threading
    import time

    bridge, proc_mgr = _make_bridge(tmp_path, is_admin_val=True, binaries_ready=True)
    bridge.import_from_clipboard()

    running = {"val": False}
    started_ev = threading.Event()

    def fake_start(_cfg):
        running["val"] = True
        started_ev.set()

    proc_mgr.is_running.side_effect = lambda: running["val"]
    proc_mgr.start.side_effect = fake_start
    proc_mgr.stop.side_effect = lambda: running.__setitem__("val", False) or True

    fake_clash = MagicMock()
    fake_clash.is_alive.return_value = False  # simulate slow TUN/Clash readiness
    monkeypatch.setattr(api, "ClashClient", MagicMock(return_value=fake_clash))

    conn_result = {}

    def run_connect():
        conn_result.update(bridge.connect())

    t = threading.Thread(target=run_connect, daemon=True)
    t.start()
    assert started_ev.wait(timeout=2.0)
    time.sleep(0.05)

    disc_res = bridge.disconnect()
    t.join(timeout=2.0)

    assert disc_res["ok"] is True
    assert conn_result.get("cancelled") is True
    assert bridge.get_state()["state"] == "disconnected"
    assert bridge.get_state()["last_error"] == ""
    bridge.ttl_mgr.restore_default_ttl.assert_called()


def test_connect_timeout_never_marks_connected_or_leaks_auto_sub(tmp_path: Path, monkeypatch):
    bridge, proc_mgr = _make_bridge(tmp_path, is_admin_val=True, binaries_ready=True)
    bridge.import_from_clipboard()
    bridge._settings["subscription_url"] = "https://203.0.113.10/sub/tok"
    bridge.store.save_settings(bridge._settings)

    running = {"val": False}
    proc_mgr.is_running.side_effect = lambda: running["val"]
    proc_mgr.start.side_effect = lambda _cfg: running.__setitem__("val", True)
    proc_mgr.stop.side_effect = lambda: running.__setitem__("val", False) or True

    fake_clash = MagicMock()
    fake_clash.is_alive.return_value = False
    monkeypatch.setattr(api, "ClashClient", MagicMock(return_value=fake_clash))

    # Fast-forward time.monotonic so deadline triggers immediately
    ticks = iter([0.0, 0.0, 25.0, 25.0])
    monkeypatch.setattr(api.time, "monotonic", lambda: next(ticks, 25.0))

    res = bridge.connect()
    assert res["ok"] is False
    assert bridge.get_state()["state"] == "error"
    bridge._fetch_subscription.assert_not_called()
    bridge.ttl_mgr.restore_default_ttl.assert_called()


def test_unexpected_exit_ignored_when_disconnected_or_connecting(tmp_path: Path):
    bridge, _ = _make_bridge(tmp_path)
    bridge.handle_unexpected_exit(1)
    assert bridge.get_state()["state"] == "disconnected"
    bridge._set_state("connecting")
    bridge.handle_unexpected_exit(1)
    assert bridge.get_state()["state"] == "connecting"


def test_disconnect_connect_records_stop_diagnostics_and_reuses_fixed_singtun_interface(tmp_path: Path, monkeypatch):
    import json
    import time

    bridge, proc_mgr = _make_bridge(tmp_path, is_admin_val=True, binaries_ready=True)
    bridge.import_from_clipboard()

    fake_clash = MagicMock()
    fake_clash.is_alive.return_value = True
    fake_clash.measure_delay.return_value = 42
    monkeypatch.setattr(api, "ClashClient", MagicMock(return_value=fake_clash))

    flush_calls = []
    monkeypatch.setattr(api, "_flush_dns_cache_inproc", lambda: flush_calls.append("inproc_flush"))

    running = {"val": False}
    started_ifaces = []
    stop_clean = {"val": True}
    proc_mgr.is_running.side_effect = lambda: running["val"]

    def fake_start(cfg):
        running["val"] = True
        started_ifaces.append(cfg["inbounds"][0]["interface_name"])

    proc_mgr.start.side_effect = fake_start
    proc_mgr.get_logs.return_value = ["WARN line1", "WARN line2"]

    def fake_stop():
        running["val"] = False
        is_clean = stop_clean["val"]
        proc_mgr.last_stop_info = {
            "clean_exit": is_clean,
            "stop_method": "isolated_signal_break" if is_clean else "isolated_signal_break+terminate",
            "stop_rc": 0 if is_clean else 15,
            "ctrl_break_err": "",
        }
        return is_clean

    proc_mgr.stop.side_effect = fake_stop

    assert bridge.connect()["ok"] is True
    assert flush_calls == []
    assert bridge.disconnect()["ok"] is True
    fake_clash.close_all_connections.assert_called_once_with(timeout=0.25)
    fake_clash.close.assert_called()
    # Clean exit lets sing-box flush DNS itself without colliding with Wintun
    assert flush_calls == []
    assert bridge.connect()["ok"] is True
    assert started_ifaces == ["SingTun", "SingTun"]

    timing_path = tmp_path / "runtime" / "last_connect_timing.json"
    data = json.loads(timing_path.read_text(encoding="utf-8"))
    assert data["mode"] == "disconnect_connect"
    assert data["tun_interface"] == "SingTun"
    assert data["clean_exit"] is True
    assert data["stop_method"] == "isolated_signal_break"
    assert data["stop_rc"] == 0
    assert data["ctrl_break_err"] == ""
    assert data["stop_logs_tail"] == ["WARN line1", "WARN line2"]
    assert data["start_logs_tail"] == ["WARN line1", "WARN line2"]

    stop_start_log = tmp_path / "runtime" / "last_singbox_stop_start.log"
    log_text = stop_start_log.read_text(encoding="utf-8")
    assert "STOP LOGS" in log_text and "START LOGS" in log_text and "WARN line1" in log_text

    # Forced stop falls back to post-stop in-process DNS cache flush asynchronously
    stop_clean["val"] = False
    assert bridge.disconnect()["ok"] is True
    deadline = time.monotonic() + 1.0
    while not flush_calls and time.monotonic() < deadline:
        time.sleep(0.01)
    assert flush_calls == ["inproc_flush"]


def test_user_disconnect_with_forced_kill_and_fatal_log_never_shows_error_state(
    tmp_path: Path, monkeypatch
):
    bridge, proc_mgr = _make_bridge(tmp_path, is_admin_val=True, binaries_ready=True)
    bridge.import_from_clipboard()

    fake_clash = MagicMock()
    fake_clash.is_alive.return_value = True
    monkeypatch.setattr(api, "ClashClient", MagicMock(return_value=fake_clash))
    monkeypatch.setattr(api, "_flush_dns_cache_inproc", lambda: True)

    running = {"val": False}
    proc_mgr.is_running.side_effect = lambda: running["val"]
    proc_mgr.start.side_effect = lambda _cfg: running.__setitem__("val", True)
    proc_mgr.get_logs.return_value = [
        "WARN close inbound/tun[tun-in] take too much time to finish!",
        "FATAL[0036] sing-box did not close!",
    ]

    def forced_stop():
        running["val"] = False
        # Simulate an unexpected-exit callback racing while user disconnect is in progress
        bridge.handle_unexpected_exit(1)
        proc_mgr.last_stop_info = {
            "clean_exit": False,
            "stop_method": "isolated_signal_break+kill",
            "stop_rc": 1,
            "ctrl_break_err": "",
        }
        return False

    proc_mgr.stop.side_effect = forced_stop

    assert bridge.connect()["ok"] is True
    assert bridge.get_state()["state"] == "connected"

    res = bridge.disconnect()
    state = bridge.get_state()
    assert res == {"ok": True}
    assert state["state"] == "disconnected"
    assert state["last_error"] == ""


def test_get_state_triggers_full_unexpected_exit_cleanup_on_singbox_crash(tmp_path: Path, monkeypatch):
    state_events = []
    bridge, proc_mgr = _make_bridge(tmp_path, is_admin_val=True, binaries_ready=True)
    bridge._on_state_change = state_events.append
    bridge.import_from_clipboard()

    fake_clash = MagicMock()
    fake_clash.is_alive.return_value = True
    monkeypatch.setattr(api, "ClashClient", MagicMock(return_value=fake_clash))

    running = {"val": False}
    proc_mgr.is_running.side_effect = lambda: running["val"]
    proc_mgr.start.side_effect = lambda _cfg: running.__setitem__("val", True)

    assert bridge.connect()["ok"] is True
    assert bridge.get_state()["state"] == "connected"

    # Simulate unexpected sing-box crash BEFORE _consume_output calls handle_unexpected_exit
    running["val"] = False
    snap = bridge.get_state()

    assert snap["state"] == "error"
    assert "beklenmedik" in snap["last_error"]
    assert "error" in state_events
    fake_clash.close.assert_called_once()
    bridge.ttl_mgr.restore_default_ttl.assert_called()


def test_subscription_remove_during_inflight_fetch_never_resurrects(tmp_path: Path):
    import threading

    from core.parser import parse_share_link
    from core.subscription import SubscriptionFetchResult

    started = threading.Event()
    release = threading.Event()
    sub_url = "https://203.0.113.10/sub/tok"

    def slow_fetch(url: str):
        started.set()
        assert release.wait(timeout=3.0)
        return SubscriptionFetchResult(
            url=url,
            profiles=[parse_share_link("vless://11111111-1111-1111-1111-111111111111@198.51.100.9:443?type=tcp#SubNode")],
            skipped_count=0,
            updated_at=1700000000,
        )

    bridge, _ = _make_bridge(tmp_path)
    bridge._fetch_subscription = slow_fetch
    bridge._settings["subscription_url"] = sub_url
    bridge.store.save_settings(bridge._settings)

    fetch_result = {}
    t = threading.Thread(target=lambda: fetch_result.update(bridge.refresh_subscription(auto=False)), daemon=True)
    t.start()
    assert started.wait(timeout=2.0)

    # User removes subscription while HTTP fetch is still in flight
    assert bridge.remove_subscription()["ok"] is True
    release.set()
    t.join(timeout=2.0)

    assert fetch_result.get("skipped") is True
    snap = bridge.get_state()
    assert snap["subscription"]["configured"] is False
    assert snap["profiles"] == []


def test_get_state_skips_log_payload_when_log_version_unchanged(tmp_path: Path):
    bridge, proc_mgr = _make_bridge(tmp_path)
    ver = {"n": 3}
    proc_mgr.get_log_version = lambda: ver["n"]
    proc_mgr.get_logs.return_value = ["line1", "line2"]

    first = bridge.get_state()
    assert first["log_version"] == 3
    assert first["logs_unchanged"] is False
    assert first["logs"] == ["line1", "line2"]

    second = bridge.get_state(last_log_version=3)
    assert second["log_version"] == 3
    assert second["logs_unchanged"] is True
    assert second["logs"] is None

    ver["n"] = 4
    proc_mgr.get_logs.return_value = ["line1", "line2", "line3"]
    third = bridge.get_state(last_log_version=3)
    assert third["log_version"] == 4
    assert third["logs_unchanged"] is False
    assert third["logs"] == ["line1", "line2", "line3"]
