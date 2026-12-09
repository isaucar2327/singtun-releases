package com.singtun.android.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

class ShareLinkParserTest {

    @Test
    fun parseVlessRealityFrom3xui() {
        val uri = "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443" +
            "?type=tcp&security=reality&pbk=PUBKEY123&fp=chrome&sni=g.whatsapp.net" +
            "&sid=ab12cd&flow=xtls-rprx-vision-udp443#3xui-WA-Reality"

        val profile = ShareLinkParser.parse(uri)
        assertEquals("vless", profile.protocol)
        assertEquals("3xui-WA-Reality", profile.name)
        assertEquals("203.0.113.10", profile.server)
        assertEquals(443, profile.port)
        assertEquals("tcp", profile.network)
        assertEquals("reality", profile.security)
        assertEquals("g.whatsapp.net", profile.sni)
        assertEquals("g.whatsapp.net", profile.sniDisplay)
        assertEquals("chrome", profile.fingerprint)
        assertEquals("PUBKEY123", profile.publicKey)
        assertEquals("ab12cd", profile.shortId)
        assertEquals("xtls-rprx-vision", profile.flow)
    }

    @Test
    fun parseVlessTlsWsWithEarlyDataAndHost() {
        val uri = "vless://aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee@vds.example.com:8443" +
            "?type=ws&security=tls&path=%2Fchat%3Fed%3D2048&host=g.whatsapp.net" +
            "&sni=g.whatsapp.net&fp=randomized&alpn=http%2F1.1&allowInsecure=1#WA-WS"

        val profile = ShareLinkParser.parse(uri)
        assertEquals("ws", profile.network)
        assertEquals("tls", profile.security)
        assertEquals("/chat", profile.wsPath)
        assertEquals(2048, profile.maxEarlyData)
        assertEquals("Sec-WebSocket-Protocol", profile.earlyDataHeaderName)
        assertEquals("g.whatsapp.net", profile.host)
        assertEquals(listOf("http/1.1"), profile.alpn)
        assertTrue(profile.allowInsecure)
    }

    @Test
    fun parseVmessBase64WithFallbackSniAndUnpadded() {
        val json = """
            {"v":"2","ps":"WA-VMess","add":"192.0.2.55","port":"443",
            "id":"99999999-8888-7777-6666-555555555555","aid":"0","scy":"auto",
            "net":"ws","type":"none","host":"g.whatsapp.net","path":"/vm?ed=2048",
            "tls":"tls","sni":"","alpn":"h2,http/1.1","fp":"chrome"}
        """.trimIndent()
        val b64 = Base64.getEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
        val profile = ShareLinkParser.parse("vmess://$b64")

        assertEquals("vmess", profile.protocol)
        assertEquals("WA-VMess", profile.name)
        assertEquals("192.0.2.55", profile.server)
        assertEquals(443, profile.port)
        assertEquals("g.whatsapp.net", profile.sni)
        assertEquals("/vm", profile.wsPath)
        assertEquals(2048, profile.maxEarlyData)
        assertEquals(listOf("h2", "http/1.1"), profile.alpn)
    }

    @Test
    fun parseVlessHandlesUnencodedSpacesAndPercentInRemark() {
        val uri = "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443" +
            "?type=tcp&security=reality&pbk=PUBKEY123&sni=g.whatsapp.net#Ev İnterneti 100% Hızlı"

        val profile = ShareLinkParser.parse(uri)
        assertEquals("Ev İnterneti 100% Hızlı", profile.name)
        assertEquals("203.0.113.10", profile.server)
    }

    @Test
    fun rejectUnsupported3xuiTransportsClearly() {
        listOf("xhttp", "splithttp", "kcp").forEach { net ->
            val uri = "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443?type=$net&security=tls#Bad"
            try {
                ShareLinkParser.parse(uri)
                fail("Expected ShareLinkException for $net")
            } catch (ex: ShareLinkException) {
                val msg = ex.message.orEmpty().lowercase()
                assertTrue(msg.contains(net))
            }
        }
    }

    @Test
    fun parseVlessPreservesPlusInRemarkAndPbkHandlesMixedPercentAndIpv6Host() {
        val uri = "\uFEFFvless://11111111-2222-3333-4444-555555555555@[2001:db8::1]:443" +
            "?type=grpc&path=mygrpc&security=reality&pbk=abc+def%2Bghi&sni=g.whatsapp.net#VIP+Fast%20100%"

        val profile = ShareLinkParser.parse(uri)
        assertEquals("2001:db8::1", profile.server)
        assertEquals("grpc", profile.network)
        assertEquals("mygrpc", profile.serviceName)
        assertEquals("abc+def+ghi", profile.publicKey)
        assertEquals("VIP+Fast 100%", profile.name)
    }

    @Test
    fun parseVmessHandlesHashRemarkNullJsonFieldsAndNumericPort() {
        val json = """
            {"v":"2","ps":"","add":"203.0.113.20","port":8443,
            "id":"99999999-8888-7777-6666-555555555555","aid":0,"scy":"auto",
            "net":"httpupgrade","host":"cdn.example.com","path":"ws-edge",
            "tls":"tls","sni":null,"fp":null,"alpn":null}
        """.trimIndent()
        val b64 = Base64.getEncoder().withoutPadding().encodeToString(json.toByteArray(Charsets.UTF_8))
        val profile = ShareLinkParser.parse("vmess://$b64#VMess+Edge%20Node")

        assertEquals("VMess+Edge Node", profile.name)
        assertEquals(8443, profile.port)
        assertEquals("httpupgrade", profile.network)
        assertEquals("/ws-edge", profile.wsPath)
        assertEquals("cdn.example.com", profile.sni)
        assertEquals("", profile.fingerprint)
        assertTrue(profile.alpn.isEmpty())
    }

    @Test
    fun rejectOutOfRangePorts() {
        val vlessBad = "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:70000?type=tcp#BadPort"
        try {
            ShareLinkParser.parse(vlessBad)
            fail("Expected ShareLinkException for port 70000")
        } catch (_: ShareLinkException) {
        }
    }
}
