"""Build arm64-v8a libbox.aar from official SagerNet/sing-box v1.14.7 source."""

from __future__ import annotations

import os
import shutil
import subprocess
from pathlib import Path

TOOLS_ROOT = Path(r"C:\AndroidTools")
JDK_DIR = TOOLS_ROOT / "jdk-17"
GO_DIR = TOOLS_ROOT / "go"
GOPATH_DIR = TOOLS_ROOT / "gopath"
SDK_DIR = TOOLS_ROOT / "sdk"
NDK_VERSION = "28.0.13004108"
NDK_DIR = SDK_DIR / "ndk" / NDK_VERSION
SINGBOX_SRC = TOOLS_ROOT / "src" / "sing-box"
SINGBOX_TAG = "v1.14.7"

PROJECT_ROOT = Path(__file__).resolve().parent.parent
TARGET_AAR = PROJECT_ROOT / "app" / "libs" / "libbox.aar"


def build_env() -> dict[str, str]:
    env = os.environ.copy()
    env["JAVA_HOME"] = str(JDK_DIR)
    env["ANDROID_HOME"] = str(SDK_DIR)
    env["ANDROID_SDK_HOME"] = str(SDK_DIR)
    env["ANDROID_SDK_ROOT"] = str(SDK_DIR)
    env["ANDROID_NDK_HOME"] = str(NDK_DIR)
    env["NDK"] = str(NDK_DIR)
    env["GOPATH"] = str(GOPATH_DIR)
    env["GOMODCACHE"] = str(GOPATH_DIR / "pkg" / "mod")
    env["CGO_ENABLED"] = "1"
    ndk_bin = NDK_DIR / "toolchains" / "llvm" / "prebuilt" / "windows-x86_64" / "bin"
    env["PATH"] = ";".join(
        [
            str(JDK_DIR / "bin"),
            str(GO_DIR / "bin"),
            str(GOPATH_DIR / "bin"),
            str(SDK_DIR / "platform-tools"),
            str(ndk_bin),
            env.get("PATH", ""),
        ]
    )
    return env


def ensure_singbox_source(env: dict[str, str]) -> None:
    if (SINGBOX_SRC / ".git").is_dir():
        print(f"[libbox] Kaynak dizini mevcut: {SINGBOX_SRC}", flush=True)
        subprocess.run(
            ["git", "-C", str(SINGBOX_SRC), "checkout", SINGBOX_TAG],
            env=env,
            check=True,
        )
        return
    SINGBOX_SRC.parent.mkdir(parents=True, exist_ok=True)
    print(f"[libbox] SagerNet/sing-box {SINGBOX_TAG} klonlanıyor...", flush=True)
    subprocess.run(
        [
            "git",
            "clone",
            "--depth",
            "1",
            "--branch",
            SINGBOX_TAG,
            "https://github.com/SagerNet/sing-box.git",
            str(SINGBOX_SRC),
        ],
        env=env,
        check=True,
    )


def ensure_gomobile(env: dict[str, str]) -> None:
    go_exe = str(GO_DIR / "bin" / "go.exe")
    gomobile_exe = GOPATH_DIR / "bin" / "gomobile.exe"
    gobind_exe = GOPATH_DIR / "bin" / "gobind.exe"
    if not gomobile_exe.is_file() or not gobind_exe.is_file():
        print("[libbox] sagernet/gomobile@v0.1.12 kuruluyor...", flush=True)
        subprocess.run(
            [go_exe, "install", "github.com/sagernet/gomobile/cmd/gomobile@v0.1.12"],
            cwd=str(SINGBOX_SRC),
            env=env,
            check=True,
        )
        subprocess.run(
            [go_exe, "install", "github.com/sagernet/gomobile/cmd/gobind@v0.1.12"],
            cwd=str(SINGBOX_SRC),
            env=env,
            check=True,
        )
        subprocess.run([str(gomobile_exe), "init"], env=env, check=True)


def build_arm64_aar(env: dict[str, str]) -> None:
    go_exe = str(GO_DIR / "bin" / "go.exe")
    print("[libbox] libbox.aar (android/arm64) derleniyor...", flush=True)
    subprocess.run(
        [
            go_exe,
            "run",
            "./cmd/internal/build_libbox",
            "-target",
            "android",
            "-platform",
            "android/arm64",
        ],
        cwd=str(SINGBOX_SRC),
        env=env,
        check=True,
    )
    built_aar = SINGBOX_SRC / "libbox.aar"
    if not built_aar.is_file():
        raise RuntimeError(f"Beklenen çıktı bulunamadı: {built_aar}")
    TARGET_AAR.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(built_aar, TARGET_AAR)
    size_mb = TARGET_AAR.stat().st_size / (1024 * 1024)
    print(f"[libbox] Hazır: {TARGET_AAR} ({size_mb:.1f} MB)", flush=True)


def main() -> None:
    env = build_env()
    ensure_singbox_source(env)
    ensure_gomobile(env)
    build_arm64_aar(env)


if __name__ == "__main__":
    main()
