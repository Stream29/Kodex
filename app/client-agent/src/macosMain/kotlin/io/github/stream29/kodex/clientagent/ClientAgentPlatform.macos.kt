@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.stream29.kodex.clientagent

import io.ktor.client.engine.cio.CIO
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import platform.Foundation.NSBundle
import platform.posix.SIGINT
import platform.posix.SIGTERM
import platform.posix.X_OK
import platform.posix.access
import platform.posix.errno
import platform.posix.gethostname
import platform.posix.signal
import platform.posix.strerror
import kotlin.concurrent.atomics.AtomicInt

private val macosShutdownRequested: AtomicInt = AtomicInt(0)

public actual fun currentOsPlatform(): OsPlatform = OsPlatform.Macos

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

internal actual fun currentExecutableDirectory(): String? {
    val exePath = NSBundle.mainBundle.executablePath?.trim()?.takeIf(String::isNotEmpty) ?: return null
    val lastSlash = exePath.lastIndexOf('/')
    return if (lastSlash > 0) exePath.substring(0, lastSlash) else null
}

internal actual fun installDaemonShutdownSignalHandler(): AutoCloseable {
    macosShutdownRequested.store(0)
    val handler = staticCFunction<Int, Unit> { _ ->
        macosShutdownRequested.store(1)
    }
    val prevInt = signal(SIGINT, handler)
    val prevTerm = signal(SIGTERM, handler)
    return AutoCloseable {
        signal(SIGINT, prevInt)
        signal(SIGTERM, prevTerm)
    }
}

internal actual fun isDaemonShutdownSignalRequested(): Boolean = macosShutdownRequested.load() != 0

internal actual fun createPlatformClientAgentHttpClient(
    block: io.ktor.client.HttpClientConfig<*>.() -> Unit,
// Darwin's WebSocket upgrade errors don't expose the HTTP status (e.g. 426).
): io.ktor.client.HttpClient = io.ktor.client.HttpClient(CIO) {
    block()
}

internal actual fun acpExecutableAccessError(path: String): String? {
    if (access(path, X_OK) == 0) return null
    val code = errno
    return "errno $code: ${strerror(code)?.toKString() ?: "executable access failed"}"
}
