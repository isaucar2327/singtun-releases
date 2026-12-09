package com.singtun.android.model

data class ProxyProfile(
    val id: String,
    val name: String,
    val protocol: String,
    val server: String,
    val port: Int,
    val uuid: String,
    val network: String = "tcp",
    val security: String = "none",
    val sni: String = "",
    val host: String = "",
    val wsPath: String = "/",
    val serviceName: String = "",
    val fingerprint: String = "",
    val alpn: List<String> = emptyList(),
    val allowInsecure: Boolean = false,
    val publicKey: String = "",
    val shortId: String = "",
    val flow: String = "",
    val alterId: Int = 0,
    val cipher: String = "auto",
    val maxEarlyData: Int = 0,
    val earlyDataHeaderName: String = "",
    val rawUri: String = "",
    val subscriptionUrl: String = ""
) {
    val sniDisplay: String
        get() = sni.ifBlank { host.ifBlank { "Yok" } }
}

enum class VpnStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    ERROR
}
