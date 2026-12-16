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
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.plugin
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.http.HttpMethod
import io.ktor.http.URLProtocol
import io.ktor.http.content.OutgoingContent
import io.ktor.http.isWebsocket
import io.ktor.http.takeFrom
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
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
    block: HttpClientConfig<*>.() -> Unit,
): HttpClient = createPlatformHttpClient {
    block()
    // Ktor 3.6.2's WinHttpWebSocket reader and writer both register callbacks in the
    // same mutable WinHttpConnect.handlers map. Serialize those engine continuations;
    // WinHTTP I/O stays asynchronous and the daemon dispatches calls in its own scope.
    engine { dispatcher = Dispatchers.IO.limitedParallelism(1) }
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
        try {
            execute(request)
        } catch (failure: IllegalStateException) {
            if (failure is CancellationException ||
                failure.message?.startsWith("Unable to upgrade websocket:") != true
            ) throw failure

            // Ktor WinHTTP calls CompleteUpgrade even for non-101 responses, losing the status.
            // Repeat only the handshake GET with the same headers but without ClientUpgradeContent
            // so WinHTTP returns the HTTP response instead of trying to open another socket.
            val rejection = try {
                client.prepareGet {
                    url.takeFrom(request.url)
                    url.protocol = if (request.url.protocol == URLProtocol.WSS) URLProtocol.HTTPS else URLProtocol.HTTP
                    headers.appendAll(request.headers.build())
                    setBody(object : OutgoingContent.NoContent() {
                        override val headers = upgrade.headers
                    })
                    expectSuccess = false
                }.execute { response ->
                    classifyHttpUpgradeStatus(response.status.value)?.let { ResponseException(response, "") }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (probeFailure: Exception) {
                failure.addSuppressed(probeFailure)
                throw failure
            }
            if (rejection == null) throw failure
            rejection.addSuppressed(failure)
            throw rejection
        }
    }
}

internal actual fun acpExecutableAccessError(path: String): String? = null
