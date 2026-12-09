"""Share link parser for vless:// and vmess:// (including 3x-ui VDS exports)."""

from __future__ import annotations

import base64
import json
import uuid as uuid_lib
from dataclasses import asdict, dataclass, field
from typing import Any
from urllib.parse import parse_qs, unquote, urlencode, urlsplit


class ParseError(ValueError):
    """Raised when a share link is malformed or uses an unsupported transport."""


SUPPORTED_TRANSPORTS = {"tcp", "ws", "grpc", "httpupgrade", "http"}
UNSUPPORTED_TRANSPORTS = {"xhttp", "splithttp", "kcp"}


@dataclass
class ProxyProfile:
    """Normalized proxy profile parsed from a share URI."""

    id: str
    name: str
    protocol: str
    server: str
    port: int
    uuid: str
    network: str = "tcp"
    security: str = "none"
    sni: str = ""
    host: str = ""
    ws_path: str = "/"
    service_name: str = ""
    fingerprint: str = ""
    alpn: list[str] = field(default_factory=list)
    allow_insecure: bool = False
    public_key: str = ""
    short_id: str = ""
    flow: str = ""
    alter_id: int = 0
    cipher: str = "auto"
    max_early_data: int = 0
    early_data_header_name: str = ""
    raw_uri: str = ""
    subscription_url: str = ""

    def to_dict(self) -> dict[str, Any]:
        """Convert profile to JSON-serializable dict."""
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> ProxyProfile:
        """Rehydrate a ProxyProfile from a stored dictionary."""
        valid = {f for f in cls.__dataclass_fields__}
        filtered = {k: v for k, v in data.items() if k in valid}
        if "server" in filtered and filtered["server"] is not None:
            filtered["server"] = str(filtered["server"]).strip().strip("[]")
        if "port" in filtered:
            try:
                filtered["port"] = int(filtered["port"])
            except (TypeError, ValueError):
                filtered["port"] = 0
        if "alter_id" in filtered:
            try:
                filtered["alter_id"] = int(filtered["alter_id"] or 0)
            except (TypeError, ValueError):
                filtered["alter_id"] = 0
        if "max_early_data" in filtered:
            try:
                filtered["max_early_data"] = int(filtered["max_early_data"] or 0)
            except (TypeError, ValueError):
                filtered["max_early_data"] = 0
        if "alpn" in filtered:
            raw_alpn = filtered["alpn"]
            if isinstance(raw_alpn, list):
                filtered["alpn"] = [str(x).strip() for x in raw_alpn if str(x).strip()]
            elif isinstance(raw_alpn, str):
                filtered["alpn"] = _parse_alpn(raw_alpn)
            else:
                filtered["alpn"] = []
        filtered["allow_insecure"] = bool(filtered.get("allow_insecure", False))
        return cls(**filtered)


def extract_sni_display(profile: ProxyProfile) -> str:
    """Return the effective SNI/Host string displayed for zero-rating verification."""
    return profile.sni or profile.host or "Yok"


def _validate_transport(network: str) -> str:
    norm = (network or "tcp").strip().lower()
    if norm == "h2":
        norm = "http"
    if norm in UNSUPPORTED_TRANSPORTS:
        raise ParseError(
            f"'{norm}' taşıma türü resmi sing-box tarafından desteklenmiyor. "
            "3x-ui panelinizde TCP (Reality), WebSocket (ws), HTTPUpgrade veya gRPC seçin."
        )
    if norm not in SUPPORTED_TRANSPORTS:
        raise ParseError(f"Desteklenmeyen taşıma türü: '{norm}'.")
    return norm


def _split_early_data(raw_path: str) -> tuple[str, int, str]:
    """Separate Xray ?ed=N WebSocket early-data parameter from the path."""
    cleaned = raw_path or "/"
    parsed = urlsplit(cleaned)
    query = parse_qs(parsed.query, keep_blank_values=True)
    max_ed = 0
    ed_header = ""
    if "ed" in query:
        try:
            max_ed = max(0, int(query.pop("ed")[0]))
        except (ValueError, IndexError):
            max_ed = 0
        if max_ed > 0:
            ed_header = "Sec-WebSocket-Protocol"
    rebuilt_query = urlencode(query, doseq=True)
    path_only = parsed.path or "/"
    final_path = f"{path_only}?{rebuilt_query}" if rebuilt_query else path_only
    return final_path, max_ed, ed_header


def _parse_raw_query(query_str: str) -> tuple[dict[str, list[str]], dict[str, list[str]]]:
    """Decode query params via RFC 3986 unquote (preserving literal '+' in Reality keys)."""
    exact: dict[str, list[str]] = {}
    lowered: dict[str, list[str]] = {}
    if not query_str:
        return exact, lowered
    for part in query_str.split("&"):
        if not part:
            continue
        if "=" in part:
            raw_k, raw_v = part.split("=", 1)
        else:
            raw_k, raw_v = part, ""
        k = unquote(raw_k)
        v = unquote(raw_v)
        exact.setdefault(k, []).append(v)
        lowered.setdefault(k.lower(), []).append(v)
    return exact, lowered


def _parse_alpn(raw_alpn: Any) -> list[str]:
    if not raw_alpn:
        return []
    if isinstance(raw_alpn, list):
        return [str(part).strip() for part in raw_alpn if str(part).strip()]
    return [part.strip() for part in str(raw_alpn).split(",") if part.strip()]


def _parse_vless(uri: str) -> ProxyProfile:
    parts = urlsplit(uri)
    try:
        port = parts.port
    except ValueError as exc:
        raise ParseError("Geçersiz vless:// port değeri.") from exc
    if not parts.username or not parts.hostname or port is None or not (1 <= int(port) <= 65535):
        raise ParseError("Geçersiz vless:// bağlantısı: kullanıcı kimliği, sunucu veya port eksik.")

    exact_q, lower_q = _parse_raw_query(parts.query)

    def qget(key: str, default: str = "") -> str:
        vals = exact_q.get(key) or lower_q.get(key.lower())
        return vals[0] if vals else default

    raw_type = qget("type", "tcp").lower()
    header_type = qget("headerType", "none").lower()
    network = _validate_transport(raw_type)
    if network == "tcp" and header_type == "http":
        network = "http"

    security = qget("security", "none").lower() or "none"
    host = qget("host", "")
    sni = qget("sni", "") or (host if security in ("tls", "reality") else "")
    raw_path = qget("path", "/")
    ws_path, max_ed, ed_header = (
        _split_early_data(raw_path) if network == "ws" else (raw_path or "/", 0, "")
    )
    fingerprint = qget("fp", "")
    if security == "reality" and not fingerprint:
        fingerprint = "chrome"

    flow = qget("flow", "").strip()
    if flow == "xtls-rprx-vision-udp443":
        flow = "xtls-rprx-vision"

    allow_insec_raw = qget("allowInsecure", "") or qget("insecure", "0")
    name = unquote(parts.fragment).strip() or f"{parts.hostname}:{port}"
    return ProxyProfile(
        id=str(uuid_lib.uuid4()),
        name=name,
        protocol="vless",
        server=parts.hostname,
        port=int(port),
        uuid=unquote(parts.username),
        network=network,
        security=security,
        sni=sni,
        host=host,
        ws_path=ws_path,
        service_name=qget("serviceName", ""),
        fingerprint=fingerprint,
        alpn=_parse_alpn(qget("alpn", "")),
        allow_insecure=allow_insec_raw.lower() in ("1", "true", "yes"),
        public_key=qget("pbk", ""),
        short_id=qget("sid", ""),
        flow=flow,
        max_early_data=max_ed,
        early_data_header_name=ed_header,
        raw_uri=uri,
    )


def _decode_b64_json(encoded: str) -> dict[str, Any]:
    cleaned = encoded.strip()
    padded = cleaned + "=" * (-len(cleaned) % 4)
    for decoder in (base64.b64decode, base64.urlsafe_b64decode):
        try:
            raw_bytes = decoder(padded.encode("ascii"), validate=False)
            data = json.loads(raw_bytes.decode("utf-8"))
            if isinstance(data, dict):
                return data
        except Exception:
            continue
    raise ParseError("Geçersiz vmess:// bağlantısı: Base64/JSON çözümlenemedi.")


def _parse_vmess(uri: str) -> ProxyProfile:
    raw_body = uri[len("vmess://") :]
    fragment_name = ""
    if "#" in raw_body:
        raw_body, frag = raw_body.split("#", 1)
        fragment_name = unquote(frag).strip()
    if "?" in raw_body:
        raw_body = raw_body.split("?", 1)[0]
    payload_str = raw_body.strip()
    if not payload_str:
        raise ParseError("Boş vmess:// bağlantısı.")
    data = _decode_b64_json(payload_str)

    server = str(data.get("add") or "").strip().strip("[]")
    user_id = str(data.get("id") or "").strip()
    try:
        port = int(data.get("port") or 0)
    except (TypeError, ValueError) as exc:
        raise ParseError("Geçersiz vmess:// port değeri.") from exc

    if not server or not user_id or not (1 <= port <= 65535):
        raise ParseError("Geçersiz vmess:// bağlantısı: sunucu, port veya UUID eksik.")

    network = _validate_transport(str(data.get("net") or "tcp"))
    if network == "tcp" and str(data.get("type") or "").lower() == "http":
        network = "http"

    tls_raw = str(data.get("tls") or "").strip().lower()
    security = "tls" if tls_raw in ("tls", "1", "true") else "none"
    host = str(data.get("host") or "").strip()
    sni = str(data.get("sni") or "").strip() or (host if security == "tls" else "")
    raw_path = str(data.get("path") or "/")
    ws_path, max_ed, ed_header = (
        _split_early_data(raw_path) if network == "ws" else (raw_path, 0, "")
    )
    try:
        alter_id = int(data.get("aid") or 0)
    except (TypeError, ValueError):
        alter_id = 0

    allow_insecure = str(data.get("allowInsecure") or data.get("insecure") or "").lower() in ("1", "true", "yes")
    name = str(data.get("ps") or "").strip() or fragment_name or f"{server}:{port}"
    return ProxyProfile(
        id=str(uuid_lib.uuid4()),
        name=name,
        protocol="vmess",
        server=server,
        port=port,
        uuid=user_id,
        network=network,
        security=security,
        sni=sni,
        host=host,
        ws_path=ws_path,
        service_name=raw_path.lstrip("/") if network == "grpc" else "",
        fingerprint=str(data.get("fp") or "").strip(),
        alpn=_parse_alpn(data.get("alpn")),
        allow_insecure=allow_insecure,
        alter_id=alter_id,
        cipher=str(data.get("scy") or data.get("cipher") or "auto"),
        max_early_data=max_ed,
        early_data_header_name=ed_header,
        raw_uri=uri,
    )


def parse_share_link(uri: str) -> ProxyProfile:
    """Parse a vless:// or vmess:// share URI into a ProxyProfile."""
    cleaned = (uri or "").strip()
    if not cleaned:
        raise ParseError("Bağlantı metni boş.")
    lower = cleaned.lower()
    if lower.startswith("vless://"):
        return _parse_vless(cleaned)
    if lower.startswith("vmess://"):
        return _parse_vmess(cleaned)
    raise ParseError("Yalnızca vless:// ve vmess:// bağlantıları destekleniyor.")
