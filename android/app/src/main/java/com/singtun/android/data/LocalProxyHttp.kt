package com.singtun.android.data

import java.net.Authenticator
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

internal object LocalProxyHttp {
    private data class ProxyCreds(val port: Int, val username: String, val password: String)

    private val threadProxyCreds = ThreadLocal<ProxyCreds?>()
    private val authenticatorInstalled = AtomicBoolean(false)

    private fun ensureProxyAuthenticator() {
        if (authenticatorInstalled.compareAndSet(false, true)) {
            Authenticator.setDefault(object : Authenticator() {
                override fun getPasswordAuthentication(): PasswordAuthentication? {
                    val creds = threadProxyCreds.get() ?: return null
                    if (requestorType == RequestorType.PROXY &&
                        requestingPort == creds.port &&
                        (requestingHost == "127.0.0.1" || requestingHost.equals("localhost", ignoreCase = true))
                    ) {
                        return PasswordAuthentication(creds.username, creds.password.toCharArray())
                    }
                    return null
                }
            })
        }
    }

    fun buildProxy(localProxyPort: Int?): Proxy =
        if (localProxyPort != null && localProxyPort > 0) {
            Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", localProxyPort))
        } else {
            Proxy.NO_PROXY
        }

    fun basicAuthHeader(username: String?, password: String?): String? {
        if (username.isNullOrBlank() || password.isNullOrBlank()) return null
        return "Basic " + Base64.getEncoder()
            .encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
    }

    fun applyAuthHeader(connection: HttpURLConnection, authHeader: String?) {
        if (authHeader != null) {
            connection.setRequestProperty("Proxy-Authorization", authHeader)
        }
    }

    fun <T> withProxyAuth(
        localProxyPort: Int?,
        username: String?,
        password: String?,
        block: (proxy: Proxy, authHeader: String?) -> T
    ): T {
        val useProxy = localProxyPort != null && localProxyPort > 0
        val proxy = buildProxy(localProxyPort)
        val authHeader = if (useProxy) basicAuthHeader(username, password) else null
        if (useProxy && authHeader != null) {
            ensureProxyAuthenticator()
            threadProxyCreds.set(ProxyCreds(localProxyPort!!, username!!, password!!))
        }
        return try {
            block(proxy, authHeader)
        } finally {
            threadProxyCreds.remove()
        }
    }
}
