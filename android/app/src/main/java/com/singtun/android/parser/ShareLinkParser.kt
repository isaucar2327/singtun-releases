package com.singtun.android.parser

import com.singtun.android.model.ProxyProfile
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Base64
import java.util.UUID

class ShareLinkException(message: String) : IllegalArgumentException(message)

object ShareLinkParser {
    private val supportedTransports = setOf("tcp", "ws", "grpc", "httpupgrade", "http")
    private val unsupportedTransports = setOf("xhttp", "splithttp", "kcp")

    fun parse(rawInput: String): ProxyProfile {
        val cleaned = rawInput.trim().trimStart('\uFEFF').trim()
        if (cleaned.isEmpty()) {
            throw ShareLinkException("Bağlantı metni boş.")
        }
        val candidate = extractCandidateUri(cleaned)
        val lower = candidate.lowercase()
        return when {
            lower.startsWith("vless://") -> parseVless(candidate)
            lower.startsWith("vmess://") -> parseVmess(candidate)
            else -> throw ShareLinkException("Yalnızca vless:// ve vmess:// bağlantıları destekleniyor.")
        }
    }

    private fun extractCandidateUri(raw: String): String {
        val lower = raw.lowercase()
        if (lower.startsWith("vless://") || lower.startsWith("vmess://")) {
            return raw
        }
        return raw.lineSequence()
            .map { it.trim().trimStart('\uFEFF').trim() }
            .firstOrNull { line ->
                val l = line.lowercase()
                l.startsWith("vless://") || l.startsWith("vmess://")
            } ?: raw
    }

    private fun validateTransport(rawType: String): String {
        val norm = rawType.trim().lowercase().ifEmpty { "tcp" }.let {
            if (it == "h2") "http" else it
        }
        if (norm in unsupportedTransports) {
            throw ShareLinkException(
                "'$norm' taşıma türü resmi sing-box tarafından desteklenmiyor. " +
                    "3x-ui panelinde TCP (Reality), WebSocket (ws), HTTPUpgrade veya gRPC seçin."
            )
        }
        if (norm !in supportedTransports) {
            throw ShareLinkException("Desteklenmeyen taşıma türü: '$norm'.")
        }
        return norm
    }

    private fun splitEarlyData(rawPath: String): Triple<String, Int, String> {
        val cleaned = rawPath.ifBlank { "/" }
        val qIdx = cleaned.indexOf('?')
        if (qIdx < 0) return Triple(cleaned, 0, "")

        val basePath = cleaned.substring(0, qIdx).ifBlank { "/" }
        val queryStr = cleaned.substring(qIdx + 1)
        val remaining = mutableListOf<String>()
        var maxEd = 0

        for (pair in queryStr.split('&')) {
            if (pair.isBlank()) continue
            val eqIdx = pair.indexOf('=')
            val key = if (eqIdx >= 0) pair.substring(0, eqIdx) else pair
            val valStr = if (eqIdx >= 0) pair.substring(eqIdx + 1) else ""
            if (key == "ed") {
                maxEd = valStr.toIntOrNull()?.coerceAtLeast(0) ?: 0
            } else {
                remaining.add(pair)
            }
        }
        val finalPath = if (remaining.isEmpty()) basePath else "$basePath?${remaining.joinToString("&")}"
        val edHeader = if (maxEd > 0) "Sec-WebSocket-Protocol" else ""
        return Triple(finalPath, maxEd, edHeader)
    }

    private fun normalizeHttpPath(rawPath: String, network: String): String {
        val cleaned = rawPath.trim().ifBlank { "/" }
        return if (network in setOf("ws", "httpupgrade", "http") && !cleaned.startsWith("/")) {
            "/$cleaned"
        } else {
            cleaned
        }
    }

    private fun parseQueryMap(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val map = linkedMapOf<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isBlank()) continue
            val idx = pair.indexOf('=')
            val key = decodePercent(if (idx >= 0) pair.substring(0, idx) else pair)
            val value = decodePercent(if (idx >= 0) pair.substring(idx + 1) else "")
            if (key.isNotEmpty() && key !in map) {
                map[key] = value
            }
        }
        return map
    }

    private fun parseAlpn(raw: String): List<String> =
        raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * RFC 3986 percent-decoding that preserves literal '+' (critical for Base64 pbk and #remark)
     * and preserves malformed '%' sequences (e.g. '#100% Fast') while still decoding valid %XX.
     */
    private fun decodePercent(value: String): String {
        if ('%' !in value) return value
        val out = StringBuilder(value.length)
        val byteBuf = ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c == '%' && i + 2 < value.length) {
                val hi = value[i + 1].digitToIntOrNull(16)
                val lo = value[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    byteBuf.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            if (byteBuf.size() > 0) {
                out.append(byteBuf.toString(Charsets.UTF_8.name()))
                byteBuf.reset()
            }
            out.append(c)
            i++
        }
        if (byteBuf.size() > 0) {
            out.append(byteBuf.toString(Charsets.UTF_8.name()))
        }
        return out.toString()
    }

    private fun JSONObject.optNonNullString(key: String, default: String = ""): String =
        if (!has(key) || isNull(key)) default else optString(key, default)

    private fun parseVless(uriStr: String): ProxyProfile {
        val hashIdx = uriStr.indexOf('#')
        val rawBase = if (hashIdx >= 0) uriStr.substring(0, hashIdx) else uriStr
        val rawFragment = if (hashIdx >= 0) uriStr.substring(hashIdx + 1) else ""
        val sanitizedBase = rawBase
            .trim()
            .replace(" ", "%20")
            .replace("|", "%7C")

        val uri = try {
            URI(sanitizedBase)
        } catch (ex: Exception) {
            throw ShareLinkException("Geçersiz vless:// sözdizimi.")
        }
        val userId = uri.rawUserInfo?.let(::decodePercent)?.trim().orEmpty()
        val hostServer = uri.host?.trim()?.removePrefix("[")?.removeSuffix("]").orEmpty()
        val port = uri.port
        if (userId.isEmpty() || hostServer.isEmpty() || port !in 1..65535) {
            throw ShareLinkException("Geçersiz vless:// bağlantısı: UUID, sunucu veya port eksik.")
        }

        val q = parseQueryMap(uri.rawQuery)
        val rawType = q["type"] ?: "tcp"
        val headerType = (q["headerType"] ?: "none").lowercase()
        var network = validateTransport(rawType)
        if (network == "tcp" && headerType == "http") {
            network = "http"
        }

        val security = (q["security"] ?: "none").lowercase().ifBlank { "none" }
        val hostHeader = q["host"].orEmpty()
        val sni = (q["sni"].orEmpty()).ifBlank {
            if (security == "tls" || security == "reality") hostHeader else ""
        }
        val rawPath = q["path"] ?: "/"
        val (wsPath, maxEd, edHeader) = if (network == "ws") {
            val (edPath, maxEarly, header) = splitEarlyData(rawPath)
            Triple(normalizeHttpPath(edPath, network), maxEarly, header)
        } else {
            Triple(normalizeHttpPath(rawPath, network), 0, "")
        }

        var fingerprint = q["fp"].orEmpty()
        if (security == "reality" && fingerprint.isBlank()) {
            fingerprint = "chrome"
        }

        var flow = (q["flow"] ?: "").trim()
        if (flow == "xtls-rprx-vision-udp443") {
            flow = "xtls-rprx-vision"
        }

        val serviceName = q["serviceName"].orEmpty().ifBlank {
            if (network == "grpc") (q["path"] ?: "").trimStart('/') else ""
        }

        val remark = decodePercent(rawFragment).trim()
            .ifBlank { "$hostServer:$port" }

        return ProxyProfile(
            id = UUID.randomUUID().toString(),
            name = remark,
            protocol = "vless",
            server = hostServer,
            port = port,
            uuid = userId,
            network = network,
            security = security,
            sni = sni,
            host = hostHeader,
            wsPath = wsPath,
            serviceName = serviceName,
            fingerprint = fingerprint,
            alpn = parseAlpn(q["alpn"].orEmpty()),
            allowInsecure = (q["allowInsecure"] ?: "0").lowercase() in setOf("1", "true", "yes"),
            publicKey = q["pbk"].orEmpty(),
            shortId = q["sid"].orEmpty(),
            flow = flow,
            maxEarlyData = maxEd,
            earlyDataHeaderName = edHeader,
            rawUri = uriStr
        )
    }

    private fun decodeBase64Json(encoded: String): JSONObject {
        val compact = encoded.replace(Regex("""\s+"""), "")
        val padded = compact + "=".repeat((4 - compact.length % 4) % 4)
        val decoders = listOf(Base64.getDecoder(), Base64.getUrlDecoder())
        for (decoder in decoders) {
            try {
                val bytes = decoder.decode(padded)
                return JSONObject(String(bytes, Charsets.UTF_8))
            } catch (_: Exception) {
            }
        }
        throw ShareLinkException("Geçersiz vmess:// bağlantısı: Base64/JSON çözümlenemedi.")
    }

    private fun parseVmess(uriStr: String): ProxyProfile {
        val rawBody = uriStr.substring("vmess://".length).trim()
        val hashIdx = rawBody.indexOf('#')
        val payload = (if (hashIdx >= 0) rawBody.substring(0, hashIdx) else rawBody).trim()
        val fragmentRemark = if (hashIdx >= 0) decodePercent(rawBody.substring(hashIdx + 1)).trim() else ""
        if (payload.isEmpty()) throw ShareLinkException("Boş vmess:// bağlantısı.")
        val json = decodeBase64Json(payload)

        val server = json.optNonNullString("add", "").trim().removePrefix("[").removeSuffix("]")
        val uuid = json.optNonNullString("id", "").trim()
        val port = json.optNonNullString("port", "").toIntOrNull()
            ?: if (json.has("port") && !json.isNull("port")) json.optInt("port", 0) else 0
        if (server.isEmpty() || uuid.isEmpty() || port !in 1..65535) {
            throw ShareLinkException("Geçersiz vmess:// bağlantısı: sunucu, port veya UUID eksik.")
        }

        var network = validateTransport(json.optNonNullString("net", "tcp"))
        if (network == "tcp" && json.optNonNullString("type", "").equals("http", ignoreCase = true)) {
            network = "http"
        }

        val tlsRaw = json.optNonNullString("tls", "").trim().lowercase()
        val security = if (tlsRaw in setOf("tls", "1", "true")) "tls" else "none"
        val hostHeader = json.optNonNullString("host", "").trim()
        val sni = json.optNonNullString("sni", "").trim().ifBlank {
            if (security == "tls") hostHeader else ""
        }
        val rawPath = json.optNonNullString("path", "/").ifBlank { "/" }
        val (wsPath, maxEd, edHeader) = if (network == "ws") {
            val (edPath, maxEarly, header) = splitEarlyData(rawPath)
            Triple(normalizeHttpPath(edPath, network), maxEarly, header)
        } else {
            Triple(normalizeHttpPath(rawPath, network), 0, "")
        }

        val alterId = json.optNonNullString("aid", "").toIntOrNull()
            ?: if (json.has("aid") && !json.isNull("aid")) json.optInt("aid", 0) else 0
        val cipher = json.optNonNullString("scy", "").ifBlank { json.optNonNullString("cipher", "auto") }
        val allowInsecure = json.optNonNullString("allowInsecure", "").lowercase() in setOf("1", "true", "yes") ||
            json.optBoolean("allowInsecure", false)
        val serviceName = if (network == "grpc") {
            json.optNonNullString("serviceName", "").trim().ifBlank { rawPath.trimStart('/') }
        } else {
            ""
        }
        val remark = json.optNonNullString("ps", "").trim()
            .ifBlank { fragmentRemark }
            .ifBlank { "$server:$port" }

        return ProxyProfile(
            id = UUID.randomUUID().toString(),
            name = remark,
            protocol = "vmess",
            server = server,
            port = port,
            uuid = uuid,
            network = network,
            security = security,
            sni = sni,
            host = hostHeader,
            wsPath = wsPath,
            serviceName = serviceName,
            fingerprint = json.optNonNullString("fp", "").trim(),
            alpn = parseAlpn(json.optNonNullString("alpn", "")),
            allowInsecure = allowInsecure,
            alterId = alterId,
            cipher = cipher.ifBlank { "auto" },
            maxEarlyData = maxEd,
            earlyDataHeaderName = edHeader,
            rawUri = uriStr
        )
    }
}
