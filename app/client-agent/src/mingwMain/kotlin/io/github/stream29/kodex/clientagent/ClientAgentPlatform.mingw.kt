@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import platform.windows.BOOL
import platform.windows.CTRL_BREAK_EVENT
import platform.windows.CTRL_CLOSE_EVENT
import platform.windows.CTRL_C_EVENT
import platform.windows.CTRL_SHUTDOWN_EVENT
import platform.windows.DWORD
import platform.windows.FALSE
import platform.windows.GetModuleFileNameW
import platform.windows.SetConsoleCtrlHandler
import platform.windows.TRUE
import platform.windows.WCHARVar
import kotlin.concurrent.atomics.AtomicInt

private val mingwShutdownRequested: AtomicInt = AtomicInt(0)

public actual fun currentOsPlatform(): OsPlatform = OsPlatform.Windows

public actual fun defaultHostname(): String =
    environmentVariable("COMPUTERNAME")?.trim()?.takeIf(String::isNotEmpty)
        ?: environmentVariable("HOSTNAME")?.trim()?.takeIf(String::isNotEmpty)
        ?: "localhost"

internal actual fun currentExecutableDirectory(): String? {
    var capacity = 260
    while (capacity <= 32_768) {
        val exePath = memScoped {
            val buffer = allocArray<WCHARVar>(capacity)
            val length = GetModuleFileNameW(null, buffer, capacity.toUInt()).toInt()
            when {
                length <= 0 -> return null
                length < capacity -> buffer.toKString()
                else -> null
            }
        }
        if (exePath != null) {
            val lastSep = maxOf(exePath.lastIndexOf('\\'), exePath.lastIndexOf('/'))
            return if (lastSep > 0) exePath.substring(0, lastSep) else null
        }
        capacity *= 2
    }
    return null
}

internal actual fun installDaemonShutdownSignalHandler(): AutoCloseable {
    mingwShutdownRequested.store(0)
    val handler = staticCFunction<DWORD, BOOL> { ctrlType ->
        when (ctrlType.toInt()) {
            CTRL_C_EVENT,
            CTRL_BREAK_EVENT,
            CTRL_CLOSE_EVENT,
            CTRL_SHUTDOWN_EVENT,
            -> {
                mingwShutdownRequested.store(1)
                TRUE
            }
            else -> FALSE
        }
    }
    SetConsoleCtrlHandler(handler, TRUE)
    return AutoCloseable {
        SetConsoleCtrlHandler(handler, FALSE)
    }
}

internal actual fun isDaemonShutdownSignalRequested(): Boolean = mingwShutdownRequested.load() != 0

internal actual fun createPlatformClientAgentHttpClient(
    block: io.ktor.client.HttpClientConfig<*>.() -> Unit,
): io.ktor.client.HttpClient = createPlatformHttpClient(block)

internal actual fun acpExecutableAccessError(path: String): String? = null
