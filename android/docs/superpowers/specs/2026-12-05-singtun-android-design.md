# SingTun Android — Design Specification

**Date:** 2026-12-05
**Platform:** Android (minSdk 26 / targetSdk 35, `arm64-v8a` only)
**Tech Stack:** Kotlin + Jetpack Compose (Material 3) + `libbox.aar` (`SagerNet/sing-box v1.14.7`)
**Toolchain Root:** `C:\AndroidTools` (Portable Temurin JDK 17, Android Command-Line Tools, SDK 35, NDK, Go + `gomobile`)

## 1. Core & Build Constraints
- Embed `libbox.aar` compiled directly from `SagerNet/sing-box` tag `v1.14.7` targeting `android/arm64` only.
- APK ABI split/filter strictly limited to `arm64-v8a` for minimal APK size and memory footprint.
- TUN `stack` omitted in `SingBoxConfigBuilder` (uses 1.14.7 default `mixed`, forward-compatible with 1.15+ `sing-tun`).
- Default log level `"warn"`, `"timestamp": true` (minimal CPU/disk overhead).

## 2. Battery & Performance
- No `WakeLock` (`PARTIAL_WAKE_LOCK` forbidden). Standard Android `VpnService` `startForeground` (`FOREGROUND_SERVICE_TYPE_SPECIAL_USE`) with persistent VPN notification.
- `CommandClient` status/speed (`WriteStatus`) and log (`WriteLogs`) listeners run **only** while UI is in `Lifecycle.State.STARTED` (`repeatOnLifecycle(Lifecycle.State.STARTED)`), completely stopped in background or screen-off.

## 3. Leak Protection & 3x-ui / WhatsApp SNI Safety
- Strict TUN-only routing via `VpnService.Builder`:
  - `addDisallowedApplication(packageName)` prevents VPN loop.
  - Captures all IPv4 (`0.0.0.0/0`) and, when `blockIpv6` is enabled, also captures IPv6 (`::/0` + `fdfe:dcba:9876::1/126`) into TUN and drops IPv6 inside `sing-box` (`{"ip_version": 6, "action": "reject"}` + DNS `ipv4_only`) so cellular native IPv6 cannot bypass TUN.
  - `sniff` + `hijack-dns` forces all DNS through `remote_dns` (`1.1.1.1` DoH, `detour: "proxy"`).
  - Zero `geoip` / `geosite` direct bypasses.
- Quick Settings `TileService` for single-tap connect/disconnect from notification shade.

## 4. UI/UX (Material 3 Dark, `/ui-ux-pro-max`)
- Colors: `#0F172A` background, `#192134` cards, `#1E3A5F` primary, `#22C55E` connected accent, `#DC2626` error/disconnect, `#94A3B8` secondary text.
- Roboto typography + tabular monospace figures for live speeds, ping, and SNI badge; vector `Icons.Rounded.*` only (no emojis).
- Screens/Components: Connect/Disconnect button, active profile & SNI badge, foreground-only live speed & ping, clipboard/manual `vless://` & `vmess://` import, profile list, `IPv6 Engelle` toggle, and collapsible log sheet/drawer.
