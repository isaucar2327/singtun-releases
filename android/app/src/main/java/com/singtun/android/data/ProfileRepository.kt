package com.singtun.android.data

import com.singtun.android.model.ProxyProfile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

data class AppSettings(
    val blockIpv6: Boolean = true,
    val blockAds: Boolean = false,
    val adblockDualLayerDns: Boolean = false,
    val adblockWhitelistDomains: List<String> = emptyList(),
    val adblockBypassPackages: List<String> = ProfileRepository.DEFAULT_ADBLOCK_BYPASS_PACKAGES,
    val activeProfileId: String? = null,
    val subscriptionUrl: String = "",
    val subscriptionUsedBytes: Long? = null,
    val subscriptionTotalBytes: Long? = null,
    val subscriptionExpireSec: Long? = null,
    val subscriptionServerResetDay: Int? = null,
    val subscriptionResetDay: Int? = null,
    val subscriptionUpdatedAtSec: Long? = null
)

class ProfileRepository(private val rootDir: File) {
    companion object {
        val DEFAULT_ADBLOCK_BYPASS_PACKAGES = listOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "tr.gov.turkiye.edevlet.kapisi"
        )
    }
    private val profilesFile = File(rootDir, "profiles.json")
    private val profilesBakFile = File(rootDir, "profiles.json.bak")
    private val settingsFile = File(rootDir, "settings.json")
    private val settingsBakFile = File(rootDir, "settings.json.bak")
    private val ioLock = Any()

    private fun writeSynced(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { fos ->
            fos.write(bytes)
            fos.flush()
            runCatching { fos.fd.sync() }
        }
    }

    private fun writeAtomic(target: File, bak: File, content: String) {
        if (!rootDir.exists()) rootDir.mkdirs()
        val bytes = content.toByteArray(Charsets.UTF_8)
        val tid = Thread.currentThread().id
        val tmp = File(rootDir, "${target.name}.$tid.tmp")
        val bakTmp = File(rootDir, "${bak.name}.$tid.tmp")
        try {
            writeSynced(tmp, bytes)
            if (!tmp.renameTo(target)) {
                writeSynced(target, bytes)
            }
            runCatching {
                writeSynced(bakTmp, bytes)
                if (!bakTmp.renameTo(bak)) {
                    writeSynced(bak, bytes)
                }
            }
        } finally {
            if (tmp.exists()) tmp.delete()
            if (bakTmp.exists()) bakTmp.delete()
        }
    }

    private fun parseProfilesFile(file: File): List<ProxyProfile>? {
        if (!file.exists()) return null
        return try {
            val arr = JSONArray(file.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    runCatching { profileFromJson(obj) }.getOrNull()?.let(::add)
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun loadProfiles(): List<ProxyProfile> = synchronized(ioLock) {
        parseProfilesFile(profilesFile)
            ?: parseProfilesFile(profilesBakFile)
            ?: emptyList()
    }

    fun saveProfiles(profiles: List<ProxyProfile>) = synchronized(ioLock) {
        val arr = JSONArray()
        profiles.forEach { arr.put(profileToJson(it)) }
        writeAtomic(profilesFile, profilesBakFile, arr.toString(2))
    }

    fun loadSettings(): AppSettings = synchronized(ioLock) {
        loadSettingsLocked()
    }

    fun saveSettings(settings: AppSettings) = synchronized(ioLock) {
        saveSettingsLocked(settings)
    }

    fun updateSettings(mutate: (AppSettings) -> AppSettings): AppSettings = synchronized(ioLock) {
        val next = mutate(loadSettingsLocked())
        saveSettingsLocked(next)
        next
    }

    private fun parseSettingsFile(file: File): AppSettings? {
        if (!file.exists()) return null
        return try {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val active = obj.optNonNullString("active_profile_id", "").ifBlank { null }
            fun optLongNullable(key: String): Long? =
                if (obj.has(key) && !obj.isNull(key)) obj.optLong(key) else null
            fun optIntNullable(key: String): Int? =
                if (obj.has(key) && !obj.isNull(key)) obj.optInt(key) else null
            fun optStringList(key: String, default: List<String>): List<String> {
                if (!obj.has(key) || obj.isNull(key)) return default
                val arr = obj.optJSONArray(key) ?: return default
                return buildList {
                    for (i in 0 until arr.length()) {
                        val item = arr.optString(i, "").trim()
                        if (item.isNotEmpty() && item !in this) add(item)
                    }
                }
            }
            AppSettings(
                blockIpv6 = obj.optBoolean("block_ipv6", true),
                blockAds = obj.optBoolean("block_ads", false),
                adblockDualLayerDns = obj.optBoolean("adblock_dual_layer_dns", false),
                adblockWhitelistDomains = optStringList("adblock_whitelist_domains", emptyList()),
                adblockBypassPackages = optStringList("adblock_bypass_packages", DEFAULT_ADBLOCK_BYPASS_PACKAGES),
                activeProfileId = active,
                subscriptionUrl = obj.optNonNullString("subscription_url", ""),
                subscriptionUsedBytes = optLongNullable("subscription_used_bytes"),
                subscriptionTotalBytes = optLongNullable("subscription_total_bytes"),
                subscriptionExpireSec = optLongNullable("subscription_expire_sec"),
                subscriptionServerResetDay = optIntNullable("subscription_server_reset_day"),
                subscriptionResetDay = optIntNullable("subscription_reset_day"),
                subscriptionUpdatedAtSec = optLongNullable("subscription_updated_at_sec")
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun loadSettingsLocked(): AppSettings {
        return parseSettingsFile(settingsFile)
            ?: parseSettingsFile(settingsBakFile)
            ?: AppSettings()
    }

    private fun saveSettingsLocked(settings: AppSettings) {
        val obj = JSONObject().apply {
            put("block_ipv6", settings.blockIpv6)
            put("block_ads", settings.blockAds)
            put("adblock_dual_layer_dns", settings.adblockDualLayerDns)
            put("adblock_whitelist_domains", JSONArray(settings.adblockWhitelistDomains))
            put("adblock_bypass_packages", JSONArray(settings.adblockBypassPackages))
            put("active_profile_id", settings.activeProfileId ?: JSONObject.NULL)
            put("subscription_url", settings.subscriptionUrl)
            put("subscription_used_bytes", settings.subscriptionUsedBytes ?: JSONObject.NULL)
            put("subscription_total_bytes", settings.subscriptionTotalBytes ?: JSONObject.NULL)
            put("subscription_expire_sec", settings.subscriptionExpireSec ?: JSONObject.NULL)
            put("subscription_server_reset_day", settings.subscriptionServerResetDay ?: JSONObject.NULL)
            put("subscription_reset_day", settings.subscriptionResetDay ?: JSONObject.NULL)
            put("subscription_updated_at_sec", settings.subscriptionUpdatedAtSec ?: JSONObject.NULL)
        }
        writeAtomic(settingsFile, settingsBakFile, obj.toString(2))
    }

    private fun JSONObject.optNonNullString(key: String, default: String = ""): String =
        if (!has(key) || isNull(key)) default else optString(key, default)

    private fun profileToJson(p: ProxyProfile): JSONObject = JSONObject().apply {
        put("id", p.id)
        put("name", p.name)
        put("protocol", p.protocol)
        put("server", p.server)
        put("port", p.port)
        put("uuid", p.uuid)
        put("network", p.network)
        put("security", p.security)
        put("sni", p.sni)
        put("host", p.host)
        put("wsPath", p.wsPath)
        put("serviceName", p.serviceName)
        put("fingerprint", p.fingerprint)
        put("alpn", JSONArray(p.alpn))
        put("allowInsecure", p.allowInsecure)
        put("publicKey", p.publicKey)
        put("shortId", p.shortId)
        put("flow", p.flow)
        put("alterId", p.alterId)
        put("cipher", p.cipher)
        put("maxEarlyData", p.maxEarlyData)
        put("earlyDataHeaderName", p.earlyDataHeaderName)
        put("rawUri", p.rawUri)
        put("subscriptionUrl", p.subscriptionUrl)
    }

    private fun profileFromJson(obj: JSONObject): ProxyProfile {
        val alpnArr = obj.optJSONArray("alpn")
        val alpn = buildList {
            if (alpnArr != null) {
                for (i in 0 until alpnArr.length()) {
                    val v = alpnArr.optString(i, "")
                    if (v.isNotBlank()) add(v)
                }
            }
        }
        return ProxyProfile(
            id = obj.getString("id"),
            name = obj.getString("name"),
            protocol = obj.getString("protocol"),
            server = obj.getString("server"),
            port = obj.getInt("port"),
            uuid = obj.getString("uuid"),
            network = obj.optNonNullString("network", "tcp"),
            security = obj.optNonNullString("security", "none"),
            sni = obj.optNonNullString("sni", ""),
            host = obj.optNonNullString("host", ""),
            wsPath = obj.optNonNullString("wsPath", "/"),
            serviceName = obj.optNonNullString("serviceName", ""),
            fingerprint = obj.optNonNullString("fingerprint", ""),
            alpn = alpn,
            allowInsecure = obj.optBoolean("allowInsecure", false),
            publicKey = obj.optNonNullString("publicKey", ""),
            shortId = obj.optNonNullString("shortId", ""),
            flow = obj.optNonNullString("flow", ""),
            alterId = obj.optInt("alterId", 0),
            cipher = obj.optNonNullString("cipher", "auto"),
            maxEarlyData = obj.optInt("maxEarlyData", 0),
            earlyDataHeaderName = obj.optNonNullString("earlyDataHeaderName", ""),
            rawUri = obj.optNonNullString("rawUri", ""),
            subscriptionUrl = obj.optNonNullString("subscriptionUrl", "")
        )
    }
}
