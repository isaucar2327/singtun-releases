package com.singtun.android.config

import com.singtun.android.data.LocalRuleSetEntry
import com.singtun.android.data.ProfileRepository
import com.singtun.android.data.RuleSetRole
import com.singtun.android.model.ProxyProfile
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.util.Locale

data class AdblockConfig(
    val dualLayerDns: Boolean = false,
    val userWhitelistDomains: List<String> = emptyList(),
    val bypassPackages: List<String> = ProfileRepository.DEFAULT_ADBLOCK_BYPASS_PACKAGES,
    val localRuleSets: List<LocalRuleSetEntry> = emptyList()
)

object SingBoxConfigBuilder {

    const val TAG_USER_ALLOWLIST = "user-allowlist"

    val BUILTIN_SAFE_ALLOWLIST_DOMAINS = listOf(
        "turkiye.gov.tr",
        "edevlet.gov.tr",
        "whatsapp.com",
        "whatsapp.net",
        "wa.me"
    )

    private val hostnameRegex = Regex("""^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$""")

    fun normalizeAllowlistDomain(raw: String): String? {
        var cleaned = raw.trim().lowercase(Locale.US)
        if (cleaned.isEmpty()) return null
        cleaned = cleaned
            .removePrefix("https://")
            .removePrefix("http://")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringBefore(':')
            .trim()
            .removePrefix("*.")
            .trimStart('.')
            .trimEnd('.')
        if (cleaned.isEmpty() || cleaned.length > 253) return null
        return if (hostnameRegex.matches(cleaned)) cleaned else null
    }

    private fun isIpLiteral(host: String): Boolean {
        val stripped = host.trim().trimStart('[').trimEnd(']').substringBefore('%')
        if (stripped.isEmpty()) return false
        val ipv4Regex = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
        if (ipv4Regex.matches(stripped)) {
            return stripped.split('.').all { it.toIntOrNull()?.let { n -> n in 0..255 } == true }
        }
        val ipv6CharsRegex = Regex("""^[0-9a-fA-F:.]+$""")
        if (':' in stripped && ipv6CharsRegex.matches(stripped)) {
            return try {
                InetAddress.getByName(stripped) != null
            } catch (_: Exception) {
                false
            }
        }
        return false
    }

    private fun buildTls(profile: ProxyProfile): JSONObject? {
        if (profile.security != "tls" && profile.security != "reality") return null
        val tls = JSONObject().apply {
            put("enabled", true)
            put("server_name", profile.sni.ifBlank { profile.host.ifBlank { profile.server } })
            if (profile.allowInsecure) put("insecure", true)
            if (profile.alpn.isNotEmpty()) put("alpn", JSONArray(profile.alpn))
            if (profile.fingerprint.isNotBlank()) {
                put("utls", JSONObject().apply {
                    put("enabled", true)
                    put("fingerprint", profile.fingerprint)
                })
            }
            if (profile.security == "reality") {
                put("reality", JSONObject().apply {
                    put("enabled", true)
                    put("public_key", profile.publicKey)
                    if (profile.shortId.isNotBlank()) put("short_id", profile.shortId)
                })
                if (!has("utls")) {
                    put("utls", JSONObject().apply {
                        put("enabled", true)
                        put("fingerprint", "chrome")
                    })
                }
            }
        }
        return tls
    }

    private fun buildTransport(profile: ProxyProfile): JSONObject? = when (profile.network) {
        "ws" -> JSONObject().apply {
            put("type", "ws")
            put("path", profile.wsPath.ifBlank { "/" })
            if (profile.host.isNotBlank()) {
                put("headers", JSONObject().put("Host", profile.host))
            }
            if (profile.maxEarlyData > 0) {
                put("max_early_data", profile.maxEarlyData)
                put("early_data_header_name", profile.earlyDataHeaderName.ifBlank { "Sec-WebSocket-Protocol" })
            }
        }
        "grpc" -> JSONObject().apply {
            put("type", "grpc")
            put("service_name", profile.serviceName)
        }
        "httpupgrade" -> JSONObject().apply {
            put("type", "httpupgrade")
            put("path", profile.wsPath.ifBlank { "/" })
            if (profile.host.isNotBlank()) put("host", profile.host)
        }
        "http" -> JSONObject().apply {
            put("type", "http")
            put("path", profile.wsPath.ifBlank { "/" })
            val hosts = profile.host.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (hosts.isNotEmpty()) put("host", JSONArray(hosts))
        }
        else -> null
    }

    private fun buildProxyOutbound(profile: ProxyProfile, useLocalResolver: Boolean): JSONObject =
        JSONObject().apply {
            val cleanServer = profile.server.trim().removePrefix("[").removeSuffix("]")
            put("type", profile.protocol)
            put("tag", "proxy")
            put("server", cleanServer)
            put("server_port", profile.port)
            put("uuid", profile.uuid)
            if (profile.protocol == "vless") {
                if (profile.flow.isNotBlank()) put("flow", profile.flow)
            } else if (profile.protocol == "vmess") {
                put("security", profile.cipher.ifBlank { "auto" })
                put("alter_id", profile.alterId)
            }
            buildTls(profile)?.let { put("tls", it) }
            buildTransport(profile)?.let { put("transport", it) }
            put("tcp_keep_alive", "10m")
            put("tcp_keep_alive_interval", "2m")
            if (useLocalResolver) {
                put("domain_resolver", "local_dns")
            }
        }

    private fun buildRemoteDns(useAdguardUpstream: Boolean): JSONObject = JSONObject().apply {
        put("tag", "remote_dns")
        put("type", "https")
        if (useAdguardUpstream) {
            put("server", "94.140.14.14")
            put("path", "/dns-query")
            put("detour", "proxy")
            put("tls", JSONObject().apply {
                put("enabled", true)
                put("server_name", "dns.adguard-dns.com")
            })
        } else {
            put("server", "1.1.1.1")
            put("detour", "proxy")
        }
    }

    private val dohBypassDomains = listOf(
        "dns.google",
        "dns.google.com",
        "8888.google",
        "dns64.dns.google",
        "cloudflare-dns.com",
        "one.one.one.one",
        "1dot1dot1dot1.cloudflare-dns.com",
        "mozilla.cloudflare-dns.com",
        "chrome.cloudflare-dns.com",
        "security.cloudflare-dns.com",
        "family.cloudflare-dns.com",
        "cloudflare-gateway.com",
        "dns.quad9.net",
        "dns9.quad9.net",
        "dns10.quad9.net",
        "dns11.quad9.net",
        "doh.opendns.com",
        "dns.opendns.com",
        "doh.cleanbrowsing.org",
        "dns.nextdns.io",
        "freedns.controld.com",
        "dns.controld.com",
        "doh.dns.sb",
        "dns.mullvad.net",
        "doh.mullvad.net",
        "use-application-dns.net",
        "mask.icloud.com",
        "mask-h2.icloud.com"
    )

    private val dohBypassIpCidrs = listOf(
        "8.8.8.8/32",
        "8.8.4.4/32",
        "1.1.1.1/32",
        "1.0.0.1/32",
        "1.1.1.2/32",
        "1.0.0.2/32",
        "1.1.1.3/32",
        "1.0.0.3/32",
        "9.9.9.9/32",
        "9.9.9.10/32",
        "9.9.9.11/32",
        "149.112.112.10/32",
        "149.112.112.11/32",
        "149.112.112.112/32",
        "208.67.222.222/32",
        "208.67.220.220/32",
        "76.76.2.0/32",
        "76.76.10.0/32",
        "45.90.28.0/32",
        "45.90.30.0/32",
        "94.140.15.15/32",
        "2001:4860:4860::8888/128",
        "2001:4860:4860::8844/128",
        "2606:4700:4700::1111/128",
        "2606:4700:4700::1001/128",
        "2606:4700:4700::1112/128",
        "2606:4700:4700::1113/128",
        "2620:fe::fe/128",
        "2620:fe::9/128",
        "2620:fe::11/128",
        "2620:119:35::35/128",
        "2620:119:53::53/128",
        "2606:1a40::/48",
        "2a10:50c0::ad1:ff/128",
        "2a10:50c0::ad2:ff/128"
    )

    private val lanCidrs = listOf(
        "192.168.0.0/16",
        "172.16.0.0/12",
        "10.0.0.0/8"
    )

    fun build(
        profile: ProxyProfile,
        blockIpv6: Boolean = true,
        blockAds: Boolean = false,
        localHttpPort: Int = 0,
        localHttpUsername: String = "",
        localHttpPassword: String = "",
        mtu: Int = 9000,
        adblock: AdblockConfig = AdblockConfig()
    ): String {
        val serverIsDomain = !isIpLiteral(profile.server)

        // Resolve active local .srs rule sets only when adblocking is enabled
        val activeLocalRuleSets = if (blockAds) {
            adblock.localRuleSets.filter { entry ->
                entry.tag.isNotBlank() && entry.path.isNotBlank()
            }
        } else {
            emptyList()
        }
        val blockRuleSetTags = activeLocalRuleSets
            .filter { it.role == RuleSetRole.BLOCK }
            .map { it.tag }
        val dohRuleSetTag = activeLocalRuleSets
            .firstOrNull { it.role == RuleSetRole.DOH_BLOCK }
            ?.tag
        val hasLocalBlockSrs = blockRuleSetTags.isNotEmpty()
        // Fail-safe: fall back to AdGuard DoH whenever local .srs rules are not yet on disk,
        // or when user enables Dual-Layer (Pro + AdGuard).
        val useAdguardUpstream = blockAds && (!hasLocalBlockSrs || adblock.dualLayerDns)

        val mergedAllowlistDomains = if (blockAds) {
            buildList {
                addAll(BUILTIN_SAFE_ALLOWLIST_DOMAINS)
                adblock.userWhitelistDomains.forEach { raw ->
                    val normalized = normalizeAllowlistDomain(raw)
                    if (normalized != null && normalized !in this) add(normalized)
                }
            }
        } else {
            emptyList()
        }
        val cleanBypassPackages = if (blockAds) {
            adblock.bypassPackages.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        } else {
            emptyList()
        }

        val dnsServers = JSONArray().apply {
            put(buildRemoteDns(useAdguardUpstream))
            if (serverIsDomain) {
                put(JSONObject().apply {
                    put("tag", "local_dns")
                    put("type", "local")
                })
            }
        }

        val dnsRules = JSONArray().apply {
            if (blockAds) {
                // 1) User + built-in safe domain allowlist always resolves cleanly
                put(JSONObject().apply {
                    put("rule_set", JSONArray(listOf(TAG_USER_ALLOWLIST)))
                    put("action", "route")
                    put("server", "remote_dns")
                })
                // 2) Bypassed apps (WhatsApp, e-Devlet, selected banking apps) skip adblock rules
                if (cleanBypassPackages.isNotEmpty()) {
                    put(JSONObject().apply {
                        put("package_name", JSONArray(cleanBypassPackages))
                        put("action", "route")
                        put("server", "remote_dns")
                    })
                }
                // 3) Block DoH bypass + local ad/tracker/badware rule sets via NXDOMAIN
                val dnsBlockTags = buildList {
                    if (dohRuleSetTag != null) add(dohRuleSetTag)
                    addAll(blockRuleSetTags)
                }
                if (dnsBlockTags.isNotEmpty()) {
                    put(JSONObject().apply {
                        put("rule_set", JSONArray(dnsBlockTags))
                        put("action", "predefined")
                        put("rcode", "NXDOMAIN")
                    })
                }
                if (dohRuleSetTag == null) {
                    put(JSONObject().apply {
                        put("domain", JSONArray(dohBypassDomains))
                        put("action", "predefined")
                        put("rcode", "NXDOMAIN")
                    })
                }
            }
        }

        val routeRuleSets = JSONArray().apply {
            if (blockAds) {
                put(JSONObject().apply {
                    put("type", "inline")
                    put("tag", TAG_USER_ALLOWLIST)
                    put("rules", JSONArray().put(
                        JSONObject().put("domain_suffix", JSONArray(mergedAllowlistDomains))
                    ))
                })
                activeLocalRuleSets.forEach { entry ->
                    put(JSONObject().apply {
                        put("type", "local")
                        put("tag", entry.tag)
                        put("format", "binary")
                        put("path", entry.path)
                    })
                }
            }
        }

        val routeRules = JSONArray().apply {
            if (blockIpv6) {
                put(JSONObject().put("ip_version", 6).put("action", "reject"))
            }
            // Always reject DoT/DoQ (port 853) so Android Private DNS falls back to hijacked TUN DNS
            put(JSONObject().put("port", JSONArray(listOf(853))).put("action", "reject"))
            // Hijack port 53 DNS before LAN bypass so TUN DNS (172.19.0.2:53) and LAN DNS never bypass remote_dns
            put(JSONObject().put("port", JSONArray(listOf(53))).put("action", "hijack-dns"))
            // Only bypass real RFC 1918 LAN ranges; never bypass carrier CGNAT (100.64.0.0/10)
            put(JSONObject().put("ip_cidr", JSONArray(lanCidrs)).put("outbound", "direct"))
            if (blockAds) {
                put(JSONObject().apply {
                    put("port", JSONArray(listOf(80, 443)))
                    put("action", "sniff")
                    put("sniffer", JSONArray(listOf("http", "tls", "quic")))
                    put("timeout", "100ms")
                })
                // Allow rules first (still tunneled through proxy — zero cellular leak)
                put(JSONObject().apply {
                    put("rule_set", JSONArray(listOf(TAG_USER_ALLOWLIST)))
                    put("outbound", "proxy")
                })
                if (cleanBypassPackages.isNotEmpty()) {
                    put(JSONObject().apply {
                        put("package_name", JSONArray(cleanBypassPackages))
                        put("outbound", "proxy")
                    })
                }
                // DoH bypass blockers
                if (dohRuleSetTag != null) {
                    put(JSONObject().apply {
                        put("rule_set", JSONArray(listOf(dohRuleSetTag)))
                        put("action", "reject")
                    })
                } else {
                    put(JSONObject().put("domain", JSONArray(dohBypassDomains)).put("action", "reject"))
                }
                put(JSONObject().apply {
                    put("ip_cidr", JSONArray(dohBypassIpCidrs))
                    put("port", JSONArray(listOf(443)))
                    put("action", "reject")
                })
                // Local ad/tracker/badware route-level reject
                if (blockRuleSetTags.isNotEmpty()) {
                    put(JSONObject().apply {
                        put("rule_set", JSONArray(blockRuleSetTags))
                        put("action", "reject")
                    })
                }
            }
        }

        val tunAddresses = JSONArray(listOf("172.19.0.1/30", "fdfe:dcba:9876::1/126"))
        val inbounds = JSONArray().apply {
            put(JSONObject().apply {
                put("type", "tun")
                put("tag", "tun-in")
                put("address", tunAddresses)
                put("mtu", mtu)
                put("stack", "gvisor")
                put("auto_route", true)
                put("strict_route", true)
            })
            if (localHttpPort > 0) {
                put(JSONObject().apply {
                    put("type", "mixed")
                    put("tag", "local-sub-in")
                    put("listen", "127.0.0.1")
                    put("listen_port", localHttpPort)
                    if (localHttpUsername.isNotBlank() && localHttpPassword.isNotBlank()) {
                        put("users", JSONArray().put(
                            JSONObject().apply {
                                put("username", localHttpUsername)
                                put("password", localHttpPassword)
                            }
                        ))
                    }
                })
            }
        }

        val dnsObject = JSONObject().apply {
            put("servers", dnsServers)
            if (dnsRules.length() > 0) {
                put("rules", dnsRules)
            }
            put("final", "remote_dns")
            put("strategy", if (blockIpv6) "ipv4_only" else "prefer_ipv4")
            put("cache_capacity", 4096)
            put("optimistic", JSONObject().apply {
                put("enabled", true)
                put("timeout", "3d")
            })
        }

        val root = JSONObject().apply {
            put("log", JSONObject().apply {
                put("level", "warn")
                put("timestamp", true)
            })
            put("dns", dnsObject)
            put("inbounds", inbounds)
            put("outbounds", JSONArray().apply {
                put(buildProxyOutbound(profile, useLocalResolver = serverIsDomain))
                put(JSONObject().put("type", "direct").put("tag", "direct"))
            })
            put("route", JSONObject().apply {
                if (routeRuleSets.length() > 0) {
                    put("rule_set", routeRuleSets)
                }
                put("rules", routeRules)
                put("final", "proxy")
                put("auto_detect_interface", true)
                put("default_domain_resolver", "remote_dns")
            })
            put("experimental", JSONObject().apply {
                put("cache_file", JSONObject().apply {
                    put("enabled", true)
                    put("path", "cache.db")
                    put("store_dns", false)
                })
            })
        }

        return root.toString(2)
    }
}
