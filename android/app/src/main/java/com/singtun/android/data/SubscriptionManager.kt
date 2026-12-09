package com.singtun.android.data

import com.singtun.android.model.ProxyProfile
import com.singtun.android.parser.ShareLinkException
import com.singtun.android.parser.ShareLinkParser
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.Locale

class SubscriptionFetchException(message: String) : RuntimeException(message)

data class SubscriptionUserInfo(
    val uploadBytes: Long? = null,
    val downloadBytes: Long? = null,
    val usedBytes: Long? = null,
    val totalBytes: Long? = null,
    val expireSec: Long? = null,
    val serverResetDay: Int? = null
)

data class RenewalStatus(
    val effectiveDay: Int?,
    val daysLeft: Long?,
    val source: String,
    val label: String
)

data class SubscriptionFetchResult(
    val url: String,
    val profiles: List<ProxyProfile>,
    val skippedCount: Int,
    val userInfo: SubscriptionUserInfo,
    val updatedAtSec: Long
)

object SubscriptionManager {
    private const val MAX_REDIRECTS = 5
    private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
    const val MAX_PROFILES = 500
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 15_000
    private val keyValRegex = Regex("""([a-zA-Z0-9_-]+)\s*=\s*(-?\d+)""")
    private val dateFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy", Locale.US)

    fun isSubscriptionUrl(value: String): Boolean {
        val cleaned = value.trim()
        if (cleaned.isEmpty()) return false
        val lower = cleaned.lowercase(Locale.US)
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        return try {
            !URI(cleaned).host.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }

    fun parseUserInfoHeader(header: String?): SubscriptionUserInfo {
        if (header.isNullOrBlank()) return SubscriptionUserInfo()
        val rawMap = mutableMapOf<String, Long>()
        keyValRegex.findAll(header).forEach { match ->
            val key = match.groupValues[1].trim().lowercase(Locale.US)
            val parsed = match.groupValues[2].toLongOrNull() ?: return@forEach
            rawMap[key] = parsed.coerceAtLeast(0L)
        }

        val up = rawMap["upload"]
        val down = rawMap["download"]
        val used = if (up != null || down != null) (up ?: 0L) + (down ?: 0L) else null
        val total = rawMap["total"]
        val rawExpire = rawMap["expire"]
            ?.takeIf { it > 0L }
            ?.let { ts -> if (ts > 10_000_000_000L) ts / 1000L else ts }

        var serverDay: Int? = null
        if (rawExpire != null) {
            runCatching {
                val expDate = Instant.ofEpochSecond(rawExpire).atZone(ZoneId.systemDefault()).toLocalDate()
                serverDay = expDate.dayOfMonth
            }
        }
        for (key in listOf("reset_day", "resetday", "reset-day")) {
            val candidate = rawMap[key]?.takeIf { it in 1L..31L }?.toInt()
            if (candidate != null) {
                serverDay = candidate
                break
            }
        }

        return SubscriptionUserInfo(
            uploadBytes = up,
            downloadBytes = down,
            usedBytes = used,
            totalBytes = total,
            expireSec = rawExpire,
            serverResetDay = serverDay
        )
    }

    fun decodeSubscriptionPayload(rawText: String): List<String> {
        val cleaned = rawText.trim().trimStart('\uFEFF')
        if (cleaned.isEmpty()) return emptyList()

        val direct = extractUriLines(cleaned)
        if (direct.isNotEmpty()) return direct

        val compact = cleaned.replace(Regex("""\s+"""), "")
        val padded = compact + "=".repeat((4 - compact.length % 4) % 4)
        for (decoder in listOf(Base64.getDecoder(), Base64.getUrlDecoder())) {
            try {
                val decoded = String(decoder.decode(padded), Charsets.UTF_8)
                val lines = extractUriLines(decoded)
                if (lines.isNotEmpty()) return lines
            } catch (_: Exception) {
            }
        }
        return emptyList()
    }

    private fun extractUriLines(text: String): List<String> =
        text.lineSequence()
            .map { it.trim().trimStart('\uFEFF').trim() }
            .filter { line ->
                val lower = line.lowercase(Locale.US)
                lower.startsWith("vless://") || lower.startsWith("vmess://")
            }
            .toList()

    fun formatBytes(bytes: Long?): String {
        if (bytes == null) return "—"
        val v = bytes.coerceAtLeast(0L)
        if (v < 1024L) return "$v B"
        if (v < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", v / 1024.0)
        if (v < 1024L * 1024L * 1024L) return String.format(Locale.US, "%.1f MB", v / (1024.0 * 1024.0))
        return String.format(Locale.US, "%.2f GB", v / (1024.0 * 1024.0 * 1024.0))
    }

    private fun nextMonthlyResetDate(resetDay: Int, today: LocalDate): LocalDate {
        val currentMonthLen = YearMonth.of(today.year, today.month).lengthOfMonth()
        val clampedThis = resetDay.coerceAtMost(currentMonthLen)
        if (today.dayOfMonth <= clampedThis) {
            return today.withDayOfMonth(clampedThis)
        }
        val nextMonth = today.plusMonths(1)
        val nextMonthLen = YearMonth.of(nextMonth.year, nextMonth.month).lengthOfMonth()
        return nextMonth.withDayOfMonth(resetDay.coerceAtMost(nextMonthLen))
    }

    fun computeRenewalStatus(
        expireSec: Long?,
        manualResetDay: Int?,
        today: LocalDate = LocalDate.now(),
        serverResetDay: Int? = null
    ): RenewalStatus {
        if (manualResetDay != null && manualResetDay in 1..31) {
            val nextDate = nextMonthlyResetDate(manualResetDay, today)
            val daysLeft = ChronoUnit.DAYS.between(today, nextDate).coerceAtLeast(0L)
            val label = if (daysLeft == 0L) {
                "Bugün yenilenir (Ayın $manualResetDay'i)"
            } else {
                "Ayın $manualResetDay'inde yenilenir · $daysLeft gün kaldı"
            }
            return RenewalStatus(
                effectiveDay = manualResetDay,
                daysLeft = daysLeft,
                source = "manual",
                label = label
            )
        }

        val normalizedExpire = expireSec?.takeIf { it > 0L }
            ?.let { ts -> if (ts > 10_000_000_000L) ts / 1000L else ts }
        val validServerDay = serverResetDay?.takeIf { it in 1..31 }

        if (normalizedExpire != null) {
            try {
                val expDate = Instant.ofEpochSecond(normalizedExpire)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                if (validServerDay != null && validServerDay != expDate.dayOfMonth) {
                    val nextDate = nextMonthlyResetDate(validServerDay, today)
                    val daysLeft = ChronoUnit.DAYS.between(today, nextDate).coerceAtLeast(0L)
                    val label = if (daysLeft == 0L) {
                        "Bugün yenilenir (Ayın $validServerDay'i)"
                    } else {
                        "Ayın $validServerDay'inde yenilenir · $daysLeft gün kaldı"
                    }
                    return RenewalStatus(
                        effectiveDay = validServerDay,
                        daysLeft = daysLeft,
                        source = "server",
                        label = label
                    )
                }
                if (expDate.isBefore(today)) {
                    return RenewalStatus(
                        effectiveDay = expDate.dayOfMonth,
                        daysLeft = 0L,
                        source = "server",
                        label = "Süresi doldu (${expDate.format(dateFormatter)})"
                    )
                }
                val daysLeft = ChronoUnit.DAYS.between(today, expDate).coerceAtLeast(0L)
                val label = if (daysLeft == 0L) {
                    "Bugün yenilenir (${expDate.format(dateFormatter)})"
                } else {
                    "Yenilenme: ${expDate.format(dateFormatter)} · $daysLeft gün kaldı"
                }
                return RenewalStatus(
                    effectiveDay = expDate.dayOfMonth,
                    daysLeft = daysLeft,
                    source = "server",
                    label = label
                )
            } catch (_: Exception) {
            }
        }

        if (validServerDay != null) {
            val nextDate = nextMonthlyResetDate(validServerDay, today)
            val daysLeft = ChronoUnit.DAYS.between(today, nextDate).coerceAtLeast(0L)
            val label = if (daysLeft == 0L) {
                "Bugün yenilenir (Ayın $validServerDay'i)"
            } else {
                "Ayın $validServerDay'inde yenilenir · $daysLeft gün kaldı"
            }
            return RenewalStatus(
                effectiveDay = validServerDay,
                daysLeft = daysLeft,
                source = "server",
                label = label
            )
        }

        return RenewalStatus(
            effectiveDay = null,
            daysLeft = null,
            source = "unset",
            label = "Yenileme günü seçin (1–31)"
        )
    }

    private fun readLimitedUtf8(stream: java.io.InputStream): String {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > MAX_RESPONSE_BYTES) {
                throw SubscriptionFetchException("Abonelik yanıtı çok büyük.")
            }
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    internal fun resolveAndValidateRedirect(currentUrl: URL, location: String): URL {
        val nextUrl = URL(currentUrl, location)
        if (!isSubscriptionUrl(nextUrl.toString())) {
            throw SubscriptionFetchException("Desteklenmeyen yönlendirme protokolü: ${nextUrl.protocol}")
        }
        if (currentUrl.protocol.equals("https", ignoreCase = true) &&
            nextUrl.protocol.equals("http", ignoreCase = true)
        ) {
            throw SubscriptionFetchException("Güvenlik nedeniyle HTTPS bağlantısından HTTP yönlendirmesi reddedildi.")
        }
        return nextUrl
    }

    fun fetch(
        urlStr: String,
        localProxyPort: Int? = null,
        proxyUsername: String? = null,
        proxyPassword: String? = null
    ): SubscriptionFetchResult {
        val cleaned = urlStr.trim()
        if (!isSubscriptionUrl(cleaned)) {
            throw SubscriptionFetchException("Geçersiz abonelik bağlantısı (http:// veya https:// olmalı).")
        }

        var currentUrl = try {
            URL(cleaned)
        } catch (ex: Exception) {
            throw SubscriptionFetchException("Abonelik bağlantısı açılamadı: ${ex.message}")
        }

        return LocalProxyHttp.withProxyAuth(localProxyPort, proxyUsername, proxyPassword) { proxy, proxyAuthHeader ->
            for (hop in 0..MAX_REDIRECTS) {
                val connection = try {
                    (currentUrl.openConnection(proxy) as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        useCaches = false
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = READ_TIMEOUT_MS
                        requestMethod = "GET"
                        setRequestProperty("User-Agent", "SingTun-Android/1.0")
                        setRequestProperty("Connection", "close")
                        LocalProxyHttp.applyAuthHeader(this, proxyAuthHeader)
                    }
                } catch (ex: Exception) {
                    throw SubscriptionFetchException("Abonelik bağlantısı açılamadı: ${ex.message}")
                }

                try {
                    val code = connection.responseCode
                    if (code in setOf(301, 302, 303, 307, 308)) {
                        val location = connection.headerFields.entries
                            .firstOrNull { (k, _) -> k != null && k.equals("location", ignoreCase = true) }
                            ?.value
                            ?.firstOrNull { !it.isNullOrBlank() }
                            ?.trim()
                        runCatching { connection.inputStream?.close() }
                        runCatching { connection.errorStream?.close() }
                        if (location.isNullOrEmpty()) {
                            throw SubscriptionFetchException("Abonelik yönlendirmesi geçersiz (HTTP $code).")
                        }
                        if (hop == MAX_REDIRECTS) {
                            throw SubscriptionFetchException("Çok fazla yönlendirme (HTTP $code).")
                        }
                        currentUrl = resolveAndValidateRedirect(currentUrl, location)
                        continue
                    }

                    if (code !in 200..299) {
                        runCatching { connection.errorStream?.close() }
                        throw SubscriptionFetchException("Abonelik sunucusu HTTP $code döndürdü.")
                    }

                    val bodyText = connection.inputStream.use { readLimitedUtf8(it) }
                    val lines = decodeSubscriptionPayload(bodyText)
                    if (lines.isEmpty()) {
                        throw SubscriptionFetchException("Abonelik yanıtında vless:// veya vmess:// profili bulunamadı.")
                    }

                    val parsed = mutableListOf<ProxyProfile>()
                    var skipped = 0
                    for (line in lines) {
                        if (parsed.size >= MAX_PROFILES) {
                            skipped++
                            continue
                        }
                        try {
                            parsed.add(ShareLinkParser.parse(line).copy(subscriptionUrl = cleaned))
                        } catch (_: ShareLinkException) {
                            skipped++
                        }
                    }
                    if (parsed.isEmpty()) {
                        throw SubscriptionFetchException("Abonelik içindeki bağlantılar SingTun tarafından desteklenmiyor.")
                    }

                    val userinfoHeader = connection.headerFields.entries
                        .firstOrNull { (k, _) -> k != null && k.equals("subscription-userinfo", ignoreCase = true) }
                        ?.value
                        ?.firstOrNull { !it.isNullOrBlank() }

                    return@withProxyAuth SubscriptionFetchResult(
                        url = cleaned,
                        profiles = parsed,
                        skippedCount = skipped,
                        userInfo = parseUserInfoHeader(userinfoHeader),
                        updatedAtSec = Instant.now().epochSecond
                    )
                } catch (ex: SubscriptionFetchException) {
                    throw ex
                } catch (ex: Exception) {
                    throw SubscriptionFetchException("Abonelik okunamadı: ${ex.message}")
                } finally {
                    connection.disconnect()
                }
            }
            throw SubscriptionFetchException("Çok fazla yönlendirme.")
        }
    }
}
