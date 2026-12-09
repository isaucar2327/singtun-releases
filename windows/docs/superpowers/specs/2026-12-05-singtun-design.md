# SingTun — Design Specification

**Date:** 2026-12-05
**Platform:** Windows 10/11 (amd64), Python 3.12
**Mode:** TUN-only (Wintun + official `sing-box.exe`), zero-leak mobile quota protection (WhatsApp SNI / 3x-ui VDS compatible)

## 1. Goals & Non-Goals
- **Goals:**
  - Strict TUN-only routing via `sing-box` (`auto_route: true`, `strict_route: true`) — no System Proxy mode.
  - Zero mobile data leak for WhatsApp SNI zero-rating setups:
    - All system DNS hijacked via `sniff` + `hijack-dns` to a tunneled `remote_dns` (`detour: "proxy"`).
    - Only the proxy server's own domain (when not already an IP) is resolved via `local_dns` using outbound `domain_resolver` (never for general queries).
    - IPv6 captured into TUN and either explicitly blocked (`ip_version: 6 -> action: "reject"` + DNS `ipv4_only`) or tunneled, controlled via a UI toggle.
    - No `geoip` / `geosite` direct bypasses; only `ip_is_private: true` routes `direct`.
    - Clean shutdown & crash protection: `CTRL_BREAK_EVENT` graceful stop, Win32 Job Object (`KILL_ON_JOB_CLOSE`), orphan process cleanup on startup.
  - 3x-ui VDS compatibility (`vless://`, `vmess://` URI parsing with TLS, Reality, uTLS, flow, TCP, WS with `ed` -> `Sec-WebSocket-Protocol`, gRPC, HTTPUpgrade, HTTP/h2). Clear error when unsupported transports (`xhttp`/`splithttp`, `kcp`) are imported.
  - Compact 440×680 dark UI (`pywebview`) on main thread, `pystray` (`run_detached`) in background thread, collapsible live log drawer, Clash API (`127.0.0.1` + random secret) for live Up/Down speed & tunneled ping.
  - Assisted binary manager in `bin/`: detect existing `sing-box.exe` + `wintun.dll` or download official Windows amd64 packages with SHA256 verification when published (never failing when Wintun archive ships without a separate `.sha256` file).
- **Non-Goals:**
  - System proxy settings (`http_proxy` / Windows Internet Settings).
  - Multi-hop / split-tunnel geo rules that could leak cellular data.
