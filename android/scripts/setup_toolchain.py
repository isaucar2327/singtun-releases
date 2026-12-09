"""Install portable JDK 17, Go, Android Command-Line Tools, SDK 35, and NDK 28 into C:\\AndroidTools."""

from __future__ import annotations

import io
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

import requests

TOOLS_ROOT = Path(r"C:\AndroidTools")
JDK_DIR = TOOLS_ROOT / "jdk-17"
GO_DIR = TOOLS_ROOT / "go"
SDK_DIR = TOOLS_ROOT / "sdk"
CLT_LATEST_DIR = SDK_DIR / "cmdline-tools" / "latest"
NDK_VERSION = "28.0.13004108"


def _download_zip(url: str, label: str) -> bytes:
    print(f"[setup] İndiriliyor: {label} -> {url}", flush=True)
    resp = requests.get(url, timeout=180, stream=True)
    resp.raise_for_status()
    chunks = []
    total = 0
    for chunk in resp.iter_content(chunk_size=1024 * 256):
        if chunk:
            chunks.append(chunk)
            total += len(chunk)
    print(f"[setup] İndirildi ({total // (1024 * 1024)} MB): {label}", flush=True)
    return b"".join(chunks)


def _extract_strip_top(zip_bytes: bytes, dest: Path) -> None:
    tmp_dir = dest.with_name(dest.name + "_tmp")
    if tmp_dir.exists():
        shutil.rmtree(tmp_dir)
    tmp_dir.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(io.BytesIO(zip_bytes)) as zf:
        zf.extractall(tmp_dir)

    children = list(tmp_dir.iterdir())
    source_root = children[0] if len(children) == 1 and children[0].is_dir() else tmp_dir
    if dest.exists():
        shutil.rmtree(dest)
    dest.parent.mkdir(parents=True, exist_ok=True)
    shutil.move(str(source_root), str(dest))
    if tmp_dir.exists():
        shutil.rmtree(tmp_dir, ignore_errors=True)


def install_jdk17() -> None:
    if (JDK_DIR / "bin" / "javac.exe").is_file():
        print("[setup] JDK 17 zaten kurulu.", flush=True)
        return
    url = requests.get(
        "https://api.adoptium.net/v3/assets/latest/17/hotspot?architecture=x64&image_type=jdk&os=windows",
        timeout=30,
    ).json()[0]["binary"]["package"]["link"]
    _extract_strip_top(_download_zip(url, "Temurin JDK 17"), JDK_DIR)


def install_go() -> None:
    if (GO_DIR / "bin" / "go.exe").is_file():
        print("[setup] Go zaten kurulu.", flush=True)
        return
    releases = requests.get("https://go.dev/dl/?mode=json", timeout=30).json()
    stable = next(r for r in releases if r.get("stable"))
    filename = next(
        f["filename"]
        for f in stable["files"]
        if f["os"] == "windows" and f["arch"] == "amd64" and f["kind"] == "archive"
    )
    _extract_strip_top(_download_zip(f"https://go.dev/dl/{filename}", f"Go {stable['version']}"), GO_DIR)


def install_cmdline_tools() -> None:
    if (CLT_LATEST_DIR / "bin" / "sdkmanager.bat").is_file():
        print("[setup] Android Command-Line Tools zaten kurulu.", flush=True)
        return
    xml = requests.get("https://dl.google.com/android/repository/repository2-3.xml", timeout=30).text
    matches = re.findall(r"commandlinetools-win-([0-9]+)_latest\.zip", xml)
    if not matches:
        raise RuntimeError("Android Command-Line Tools zip bağlantısı bulunamadı.")
    latest_build = max(matches, key=int)
    url = f"https://dl.google.com/android/repository/commandlinetools-win-{latest_build}_latest.zip"
    _extract_strip_top(_download_zip(url, f"Android cmdline-tools ({latest_build})"), CLT_LATEST_DIR)


def install_sdk_packages() -> None:
    android_exe = str(CLT_LATEST_DIR / "bin" / "android.exe")
    env = os.environ.copy()
    env["JAVA_HOME"] = str(JDK_DIR)
    env["ANDROID_HOME"] = str(SDK_DIR)
    env["ANDROID_SDK_ROOT"] = str(SDK_DIR)
    env["PATH"] = f"{JDK_DIR / 'bin'};{CLT_LATEST_DIR / 'bin'};{env.get('PATH', '')}"

    packages = [
        "platform-tools",
        "platforms/android-35",
        "build-tools/35.0.0",
        f"ndk/{NDK_VERSION}",
    ]
    print(f"[setup] SDK paketleri kuruluyor: {', '.join(packages)}", flush=True)
    subprocess.run(
        [android_exe, f"--sdk={SDK_DIR}", "sdk", "install", *packages],
        input="y\n" * 20,
        text=True,
        env=env,
        check=True,
    )


def verify_installation() -> None:
    env = os.environ.copy()
    env["JAVA_HOME"] = str(JDK_DIR)
    env["PATH"] = f"{JDK_DIR / 'bin'};{GO_DIR / 'bin'};{SDK_DIR / 'platform-tools'};{env.get('PATH', '')}"
    subprocess.run([str(JDK_DIR / "bin" / "java.exe"), "--version"], env=env, check=True)
    subprocess.run([str(GO_DIR / "bin" / "go.exe"), "version"], env=env, check=True)
    ndk_clang = SDK_DIR / "ndk" / NDK_VERSION / "toolchains" / "llvm" / "prebuilt" / "windows-x86_64" / "bin" / "clang.exe"
    if not ndk_clang.is_file():
        raise RuntimeError(f"NDK clang bulunamadı: {ndk_clang}")
    print(f"[setup] Hazır! NDK clang doğrulandı: {ndk_clang}", flush=True)


def main() -> None:
    TOOLS_ROOT.mkdir(parents=True, exist_ok=True)
    install_jdk17()
    install_go()
    install_cmdline_tools()
    install_sdk_packages()
    verify_installation()


if __name__ == "__main__":
    main()
