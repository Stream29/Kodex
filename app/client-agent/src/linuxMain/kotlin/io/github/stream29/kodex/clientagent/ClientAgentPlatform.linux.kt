@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import platform.posix.SIGINT
import platform.posix.SIGTERM
import platform.posix.X_OK
import platform.posix.access
import platform.posix.errno
import platform.posix.gethostname
import platform.posix.readlink
import platform.posix.signal
import platform.posix.strerror
import kotlin.concurrent.atomics.AtomicInt

private val linuxShutdownRequested: AtomicInt = AtomicInt(0)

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

internal actual fun currentExecutableDirectory(): String? = memScoped {
    val buffer = allocArray<ByteVar>(4096)
    val length = readlink("/proc/self/exe", buffer, 4095.convert()).toInt()
    if (length <= 0) return@memScoped null
    val exePath = buffer.toKString().substring(0, minOf(length, buffer.toKString().length))
    val lastSlash = exePath.lastIndexOf('/')
    if (lastSlash > 0) exePath.substring(0, lastSlash) else null
}

internal actual fun installDaemonShutdownSignalHandler(): AutoCloseable {
    linuxShutdownRequested.store(0)
    val handler = staticCFunction<Int, Unit> { _ ->
        linuxShutdownRequested.store(1)
    }
    val prevInt = signal(SIGINT, handler)
    val prevTerm = signal(SIGTERM, handler)
    return AutoCloseable {
        signal(SIGINT, prevInt)
        signal(SIGTERM, prevTerm)
    }
}

internal actual fun isDaemonShutdownSignalRequested(): Boolean = linuxShutdownRequested.load() != 0

internal actual fun createPlatformClientAgentHttpClient(
    block: io.ktor.client.HttpClientConfig<*>.() -> Unit,
): io.ktor.client.HttpClient = createPlatformHttpClient(block)

internal actual fun acpExecutableAccessError(path: String): String? {
    if (access(path, X_OK) == 0) return null
    val code = errno
    return "errno $code: ${strerror(code)?.toKString() ?: "executable access failed"}"
}
