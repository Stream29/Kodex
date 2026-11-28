@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.io.files.Path
import platform.posix.gethostname

public actual fun currentOsPlatform(): OsPlatform = OsPlatform.Linux

public actual fun defaultHostname(): String {
    val posixHost = memScoped {
        val buffer = allocArray<ByteVar>(256)
        if (gethostname(buffer, 255.convert()) == 0) {
            buffer.toKString().trim().takeIf(String::isNotEmpty)
        } else {
            null
        }
    }
    return posixHost
        ?: environmentVariable("HOSTNAME")?.trim()?.takeIf(String::isNotEmpty)
        ?: "localhost"
}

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
