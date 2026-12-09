package com.singtun.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URL
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SubscriptionManagerTest {

    @Test
    fun parseUserInfoHeaderHandlesCaseAndUsedSum() {
        val header = "upload=1073741824; Download=2147483648; total=53687091200; Expire=1798416000"
        val info = SubscriptionManager.parseUserInfoHeader(header)
        assertEquals(1073741824L, info.uploadBytes)
        assertEquals(2147483648L, info.downloadBytes)
        assertEquals(3221225472L, info.usedBytes)
        assertEquals(53687091200L, info.totalBytes)
        assertEquals(1798416000L, info.expireSec)
        assertEquals("3.00 GB", SubscriptionManager.formatBytes(info.usedBytes))
    }

    @Test
    fun decodeSubscriptionPayloadSupportsPlainAndBase64() {
        val line1 = "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443?type=tcp&security=reality&pbk=PK&sni=g.whatsapp.net#A"
        val line2 = "vmess://eyJhZGQiOiIyMDMuMC4xMTMuMTEiLCJwb3J0IjoiNDQzIiwiaWQiOiJhIn0"
        val plain = "$line1\n$line2\n"
        assertEquals(listOf(line1, line2), SubscriptionManager.decodeSubscriptionPayload(plain))

        val b64 = Base64.getEncoder().encodeToString(plain.toByteArray(Charsets.UTF_8))
        assertEquals(listOf(line1, line2), SubscriptionManager.decodeSubscriptionPayload(b64))
    }

    @Test
    fun computeRenewalStatusSupportsServerManualClampAndUnset() {
        val febNow = LocalDate.of(2026, 2, 10)
        val resManual = SubscriptionManager.computeRenewalStatus(
            expireSec = null,
            manualResetDay = 31,
            today = febNow
        )
        assertEquals(31, resManual.effectiveDay)
        assertEquals(18L, resManual.daysLeft)
        assertEquals("manual", resManual.source)

        val expDate = LocalDate.of(2026, 3, 27)
        val expSec = expDate.atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
        val resServer = SubscriptionManager.computeRenewalStatus(
            expireSec = expSec,
            manualResetDay = null,
            today = LocalDate.of(2026, 3, 17)
        )
        assertEquals(27, resServer.effectiveDay)
        assertEquals(10L, resServer.daysLeft)
        assertEquals("server", resServer.source)

        val resUnset = SubscriptionManager.computeRenewalStatus(
            expireSec = 0L,
            manualResetDay = null,
            today = febNow
        )
        assertEquals("unset", resUnset.source)
        assertNull(resUnset.daysLeft)
    }

    @Test
    fun isSubscriptionUrlAcceptsCleartextIpAndHttpsRejectsVless() {
        assertTrue(SubscriptionManager.isSubscriptionUrl("http://198.51.100.10:2096/sub/token"))
        assertTrue(SubscriptionManager.isSubscriptionUrl("https://panel.example.com/sub/abc"))
        assertFalse(SubscriptionManager.isSubscriptionUrl("vless://uuid@1.2.3.4:443"))
    }

    @Test
    fun parseUserInfoHandlesResetDayOverflowAndMillisExpireAndServerResetDay() {
        val header = "upload=100; download=200; expire=1798416000000; RESET-DAY=15"
        val info = SubscriptionManager.parseUserInfoHeader(header)
        assertEquals(300L, info.usedBytes)
        assertEquals(1798416000L, info.expireSec)
        assertEquals(15, info.serverResetDay)

        val overflowHeader = "reset_day=4294967297"
        val overflowInfo = SubscriptionManager.parseUserInfoHeader(overflowHeader)
        assertNull(overflowInfo.serverResetDay)

        val serverOnlyReset = SubscriptionManager.computeRenewalStatus(
            expireSec = null,
            manualResetDay = null,
            today = LocalDate.of(2026, 3, 20),
            serverResetDay = 15
        )
        assertEquals(15, serverOnlyReset.effectiveDay)
        assertEquals(26L, serverOnlyReset.daysLeft)
        assertEquals("server", serverOnlyReset.source)

        val pastExp = LocalDate.of(2025, 1, 10).atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
        val expired = SubscriptionManager.computeRenewalStatus(
            expireSec = pastExp,
            manualResetDay = null,
            today = LocalDate.of(2026, 3, 20),
            serverResetDay = 10
        )
        assertEquals(0L, expired.daysLeft)
        assertTrue(expired.label.startsWith("Süresi doldu"))
    }

    @Test
    fun decodeSubscriptionPayloadHandlesUtf8BomInsideBase64() {
        val line = "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443?type=tcp&security=reality&pbk=PK#BOM"
        val b64WithBom = Base64.getEncoder().encodeToString(("\uFEFF$line").toByteArray(Charsets.UTF_8))
        assertEquals(listOf(line), SubscriptionManager.decodeSubscriptionPayload(b64WithBom))
    }

    @Test
    fun fetchFollowsRedirectsViaExplicitHttpProxyAndReadsCaseInsensitiveHeader() {
        val subLine = "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443?type=tcp&security=reality&pbk=PK#Sub"
        val directHits = AtomicInteger(0)
        val targetSocket = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val targetThread = Thread {
            while (!targetSocket.isClosed) {
                val client = runCatching { targetSocket.accept() }.getOrNull() ?: break
                directHits.incrementAndGet()
                runCatching { client.close() }
            }
        }
        targetThread.isDaemon = true
        targetThread.start()

        val proxyHits = AtomicInteger(0)
        val lastRequestLine = AtomicReference("")
        val lastProxyAuth = AtomicReference("")
        val proxySocket = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val proxyThread = Thread {
            while (!proxySocket.isClosed) {
                val client = runCatching { proxySocket.accept() }.getOrNull() ?: break
                proxyHits.incrementAndGet()
                Thread {
                    client.use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        val reqLine = reader.readLine().orEmpty()
                        lastRequestLine.set(reqLine)
                        while (true) {
                            val h = reader.readLine() ?: break
                            if (h.isEmpty()) break
                            if (h.startsWith("Proxy-Authorization:", ignoreCase = true)) {
                                lastProxyAuth.set(h.substringAfter(":").trim())
                            }
                        }
                        val path = reqLine.split(" ").getOrNull(1).orEmpty()
                        val out = sock.getOutputStream()
                        if (path.endsWith("/old")) {
                            val resp = "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:${targetSocket.localPort}/final\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            out.write(resp.toByteArray(Charsets.ISO_8859_1))
                        } else {
                            val payload = Base64.getEncoder().encodeToString(subLine.toByteArray(Charsets.UTF_8))
                            val resp = "HTTP/1.1 200 OK\r\nsUbScRiPtIoN-uSeRiNfO: Upload=512; Download=512; total=4096; reset_day=12\r\nContent-Length: ${payload.length}\r\nConnection: close\r\n\r\n$payload"
                            out.write(resp.toByteArray(Charsets.ISO_8859_1))
                        }
                        out.flush()
                    }
                }.start()
            }
        }
        proxyThread.isDaemon = true
        proxyThread.start()

        try {
            val url = "http://127.0.0.1:${targetSocket.localPort}/old"
            val result = SubscriptionManager.fetch(
                urlStr = url,
                localProxyPort = proxySocket.localPort,
                proxyUsername = "st-user",
                proxyPassword = "st-password"
            )
            assertEquals(url, result.url)
            assertEquals(1, result.profiles.size)
            assertEquals("Sub", result.profiles[0].name)
            assertEquals(1024L, result.userInfo.usedBytes)
            assertEquals(12, result.userInfo.serverResetDay)
            assertEquals(2, proxyHits.get())
            assertEquals(0, directHits.get())
            assertTrue(lastRequestLine.get().contains("/final"))
            val expectedAuth = "Basic " + Base64.getEncoder().encodeToString("st-user:st-password".toByteArray(Charsets.UTF_8))
            assertEquals(expectedAuth, lastProxyAuth.get())
        } finally {
            runCatching { proxySocket.close() }
            runCatching { targetSocket.close() }
        }
    }

    @Test
    fun rejectHttpsToHttpRedirectDowngrade() {
        val httpsUrl = URL("https://panel.example.com/sub/token")
        try {
            SubscriptionManager.resolveAndValidateRedirect(httpsUrl, "http://panel.example.com/sub/plain")
            fail("Expected SubscriptionFetchException for HTTPS -> HTTP downgrade")
        } catch (ex: SubscriptionFetchException) {
            assertTrue(ex.message.orEmpty().contains("HTTPS"))
        }

        val upgraded = SubscriptionManager.resolveAndValidateRedirect(
            URL("http://panel.example.com/sub/token"),
            "https://panel.example.com/sub/secure"
        )
        assertEquals("https", upgraded.protocol)
    }

    @Test
    fun fetchCapsProfilesAtMax500() {
        val lines = (1..550).joinToString("\n") { i ->
            "vless://11111111-2222-3333-4444-555555555555@203.0.113.10:443?type=tcp&security=reality&pbk=PK#Node-$i"
        }
        val payload = Base64.getEncoder().encodeToString(lines.toByteArray(Charsets.UTF_8))
        val server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val t = Thread {
            val client = runCatching { server.accept() }.getOrNull() ?: return@Thread
            client.use { sock ->
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                while (true) {
                    val h = reader.readLine() ?: break
                    if (h.isEmpty()) break
                }
                val resp = "HTTP/1.1 200 OK\r\nContent-Length: ${payload.length}\r\nConnection: close\r\n\r\n$payload"
                sock.getOutputStream().write(resp.toByteArray(Charsets.ISO_8859_1))
                sock.getOutputStream().flush()
            }
        }
        t.isDaemon = true
        t.start()

        try {
            val result = SubscriptionManager.fetch("http://127.0.0.1:${server.localPort}/sub")
            assertEquals(SubscriptionManager.MAX_PROFILES, result.profiles.size)
            assertEquals(50, result.skippedCount)
        } finally {
            runCatching { server.close() }
        }
    }
}
