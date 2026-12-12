package com.singtun.android.config

import com.singtun.android.data.AdblockRuleSetManager
import com.singtun.android.data.LocalRuleSetEntry
import com.singtun.android.data.RuleSetRole
import com.singtun.android.model.ProxyProfile
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SingBoxConfigBuilderTest {

    private fun sampleProfile(server: String = "203.0.113.10") = ProxyProfile(
        id = "p1",
        name = "WA-Test",
        protocol = "vless",
        server = server,
        port = 443,
        uuid = "11111111-2222-3333-4444-555555555555",
        network = "tcp",
        security = "reality",
        sni = "g.whatsapp.net",
        fingerprint = "chrome",
        publicKey = "PUBKEY123",
        shortId = "ab12",
        flow = "xtls-rprx-vision"
    )

    @Test
    fun buildConfigUsesGvisorStackSetsWarnLogAndStrictLeakRules() {
        val jsonText = SingBoxConfigBuilder.build(sampleProfile(), blockIpv6 = true)
        val root = JSONObject(jsonText)

        // Log level warn for minimum CPU/disk overhead
        assertEquals("warn", root.getJSONObject("log").getString("level"))

        // Android VpnService uses gVisor TUN stack so TCP doesn't stall on kernel/system NAT,
        // with Android-optimal MTU 9000 to cut per-packet syscall and GC overhead.
        val tun = root.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("tun", tun.getString("type"))
        assertEquals("gvisor", tun.getString("stack"))
        assertTrue(tun.getBoolean("auto_route"))
        assertTrue(tun.getBoolean("strict_route"))
        assertEquals(9000, tun.getInt("mtu"))

        // Route rules (blockAds=false): ip_version 6 reject -> port 853 reject -> port 53 hijack-dns -> LAN direct (no sniff)
        val route = root.getJSONObject("route")
        assertEquals("proxy", route.getString("final"))
        assertEquals("remote_dns", route.getString("default_domain_resolver"))
        val rules = route.getJSONArray("rules")
        assertEquals(4, rules.length())
        assertEquals(6, rules.getJSONObject(0).getInt("ip_version"))
        assertEquals("reject", rules.getJSONObject(0).getString("action"))
        assertEquals(853, rules.getJSONObject(1).getJSONArray("port").getInt(0))
        assertEquals("reject", rules.getJSONObject(1).getString("action"))
        assertEquals(53, rules.getJSONObject(2).getJSONArray("port").getInt(0))
        assertEquals("hijack-dns", rules.getJSONObject(2).getString("action"))
        val lanRule = rules.getJSONObject(3)
        assertFalse(lanRule.has("ip_is_private"))
        val lanCidrs = (0 until lanRule.getJSONArray("ip_cidr").length()).map {
            lanRule.getJSONArray("ip_cidr").getString(it)
        }
        assertEquals(listOf("192.168.0.0/16", "172.16.0.0/12", "10.0.0.0/8"), lanCidrs)
        assertFalse("100.64.0.0/10" in lanCidrs)
        assertEquals("direct", lanRule.getString("outbound"))

        // DNS uses remote_dns over proxy, ipv4_only, optimistic cache, and 4096 cache_capacity
        val dns = root.getJSONObject("dns")
        assertEquals("remote_dns", dns.getString("final"))
        assertEquals("ipv4_only", dns.getString("strategy"))
        assertFalse(dns.has("independent_cache"))
        assertEquals(4096, dns.getInt("cache_capacity"))
        val optimistic = dns.getJSONObject("optimistic")
        assertTrue(optimistic.getBoolean("enabled"))
        assertEquals("3d", optimistic.getString("timeout"))
        assertEquals("proxy", dns.getJSONArray("servers").getJSONObject(0).getString("detour"))

        // Experimental cache_file with store_dns disabled (avoids bbolt fsync per DNS lookup)
        val cacheFile = root.getJSONObject("experimental").getJSONObject("cache_file")
        assertTrue(cacheFile.getBoolean("enabled"))
        assertEquals("cache.db", cacheFile.getString("path"))
        assertFalse(cacheFile.getBoolean("store_dns"))

        // Proxy outbound matches Windows SingTun Reality + uTLS + Vision fields + relaxed keepalive
        val proxy = root.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("vless", proxy.getString("type"))
        assertEquals("proxy", proxy.getString("tag"))
        assertEquals("203.0.113.10", proxy.getString("server"))
        assertEquals(443, proxy.getInt("server_port"))
        assertEquals("xtls-rprx-vision", proxy.getString("flow"))
        assertEquals("10m", proxy.getString("tcp_keep_alive"))
        assertEquals("2m", proxy.getString("tcp_keep_alive_interval"))
        val tls = proxy.getJSONObject("tls")
        assertTrue(tls.getBoolean("enabled"))
        assertEquals("g.whatsapp.net", tls.getString("server_name"))
        assertEquals("chrome", tls.getJSONObject("utls").getString("fingerprint"))
        assertTrue(tls.getJSONObject("utls").getBoolean("enabled"))
        val reality = tls.getJSONObject("reality")
        assertTrue(reality.getBoolean("enabled"))
        assertEquals("PUBKEY123", reality.getString("public_key"))
        assertEquals("ab12", reality.getString("short_id"))
    }

    @Test
    fun domainServerUsesLocalDomainResolverOnProxyOutboundOnly() {
        val root = JSONObject(SingBoxConfigBuilder.build(sampleProfile(server = "vds.example.com"), blockIpv6 = false))
        val proxy = root.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("local_dns", proxy.getString("domain_resolver"))
        assertEquals("prefer_ipv4", root.getJSONObject("dns").getString("strategy"))

        val rules = root.getJSONObject("route").getJSONArray("rules")
        for (i in 0 until rules.length()) {
            assertFalse(rules.getJSONObject(i).has("ip_version"))
        }
    }

    @Test
    fun blockAdsAndLocalHttpPortConfigureAdguardDohAndLoopbackInbound() {
        val root = JSONObject(
            SingBoxConfigBuilder.build(
                sampleProfile(),
                blockIpv6 = true,
                blockAds = true,
                localHttpPort = 18080,
                localHttpUsername = "st-user",
                localHttpPassword = "st-secret-password"
            )
        )
        val dns = root.getJSONObject("dns")
        assertEquals("ipv4_only", dns.getString("strategy"))
        val remote = dns.getJSONArray("servers").getJSONObject(0)
        assertEquals("https", remote.getString("type"))
        assertEquals("94.140.14.14", remote.getString("server"))
        assertEquals("/dns-query", remote.getString("path"))
        assertEquals("proxy", remote.getString("detour"))
        val remoteTls = remote.getJSONObject("tls")
        assertTrue(remoteTls.getBoolean("enabled"))
        assertEquals("dns.adguard-dns.com", remoteTls.getString("server_name"))

        val rules = root.getJSONObject("route").getJSONArray("rules")
        // 0: ipv6 reject, 1: port 853 reject, 2: port 53 hijack-dns, 3: LAN -> direct,
        // 4: scoped sniff (ports 80,443; http/tls/quic; 100ms),
        // 5: user-allowlist -> proxy, 6: bypass packages -> proxy,
        // 7: dohBypassDomains -> reject (fallback while hagezi-doh.srs absent),
        // 8: dohBypassIpCidrs:443 -> reject
        assertEquals(6, rules.getJSONObject(0).getInt("ip_version"))
        assertEquals("reject", rules.getJSONObject(0).getString("action"))
        assertEquals(853, rules.getJSONObject(1).getJSONArray("port").getInt(0))
        assertEquals("reject", rules.getJSONObject(1).getString("action"))
        assertEquals(53, rules.getJSONObject(2).getJSONArray("port").getInt(0))
        assertEquals("hijack-dns", rules.getJSONObject(2).getString("action"))
        assertFalse(rules.getJSONObject(3).has("ip_is_private"))
        assertEquals("direct", rules.getJSONObject(3).getString("outbound"))

        val sniffRule = rules.getJSONObject(4)
        assertEquals("sniff", sniffRule.getString("action"))
        assertEquals("100ms", sniffRule.getString("timeout"))
        val sniffPorts = (0 until sniffRule.getJSONArray("port").length()).map {
            sniffRule.getJSONArray("port").getInt(it)
        }
        assertEquals(listOf(80, 443), sniffPorts)
        val sniffers = (0 until sniffRule.getJSONArray("sniffer").length()).map {
            sniffRule.getJSONArray("sniffer").getString(it)
        }
        assertEquals(listOf("http", "tls", "quic"), sniffers)

        assertEquals("user-allowlist", rules.getJSONObject(5).getJSONArray("rule_set").getString(0))
        assertEquals("proxy", rules.getJSONObject(5).getString("outbound"))
        assertEquals("proxy", rules.getJSONObject(6).getString("outbound"))
        val bypassPkgs = (0 until rules.getJSONObject(6).getJSONArray("package_name").length()).map {
            rules.getJSONObject(6).getJSONArray("package_name").getString(it)
        }
        assertTrue("com.whatsapp" in bypassPkgs)
        assertTrue("tr.gov.turkiye.edevlet.kapisi" in bypassPkgs)

        val bypassDomains = rules.getJSONObject(7).getJSONArray("domain")
        assertEquals("dns.google", bypassDomains.getString(0))
        assertEquals("reject", rules.getJSONObject(7).getString("action"))
        val domainList = (0 until bypassDomains.length()).map { bypassDomains.getString(it) }
        assertTrue("use-application-dns.net" in domainList)
        assertTrue("mask.icloud.com" in domainList)
        assertTrue("dns.nextdns.io" in domainList)

        val ipRule = rules.getJSONObject(8)
        assertEquals(443, ipRule.getJSONArray("port").getInt(0))
        assertEquals("reject", ipRule.getString("action"))
        val cidrList = (0 until ipRule.getJSONArray("ip_cidr").length()).map {
            ipRule.getJSONArray("ip_cidr").getString(it)
        }
        assertTrue("8.8.8.8/32" in cidrList)
        assertTrue("1.1.1.1/32" in cidrList)
        assertTrue("1.1.1.2/32" in cidrList)
        assertTrue("94.140.15.15/32" in cidrList)

        val dnsRules = dns.getJSONArray("rules")
        assertEquals(3, dnsRules.length())
        assertEquals("route", dnsRules.getJSONObject(0).getString("action"))
        assertEquals("remote_dns", dnsRules.getJSONObject(0).getString("server"))
        assertEquals("route", dnsRules.getJSONObject(1).getString("action"))
        assertEquals("remote_dns", dnsRules.getJSONObject(1).getString("server"))
        assertEquals("predefined", dnsRules.getJSONObject(2).getString("action"))
        assertEquals("NXDOMAIN", dnsRules.getJSONObject(2).getString("rcode"))

        val inbounds = root.getJSONArray("inbounds")
        assertEquals(2, inbounds.length())
        assertEquals("gvisor", inbounds.getJSONObject(0).getString("stack"))
        assertEquals(9000, inbounds.getJSONObject(0).getInt("mtu"))
        val localProxy = inbounds.getJSONObject(1)
        assertEquals("mixed", localProxy.getString("type"))
        assertEquals("local-sub-in", localProxy.getString("tag"))
        assertEquals("127.0.0.1", localProxy.getString("listen"))
        assertEquals(18080, localProxy.getInt("listen_port"))
        val users = localProxy.getJSONArray("users")
        assertEquals(1, users.length())
        assertEquals("st-user", users.getJSONObject(0).getString("username"))
        assertEquals("st-secret-password", users.getJSONObject(0).getString("password"))
    }

    @Test
    fun localSrsAdblockUsesCloudflareUpstreamAndOrdersAllowBeforeReject() {
        val localSets = listOf(
            LocalRuleSetEntry("ads-core", "/data/rulesets/hagezi-normal.srs", RuleSetRole.BLOCK),
            LocalRuleSetEntry("ads-tr", "/data/rulesets/tur-turkish-ad-hosts.srs", RuleSetRole.BLOCK),
            LocalRuleSetEntry(AdblockRuleSetManager.TAG_DOH, "/data/rulesets/hagezi-doh.srs", RuleSetRole.DOH_BLOCK)
        )
        val root = JSONObject(
            SingBoxConfigBuilder.build(
                profile = sampleProfile(),
                blockIpv6 = true,
                blockAds = true,
                adblock = AdblockConfig(
                    dualLayerDns = false,
                    userWhitelistDomains = listOf("https://Garanti.com.tr/login", "*.ziraatbank.com.tr"),
                    bypassPackages = listOf("com.whatsapp", "com.garanti.cepsubesi"),
                    localRuleSets = localSets
                )
            )
        )

        // When local .srs rules exist and dualLayerDns=false, upstream uses fast Cloudflare 1.1.1.1 DoH
        val remoteDns = root.getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
        assertEquals("1.1.1.1", remoteDns.getString("server"))
        assertEquals("proxy", remoteDns.getString("detour"))

        // route.rule_set has inline user-allowlist + 3 local binary rule sets
        val ruleSets = root.getJSONObject("route").getJSONArray("rule_set")
        assertEquals(4, ruleSets.length())
        val inlineAllow = ruleSets.getJSONObject(0)
        assertEquals("inline", inlineAllow.getString("type"))
        assertEquals("user-allowlist", inlineAllow.getString("tag"))
        val suffixes = inlineAllow.getJSONArray("rules").getJSONObject(0).getJSONArray("domain_suffix")
        val suffixList = (0 until suffixes.length()).map { suffixes.getString(it) }
        assertTrue("turkiye.gov.tr" in suffixList)
        assertTrue("whatsapp.com" in suffixList)
        assertTrue("garanti.com.tr" in suffixList)
        assertTrue("ziraatbank.com.tr" in suffixList)

        val coreSet = ruleSets.getJSONObject(1)
        assertEquals("local", coreSet.getString("type"))
        assertEquals("binary", coreSet.getString("format"))
        assertEquals("/data/rulesets/hagezi-normal.srs", coreSet.getString("path"))

        // DNS rules: user-allowlist -> package_name -> predefined NXDOMAIN (ads-doh + ads-core + ads-tr)
        val dnsRules = root.getJSONObject("dns").getJSONArray("rules")
        assertEquals(3, dnsRules.length())
        assertEquals("user-allowlist", dnsRules.getJSONObject(0).getJSONArray("rule_set").getString(0))
        assertEquals("remote_dns", dnsRules.getJSONObject(0).getString("server"))
        assertEquals("com.garanti.cepsubesi", dnsRules.getJSONObject(1).getJSONArray("package_name").getString(1))
        assertEquals("remote_dns", dnsRules.getJSONObject(1).getString("server"))
        val dnsBlockRule = dnsRules.getJSONObject(2)
        assertEquals("predefined", dnsBlockRule.getString("action"))
        assertEquals("NXDOMAIN", dnsBlockRule.getString("rcode"))
        val dnsBlockTags = (0 until dnsBlockRule.getJSONArray("rule_set").length()).map {
            dnsBlockRule.getJSONArray("rule_set").getString(it)
        }
        assertEquals(listOf("ads-doh", "ads-core", "ads-tr"), dnsBlockTags)

        // Route rules: ipv6 reject -> port 853 reject -> port 53 hijack-dns -> LAN direct ->
        // scoped sniff -> allow -> bypass pkg -> ads-doh reject -> doh IP:443 reject -> block tags reject
        val routeRules = root.getJSONObject("route").getJSONArray("rules")
        assertEquals("sniff", routeRules.getJSONObject(4).getString("action"))
        assertEquals("user-allowlist", routeRules.getJSONObject(5).getJSONArray("rule_set").getString(0))
        assertEquals("proxy", routeRules.getJSONObject(5).getString("outbound"))
        assertEquals("proxy", routeRules.getJSONObject(6).getString("outbound"))
        assertEquals("ads-doh", routeRules.getJSONObject(7).getJSONArray("rule_set").getString(0))
        assertEquals("reject", routeRules.getJSONObject(7).getString("action"))
        assertEquals("reject", routeRules.getJSONObject(8).getString("action"))
        val routeBlockTags = (0 until routeRules.getJSONObject(9).getJSONArray("rule_set").length()).map {
            routeRules.getJSONObject(9).getJSONArray("rule_set").getString(it)
        }
        assertEquals(listOf("ads-core", "ads-tr"), routeBlockTags)
        assertEquals("reject", routeRules.getJSONObject(9).getString("action"))
    }

    @Test
    fun dualLayerProUsesAdguardAndIncludesMobileSdkListsWithoutBrokenReferral() {
        val localSets = listOf(
            LocalRuleSetEntry("ads-core", "/data/rulesets/hagezi-pro.srs", RuleSetRole.BLOCK),
            LocalRuleSetEntry("ads-mobile-aw", "/data/rulesets/aw-avenue-ads.srs", RuleSetRole.BLOCK),
            LocalRuleSetEntry("ads-mobile-adaway", "/data/rulesets/adaway.srs", RuleSetRole.BLOCK),
            LocalRuleSetEntry(AdblockRuleSetManager.TAG_DOH, "/data/rulesets/hagezi-doh.srs", RuleSetRole.DOH_BLOCK)
        )
        val root = JSONObject(
            SingBoxConfigBuilder.build(
                profile = sampleProfile(),
                blockIpv6 = true,
                blockAds = true,
                adblock = AdblockConfig(
                    dualLayerDns = true,
                    localRuleSets = localSets
                )
            )
        )

        // Dual layer keeps AdGuard DoH upstream even when local .srs rules are present
        val remoteDns = root.getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
        assertEquals("94.140.14.14", remoteDns.getString("server"))

        val dnsRules = root.getJSONObject("dns").getJSONArray("rules")
        assertEquals(3, dnsRules.length())
        val dnsBlockTags = (0 until dnsRules.getJSONObject(2).getJSONArray("rule_set").length()).map {
            dnsRules.getJSONObject(2).getJSONArray("rule_set").getString(it)
        }
        assertEquals(listOf("ads-doh", "ads-core", "ads-mobile-aw", "ads-mobile-adaway"), dnsBlockTags)

        val routeRules = root.getJSONObject("route").getJSONArray("rules")
        val routeBlockTags = (0 until routeRules.getJSONObject(9).getJSONArray("rule_set").length()).map {
            routeRules.getJSONObject(9).getJSONArray("rule_set").getString(it)
        }
        assertEquals(listOf("ads-core", "ads-mobile-aw", "ads-mobile-adaway"), routeBlockTags)
        assertEquals("reject", routeRules.getJSONObject(9).getString("action"))
    }

    @Test
    fun normalizeAllowlistDomainSanitizesAndRejectsInvalid() {
        assertEquals("garanti.com.tr", SingBoxConfigBuilder.normalizeAllowlistDomain("https://Garanti.com.tr/path?a=1"))
        assertEquals("example.org", SingBoxConfigBuilder.normalizeAllowlistDomain("  *.Example.Org:443 "))
        assertNull(SingBoxConfigBuilder.normalizeAllowlistDomain("localhost"))
        assertNull(SingBoxConfigBuilder.normalizeAllowlistDomain("bad domain!"))
        assertNull(SingBoxConfigBuilder.normalizeAllowlistDomain(""))
    }

    @Test
    fun ipv6LiteralServerStripsBracketsAndSkipsLocalDnsAndHttpSplitsHosts() {
        val profile = sampleProfile(server = "[2001:db8::1]").copy(
            network = "http",
            host = "a.example.com, b.example.com"
        )
        val root = JSONObject(SingBoxConfigBuilder.build(profile, blockIpv6 = true))
        val proxy = root.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("2001:db8::1", proxy.getString("server"))
        assertFalse(proxy.has("domain_resolver"))
        val hosts = proxy.getJSONObject("transport").getJSONArray("host")
        assertEquals(2, hosts.length())
        assertEquals("a.example.com", hosts.getString(0))
        assertEquals("b.example.com", hosts.getString(1))
    }
}
