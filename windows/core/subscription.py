"""3x-ui subscription URL fetcher, payload decoder, and Subscription-Userinfo parser."""

from __future__ import annotations

import base64
import calendar
from dataclasses import dataclass
from datetime import date, datetime
import re
from typing import Any
from urllib.parse import urlsplit

import requests

from core.parser import ParseError, ProxyProfile, parse_share_link


class SubscriptionError(RuntimeError):
    """Raised when a subscription URL cannot be fetched or contains no usable profiles."""


@dataclass
class SubscriptionFetchResult:
    """Normalized subscription response containing parsed profiles and usage headers."""

    url: str
    profiles: list[ProxyProfile]
    skipped_count: int
    upload_bytes: int | None = None
    download_bytes: int | None = None
    used_bytes: int | None = None
    total_bytes: int | None = None
    expire_ts: int | None = None
    server_reset_day: int | None = None
    updated_at: int = 0


def is_subscription_url(value: str) -> bool:
    """Return True if `value` is an http:// or https:// subscription link."""
    cleaned = (value or "").strip()
    if not cleaned:
        return False
    lower = cleaned.lower()
    if not (lower.startswith("http://") or lower.startswith("https://")):
        return False
    parsed = urlsplit(cleaned)
    return bool(parsed.hostname)


def parse_subscription_userinfo(header_value: str | None) -> dict[str, int | None]:
    """Parse `Subscription-Userinfo` key=value header fields case-insensitively."""
    result: dict[str, int | None] = {
        "upload_bytes": None,
        "download_bytes": None,
        "used_bytes": None,
        "total_bytes": None,
        "expire_ts": None,
        "server_reset_day": None,
    }
    if not header_value or not header_value.strip():
        return result

    raw_map: dict[str, int] = {}
    for match in re.finditer(r"([a-zA-Z0-9_-]+)\s*=\s*(-?\d+)", header_value):
        key = match.group(1).strip().lower()
        try:
            raw_map[key] = max(0, int(match.group(2)))
        except ValueError:
            continue

    up = raw_map.get("upload")
    down = raw_map.get("download")
    if up is not None or down is not None:
        result["upload_bytes"] = up or 0
        result["download_bytes"] = down or 0
        result["used_bytes"] = (up or 0) + (down or 0)

    if "total" in raw_map:
        result["total_bytes"] = raw_map["total"]

    if "expire" in raw_map and (raw_map["expire"] or 0) > 0:
        exp_val = raw_map["expire"]
        if exp_val > 10_000_000_000:
            exp_val //= 1000
        result["expire_ts"] = exp_val
        try:
            exp_dt = datetime.fromtimestamp(exp_val)
            result["server_reset_day"] = exp_dt.day
        except (OSError, OverflowError, ValueError):
            pass

    for key in ("reset_day", "resetday", "reset-day"):
        if key in raw_map and 1 <= raw_map[key] <= 31:
            result["server_reset_day"] = raw_map[key]
            break

    return result


def decode_subscription_payload(raw_text: str) -> list[str]:
    """Extract share-link lines from either plain text or Base64 subscription bodies."""
    cleaned = (raw_text or "").strip().lstrip("\ufeff")
    if not cleaned:
        return []

    direct_lines = _extract_uri_lines(cleaned)
    if direct_lines:
        return direct_lines

    compact = re.sub(r"\s+", "", cleaned)
    padded = compact + "=" * (-len(compact) % 4)
    for decoder in (base64.b64decode, base64.urlsafe_b64decode):
        try:
            decoded = decoder(padded.encode("ascii"), validate=False).decode("utf-8")
            decoded_lines = _extract_uri_lines(decoded)
            if decoded_lines:
                return decoded_lines
        except Exception:
            continue

    return []


def _extract_uri_lines(text: str) -> list[str]:
    lines: list[str] = []
    for line in text.splitlines():
        item = line.strip().lstrip("\ufeff")
        lower = item.lower()
        if lower.startswith("vless://") or lower.startswith("vmess://"):
            lines.append(item)
    return lines


def format_bytes(num_bytes: int | None) -> str:
    """Format byte counts clearly as B / KB / MB / GB."""
    if num_bytes is None:
        return "—"
    val = max(0, int(num_bytes))
    if val < 1024:
        return f"{val} B"
    if val < 1024 * 1024:
        return f"{val / 1024:.1f} KB"
    if val < 1024 * 1024 * 1024:
        return f"{val / (1024 * 1024):.1f} MB"
    return f"{val / (1024 * 1024 * 1024):.2f} GB"


def _next_monthly_reset_date(reset_day: int, today: date) -> date:
    day_clamped = min(reset_day, calendar.monthrange(today.year, today.month)[1])
    if today.day <= day_clamped:
        return date(today.year, today.month, day_clamped)
    if today.month == 12:
        next_year, next_month = today.year + 1, 1
    else:
        next_year, next_month = today.year, today.month + 1
    next_day = min(reset_day, calendar.monthrange(next_year, next_month)[1])
    return date(next_year, next_month, next_day)


def compute_renewal_status(
    expire_ts: int | None,
    manual_reset_day: int | None,
    now: datetime | None = None,
) -> dict[str, Any]:
    """Compute renewal label and days left from manual day (1..31) or server expire."""
    current = now or datetime.now()
    today = current.date()

    if manual_reset_day is not None and 1 <= int(manual_reset_day) <= 31:
        day_num = int(manual_reset_day)
        next_date = _next_monthly_reset_date(day_num, today)
        days_left = (next_date - today).days
        if days_left == 0:
            label = f"Bugün yenilenir (Ayın {day_num}'i)"
        else:
            label = f"Ayın {day_num}'inde yenilenir · {days_left} gün kaldı"
        return {
            "effective_day": day_num,
            "days_left": days_left,
            "source": "manual",
            "label": label,
        }

    if expire_ts is not None and int(expire_ts) > 0:
        try:
            exp_dt = datetime.fromtimestamp(int(expire_ts))
            exp_date = exp_dt.date()
            days_left = max(0, (exp_date - today).days)
            date_str = exp_date.strftime("%d.%m.%Y")
            if days_left == 0:
                label = f"Bugün yenilenir ({date_str})"
            else:
                label = f"Yenilenme: {date_str} · {days_left} gün kaldı"
            return {
                "effective_day": exp_date.day,
                "days_left": days_left,
                "source": "server",
                "label": label,
            }
        except (OSError, OverflowError, ValueError):
            pass

    return {
        "effective_day": None,
        "days_left": None,
        "source": "unset",
        "label": "Yenileme günü seçin (1–31)",
    }


def _decode_response_text(resp: Any) -> str:
    raw_content = getattr(resp, "content", None)
    if isinstance(raw_content, (bytes, bytearray)):
        if len(raw_content) > 8 * 1024 * 1024:
            raise SubscriptionError("Abonelik yanıtı beklenenden büyük (8 MB sınırı aşıldı).")
        return bytes(raw_content).decode("utf-8", errors="replace")
    return getattr(resp, "text", "") or ""


def fetch_subscription(
    url: str,
    session: Any | None = None,
    proxy_url: str | None = None,
    timeout_s: float = 15.0,
) -> SubscriptionFetchResult:
    """Download a 3x-ui subscription URL, parse profiles, and read Subscription-Userinfo."""
    cleaned_url = (url or "").strip()
    if not is_subscription_url(cleaned_url):
        raise SubscriptionError("Geçersiz abonelik bağlantısı (http:// veya https:// olmalı).")

    owned_session: requests.Session | None = None
    if session is not None:
        http = session
    else:
        owned_session = requests.Session()
        # Bypass env vars (HTTP_PROXY/HTTPS_PROXY) and Windows registry system proxy
        owned_session.trust_env = False
        http = owned_session

    req_kwargs: dict[str, Any] = {
        "headers": {"User-Agent": "SingTun/1.0"},
        "timeout": timeout_s,
    }
    if proxy_url:
        req_kwargs["proxies"] = {"http": proxy_url, "https": proxy_url}

    try:
        try:
            resp = http.get(cleaned_url, **req_kwargs)
            resp.raise_for_status()
        except Exception as exc:
            raise SubscriptionError(f"Abonelik alınamadı: {exc}") from exc

        raw_lines = decode_subscription_payload(_decode_response_text(resp))
    finally:
        if owned_session is not None:
            owned_session.close()
    if not raw_lines:
        raise SubscriptionError("Abonelik yanıtında vless:// veya vmess:// profili bulunamadı.")

    profiles: list[ProxyProfile] = []
    skipped = 0
    for line in raw_lines:
        try:
            profiles.append(parse_share_link(line))
        except ParseError:
            skipped += 1

    if not profiles:
        raise SubscriptionError("Abonelik içindeki bağlantılar SingTun tarafından desteklenmiyor.")

    headers = getattr(resp, "headers", {}) or {}
    userinfo_header = None
    for k, v in headers.items():
        if str(k).lower() == "subscription-userinfo":
            userinfo_header = str(v)
            break

    usage = parse_subscription_userinfo(userinfo_header)
    return SubscriptionFetchResult(
        url=cleaned_url,
        profiles=profiles,
        skipped_count=skipped,
        upload_bytes=usage["upload_bytes"],
        download_bytes=usage["download_bytes"],
        used_bytes=usage["used_bytes"],
        total_bytes=usage["total_bytes"],
        expire_ts=usage["expire_ts"],
        server_reset_day=usage["server_reset_day"],
        updated_at=int(datetime.now().timestamp()),
    )
