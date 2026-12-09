"""Leak-proof TUN-only sing-box 1.12+ configuration builder."""

from __future__ import annotations

import ipaddress
from typing import Any

from core.parser import ProxyProfile


def _is_ip_address(host: str) -> bool:
    try:
        ipaddress.ip_address(host.strip("[]"))
        return True
    except ValueError:
        return False


def _build_tls(profile: ProxyProfile) -> dict[str, Any] | None:
    if profile.security not in ("tls", "reality"):
        return None
    tls: dict[str, Any] = {
        "enabled": True,
        "server_name": profile.sni or profile.host or profile.server,
    }
    if profile.allow_insecure:
        tls["insecure"] = True
    if profile.alpn:
        tls["alpn"] = list(profile.alpn)
    if profile.fingerprint:
        tls["utls"] = {"enabled": True, "fingerprint": profile.fingerprint}
    if profile.security == "reality":
        reality: dict[str, Any] = {
            "enabled": True,
            "public_key": profile.public_key,
        }
        if profile.short_id:
            reality["short_id"] = profile.short_id
        tls["reality"] = reality
        if "utls" not in tls:
            tls["utls"] = {"enabled": True, "fingerprint": "chrome"}
    return tls


def _build_transport(profile: ProxyProfile) -> dict[str, Any] | None:
    net = profile.network
    if net == "tcp":
        return None
    if net == "ws":
        ws: dict[str, Any] = {"type": "ws", "path": profile.ws_path or "/"}
        if profile.host:
            ws["headers"] = {"Host": profile.host}
        if profile.max_early_data > 0:
            ws["max_early_data"] = profile.max_early_data
            ws["early_data_header_name"] = (
                profile.early_data_header_name or "Sec-WebSocket-Protocol"
            )
        return ws
    if net == "grpc":
        return {"type": "grpc", "service_name": profile.service_name}
    if net == "httpupgrade":
        up: dict[str, Any] = {"type": "httpupgrade", "path": profile.ws_path or "/"}
        if profile.host:
            up["host"] = profile.host
        return up
    if net == "http":
        http_tr: dict[str, Any] = {"type": "http", "path": profile.ws_path or "/"}
        if profile.host:
            http_tr["host"] = [profile.host]
        return http_tr
    return None


def _build_proxy_outbound(profile: ProxyProfile, use_local_resolver: bool) -> dict[str, Any]:
    server = profile.server.strip("[]")
    outbound: dict[str, Any] = {
        "type": profile.protocol,
        "tag": "proxy",
        "server": server,
        "server_port": profile.port,
        "uuid": profile.uuid,
    }
    if profile.protocol == "vless":
        if profile.flow:
            outbound["flow"] = profile.flow
    elif profile.protocol == "vmess":
        outbound["security"] = profile.cipher or "auto"
        outbound["alter_id"] = profile.alter_id

    tls = _build_tls(profile)
    if tls:
        outbound["tls"] = tls

    transport = _build_transport(profile)
    if transport:
        outbound["transport"] = transport

    if use_local_resolver:
        outbound["domain_resolver"] = "local_dns"

    return outbound


def build_singbox_config(
    profile: ProxyProfile,
    block_ipv6: bool = True,
    clash_port: int = 9090,
    clash_secret: str = "",
    mtu: int = 1400,
    tun_interface_name: str = "SingTun",
) -> dict[str, Any]:
    """Generate a strict TUN-only, zero-leak sing-box 1.12+ configuration dictionary."""
    server_host = profile.server.strip("[]")
    server_is_domain = not _is_ip_address(server_host)

    dns_servers: list[dict[str, Any]] = [
        {
            "tag": "remote_dns",
            "type": "https",
            "server": "1.1.1.1",
            "detour": "proxy",
        }
    ]
    if server_is_domain:
        dns_servers.append({"tag": "local_dns", "type": "local"})

    route_rules: list[dict[str, Any]] = [
        {"action": "sniff"},
        {"protocol": "dns", "action": "hijack-dns"},
        # Catch malformed/un-sniffed port-53 DNS before ip_is_private direct bypass
        {"port": [53], "action": "hijack-dns"},
    ]
    if block_ipv6:
        route_rules.append({"ip_version": 6, "action": "reject"})
    route_rules.append({"ip_is_private": True, "outbound": "direct"})

    tun_addresses = ["172.19.0.1/30", "fdfe:dcba:9876::1/126"]

    dns_block: dict[str, Any] = {
        "servers": dns_servers,
        "final": "remote_dns",
        "strategy": "ipv4_only" if block_ipv6 else "prefer_ipv4",
    }
    if block_ipv6:
        dns_block["rules"] = [
            {
                "query_type": ["AAAA"],
                "action": "predefined",
                "rcode": "NOERROR",
            }
        ]

    return {
        "log": {
            "level": "warn",
            "timestamp": True,
        },
        "dns": dns_block,
        "inbounds": [
            {
                "type": "tun",
                "tag": "tun-in",
                "interface_name": (tun_interface_name or "SingTun"),
                "address": tun_addresses,
                "mtu": mtu,
                "stack": "gvisor",
                "auto_route": True,
                "strict_route": False,
            }
        ],
        "outbounds": [
            _build_proxy_outbound(profile, use_local_resolver=server_is_domain),
            {"type": "direct", "tag": "direct"},
        ],
        "route": {
            "rules": route_rules,
            "final": "proxy",
            "auto_detect_interface": True,
            "default_domain_resolver": "remote_dns",
        },
        "experimental": {
            "clash_api": {
                "external_controller": f"127.0.0.1:{clash_port}",
                "secret": clash_secret,
            }
        },
    }
