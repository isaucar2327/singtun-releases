package com.singtun.android.data

import com.singtun.android.model.ProxyProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ProfileRepositoryTest {

    @Test
    fun saveLoadAndRecoverFromCorruptJson() {
        val tempDir = Files.createTempDirectory("singtun_repo_").toFile()
        try {
            val repo = ProfileRepository(tempDir)
            assertTrue(repo.loadProfiles().isEmpty())
            val defaults = repo.loadSettings()
            assertTrue(defaults.blockIpv6)
            assertFalse(defaults.blockAds)
            assertFalse(defaults.adblockDualLayerDns)
            assertTrue(defaults.adblockWhitelistDomains.isEmpty())
            assertEquals(ProfileRepository.DEFAULT_ADBLOCK_BYPASS_PACKAGES, defaults.adblockBypassPackages)
            assertNull(defaults.activeProfileId)
            assertEquals("", defaults.subscriptionUrl)

            val profile = ProxyProfile(
                id = "id-1",
                name = "WA-Android",
                protocol = "vless",
                server = "203.0.113.10",
                port = 443,
                uuid = "11111111-2222-3333-4444-555555555555",
                sni = "g.whatsapp.net",
                subscriptionUrl = "http://203.0.113.10:2096/sub/abc"
            )
            repo.saveProfiles(listOf(profile))
            repo.saveSettings(
                AppSettings(
                    blockIpv6 = false,
                    blockAds = true,
                    adblockDualLayerDns = true,
                    adblockWhitelistDomains = listOf("garanti.com.tr"),
                    adblockBypassPackages = listOf("com.whatsapp", "com.garanti.cepsubesi"),
                    activeProfileId = "id-1",
                    subscriptionUrl = "http://203.0.113.10:2096/sub/abc",
                    subscriptionUsedBytes = 5_000_000_000L,
                    subscriptionResetDay = 27
                )
            )

            val reloaded = ProfileRepository(tempDir)
            assertEquals(listOf(profile), reloaded.loadProfiles())
            val loadedSettings = reloaded.loadSettings()
            assertFalse(loadedSettings.blockIpv6)
            assertTrue(loadedSettings.blockAds)
            assertTrue(loadedSettings.adblockDualLayerDns)
            assertEquals(listOf("garanti.com.tr"), loadedSettings.adblockWhitelistDomains)
            assertEquals(listOf("com.whatsapp", "com.garanti.cepsubesi"), loadedSettings.adblockBypassPackages)
            assertEquals("id-1", loadedSettings.activeProfileId)
            assertEquals("http://203.0.113.10:2096/sub/abc", loadedSettings.subscriptionUrl)
            assertEquals(5_000_000_000L, loadedSettings.subscriptionUsedBytes)
            assertEquals(27, loadedSettings.subscriptionResetDay)

            // Corrupt primary recovers cleanly from .bak backup
            tempDir.resolve("profiles.json").writeText("{broken")
            tempDir.resolve("settings.json").writeText("[]")
            assertEquals(listOf(profile), reloaded.loadProfiles())
            assertFalse(reloaded.loadSettings().blockIpv6)
            assertEquals("id-1", reloaded.loadSettings().activeProfileId)

            // Corrupt both primary and .bak falls back safely to defaults
            tempDir.resolve("profiles.json.bak").writeText("{broken")
            tempDir.resolve("settings.json.bak").writeText("[]")
            assertTrue(reloaded.loadProfiles().isEmpty())
            assertTrue(reloaded.loadSettings().blockIpv6)

            // Null JSON string fields should not become literal "null"
            tempDir.resolve("profiles.json.bak").delete()
            tempDir.resolve("profiles.json").writeText(
                """[{"id":"p2","name":"NullSafe","protocol":"vless","server":"203.0.113.1","port":443,"uuid":"u1","sni":null,"host":null,"fp":null,"shortId":null}]"""
            )
            val nullSafe = reloaded.loadProfiles().single()
            assertEquals("", nullSafe.sni)
            assertEquals("", nullSafe.host)
            assertEquals("", nullSafe.shortId)

            // Legacy settings.json containing removed adblock_strict_mode key loads cleanly without crashing
            tempDir.resolve("settings.json.bak").delete()
            tempDir.resolve("settings.json").writeText(
                """{"block_ipv6":true,"block_ads":true,"adblock_strict_mode":true,"adblock_dual_layer_dns":false}"""
            )
            val legacyLoaded = reloaded.loadSettings()
            assertTrue(legacyLoaded.blockAds)
            assertFalse(legacyLoaded.adblockDualLayerDns)

            // Atomic updateSettings
            reloaded.saveSettings(AppSettings(blockIpv6 = true, blockAds = false))
            val updated = reloaded.updateSettings { it.copy(blockAds = true, subscriptionResetDay = 5) }
            assertTrue(updated.blockIpv6)
            assertTrue(updated.blockAds)
            assertEquals(5, reloaded.loadSettings().subscriptionResetDay)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
