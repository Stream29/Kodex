package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.io.files.Path

public actual fun currentOsPlatform(): OsPlatform = OsPlatform.Windows

public actual fun defaultHostname(): String =
    environmentVariable("COMPUTERNAME")?.trim()?.takeIf(String::isNotEmpty)
        ?: environmentVariable("HOSTNAME")?.trim()?.takeIf(String::isNotEmpty)
        ?: "localhost"

internal actual fun createClientAgentHttpClient(
    maxFrameBytes: Long,
    tlsCaCertPath: Path?,
): HttpClient {
    if (tlsCaCertPath != null) {
        throw UnsupportedOperationException(
            "Custom tlsCaCertPath ($tlsCaCertPath) is currently supported on JVM only; install the CA certificate into the OS trust store on native targets.",
        )
    }
    return HttpClient(CIO) {
        followRedirects = false
        install(WebSockets) {
            maxFrameSize = maxFrameBytes
        }
    }
}
