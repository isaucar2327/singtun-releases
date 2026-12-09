import base64
from datetime import datetime
from unittest.mock import MagicMock

import pytest

from core import parser, subscription


def test_parse_subscription_userinfo_extracts_usage_and_expire_case_insensitive():
    info = subscription.parse_subscription_userinfo(
        "upload=1073741824; Download=2147483648; total=53687091200; Expire=1798416000"
    )
    assert info["upload_bytes"] == 1073741824
    assert info["download_bytes"] == 2147483648
    assert info["used_bytes"] == 3221225472
    assert info["total_bytes"] == 53687091200
    assert info["expire_ts"] == 1798416000
    assert info["server_reset_day"] == datetime.fromtimestamp(1798416000).day


def test_compute_renewal_status_handles_server_manual_and_short_months():
    # Manual day 31 in February 2026 (non-leap) clamps cleanly to Feb 28
    feb_now = datetime(2026, 2, 10, 12, 0)
    res_feb = subscription.compute_renewal_status(expire_ts=None, manual_reset_day=31, now=feb_now)
    assert res_feb["effective_day"] == 31
    assert res_feb["days_left"] == 18
    assert res_feb["source"] == "manual"

    # Server expire timestamp takes effect when manual_reset_day is None
    target_ts = int(datetime(2026, 3, 27, 0, 0).timestamp())
    res_srv = subscription.compute_renewal_status(
        expire_ts=target_ts,
        manual_reset_day=None,
        now=datetime(2026, 3, 17, 15, 0),
    )
    assert res_srv["effective_day"] == 27
    assert res_srv["days_left"] == 10
    assert res_srv["source"] == "server"

    # Unset both server expire and manual day prompts user to choose 1..31
    res_unset = subscription.compute_renewal_status(expire_ts=0, manual_reset_day=None, now=feb_now)
    assert res_unset["source"] == "unset"
    assert res_unset["days_left"] is None


def test_fetch_subscription_decodes_base64_and_reads_userinfo():
    v1 = (
        "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443"
        "?type=tcp&security=reality&pbk=PUBKEY&sni=g.whatsapp.net#Sub-1"
    )
    v2 = (
        "vless://22222222-3333-4444-5555-666666666666@203.0.113.11:443"
        "?type=ws&security=tls&sni=g.whatsapp.net#Sub-2"
    )
    encoded = base64.b64encode(f"{v1}\n{v2}\n".encode("utf-8")).decode("ascii")

    mock_resp = MagicMock()
    mock_resp.text = encoded
    mock_resp.headers = {
        "subscription-userinfo": "upload=536870912; download=1610612736; total=0; expire=0"
    }
    mock_session = MagicMock()
    mock_session.get.return_value = mock_resp

    fetched = subscription.fetch_subscription("http://203.0.113.10:2096/sub/abc", session=mock_session)
    assert len(fetched.profiles) == 2
    assert fetched.profiles[0].name == "Sub-1"
    assert fetched.profiles[1].name == "Sub-2"
    assert fetched.used_bytes == 2147483648
    assert subscription.format_bytes(fetched.used_bytes) == "2.00 GB"


def test_fetch_subscription_bypasses_env_proxy_and_handles_bom_utf8_and_ms_expire(monkeypatch):
    monkeypatch.setenv("HTTP_PROXY", "http://127.0.0.1:9999")
    monkeypatch.setenv("HTTPS_PROXY", "http://127.0.0.1:9999")

    captured = {}

    class FakeSession:
        def __init__(self):
            self.trust_env = True

        def __enter__(self):
            return self

        def __exit__(self, *_args):
            pass

        def get(self, url, **kwargs):
            captured["trust_env"] = self.trust_env
            captured["url"] = url
            resp = MagicMock()
            v1 = (
                "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443"
                "?type=tcp&security=reality&pbk=PUBKEY&sni=g.whatsapp.net#İstanbul"
            )
            payload = ("\ufeff" + v1).encode("utf-8")
            resp.content = base64.b64encode(payload)
            resp.headers = {
                "Subscription-Userinfo": "upload=100; download=200; total=0; expire=1798416000000; reset_day=15"
            }
            return resp

        def close(self):
            captured["closed"] = True

    monkeypatch.setattr(subscription.requests, "Session", FakeSession)
    fetched = subscription.fetch_subscription("https://203.0.113.10/sub/tok")
    assert captured["trust_env"] is False
    assert captured["closed"] is True
    assert fetched.profiles[0].name == "İstanbul"
    assert fetched.expire_ts == 1798416000
    assert fetched.server_reset_day == 15
