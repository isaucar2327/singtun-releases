# SingTun Android Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use `superpowers:executing-plans` to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build a lightweight, battery-efficient, leak-proof `arm64-v8a` Android `sing-box` VPN client in pure Kotlin + Jetpack Compose using `libbox.aar` compiled from `SagerNet/sing-box v1.14.7`.

**Architecture:** `SingTunVpnService` (`VpnService`) manages `libbox` `CommandServer`/`BoxService` and `PlatformInterface` (`OpenTun`, `AutoDetectInterfaceControl`). `MainViewModel` collects live `CommandClient` status/logs strictly during `Lifecycle.State.STARTED`. Pure Kotlin `ShareLinkParser` and `SingBoxConfigBuilder` are verified with JUnit tests before building the signed APK.

**Tech Stack:** Kotlin, Jetpack Compose BOM + Material 3, Coroutines, `libbox.aar` (`v1.14.7`, `arm64-v8a`), Gradle 8.x, JDK 17, Android SDK 35.

**Spec:** `docs/superpowers/specs/2026-12-05-singtun-android-design.md`

---

### Task 1: CLI Toolchain Setup (`C:\AndroidTools`) & `arm64-v8a` `libbox.aar` Build
- Download portable Temurin JDK 17, Go, Android Command-Line Tools into `C:\AndroidTools`.
- Install `platform-tools`, `platforms;android-35`, `build-tools;35.0.0`, and matching NDK via `sdkmanager`.
- Clone `SagerNet/sing-box` tag `v1.14.7`, install `gomobile` pinned by SagerNet, and build `libbox.aar` for `android/arm64` only.
- Inspect exported Java signatures (`javap`) in `libbox.aar` before writing Kotlin bindings.

### Task 2: Gradle Android Project Scaffold
- Create `settings.gradle.kts`, `build.gradle.kts`, `app/build.gradle.kts` (`abiFilters += "arm64-v8a"`), `gradle/wrapper/*`, `AndroidManifest.xml`, and `proguard-rules.pro`.
- Verify `./gradlew.bat tasks` runs cleanly offline/online.

### Task 3: 3x-ui `vless://` & `vmess://` Parser & Leak-Proof Config Builder (TDD)
- Write failing JUnit tests (`ShareLinkParserTest`, `SingBoxConfigBuilderTest`) covering Reality, WS `?ed=2048`, gRPC, HTTPUpgrade, VMess JSON, unsupported `xhttp`/`kcp`, omitted `stack`, `"log": {"level": "warn"}`, `sniff` + `hijack-dns`, IPv6 reject vs tunnel, and `remote_dns` (`detour: "proxy"`).
- Implement `ShareLinkParser.kt` and `SingBoxConfigBuilder.kt` to pass all unit tests.

### Task 4: Profile Persistence, `SingTunVpnService`, `PlatformBridge` & `SingTunTileService`
- Implement `ProfileRepository.kt` (JSON persistence in `filesDir`), `LibboxPlatformBridge.kt` (`OpenTun`, `protect`, `LocalDNSTransport`), `SingTunVpnService.kt` (Foreground Service without WakeLock, `addDisallowedApplication`, `CommandServer`, `urlTest` ping), and `SingTunTileService.kt` (`TileService`).

### Task 5: Jetpack Compose Material 3 Dark UI & `STARTED`-Only Telemetry
- Implement Material 3 dark theme (`#0F172A`, `#192134`, `#22C55E`, `#DC2626`), `MainViewModel.kt` (`repeatOnLifecycle(STARTED)` for `CommandClient` traffic/log streaming), and `MainScreen.kt` (Connect/Disconnect, SNI pill, live speed + ping, IPv6 switch, clipboard/manual import, profile list, collapsible log drawer).

### Task 6: Verification & Signed APK Output
- Run `./gradlew.bat testDebugUnitTest` (all unit tests pass).
- Run `./gradlew.bat assembleDebug` (and release APK check) verifying `arm64-v8a`-only ABI and signing, then output exact `.apk` path.
