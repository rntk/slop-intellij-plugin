package dev.insight.core.http

import com.intellij.openapi.diagnostic.logger
import com.intellij.util.net.JdkProxyProvider
import com.intellij.util.net.ssl.CertificateManager
import java.net.http.HttpClient
import java.time.Duration

internal object Transports {
    private val logger = logger<Transports>()
    private val defaultClient by lazy { create(false) }
    private val http1Client by lazy { create(true) }

    fun shared(http1: Boolean = false): HttpClient = if (http1) http1Client else defaultClient

    private fun create(http1: Boolean): HttpClient =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            // Avoid h2c upgrades against plain-HTTP llama-server.
            .apply { if (http1) version(HttpClient.Version.HTTP_1_1) }
            .applyPlatformNetwork()
            .build()

    /**
     * Applies the IDE's HTTP Proxy and Server Certificates settings. The platform's selector, authenticator and
     * SSL context read the settings per request, so later changes in the IDE apply to the shared client.
     * Without an application (plain unit tests) the JDK defaults stay in place.
     */
    private fun HttpClient.Builder.applyPlatformNetwork(): HttpClient.Builder {
        try {
            val proxies = JdkProxyProvider.getInstance()
            proxy(proxies.proxySelector)
            authenticator(proxies.authenticator)
            sslContext(CertificateManager.getInstance().sslContext)
        } catch (e: Throwable) {
            if (e is VirtualMachineError) throw e
            logger.info("IDE network settings unavailable; using JDK defaults for HTTP client", e)
        }
        return this
    }
}
