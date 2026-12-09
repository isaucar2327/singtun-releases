from core import config_builder, parser


def _sample_vless(server: str = "203.0.113.10") -> parser.ProxyProfile:
    return parser.ProxyProfile(
        id="p1",
        name="WA-Test",
        protocol="vless",
        server=server,
        port=443,
        uuid="11111111-2222-3333-4444-555555555555",
        network="tcp",
        security="reality",
        sni="g.whatsapp.net",
        fingerprint="chrome",
        public_key="PUBKEY123",
        short_id="ab12",
        flow="xtls-rprx-vision",
    )


def test_tun_only_and_strict_leak_protection_defaults():
    cfg = config_builder.build_singbox_config(
        _sample_vless(server="203.0.113.10"),
        block_ipv6=True,
        clash_port=19090,
        clash_secret="secret-xyz",
    )

    # Log level defaults to warn for lower CPU/pipe overhead
    assert cfg["log"]["level"] == "warn"

    # Only TUN inbound, zero system/socks/http proxy inbounds
    assert len(cfg["inbounds"]) == 1
    tun = cfg["inbounds"][0]
    assert tun["type"] == "tun"
    assert tun["interface_name"] == "SingTun"
    assert tun["stack"] == "gvisor"
    assert tun["auto_route"] is True
    assert tun["strict_route"] is False
    assert tun["address"] == ["172.19.0.1/30", "fdfe:dcba:9876::1/126"]
    assert "route_exclude_address" not in tun
    assert "inet4_address" not in tun
    assert "inet6_address" not in tun

    # Route rules: sniff -> hijack-dns -> reject IPv6 -> private direct -> final proxy
    rules = cfg["route"]["rules"]
    assert rules[0] == {"action": "sniff"}
    assert rules[1] == {"protocol": "dns", "action": "hijack-dns"}
    assert {"port": [53], "action": "hijack-dns"} in rules
    assert rules.index({"port": [53], "action": "hijack-dns"}) < rules.index(
        {"ip_is_private": True, "outbound": "direct"}
    )
    assert {"network": ["udp"], "port": [443], "action": "reject"} not in rules
    assert {"ip_version": 6, "action": "reject"} in rules
    assert {"ip_is_private": True, "outbound": "direct"} in rules
    assert cfg["route"]["auto_detect_interface"] is True
    assert cfg["route"]["final"] == "proxy"

    # Zero geoip / geosite bypass rules
    for rule in rules:
        assert "geoip" not in rule
        assert "geosite" not in rule

    # DNS routes through proxy, strategy ipv4_only, and instant predefined NOERROR for AAAA
    assert cfg["dns"]["final"] == "remote_dns"
    assert cfg["dns"]["strategy"] == "ipv4_only"
    assert cfg["dns"]["rules"] == [
        {
            "query_type": ["AAAA"],
            "action": "predefined",
            "rcode": "NOERROR",
        }
    ]
    assert "independent_cache" not in cfg["dns"]
    remote_dns = next(s for s in cfg["dns"]["servers"] if s["tag"] == "remote_dns")
    assert remote_dns["detour"] == "proxy"
    # Raw IP server does not need local_dns at all
    assert all(s["tag"] != "local_dns" for s in cfg["dns"]["servers"])

    # Clash API loopback-only
    assert cfg["experimental"]["clash_api"]["external_controller"] == "127.0.0.1:19090"
    assert cfg["experimental"]["clash_api"]["secret"] == "secret-xyz"


def test_domain_server_uses_outbound_local_domain_resolver_only():
    cfg = config_builder.build_singbox_config(
        _sample_vless(server="vds.example.com"),
        block_ipv6=True,
        clash_port=19091,
        clash_secret="sec",
    )

    local_dns = [s for s in cfg["dns"]["servers"] if s["tag"] == "local_dns"]
    assert len(local_dns) == 1
    assert local_dns[0]["type"] == "local"

    proxy_out = next(o for o in cfg["outbounds"] if o["tag"] == "proxy")
    assert proxy_out["domain_resolver"] == "local_dns"
    # General DNS traffic and fallback dialer default to remote_dns inside the tunnel
    assert cfg["dns"]["final"] == "remote_dns"
    assert cfg["route"]["default_domain_resolver"] == "remote_dns"


def test_ipv6_tunnel_mode_removes_ipv6_reject_rule():
    cfg = config_builder.build_singbox_config(
        _sample_vless(server="203.0.113.10"),
        block_ipv6=False,
        clash_port=19092,
        clash_secret="sec",
    )

    assert {"ip_version": 6, "action": "reject"} not in cfg["route"]["rules"]
    assert cfg["dns"]["strategy"] == "prefer_ipv4"
    assert "rules" not in cfg["dns"]
    # TUN still captures IPv6 so it flows through the tunnel instead of leaking
    assert "fdfe:dcba:9876::1/126" in cfg["inbounds"][0]["address"]


def test_ws_early_data_and_vmess_outbound_mapping():
    ws_vless = parser.ProxyProfile(
        id="p2",
        name="WA-WS",
        protocol="vless",
        server="203.0.113.10",
        port=443,
        uuid="aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
        network="ws",
        security="tls",
        sni="g.whatsapp.net",
        host="g.whatsapp.net",
        ws_path="/chat",
        max_early_data=2048,
        early_data_header_name="Sec-WebSocket-Protocol",
        alpn=["http/1.1"],
        allow_insecure=True,
        fingerprint="chrome",
    )
    cfg = config_builder.build_singbox_config(ws_vless, clash_port=19093, clash_secret="s")
    proxy_out = next(o for o in cfg["outbounds"] if o["tag"] == "proxy")
    assert proxy_out["transport"] == {
        "type": "ws",
        "path": "/chat",
        "headers": {"Host": "g.whatsapp.net"},
        "max_early_data": 2048,
        "early_data_header_name": "Sec-WebSocket-Protocol",
    }
    assert proxy_out["tls"]["server_name"] == "g.whatsapp.net"
    assert proxy_out["tls"]["insecure"] is True
    assert proxy_out["tls"]["utls"] == {"enabled": True, "fingerprint": "chrome"}

    vm = parser.ProxyProfile(
        id="p3",
        name="WA-VMess",
        protocol="vmess",
        server="192.0.2.55",
        port=443,
        uuid="99999999-8888-7777-6666-555555555555",
        alter_id=0,
        cipher="auto",
        network="grpc",
        security="tls",
        sni="v.whatsapp.net",
        service_name="waSvc",
    )
    cfg2 = config_builder.build_singbox_config(vm, clash_port=19094, clash_secret="s")
    vm_out = next(o for o in cfg2["outbounds"] if o["tag"] == "proxy")
    assert vm_out["type"] == "vmess"
    assert vm_out["security"] == "auto"
    assert vm_out["alter_id"] == 0
    assert vm_out["transport"] == {"type": "grpc", "service_name": "waSvc"}


def test_remote_dns_uses_cloudflare_doh_and_no_adguard_remnants():
    cfg = config_builder.build_singbox_config(
        _sample_vless(),
        block_ipv6=True,
        clash_port=19095,
        clash_secret="s",
    )
    remote = next(s for s in cfg["dns"]["servers"] if s["tag"] == "remote_dns")
    assert remote == {
        "tag": "remote_dns",
        "type": "https",
        "server": "1.1.1.1",
        "detour": "proxy",
    }
    assert cfg["dns"]["strategy"] == "ipv4_only"
    assert cfg["dns"]["rules"] == [
        {
            "query_type": ["AAAA"],
            "action": "predefined",
            "rcode": "NOERROR",
        }
    ]
    assert not hasattr(config_builder, "DOH_BYPASS_DOMAINS")
    assert not hasattr(config_builder, "DOH_BYPASS_IP_CIDRS")
    rules = cfg["route"]["rules"]
    assert {"network": ["udp"], "port": [443], "action": "reject"} not in rules
    assert {"port": [53], "action": "hijack-dns"} in rules
    assert {"port": [853], "action": "reject"} not in rules
    serialized = str(cfg)
    assert "94.140.14.14" not in serialized
    assert "adguard" not in serialized.lower()


def test_singbox_check_validates_all_config_variants(tmp_path):
    import base64
    import dataclasses
    import json
    import subprocess
    from pathlib import Path

    sb_exe = Path(__file__).resolve().parent.parent / "bin" / "sing-box.exe"
    if not sb_exe.is_file():
        return

    valid_pbk = base64.urlsafe_b64encode(b"\x01" * 32).decode("ascii").rstrip("=")
    profiles = [
        dataclasses.replace(_sample_vless(server="203.0.113.10"), public_key=valid_pbk),
        dataclasses.replace(_sample_vless(server="vds.example.com"), public_key=valid_pbk),
        parser.ProxyProfile(
            id="ws1",
            name="WS",
            protocol="vless",
            server="[2001:db8::1]",
            port=8443,
            uuid="aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
            network="ws",
            security="tls",
            sni="g.whatsapp.net",
            host="g.whatsapp.net",
            ws_path="/chat",
            max_early_data=2048,
            early_data_header_name="Sec-WebSocket-Protocol",
        ),
        parser.ProxyProfile(
            id="vm1",
            name="VM",
            protocol="vmess",
            server="198.51.100.20",
            port=443,
            uuid="99999999-8888-7777-6666-555555555555",
            network="grpc",
            security="tls",
            sni="v.whatsapp.net",
            service_name="svc",
        ),
    ]
    for idx, prof in enumerate(profiles):
        for block_ipv6 in (True, False):
            cfg = config_builder.build_singbox_config(
                prof,
                block_ipv6=block_ipv6,
                clash_port=19100 + idx,
                clash_secret="sec",
            )
            cfg_file = tmp_path / f"cfg_{idx}_{block_ipv6}.json"
            cfg_file.write_text(json.dumps(cfg), encoding="utf-8")
            res = subprocess.run(
                [str(sb_exe), "check", "-c", str(cfg_file)],
                capture_output=True,
                text=True,
            )
            assert res.returncode == 0, res.stderr
