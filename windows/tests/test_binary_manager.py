import hashlib
import io
import zipfile
from pathlib import Path
from unittest.mock import MagicMock

import pytest

from core import binary_manager


def _make_zip_bytes(entries: dict[str, bytes]) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for name, data in entries.items():
            zf.writestr(name, data)
    return buf.getvalue()


def test_check_status_detects_existing_valid_binaries(tmp_path: Path):
    status_missing = binary_manager.BinaryManager(tmp_path).check_status()
    assert status_missing.ready is False
    assert status_missing.has_singbox is False
    assert status_missing.has_wintun is False

    (tmp_path / "sing-box.exe").write_bytes(b"MZ" + b"\x00" * 128)
    (tmp_path / "wintun.dll").write_bytes(b"MZ" + b"\x00" * 128)

    status_ready = binary_manager.BinaryManager(tmp_path).check_status()
    assert status_ready.ready is True
    assert status_ready.has_singbox is True
    assert status_ready.has_wintun is True


def test_binary_manager_disables_env_proxy_and_caches_pe_reads(tmp_path: Path, monkeypatch):
    mgr = binary_manager.BinaryManager(tmp_path)
    assert mgr._session.trust_env is False

    (tmp_path / "sing-box.exe").write_bytes(b"MZ" + b"\x00" * 128)
    (tmp_path / "wintun.dll").write_bytes(b"MZ" + b"\x00" * 128)

    pe_calls = []
    orig_is_valid_pe = binary_manager._is_valid_pe

    def counting_pe(path: Path) -> bool:
        pe_calls.append(path.name)
        return orig_is_valid_pe(path)

    monkeypatch.setattr(binary_manager, "_is_valid_pe", counting_pe)
    monkeypatch.setattr(binary_manager, "_read_singbox_version", lambda _p: "sing-box version 1.14.7")

    assert mgr.check_status().ready is True
    assert pe_calls == ["sing-box.exe", "wintun.dll"]

    # Repeated polling must use (mtime_ns, size) cache and not re-open files
    assert mgr.check_status().ready is True
    assert mgr.check_status().ready is True
    assert pe_calls == ["sing-box.exe", "wintun.dll"]


def test_ensure_binaries_verifies_singbox_and_wintun_sha256(tmp_path: Path):
    singbox_bytes = b"MZ" + b"SINGBOX_EXE_PAYLOAD"
    wintun_bytes = b"MZ" + b"WINTUN_DLL_PAYLOAD"

    singbox_zip = _make_zip_bytes({"sing-box-1.12.0-windows-amd64/sing-box.exe": singbox_bytes})
    singbox_sha = hashlib.sha256(singbox_zip).hexdigest()
    wintun_zip = _make_zip_bytes({"wintun/bin/amd64/wintun.dll": wintun_bytes})
    wintun_sha = hashlib.sha256(wintun_bytes).hexdigest()

    release_json = {
        "tag_name": "v1.12.0",
        "assets": [
            {
                "name": "sing-box-1.12.0-windows-amd64.zip",
                "browser_download_url": "https://example.invalid/sing-box.zip",
            },
            {
                "name": "sing-box-1.12.0-windows-amd64.zip.sha256",
                "browser_download_url": "https://example.invalid/sing-box.zip.sha256",
            },
        ],
    }

    session = MagicMock()

    def fake_get(url, **kwargs):
        resp = MagicMock()
        resp.raise_for_status.return_value = None
        if "api.github.com" in url:
            resp.json.return_value = release_json
        elif url.endswith("sing-box.zip"):
            resp.content = singbox_zip
            resp.iter_content = lambda chunk_size=65536: [singbox_zip]
        elif url.endswith("sing-box.zip.sha256"):
            resp.text = f"{singbox_sha}  sing-box-1.12.0-windows-amd64.zip\n"
        elif url == "https://www.wintun.net/":
            resp.text = '<a href="builds/wintun-0.14.1.zip">Download Wintun</a>'
        elif url.endswith("wintun-0.14.1.zip"):
            resp.content = wintun_zip
            resp.iter_content = lambda chunk_size=65536: [wintun_zip]
        else:
            raise AssertionError(f"Unexpected URL: {url}")
        return resp

    session.get.side_effect = fake_get

    mgr = binary_manager.BinaryManager(
        tmp_path,
        session=session,
        wintun_sha256_allowlist={wintun_sha},
    )
    status = mgr.ensure_binaries()

    assert status.ready is True
    assert (tmp_path / "sing-box.exe").read_bytes() == singbox_bytes
    assert (tmp_path / "wintun.dll").read_bytes() == wintun_bytes


def test_ensure_binaries_fails_closed_when_singbox_sha256_fetch_errors_or_missing(tmp_path: Path):
    singbox_bytes = b"MZ" + b"SB"
    singbox_zip = _make_zip_bytes({"sing-box.exe": singbox_bytes})

    # Case 1: .sha256 network error must NOT silently bypass verification
    release_with_sha = {
        "tag_name": "v1.12.0",
        "assets": [
            {
                "name": "sing-box-1.12.0-windows-amd64.zip",
                "browser_download_url": "https://example.invalid/sing-box.zip",
            },
            {
                "name": "sing-box-1.12.0-windows-amd64.zip.sha256",
                "browser_download_url": "https://example.invalid/sing-box.zip.sha256",
            },
        ],
    }

    session = MagicMock()

    def fake_get_net_err(url, **kwargs):
        if url.endswith(".sha256"):
            raise RuntimeError("network timeout")
        resp = MagicMock()
        resp.raise_for_status.return_value = None
        if "api.github.com" in url:
            resp.json.return_value = release_with_sha
        elif url.endswith("sing-box.zip"):
            resp.content = singbox_zip
        return resp

    session.get.side_effect = fake_get_net_err
    mgr = binary_manager.BinaryManager(tmp_path, session=session)
    with pytest.raises(RuntimeError, match="SHA256"):
        mgr.ensure_binaries()
    assert not (tmp_path / "sing-box.exe").exists()

    # Case 2: Wintun DLL with unknown SHA256 must fail closed
    (tmp_path / "sing-box.exe").write_bytes(b"MZ" + b"\x00" * 32)
    tampered_wintun = _make_zip_bytes({"wintun/bin/amd64/wintun.dll": b"MZ" + b"TAMPERED"})
    wintun_session = MagicMock()

    def fake_get_wintun(url, **kwargs):
        resp = MagicMock()
        resp.raise_for_status.return_value = None
        if url == "https://www.wintun.net/":
            resp.text = '<a href="builds/wintun-0.14.1.zip">Download Wintun</a>'
        else:
            resp.content = tampered_wintun
        return resp

    wintun_session.get.side_effect = fake_get_wintun
    mgr2 = binary_manager.BinaryManager(tmp_path, session=wintun_session)
    with pytest.raises(RuntimeError, match="wintun.dll SHA256"):
        mgr2.ensure_binaries()
    assert not (tmp_path / "wintun.dll").exists()
