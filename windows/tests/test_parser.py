import base64
import json
import pytest

from core import parser


def _encode_vmess(payload: dict, strip_padding: bool = False) -> str:
    raw = json.dumps(payload).encode("utf-8")
    b64 = base64.b64encode(raw).decode("ascii")
    if strip_padding:
        b64 = b64.rstrip("=")
    return f"vmess://{b64}"


def test_parse_vless_reality_from_3xui():
    uri = (
        "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443"
        "?type=tcp&security=reality&pbk=PUBKEY123&fp=chrome&sni=g.whatsapp.net"
        "&sid=ab12cd&spx=%2F&flow=xtls-rprx-vision#3xui-WA-Reality"
    )
    prof = parser.parse_share_link(uri)

    assert prof.protocol == "vless"
    assert prof.name == "3xui-WA-Reality"
    assert prof.server == "203.0.113.10"
    assert prof.port == 443
    assert prof.uuid == "11111111-2222-3333-4444-555555555555"
    assert prof.network == "tcp"
    assert prof.security == "reality"
    assert prof.sni == "g.whatsapp.net"
    assert prof.fingerprint == "chrome"
    assert prof.public_key == "PUBKEY123"
    assert prof.short_id == "ab12cd"
    assert prof.flow == "xtls-rprx-vision"
    assert parser.extract_sni_display(prof) == "g.whatsapp.net"


def test_parse_vless_tls_ws_with_early_data_and_host():
    uri = (
        "vless://aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee@vds.example.com:8443"
        "?type=ws&security=tls&path=%2Fchat%3Fed%3D2048&host=g.whatsapp.net"
        "&sni=g.whatsapp.net&fp=randomized&alpn=http%2F1.1&allowInsecure=1#WA-WS"
    )
    prof = parser.parse_share_link(uri)

    assert prof.protocol == "vless"
    assert prof.name == "WA-WS"
    assert prof.server == "vds.example.com"
    assert prof.port == 8443
    assert prof.network == "ws"
    assert prof.security == "tls"
    assert prof.ws_path == "/chat"
    assert prof.max_early_data == 2048
    assert prof.early_data_header_name == "Sec-WebSocket-Protocol"
    assert prof.host == "g.whatsapp.net"
    assert prof.sni == "g.whatsapp.net"
    assert prof.alpn == ["http/1.1"]
    assert prof.allow_insecure is True
    assert prof.fingerprint == "randomized"


def test_parse_vless_grpc_and_httpupgrade():
    grpc_uri = (
        "vless://11111111-2222-3333-4444-555555555555@198.51.100.2:443"
        "?type=grpc&serviceName=waService&security=tls&sni=v.whatsapp.net#WA-gRPC"
    )
    grpc_prof = parser.parse_share_link(grpc_uri)
    assert grpc_prof.network == "grpc"
    assert grpc_prof.service_name == "waService"
    assert grpc_prof.sni == "v.whatsapp.net"

    up_uri = (
        "vless://11111111-2222-3333-4444-555555555555@198.51.100.2:443"
        "?type=httpupgrade&host=web.whatsapp.com&path=%2Fup&security=tls&sni=web.whatsapp.com#WA-Up"
    )
    up_prof = parser.parse_share_link(up_uri)
    assert up_prof.network == "httpupgrade"
    assert up_prof.host == "web.whatsapp.com"
    assert up_prof.ws_path == "/up"


def test_parse_vmess_base64_falls_back_sni_to_host_and_handles_unpadded():
    uri = _encode_vmess(
        {
            "v": "2",
            "ps": "3xui-VMess-WA",
            "add": "192.0.2.55",
            "port": "443",
            "id": "99999999-8888-7777-6666-555555555555",
            "aid": "0",
            "scy": "auto",
            "net": "ws",
            "type": "none",
            "host": "g.whatsapp.net",
            "path": "/vmess?ed=2048",
            "tls": "tls",
            "sni": "",
            "alpn": "h2,http/1.1",
            "fp": "chrome",
        },
        strip_padding=True,
    )
    prof = parser.parse_share_link(uri)

    assert prof.protocol == "vmess"
    assert prof.name == "3xui-VMess-WA"
    assert prof.server == "192.0.2.55"
    assert prof.port == 443
    assert prof.alter_id == 0
    assert prof.cipher == "auto"
    assert prof.network == "ws"
    assert prof.security == "tls"
    assert prof.sni == "g.whatsapp.net"
    assert prof.host == "g.whatsapp.net"
    assert prof.ws_path == "/vmess"
    assert prof.max_early_data == 2048
    assert prof.alpn == ["h2", "http/1.1"]
    assert prof.fingerprint == "chrome"


def test_parse_rejects_unsupported_3xui_transports_with_clear_message():
    for net in ("xhttp", "splithttp", "kcp"):
        uri = (
            f"vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443"
            f"?type={net}&security=tls&sni=g.whatsapp.net#BadTransport"
        )
        with pytest.raises(parser.ParseError) as exc_info:
            parser.parse_share_link(uri)
        assert net in str(exc_info.value).lower()


def test_parse_rejects_empty_or_unknown_scheme():
    for bad in ("", "   ", "https://whatsapp.com", "vless://broken", "vmess://not-base64"):
        with pytest.raises(parser.ParseError):
            parser.parse_share_link(bad)


def test_parse_normalizes_3xui_vision_udp443_flow():
    uri = (
        "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443"
        "?type=tcp&security=reality&pbk=PUBKEY&sni=g.whatsapp.net"
        "&flow=xtls-rprx-vision-udp443#VisionUdp443"
    )
    prof = parser.parse_share_link(uri)
    assert prof.flow == "xtls-rprx-vision"


def test_parse_preserves_plus_in_pbk_and_handles_vmess_fragment_and_bad_port():
    uri = (
        "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443"
        "?type=tcp&security=reality&pbk=abc+def/123=&spx=%2Fa+b&sni=g.whatsapp.net#A+B"
    )
    prof = parser.parse_share_link(uri)
    assert prof.public_key == "abc+def/123="
    assert prof.name == "A+B"

    vm_uri = _encode_vmess(
        {
            "add": "[2001:db8::5]",
            "port": 443,
            "id": "99999999-8888-7777-6666-555555555555",
            "net": "ws",
            "tls": True,
            "host": "g.whatsapp.net",
            "alpn": ["h2", "http/1.1"],
        }
    ) + "#Frag%20Name"
    vm_prof = parser.parse_share_link(vm_uri)
    assert vm_prof.server == "2001:db8::5"
    assert vm_prof.name == "Frag Name"
    assert vm_prof.alpn == ["h2", "http/1.1"]

    for bad_port in (
        "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:notaport?type=tcp",
        "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:70000?type=tcp",
    ):
        with pytest.raises(parser.ParseError):
            parser.parse_share_link(bad_port)
