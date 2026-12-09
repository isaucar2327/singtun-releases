"""Official Windows amd64 sing-box.exe and wintun.dll verification & downloader."""

from __future__ import annotations

import hashlib
import io
import re
import subprocess
import zipfile
from dataclasses import asdict, dataclass
from pathlib import Path
from typing import Any, Callable

import requests

SINGBOX_LATEST_API = "https://api.github.com/repos/SagerNet/sing-box/releases/latest"
WINTUN_HOMEPAGE = "https://www.wintun.net/"
WINTUN_FALLBACK_URL = "https://www.wintun.net/builds/wintun-0.14.1.zip"
KNOWN_WINTUN_DLL_SHA256: frozenset[str] = frozenset(
    {
        # Official Wintun 0.14.1 amd64/wintun.dll
        "e5da8447dc2c320edc0fc52fa01885c103de8c118481f683643cacc3220dafce",
    }
)


@dataclass
class BinaryStatus:
    """Availability status of required sing-box and Wintun binaries."""

    has_singbox: bool
    has_wintun: bool
    singbox_version: str
    ready: bool
    bin_dir: str

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)


def _is_valid_pe(path: Path) -> bool:
    if not path.is_file():
        return False
    try:
        if path.stat().st_size < 4:
            return False
        with path.open("rb") as fh:
            return fh.read(2) == b"MZ"
    except OSError:
        return False


def _read_singbox_version(exe_path: Path) -> str:
    if not _is_valid_pe(exe_path):
        return ""
    try:
        out = subprocess.check_output(
            [str(exe_path), "version"],
            stdin=subprocess.DEVNULL,
            stderr=subprocess.STDOUT,
            text=True,
            timeout=3,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        first_line = out.strip().splitlines()[0] if out.strip() else ""
        return first_line
    except Exception:
        return "detected"


def _response_bytes(resp: Any) -> bytes:
    content = getattr(resp, "content", None)
    if isinstance(content, (bytes, bytearray)):
        return bytes(content)
    chunks = [chunk for chunk in resp.iter_content(chunk_size=65536) if chunk]
    return b"".join(chunks)


def _atomic_write_bytes(target: Path, data: bytes) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = target.with_suffix(target.suffix + ".tmp")
    tmp_path.write_bytes(data)
    tmp_path.replace(target)


class BinaryManager:
    """Checks bin/ for sing-box.exe + wintun.dll and downloads missing assets."""

    def __init__(
        self,
        bin_dir: Path,
        session: Any | None = None,
        wintun_sha256_allowlist: frozenset[str] | set[str] | None = None,
    ) -> None:
        self.bin_dir = Path(bin_dir)
        self.singbox_path = self.bin_dir / "sing-box.exe"
        self.wintun_path = self.bin_dir / "wintun.dll"
        if session is not None:
            self._session = session
        else:
            owned = requests.Session()
            # Never route elevated binary downloads through ambient env/system proxies
            owned.trust_env = False
            self._session = owned
        self._wintun_sha256_allowlist = frozenset(
            s.lower()
            for s in (
                KNOWN_WINTUN_DLL_SHA256
                if wintun_sha256_allowlist is None
                else wintun_sha256_allowlist
            )
        )
        self._pe_cache: dict[Path, tuple[tuple[int, int], bool]] = {}
        self._version_cache_key: tuple[int, int] | None = None
        self._cached_version: str = ""
        if hasattr(self._session, "headers"):
            self._session.headers.setdefault("User-Agent", "SingTun-Windows-Client/1.0")

    def _is_valid_pe_cached(self, path: Path) -> tuple[bool, tuple[int, int] | None]:
        """Validate PE header once per (mtime_ns, size) without re-opening on every poll."""
        try:
            st = path.stat()
            if st.st_size < 4:
                self._pe_cache.pop(path, None)
                return False, None
            key = (int(st.st_mtime_ns), int(st.st_size))
        except OSError:
            self._pe_cache.pop(path, None)
            return False, None

        cached = self._pe_cache.get(path)
        if cached is not None and cached[0] == key:
            return cached[1], key

        valid = _is_valid_pe(path)
        self._pe_cache[path] = (key, valid)
        return valid, key

    def check_status(self) -> BinaryStatus:
        """Inspect bin/ directory and report readiness using stat-keyed PE/version cache."""
        has_sb, sb_key = self._is_valid_pe_cached(self.singbox_path)
        has_wt, _wt_key = self._is_valid_pe_cached(self.wintun_path)
        ver = ""
        if has_sb:
            if sb_key is not None and sb_key == self._version_cache_key and self._cached_version:
                ver = self._cached_version
            else:
                ver = _read_singbox_version(self.singbox_path)
                self._version_cache_key = sb_key
                self._cached_version = ver
        else:
            self._version_cache_key = None
            self._cached_version = ""
        return BinaryStatus(
            has_singbox=has_sb,
            has_wintun=has_wt,
            singbox_version=ver,
            ready=has_sb and has_wt,
            bin_dir=str(self.bin_dir),
        )

    def ensure_binaries(
        self, progress_cb: Callable[[str], None] | None = None
    ) -> BinaryStatus:
        """Download any missing binary from official sources and return updated status."""
        notify = progress_cb or (lambda _msg: None)
        self.bin_dir.mkdir(parents=True, exist_ok=True)

        if not _is_valid_pe(self.singbox_path):
            notify("sing-box (Windows amd64) indiriliyor...")
            self._download_singbox()

        if not _is_valid_pe(self.wintun_path):
            notify("Wintun sürücü kütüphanesi indiriliyor...")
            self._download_wintun()

        notify("Çekirdek dosyalar hazır.")
        return self.check_status()

    def _download_singbox(self) -> None:
        rel_resp = self._session.get(SINGBOX_LATEST_API, timeout=20)
        rel_resp.raise_for_status()
        release = rel_resp.json()
        assets = release.get("assets", [])

        zip_asset = next(
            (
                a
                for a in assets
                if a.get("name", "").endswith("-windows-amd64.zip")
                and "legacy" not in a.get("name", "").lower()
            ),
            None,
        )
        if zip_asset is None:
            raise RuntimeError("Resmi sing-box Windows amd64 arşivi sürüm listesinde bulunamadı.")

        zip_url = zip_asset["browser_download_url"]
        zip_resp = self._session.get(zip_url, timeout=60, stream=True)
        zip_resp.raise_for_status()
        zip_bytes = _response_bytes(zip_resp)

        # Fail-closed SHA256 verification (via release asset digest or companion .sha256 file)
        expected_sha = self._resolve_required_sha256(zip_asset, assets)
        actual_sha = hashlib.sha256(zip_bytes).hexdigest().lower()
        if actual_sha != expected_sha.lower():
            raise RuntimeError("sing-box SHA256 doğrulaması başarısız oldu.")

        exe_bytes = self._extract_from_zip(zip_bytes, suffix="sing-box.exe")
        if not exe_bytes.startswith(b"MZ"):
            raise RuntimeError("İndirilen sing-box.exe geçerli bir Windows çalıştırılabilir dosyası değil.")
        _atomic_write_bytes(self.singbox_path, exe_bytes)
        self._pe_cache.pop(self.singbox_path, None)

    def _resolve_required_sha256(
        self, zip_asset: dict[str, Any], assets: list[dict[str, Any]]
    ) -> str:
        digest = str(zip_asset.get("digest", ""))
        if digest.startswith("sha256:") and len(digest) > 7:
            candidate = digest.split(":", 1)[1].strip()
            if re.fullmatch(r"[0-9a-fA-F]{64}", candidate):
                return candidate.lower()

        zip_name = zip_asset.get("name", "")
        sha_asset = next(
            (
                a
                for a in assets
                if a.get("name", "") in (f"{zip_name}.sha256", f"{zip_name}.sha256sum")
            ),
            None,
        )
        if sha_asset is None:
            raise RuntimeError(
                "sing-box sürümü için SHA256 doğrulama özeti bulunamadı; güvenlik nedeniyle indirme iptal edildi."
            )

        try:
            sha_resp = self._session.get(sha_asset["browser_download_url"], timeout=15)
            sha_resp.raise_for_status()
        except Exception as exc:
            raise RuntimeError(
                f"sing-box SHA256 özeti indirilemedi; güvenlik nedeniyle indirme iptal edildi: {exc}"
            ) from exc

        match = re.search(r"\b([0-9a-fA-F]{64})\b", sha_resp.text)
        if not match:
            raise RuntimeError(
                "sing-box SHA256 özeti geçersiz formatta; güvenlik nedeniyle indirme iptal edildi."
            )
        return match.group(1).lower()

    def _download_wintun(self) -> None:
        wintun_url = WINTUN_FALLBACK_URL
        try:
            home_resp = self._session.get(WINTUN_HOMEPAGE, timeout=15)
            home_resp.raise_for_status()
            match = re.search(r'href=["\']?(builds/wintun-[0-9.]+\.zip)["\']?', home_resp.text)
            if match:
                wintun_url = f"{WINTUN_HOMEPAGE}{match.group(1)}"
        except Exception:
            pass

        zip_resp = self._session.get(wintun_url, timeout=60, stream=True)
        zip_resp.raise_for_status()
        zip_bytes = _response_bytes(zip_resp)

        dll_bytes = self._extract_from_zip(zip_bytes, suffix="amd64/wintun.dll")
        if not dll_bytes.startswith(b"MZ"):
            raise RuntimeError("İndirilen wintun.dll geçerli bir DLL dosyası değil.")
        actual_sha = hashlib.sha256(dll_bytes).hexdigest().lower()
        if actual_sha not in self._wintun_sha256_allowlist:
            raise RuntimeError(
                f"wintun.dll SHA256 doğrulaması başarısız oldu (beklenmeyen özet: {actual_sha[:16]}...)."
            )
        _atomic_write_bytes(self.wintun_path, dll_bytes)
        self._pe_cache.pop(self.wintun_path, None)

    @staticmethod
    def _extract_from_zip(zip_bytes: bytes, suffix: str) -> bytes:
        with zipfile.ZipFile(io.BytesIO(zip_bytes), "r") as zf:
            norm_suffix = suffix.replace("\\", "/").lower()
            for info in zf.infolist():
                if info.is_dir():
                    continue
                name_norm = info.filename.replace("\\", "/").lstrip("./").lower()
                if ".." in Path(info.filename).parts:
                    continue
                if name_norm == norm_suffix or name_norm.endswith("/" + norm_suffix):
                    return zf.read(info)
        raise RuntimeError(f"Arşiv içinde '{suffix}' bulunamadı.")
