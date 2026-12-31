@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.classifyHttpUpgradeStatus
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.http.isWebsocket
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
import platform.windows.GetLastError
import platform.windows.GetModuleFileNameW
import platform.windows.SetConsoleCtrlHandler
import platform.windows.TRUE
import platform.windows.WCHARVar
import kotlin.concurrent.atomics.AtomicInt

private val mingwShutdownRequested: AtomicInt = AtomicInt(0)
private val mingwShutdownHandler = staticCFunction<DWORD, BOOL> { ctrlType ->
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
    if (SetConsoleCtrlHandler(mingwShutdownHandler, TRUE) == FALSE) {
        val error = GetLastError()
        throw IllegalStateException("Failed to install console control handler (OS error $error)")
    }
    val closed = AtomicInt(0)
    return AutoCloseable {
        if (!closed.compareAndSet(0, 1)) return@AutoCloseable
        if (SetConsoleCtrlHandler(mingwShutdownHandler, FALSE) == FALSE) {
            val error = GetLastError()
            throw IllegalStateException("Failed to remove console control handler (OS error $error)")
        }
    }
}

internal actual fun isDaemonShutdownSignalRequested(): Boolean =
    mingwShutdownRequested.load() != 0 || isWindowsDaemonParentShutdownOrExitObserved()

internal actual fun createPlatformClientAgentHttpClient(
    block: HttpClientConfig<*>.() -> Unit,
): HttpClient = createPlatformHttpClient {
    block()
    install(WebSockets) {
        // WinHTTP flush() is a no-op. Hand off Close only after the writer has finished
        // AgentDraining, before Ktor releases the request on outgoing channel closure.
        channels { outgoing = bounded(capacity = 0) }
    }
}.also { client ->
    client.plugin(HttpSend).intercept { request ->
        val upgrade = request.body
        if (request.method != HttpMethod.Get || !request.url.protocol.isWebsocket() ||
            upgrade !is OutgoingContent.NoContent
        ) {
            return@intercept execute(request)
        }
        val call = execute(request)
        if (classifyHttpUpgradeStatus(call.response.status.value) != null) {
            throw ResponseException(call.response, "")
        }
        call
    }
}
