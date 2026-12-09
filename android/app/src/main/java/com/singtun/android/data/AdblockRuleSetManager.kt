package com.singtun.android.data

import android.os.Build
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant

enum class RuleSetRole {
    BLOCK,
    DOH_BLOCK
}

data class RuleSetSpec(
    val tag: String,
    val fileName: String,
    val role: RuleSetRole
)

data class LocalRuleSetEntry(
    val tag: String,
    val path: String,
    val role: RuleSetRole
)

data class LocalRuleSetSnapshot(
    val entries: List<LocalRuleSetEntry>,
    val totalExpectedCount: Int,
    val lastUpdatedAtSec: Long?
) {
    val loadedCount: Int
        get() = entries.size

    val hasAnyBlockingRules: Boolean
        get() = entries.any { it.role == RuleSetRole.BLOCK }

    val hasDohRuleSet: Boolean
        get() = entries.any { it.role == RuleSetRole.DOH_BLOCK }
}

data class RuleSetUpdateResult(
    val downloadedCount: Int,
    val unchangedCount: Int,
    val failedCount: Int,
    val totalDesired: Int,
    val anyChanged: Boolean,
    val lastUpdatedAtSec: Long?
)

class AdblockRuleSetManager(
    private val rootDir: File,
    private val primaryBaseUrl: String = CDN_BASE_URL,
    private val fallbackBaseUrl: String = RAW_BASE_URL
) {
    companion object {
        const val CDN_BASE_URL = "https://cdn.jsdelivr.net/gh/razaxq/dns-blocklists-sing-box@rule-set/"
        const val RAW_BASE_URL = "https://raw.githubusercontent.com/razaxq/dns-blocklists-sing-box/rule-set/"
        const val MAX_SRS_BYTES = 3 * 1024 * 1024 // Hard < 3 MB cap per .srs file (OOM protection)
        const val AUTO_UPDATE_INTERVAL_SEC = 24L * 60L * 60L
        private const val CONNECT_TIMEOUT_MS = 12_000
        private const val READ_TIMEOUT_MS = 20_000
        private const val TAG_CORE = "ads-core"
        const val TAG_DOH = "ads-doh"

        fun oemTrackerFileName(manufacturer: String? = Build.MANUFACTURER): String? {
            val m = manufacturer.orEmpty().trim().lowercase()
            if (m.isEmpty()) return null
            return when {
                "xiaomi" in m || "redmi" in m || "poco" in m -> "hagezi-tracker-xiaomi.srs"
                "samsung" in m -> "hagezi-tracker-samsung.srs"
                "huawei" in m || "honor" in m -> "hagezi-tracker-huawei.srs"
                "oppo" in m || "realme" in m || "oneplus" in m -> "hagezi-tracker-oppo-realme.srs"
                else -> null
            }
        }

        fun desiredSpecs(
            dualLayerPro: Boolean,
            manufacturer: String? = Build.MANUFACTURER
        ): List<RuleSetSpec> = buildList {
            if (dualLayerPro) {
                add(RuleSetSpec(TAG_CORE, "hagezi-pro.srs", RuleSetRole.BLOCK))
                add(RuleSetSpec("ads-mobile-aw", "aw-avenue-ads.srs", RuleSetRole.BLOCK))
                add(RuleSetSpec("ads-mobile-adaway", "adaway.srs", RuleSetRole.BLOCK))
            } else {
                add(RuleSetSpec(TAG_CORE, "hagezi-normal.srs", RuleSetRole.BLOCK))
            }
            add(RuleSetSpec("ads-tr", "tur-turkish-ad-hosts.srs", RuleSetRole.BLOCK))
            add(RuleSetSpec(TAG_DOH, "hagezi-doh.srs", RuleSetRole.DOH_BLOCK))
            add(RuleSetSpec("ads-badware", "hagezi-badware-hoster.srs", RuleSetRole.BLOCK))
            add(RuleSetSpec("ads-fake", "hagezi-fake.srs", RuleSetRole.BLOCK))
            add(RuleSetSpec("ads-tracker-tiktok", "hagezi-tracker-tiktok.srs", RuleSetRole.BLOCK))
            oemTrackerFileName(manufacturer)?.let { oemFile ->
                add(RuleSetSpec("ads-tracker-oem", oemFile, RuleSetRole.BLOCK))
            }
        }

        private fun allKnownFileNames(manufacturer: String?): Set<String> =
            (desiredSpecs(dualLayerPro = false, manufacturer = manufacturer) +
                desiredSpecs(dualLayerPro = true, manufacturer = manufacturer))
                .map { it.fileName }
                .toSet()

        fun isValidSrsBytes(bytes: ByteArray): Boolean {
            if (bytes.size < 4 || bytes.size >= MAX_SRS_BYTES) return false
            return bytes[0] == 'S'.code.toByte() &&
                bytes[1] == 'R'.code.toByte() &&
                bytes[2] == 'S'.code.toByte()
        }

        fun isValidSrsFile(file: File): Boolean {
            if (!file.isFile) return false
            val len = file.length()
            if (len < 4L || len >= MAX_SRS_BYTES.toLong()) return false
            return runCatching {
                val header = ByteArray(3)
                file.inputStream().use { input ->
                    val read = input.read(header)
                    read == 3 &&
                        header[0] == 'S'.code.toByte() &&
                        header[1] == 'R'.code.toByte() &&
                        header[2] == 'S'.code.toByte()
                }
            }.getOrDefault(false)
        }
    }

    private data class RuleSetMeta(
        val etags: MutableMap<String, String> = mutableMapOf(),
        var lastUpdatedAtSec: Long? = null
    )

    private val rulesetsDir = File(rootDir, "rulesets")
    private val metaFile = File(rulesetsDir, "rulesets_meta.json")
    private val ioLock = Any()

    private fun cleanupObsoleteFilesLocked(manufacturer: String?) {
        if (!rulesetsDir.isDirectory) return
        val known = allKnownFileNames(manufacturer)
        val existing = rulesetsDir.listFiles().orEmpty()
        var removedAny = false
        for (f in existing) {
            if (f.isFile && f.name.endsWith(".srs") && f.name !in known) {
                if (runCatching { f.delete() }.getOrDefault(false)) {
                    removedAny = true
                }
            }
        }
        if (removedAny && metaFile.isFile) {
            val meta = loadMetaLocked()
            val before = meta.etags.size
            meta.etags.keys.retainAll(known)
            if (meta.etags.size != before) {
                saveMetaLocked(meta)
            }
        }
    }

    fun cleanupObsoleteFiles(manufacturer: String? = Build.MANUFACTURER) = synchronized(ioLock) {
        cleanupObsoleteFilesLocked(manufacturer)
    }

    fun resolveAvailable(
        dualLayerPro: Boolean,
        manufacturer: String? = Build.MANUFACTURER
    ): LocalRuleSetSnapshot = synchronized(ioLock) {
        cleanupObsoleteFilesLocked(manufacturer)
        val specs = desiredSpecs(dualLayerPro, manufacturer)
        val available = specs.mapNotNull { spec ->
            val file = File(rulesetsDir, spec.fileName)
            if (isValidSrsFile(file)) {
                LocalRuleSetEntry(
                    tag = spec.tag,
                    path = file.absolutePath,
                    role = spec.role
                )
            } else {
                null
            }
        }
        val meta = loadMetaLocked()
        LocalRuleSetSnapshot(
            entries = available,
            totalExpectedCount = specs.size,
            lastUpdatedAtSec = meta.lastUpdatedAtSec
        )
    }

    fun needsAutoUpdate(
        dualLayerPro: Boolean,
        nowSec: Long = Instant.now().epochSecond,
        manufacturer: String? = Build.MANUFACTURER
    ): Boolean {
        val snap = resolveAvailable(dualLayerPro, manufacturer)
        if (snap.loadedCount < snap.totalExpectedCount) return true
        val last = snap.lastUpdatedAtSec ?: return true
        return (nowSec - last) >= AUTO_UPDATE_INTERVAL_SEC
    }

    fun updateAll(
        dualLayerPro: Boolean,
        localProxyPort: Int,
        proxyUsername: String? = null,
        proxyPassword: String? = null,
        manufacturer: String? = Build.MANUFACTURER
    ): RuleSetUpdateResult {
        require(localProxyPort > 0) { "Kural seti güncellemesi yalnızca aktif VPN tüneli üzerinden yapılabilir." }
        if (!rulesetsDir.exists()) rulesetsDir.mkdirs()

        val specs = desiredSpecs(dualLayerPro, manufacturer)
        val meta = synchronized(ioLock) {
            cleanupObsoleteFilesLocked(manufacturer)
            loadMetaLocked()
        }

        var downloaded = 0
        var unchanged = 0
        var failed = 0

        LocalProxyHttp.withProxyAuth(localProxyPort, proxyUsername, proxyPassword) { proxy, authHeader ->
            for (spec in specs) {
                val targetFile = File(rulesetsDir, spec.fileName)
                val existingValid = isValidSrsFile(targetFile)
                val existingEtag = if (existingValid) meta.etags[spec.fileName] else null

                val outcome = downloadWithFallback(
                    fileName = spec.fileName,
                    etag = existingEtag,
                    proxy = proxy,
                    authHeader = authHeader
                )
                when (outcome) {
                    is DownloadOutcome.NotModified -> {
                        unchanged++
                    }
                    is DownloadOutcome.Downloaded -> {
                        synchronized(ioLock) {
                            writeAtomicSynced(targetFile, outcome.bytes)
                            if (!outcome.etag.isNullOrBlank()) {
                                meta.etags[spec.fileName] = outcome.etag
                            }
                        }
                        downloaded++
                    }
                    DownloadOutcome.Failed -> {
                        failed++
                    }
                }
            }
        }

        val nowSec = Instant.now().epochSecond
        val savedUpdatedAt = synchronized(ioLock) {
            if (downloaded > 0 || (unchanged > 0 && failed == 0)) {
                meta.lastUpdatedAtSec = nowSec
            }
            saveMetaLocked(meta)
            meta.lastUpdatedAtSec
        }

        return RuleSetUpdateResult(
            downloadedCount = downloaded,
            unchangedCount = unchanged,
            failedCount = failed,
            totalDesired = specs.size,
            anyChanged = downloaded > 0,
            lastUpdatedAtSec = savedUpdatedAt
        )
    }

    private sealed interface DownloadOutcome {
        data class Downloaded(val bytes: ByteArray, val etag: String?) : DownloadOutcome
        data object NotModified : DownloadOutcome
        data object Failed : DownloadOutcome
    }

    private fun downloadWithFallback(
        fileName: String,
        etag: String?,
        proxy: java.net.Proxy,
        authHeader: String?
    ): DownloadOutcome {
        val primary = tryDownloadUrl("$primaryBaseUrl$fileName", etag, proxy, authHeader)
        if (primary !is DownloadOutcome.Failed) return primary
        if (fallbackBaseUrl.isBlank() || fallbackBaseUrl == primaryBaseUrl) return primary
        return tryDownloadUrl("$fallbackBaseUrl$fileName", etag, proxy, authHeader)
    }

    private fun tryDownloadUrl(
        urlStr: String,
        etag: String?,
        proxy: java.net.Proxy,
        authHeader: String?
    ): DownloadOutcome {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(urlStr)
            connection = (url.openConnection(proxy) as HttpURLConnection).apply {
                instanceFollowRedirects = true
                useCaches = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "SingTun-Android/1.0")
                setRequestProperty("Connection", "close")
                if (!etag.isNullOrBlank()) {
                    setRequestProperty("If-None-Match", etag)
                }
                LocalProxyHttp.applyAuthHeader(this, authHeader)
            }

            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                return DownloadOutcome.NotModified
            }
            if (code !in 200..299) {
                runCatching { connection.errorStream?.close() }
                return DownloadOutcome.Failed
            }

            val contentLen = connection.contentLengthLong
            if (contentLen >= MAX_SRS_BYTES.toLong()) {
                return DownloadOutcome.Failed
            }

            val bytes = connection.inputStream.use { readLimitedBytes(it) } ?: return DownloadOutcome.Failed
            if (!isValidSrsBytes(bytes)) {
                return DownloadOutcome.Failed
            }
            val newEtag = connection.getHeaderField("ETag")?.trim()
            DownloadOutcome.Downloaded(bytes, newEtag)
        } catch (_: Exception) {
            DownloadOutcome.Failed
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun readLimitedBytes(stream: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16_384)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total >= MAX_SRS_BYTES) {
                return null
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun writeSynced(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { fos ->
            fos.write(bytes)
            fos.flush()
            runCatching { fos.fd.sync() }
        }
    }

    private fun writeAtomicSynced(target: File, bytes: ByteArray) {
        if (!rulesetsDir.exists()) rulesetsDir.mkdirs()
        val tmp = File(rulesetsDir, "${target.name}.${Thread.currentThread().id}.tmp")
        try {
            writeSynced(tmp, bytes)
            if (!tmp.renameTo(target)) {
                writeSynced(target, bytes)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun loadMetaLocked(): RuleSetMeta {
        if (!metaFile.isFile) return RuleSetMeta()
        return runCatching {
            val obj = JSONObject(metaFile.readText(Charsets.UTF_8))
            val updated = if (obj.has("last_updated_at_sec") && !obj.isNull("last_updated_at_sec")) {
                obj.optLong("last_updated_at_sec")
            } else {
                null
            }
            val etags = mutableMapOf<String, String>()
            val etagObj = obj.optJSONObject("etags")
            if (etagObj != null) {
                val keys = etagObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = etagObj.optString(k, "")
                    if (v.isNotBlank()) etags[k] = v
                }
            }
            RuleSetMeta(etags = etags, lastUpdatedAtSec = updated)
        }.getOrDefault(RuleSetMeta())
    }

    private fun saveMetaLocked(meta: RuleSetMeta) {
        val obj = JSONObject().apply {
            put("last_updated_at_sec", meta.lastUpdatedAtSec ?: JSONObject.NULL)
            val etagsObj = JSONObject()
            meta.etags.forEach { (k, v) -> etagsObj.put(k, v) }
            put("etags", etagsObj)
        }
        writeAtomicSynced(metaFile, obj.toString(2).toByteArray(Charsets.UTF_8))
    }
}
