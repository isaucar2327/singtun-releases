# SingTun Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use `superpowers:executing-plans` to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build a Windows Python 3.12 TUN-only leak-protected `sing-box` desktop client (`pywebview` + `pystray`) with 3x-ui compatibility and WhatsApp SNI zero-leak guarantees.

**Architecture:** Compact single-window `pywebview` shell (main thread) bridged via `js_api` to modular Python services (`uac`, `parser`, `config_builder`, `process_manager`, `binary_manager`, `clash_client`, `tray`). Live speed and tunneled ping stream from `sing-box`'s loopback-only Clash API.

**Tech Stack:** Python 3.12, `pywebview`, `pystray`, `Pillow`, `websocket-client`, `requests`, `pytest`, `sing-box` (Windows amd64), `Wintun`.

**Spec:** `docs/superpowers/specs/2026-12-05-singtun-design.md`

## Global Constraints
- Python 3.12 isolated `.venv` in project root.
- TUN-only (`auto_route: true`, `strict_route: true`), no system proxy.
- `sing-box` 1.12+ schema: unified `tun.address`, `sniff` + `hijack-dns` rule actions, `type`/`server`/`detour` DNS servers, `domain_resolver` on proxy outbound, omit deprecated `stack` and `inet4_*`/`inet6_*`.
- `pywebview` on main thread; `pystray.Icon.run_detached()` for tray.
- Dark Swiss-minimal UI (`440x680` compact window, collapsible live logs, SVG-only icons, no emojis).

## Review Focus
- IPv6 traffic leaking onto physical cellular interface when `block_ipv6=True` vs `False`.
- Bootstrap DNS loop or non-proxy DNS leak when server host is a domain vs raw IP.
- `vless://` WebSocket `?ed=2048` and Reality `pbk`/`sid`/`fp` parsing from 3x-ui exports, plus clean rejection of `xhttp`/`kcp`.
- Leftover `sing-box.exe` lock or orphaned runtime config cleanup after unclean exit.
- `wintun.zip` extraction when no upstream `.sha256` file exists (verify zip & DLL PE header without crashing).

---

### Task 1: Project Scaffolding, Storage & UAC Helper (`core/uac.py`, `core/storage.py`)
**Files:**
- Create: `requirements.txt`, `core/__init__.py`, `core/uac.py`, `core/storage.py`
- Test: `tests/test_uac_and_storage.py`

**Interfaces:**
- Produces: `is_admin() -> bool`, `relaunch_as_admin(script_path: str | None = None, args: list[str] | None = None) -> bool`
- Produces: `ProfileStore(data_dir: Path)` with `load_profiles()`, `save_profiles()`, `load_settings()`, `save_settings()`

- [ ] Write failing tests for admin check wrapper, elevated command quoting, and profile/settings JSON persistence.
- [ ] Run `pytest tests/test_uac_and_storage.py -v` -> verify RED.
- [ ] Implement `core/uac.py` and `core/storage.py`.
- [ ] Run `pytest tests/test_uac_and_storage.py -v` -> verify GREEN.

### Task 2: 3x-ui URI Parser (`core/parser.py`)
**Files:**
- Create: `core/parser.py`
- Test: `tests/test_parser.py`

**Interfaces:**
- Produces: `ProxyProfile` dataclass, `parse_share_link(uri: str) -> ProxyProfile`, `extract_sni_display(profile: ProxyProfile) -> str`

- [ ] Write failing tests for `vless://` (Reality, TLS+WS with `?ed=2048`, gRPC, HTTPUpgrade, TCP+HTTP header), `vmess://` (base64 JSON with `sni`/`host`/`fp`/`alpn`/`scy`), malformed URIs, and explicit friendly errors for `xhttp`/`splithttp`/`kcp`.
- [ ] Run `pytest tests/test_parser.py -v` -> verify RED.
- [ ] Implement `core/parser.py`.
- [ ] Run `pytest tests/test_parser.py -v` -> verify GREEN.

### Task 3: Leak-Proof `sing-box` Config Builder (`core/config_builder.py`)
**Files:**
- Create: `core/config_builder.py`
- Test: `tests/test_config_builder.py`

**Interfaces:**
- Consumes: `ProxyProfile`
- Produces: `build_singbox_config(profile: ProxyProfile, block_ipv6: bool = True, clash_port: int = 9090, clash_secret: str = "", mtu: int = 1500) -> dict`

- [ ] Write failing tests verifying TUN unified `address`, `auto_route=True`, `strict_route=True`, `sniff` + `hijack-dns`, `remote_dns` (`detour: "proxy"`), `local_dns` used ONLY via `domain_resolver` when server is a domain (and omitted when IP), IPv6 reject rule + `ipv4_only` vs IPv6 tunnel mode, zero `geoip/geosite` direct bypasses, and `experimental.clash_api` bound to `127.0.0.1`.
- [ ] Run `pytest tests/test_config_builder.py -v` -> verify RED.
- [ ] Implement `core/config_builder.py`.
- [ ] Run `pytest tests/test_config_builder.py -v` -> verify GREEN.

### Task 4: Binary Manager (`core/binary_manager.py`)
**Files:**
- Create: `core/binary_manager.py`
- Test: `tests/test_binary_manager.py`

**Interfaces:**
- Produces: `BinaryStatus` dataclass, `BinaryManager(bin_dir: Path)` with `check_status()`, `ensure_binaries(progress_cb=None)` (recognizes existing `bin/sing-box.exe` & `bin/wintun.dll`, downloads official `sing-box` amd64 zip + optional `.sha256` if present, downloads `wintun` zip without requiring a separate `.sha256` file, extracts amd64 `wintun.dll`).

- [ ] Write failing tests for local `bin/` detection, GitHub release asset selection (windows-amd64.zip + optional sha256), and Wintun zip extraction without `.sha256`.
- [ ] Run `pytest tests/test_binary_manager.py -v` -> verify RED.
- [ ] Implement `core/binary_manager.py`.
- [ ] Run `pytest tests/test_binary_manager.py -v` -> verify GREEN.

### Task 5: Process Manager & Crash Cleanup (`core/process_manager.py`)
**Files:**
- Create: `core/process_manager.py`
- Test: `tests/test_process_manager.py`

**Interfaces:**
- Produces: `SingBoxProcessManager(bin_dir: Path, runtime_dir: Path)` with `start(config_dict)`, `stop()`, `cleanup_orphans()`, `get_logs()`, `is_running()`.

- [ ] Write failing tests for PID tracking, orphan cleanup, log ring buffer, Win32 Job Object creation (`KILL_ON_JOB_CLOSE`), and graceful `CTRL_BREAK_EVENT` -> fallback terminate lifecycle.
- [ ] Run `pytest tests/test_process_manager.py -v` -> verify RED.
- [ ] Implement `core/process_manager.py`.
- [ ] Run `pytest tests/test_process_manager.py -v` -> verify GREEN.

### Task 6: Clash API Telemetry Client (`core/clash_client.py`) & Tray (`core/tray.py`)
**Files:**
- Create: `core/clash_client.py`, `core/tray.py`
- Test: `tests/test_clash_client.py`

**Interfaces:**
- Produces: `ClashClient(host, port, secret)` with `measure_delay(proxy_tag="proxy", timeout_ms=5000)`, `stream_traffic(on_traffic, stop_event)`
- Produces: `TrayManager(on_show, on_toggle_connect, on_quit)` using `pystray.Icon.run_detached()`

- [ ] Write failing tests for `measure_delay` (200/503/504/connection error handling) and traffic JSON frame parsing (`up`/`down`).
- [ ] Run `pytest tests/test_clash_client.py -v` -> verify RED.
- [ ] Implement `core/clash_client.py` and `core/tray.py`.
- [ ] Run `pytest tests/test_clash_client.py -v` -> verify GREEN.

### Task 7: `pywebview` API Bridge, Compact Dark UI & Entry Point (`app.py`, `core/api.py`, `ui/*`)
**Files:**
- Create: `core/api.py`, `app.py`, `ui/index.html`, `ui/styles.css`, `ui/app.js`
- Test: `tests/test_api.py`

**Interfaces:**
- Consumes: all `core/*` modules
- Produces: `BridgeApi` exposed via `js_api`, `440x680` compact window with UAC banner/relaunch prompt, binary readiness bar, SNI badge, connect/disconnect toggle, live Up/Down + ping, IPv6 leak toggle, clipboard import (`vless://`/`vmess://`), collapsible live log drawer, tray hide-on-close.

- [ ] Write failing tests for `BridgeApi` state transitions, clipboard import validation, UAC guard blocking TUN start when not admin, and cleanup on exit.
- [ ] Run full `pytest -v` -> verify RED then GREEN.
- [ ] Verify UI loading / static HTML+CSS+JS checks and run full test suite `pytest -v`.
