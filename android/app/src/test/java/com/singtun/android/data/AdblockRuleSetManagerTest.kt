package com.singtun.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AdblockRuleSetManagerTest {

    @Test
    fun desiredSpecsSelectNormalVsDualLayerProAndNeverIncludeBrokenReferralOrTif() {
        val normalXiaomi = AdblockRuleSetManager.desiredSpecs(dualLayerPro = false, manufacturer = "Xiaomi")
        val normalNames = normalXiaomi.map { it.fileName }
        assertTrue("hagezi-normal.srs" in normalNames)
        assertFalse("hagezi-pro.srs" in normalNames)
        assertFalse("aw-avenue-ads.srs" in normalNames)
        assertFalse("adaway.srs" in normalNames)
        assertFalse("hagezi-allowlist-referral.srs" in normalNames)
        assertTrue("tur-turkish-ad-hosts.srs" in normalNames)
        assertTrue("hagezi-doh.srs" in normalNames)
        assertTrue("hagezi-badware-hoster.srs" in normalNames)
        assertTrue("hagezi-fake.srs" in normalNames)
        assertTrue("hagezi-tracker-tiktok.srs" in normalNames)
        assertTrue("hagezi-tracker-xiaomi.srs" in normalNames)
        assertFalse(normalNames.any { "tif" in it })

        val proPixel = AdblockRuleSetManager.desiredSpecs(dualLayerPro = true, manufacturer = "Google")
        val proNames = proPixel.map { it.fileName }
        assertTrue("hagezi-pro.srs" in proNames)
        assertTrue("aw-avenue-ads.srs" in proNames)
        assertTrue("adaway.srs" in proNames)
        assertFalse("hagezi-normal.srs" in proNames)
        assertFalse("hagezi-allowlist-referral.srs" in proNames)
        assertFalse(proNames.any { "tracker-xiaomi" in it || "tracker-samsung" in it })
        assertFalse(proNames.any { "tif" in it })

        assertEquals("hagezi-tracker-samsung.srs", AdblockRuleSetManager.oemTrackerFileName("SAMSUNG"))
        assertEquals("hagezi-tracker-huawei.srs", AdblockRuleSetManager.oemTrackerFileName("HUAWEI"))
        assertEquals("hagezi-tracker-oppo-realme.srs", AdblockRuleSetManager.oemTrackerFileName("realme"))
        assertNull(AdblockRuleSetManager.oemTrackerFileName("Google"))
    }

    @Test
    fun cleanupRemovesObsoleteRuleSetFilesLikeReferralAllowlist() {
        val tempDir = Files.createTempDirectory("singtun_cleanup_").toFile()
        try {
            val rulesDir = File(tempDir, "rulesets").apply { mkdirs() }
            val validSrs = byteArrayOf('S'.code.toByte(), 'R'.code.toByte(), 'S'.code.toByte(), 2, 1, 2)
            val obsoleteReferral = File(rulesDir, "hagezi-allowlist-referral.srs").apply { writeBytes(validSrs) }
            val obsoleteRandom = File(rulesDir, "old-removed.srs").apply { writeBytes(validSrs) }
            val validNormal = File(rulesDir, "hagezi-normal.srs").apply { writeBytes(validSrs) }
            val validPro = File(rulesDir, "hagezi-pro.srs").apply { writeBytes(validSrs) }

            val mgr = AdblockRuleSetManager(tempDir)
            val snap = mgr.resolveAvailable(dualLayerPro = false, manufacturer = "Google")

            assertFalse(obsoleteReferral.exists())
            assertFalse(obsoleteRandom.exists())
            assertTrue(validNormal.exists())
            assertTrue(validPro.exists())
            assertEquals(1, snap.loadedCount)
            assertEquals("ads-core", snap.entries.single().tag)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun srsValidationRejectsNonMagicAndOversizedFiles() {
        val valid = byteArrayOf('S'.code.toByte(), 'R'.code.toByte(), 'S'.code.toByte(), 2, 0, 1)
        assertTrue(AdblockRuleSetManager.isValidSrsBytes(valid))
        assertFalse(AdblockRuleSetManager.isValidSrsBytes("<html>404</html>".toByteArray()))
        assertFalse(AdblockRuleSetManager.isValidSrsBytes(byteArrayOf('S'.code.toByte(), 'R'.code.toByte(), 'S'.code.toByte())))
        val oversized = ByteArray(AdblockRuleSetManager.MAX_SRS_BYTES)
        oversized[0] = 'S'.code.toByte()
        oversized[1] = 'R'.code.toByte()
        oversized[2] = 'S'.code.toByte()
        assertFalse(AdblockRuleSetManager.isValidSrsBytes(oversized))
    }

    @Test
    fun updateAllUsesAuthenticatedProxyFallbackEtagAndPreservesValidOnBadPayload() {
        val tempDir = Files.createTempDirectory("singtun_rulesets_").toFile()
        val validSrs = byteArrayOf('S'.code.toByte(), 'R'.code.toByte(), 'S'.code.toByte(), 2, 10, 20, 30)
        val receivedAuth = AtomicReference("")
        val sawIfNoneMatch = AtomicInteger(0)
        val fallbackHits = AtomicInteger(0)

        val proxySocket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val proxyThread = Thread {
            while (!proxySocket.isClosed) {
                val client = runCatching { proxySocket.accept() }.getOrNull() ?: break
                Thread {
                    client.use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        val reqLine = reader.readLine().orEmpty()
                        var ifNoneMatch: String? = null
                        while (true) {
                            val h = reader.readLine() ?: break
                            if (h.isEmpty()) break
                            if (h.startsWith("Proxy-Authorization:", ignoreCase = true)) {
                                receivedAuth.set(h.substringAfter(":").trim())
                            } else if (h.startsWith("If-None-Match:", ignoreCase = true)) {
                                ifNoneMatch = h.substringAfter(":").trim()
                            }
                        }
                        val target = reqLine.split(" ").getOrNull(1).orEmpty()
                        val out = sock.getOutputStream()
                        when {
                            target.contains("/primary/") && target.endsWith("hagezi-normal.srs") -> {
                                // Simulate CDN failure on primary so fallback must be used
                                val resp = "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                out.write(resp.toByteArray(Charsets.ISO_8859_1))
                            }
                            target.contains("/fallback/") && target.endsWith("hagezi-normal.srs") -> {
                                fallbackHits.incrementAndGet()
                                if (ifNoneMatch == "\"etag-norm\"") {
                                    sawIfNoneMatch.incrementAndGet()
                                    val resp = "HTTP/1.1 304 Not Modified\r\nConnection: close\r\n\r\n"
                                    out.write(resp.toByteArray(Charsets.ISO_8859_1))
                                } else {
                                    val hdr = "HTTP/1.1 200 OK\r\nETag: \"etag-norm\"\r\nContent-Length: ${validSrs.size}\r\nConnection: close\r\n\r\n"
                                    out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                                    out.write(validSrs)
                                }
                            }
                            target.endsWith("hagezi-fake.srs") -> {
                                // Corrupt non-SRS payload must be rejected
                                val body = "NOT_AN_SRS_HTML".toByteArray(Charsets.UTF_8)
                                val hdr = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                                out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                                out.write(body)
                            }
                            else -> {
                                if (ifNoneMatch == "\"etag-ok\"") {
                                    sawIfNoneMatch.incrementAndGet()
                                    val resp = "HTTP/1.1 304 Not Modified\r\nConnection: close\r\n\r\n"
                                    out.write(resp.toByteArray(Charsets.ISO_8859_1))
                                } else {
                                    val hdr = "HTTP/1.1 200 OK\r\nETag: \"etag-ok\"\r\nContent-Length: ${validSrs.size}\r\nConnection: close\r\n\r\n"
                                    out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                                    out.write(validSrs)
                                }
                            }
                        }
                        out.flush()
                    }
                }.start()
            }
        }
        proxyThread.isDaemon = true
        proxyThread.start()

        try {
            val mgr = AdblockRuleSetManager(
                rootDir = tempDir,
                primaryBaseUrl = "http://127.0.0.1:9/primary/",
                fallbackBaseUrl = "http://127.0.0.1:9/fallback/"
            )

            // Before download: empty snapshot, fail-safe, needsAutoUpdate=true
            val emptySnap = mgr.resolveAvailable(dualLayerPro = false, manufacturer = "Google")
            assertEquals(0, emptySnap.loadedCount)
            assertFalse(emptySnap.hasAnyBlockingRules)
            assertTrue(mgr.needsAutoUpdate(dualLayerPro = false, manufacturer = "Google"))

            // First update via authenticated proxy
            val res1 = mgr.updateAll(
                dualLayerPro = false,
                localProxyPort = proxySocket.localPort,
                proxyUsername = "st-u",
                proxyPassword = "st-p",
                manufacturer = "Google"
            )
            val expectedAuth = "Basic " + Base64.getEncoder().encodeToString("st-u:st-p".toByteArray(Charsets.UTF_8))
            assertEquals(expectedAuth, receivedAuth.get())
            assertTrue(fallbackHits.get() >= 1)
            assertEquals(5, res1.downloadedCount)
            assertEquals(1, res1.failedCount) // hagezi-fake.srs had invalid magic
            assertTrue(res1.anyChanged)

            val snap1 = mgr.resolveAvailable(dualLayerPro = false, manufacturer = "Google")
            assertEquals(5, snap1.loadedCount)
            assertTrue(snap1.hasAnyBlockingRules)
            assertTrue(snap1.hasDohRuleSet)
            assertFalse(File(tempDir, "rulesets/hagezi-fake.srs").exists())

            // Second update: valid files return 304 Not Modified via If-None-Match
            val res2 = mgr.updateAll(
                dualLayerPro = false,
                localProxyPort = proxySocket.localPort,
                proxyUsername = "st-u",
                proxyPassword = "st-p",
                manufacturer = "Google"
            )
            assertEquals(0, res2.downloadedCount)
            assertEquals(5, res2.unchangedCount)
            assertFalse(res2.anyChanged)
            assertTrue(sawIfNoneMatch.get() >= 5)
        } finally {
            runCatching { proxySocket.close() }
            tempDir.deleteRecursively()
        }
    }
}
