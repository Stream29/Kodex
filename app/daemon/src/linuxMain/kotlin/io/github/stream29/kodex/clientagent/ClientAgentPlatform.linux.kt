@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.clientagent.regular.agent_daemon_install_signals
import io.github.stream29.kodex.clientagent.regular.agent_daemon_shutdown_requested
import io.github.stream29.kodex.clientagent.regular.agent_daemon_uninstall_signals
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import platform.posix.gethostname
import platform.posix.readlink
import kotlin.concurrent.atomics.AtomicInt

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
    val status = agent_daemon_install_signals()
    if (status != 0) {
        throw IllegalStateException("Failed to install shutdown signal handlers (OS error $status)")
    }
    val closed = AtomicInt(0)
    return AutoCloseable {
        if (!closed.compareAndSet(0, 1)) return@AutoCloseable
        val restoreStatus = agent_daemon_uninstall_signals()
        if (restoreStatus != 0) {
            throw IllegalStateException("Failed to restore shutdown signal handlers (OS error $restoreStatus)")
        }
    }
}

internal actual fun isDaemonShutdownSignalRequested(): Boolean = agent_daemon_shutdown_requested() != 0

internal actual fun createPlatformClientAgentHttpClient(
    block: io.ktor.client.HttpClientConfig<*>.() -> Unit,
): io.ktor.client.HttpClient = createPlatformHttpClient(block)
