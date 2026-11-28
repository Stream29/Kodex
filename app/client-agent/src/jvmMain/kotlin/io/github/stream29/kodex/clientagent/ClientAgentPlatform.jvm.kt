package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.io.files.Path
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress
import java.security.KeyStore
import java.security.cert.CertificateFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

public actual fun currentOsPlatform(): OsPlatform {
    val name = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        "mac" in name || "darwin" in name -> OsPlatform.Macos
        "win" in name -> OsPlatform.Windows
        else -> OsPlatform.Linux
    }
}

public actual fun defaultHostname(): String {
    val detected = runCatching { InetAddress.getLocalHost().hostName }
        .getOrNull()
        ?.trim()
        ?.takeIf(String::isNotEmpty)
    return detected
        ?: environmentVariable("HOSTNAME")?.trim()?.takeIf(String::isNotEmpty)
        ?: environmentVariable("COMPUTERNAME")?.trim()?.takeIf(String::isNotEmpty)
        ?: "localhost"
}

internal actual fun createClientAgentHttpClient(
    maxFrameBytes: Long,
    tlsCaCertPath: Path?,
): HttpClient {
    val customTrustManager = tlsCaCertPath?.let(::loadPemTrustManager)
    return HttpClient(CIO) {
        followRedirects = false
        install(WebSockets) {
            maxFrameSize = maxFrameBytes
        }
        if (customTrustManager != null) {
            engine {
                https {
                    trustManager = customTrustManager
                }
            }
        }
    }
}

private fun loadPemTrustManager(caCertPath: Path): X509TrustManager {
    val certFile = File(caCertPath.toString())
    require(certFile.isFile) { "TLS CA certificate file does not exist: $caCertPath" }
    val certs = ByteArrayInputStream(certFile.readBytes()).use { stream ->
        CertificateFactory.getInstance("X.509").generateCertificates(stream)
    }
    require(certs.isNotEmpty()) { "TLS CA certificate file contains no X.509 certificates: $caCertPath" }
    val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        certs.forEachIndexed { index, cert ->
            setCertificateEntry("kodex-ca-$index", cert)
        }
    }
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(trustStore)
    }
    return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
}
