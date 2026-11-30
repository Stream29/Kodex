package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.rpc.client.RpcWireSerializers
import io.github.stream29.kodex.rpc.local.ActiveRpcPeer
import io.github.stream29.kodex.rpc.local.BackendConnectionState
import io.github.stream29.kodex.rpc.local.FrontendRpcConnection
import io.github.stream29.kodex.rpc.local.ManagedFrontendRpcConnection
import io.github.stream29.kodex.rpc.websocket.WebSocketRpcTransport
import io.github.stream29.kodex.utils.kodexhome.KodexHome
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.rpc.krpc.client.InitializedKrpcClient
import kotlinx.rpc.krpc.rpcClientConfig
import kotlinx.rpc.krpc.serialization.json.json

internal data class CloudBackendConfig(
    val backendUrl: String,
    val token: String,
) {
    override fun toString(): String = "CloudBackendConfig(backendUrl=$backendUrl, token=<redacted>)"
}

internal const val CloudRpcEndpointPath: String = "/rpc/v1"
private val CloudPortPattern = Regex("[1-9][0-9]{0,4}")
private val CloudIpv6AuthorityPattern = Regex("""^\[([0-9A-Fa-f:]+)\](?::([1-9][0-9]{0,4}))?$""")

internal class MissingCloudBackendConfigurationException(message: String) : IllegalStateException(message)

internal suspend fun resolveCloudBackendConfig(
    target: CliBackendTarget?,
    env: (String) -> String? = ::environmentVariable,
    defaultHome: () -> Path = { KodexHome },
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
): CloudBackendConfig {
    val flagOrEnvUrl = target?.backendUrl
        ?: env(KodexBackendUrlEnvironmentVariable)?.trim()?.takeIf { it.isNotEmpty() }
    val flagOrEnvToken = target?.token
        ?: env(KodexBackendTokenEnvironmentVariable)?.trim()?.takeIf { it.isNotEmpty() }

    val savedConfig = if (flagOrEnvUrl == null || flagOrEnvToken == null) {
        val configPath = resolveClientConfigPath(explicitPath = null, env = env, defaultHome = defaultHome)
        if (fileSystem.exists(configPath)) {
            ClientConfigStore.load(configPath, fileSystem)
        } else {
            null
        }
    } else {
        null
    }

    val rawUrl = flagOrEnvUrl
        ?: savedConfig?.backendUrl
        ?: throw MissingCloudBackendConfigurationException(
            "Missing cloud backend URL: run 'kodex config login --backend-url <url> --token <token>', " +
                "pass --backend-url <url>, or set $KodexBackendUrlEnvironmentVariable.",
        )
    val url = parseCloudBackendUrl(rawUrl)
    val rawToken = flagOrEnvToken
        ?: savedConfig?.token
        ?: throw MissingCloudBackendConfigurationException(
            "Missing cloud backend token: run 'kodex config login --backend-url <url> --token <token>', " +
                "pass --token <token>, or set $KodexBackendTokenEnvironmentVariable.",
        )
    val token = validateBackendTokenValue(rawToken)
    return CloudBackendConfig(backendUrl = url, token = token)
}

internal fun normalizeCloudBackendUrl(value: String): String {
    val scheme = when {
        value.startsWith("https://") -> "https://"
        value.startsWith("http://") -> "http://"
        else -> throw IllegalArgumentException(
            "Cloud backend URL must use https:// or http:// (e.g. https://kodex.example.com).",
        )
    }
    val remainder = value.removePrefix(scheme)
    require(remainder.isNotEmpty()) { "Cloud backend URL host is empty." }
    require(remainder.none { it <= ' ' || it == '?' || it == '#' || it == '@' || it == '\\' }) {
        "Cloud backend URL must not contain query, fragment, credentials, or whitespace."
    }
    val slashIndex = remainder.indexOf('/')
    val authority = if (slashIndex >= 0) remainder.substring(0, slashIndex) else remainder
    val rawPath = if (slashIndex >= 0) remainder.substring(slashIndex) else ""
    require(authority.isNotEmpty()) { "Cloud backend URL host is empty." }
    if (authority.startsWith("[")) {
        val match = requireNotNull(CloudIpv6AuthorityPattern.matchEntire(authority)) {
            "Invalid IPv6 host or port in cloud backend URL."
        }
        val portText = match.groupValues[2]
        if (portText.isNotEmpty()) {
            val port = requireNotNull(portText.toIntOrNull()) { "Invalid cloud backend URL port." }
            require(port in 1..65535) { "Invalid cloud backend URL port." }
        }
    } else {
        val colonIndex = authority.indexOf(':')
        if (colonIndex >= 0) {
            require(authority.indexOf(':', colonIndex + 1) < 0) { "Invalid cloud backend URL authority." }
            val host = authority.substring(0, colonIndex)
            val portText = authority.substring(colonIndex + 1)
            require(host.isNotEmpty()) { "Cloud backend URL host is empty." }
            require(CloudPortPattern.matches(portText)) { "Invalid cloud backend URL port." }
            val port = requireNotNull(portText.toIntOrNull()) { "Invalid cloud backend URL port." }
            require(port in 1..65535) { "Invalid cloud backend URL port." }
        }
    }
    val normalizedPath = rawPath.trimEnd('/')
    return "$scheme$authority$normalizedPath"
}

internal fun cloudBackendDisplayLabel(backendUrl: String): String =
    normalizeCloudBackendUrl(backendUrl).substringAfter("://").substringBefore('/')

internal fun cloudBackendWebSocketUrl(
    backendUrl: String,
    protocol: String = BackendBusinessProtocol,
): String {
    val normalized = normalizeCloudBackendUrl(backendUrl)
    val wsBase = when {
        normalized.startsWith("https://") -> "wss://" + normalized.removePrefix("https://")
        normalized.startsWith("http://") -> "ws://" + normalized.removePrefix("http://")
        else -> throw IllegalArgumentException("Cloud backend URL must use https:// or http://.")
    }
    return "$wsBase$CloudRpcEndpointPath?protocol=$protocol"
}

private class CloudTerminalRejection(message: String) : IllegalStateException(message)
private class CloudRecoveryFailed(val failure: Throwable) : IllegalStateException()

internal fun terminalRejectionMessageForStatus(statusCode: Int): String? = when (statusCode) {
    401 -> "Cloud backend rejected authentication (HTTP 401). Check your device token."
    403 -> "Cloud backend refused access (HTTP 403)."
    426 -> "Cloud backend protocol mismatch (HTTP 426). Expected protocol $BackendBusinessProtocol."
    else -> null
}

private fun extractTerminalRejection(failure: Throwable): String? {
    var current: Throwable? = failure
    while (current != null) {
        if (current is ResponseException) {
            terminalRejectionMessageForStatus(current.response.status.value)?.let { return it }
        }
        val text = current.message.orEmpty()
        when {
            "401" in text && ("Unauthorized" in text || "status 401" in text || "code 401" in text || "received 401" in text) ->
                return terminalRejectionMessageForStatus(401)
            "403" in text && ("Forbidden" in text || "status 403" in text || "code 403" in text || "received 403" in text) ->
                return terminalRejectionMessageForStatus(403)
            "426" in text && ("Upgrade Required" in text || "status 426" in text || "code 426" in text || "received 426" in text) ->
                return terminalRejectionMessageForStatus(426)
        }
        current = current.cause?.takeIf { it !== current }
    }
    return null
}

internal fun createCloudRpcHttpClient(): HttpClient = HttpClient {
    followRedirects = false
    install(WebSockets)
    install(HttpTimeout) {
        connectTimeoutMillis = 10_000
        requestTimeoutMillis = 30_000
    }
}

internal suspend fun <R> withCloudRpcClient(
    backendUrl: String,
    token: String,
    block: suspend CoroutineScope.(FrontendRpcConnection) -> R,
): R = coroutineScope {
    val validatedUrl = normalizeCloudBackendUrl(backendUrl)
    val validatedToken = validateBackendTokenValue(token)
    val wsUrl = cloudBackendWebSocketUrl(validatedUrl, BackendBusinessProtocol)
    val http = createCloudRpcHttpClient()
    val connection = ManagedFrontendRpcConnection()
    val initial = CompletableDeferred<Unit>()

    // Always run the upstream WebSocket transport and kRPC client off any caller-owned
    // runBlocking main-thread EventLoop so native desktop WebViewWindow.run() pumps
    // (GTK main loop, AppKit NSApp.run, Win32 message loop) never starve RPC traffic.
    val loop = launch(Dispatchers.Default) connectionLoop@{
        while (true) {
            if (connection.state.value == BackendConnectionState.Failed) return@connectionLoop
            var transport: WebSocketRpcTransport? = null
            var peer: ActiveRpcPeer? = null
            try {
                val socket = withTimeout(10_000) {
                    http.webSocketSession(wsUrl) {
                        header(HttpHeaders.Authorization, "Bearer $validatedToken")
                        header("X-Kodex-Protocol", BackendBusinessProtocol)
                    }
                }
                try {
                    val opened = WebSocketRpcTransport(socket, currentCoroutineContext()).also {
                        transport = it
                    }
                    val client = object : InitializedKrpcClient(
                        rpcClientConfig { serialization { json { serializersModule = RpcWireSerializers } } },
                        opened,
                    ) {}
                    val replacement = ActiveRpcPeer(client) { opened.alive }.also { peer = it }
                    try {
                        connection.install(replacement)
                    } catch (failure: Throwable) {
                        currentCoroutineContext().ensureActive()
                        if (connection.state.value == BackendConnectionState.Failed) return@connectionLoop
                        if (opened.alive) throw CloudRecoveryFailed(failure)
                    }
                    if (opened.alive) {
                        initial.complete(Unit)
                        opened.awaitClosed()
                    }
                } finally {
                    withContext(NonCancellable) { socket.close() }
                }
            } catch (recovery: CloudRecoveryFailed) {
                throw recovery.failure
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                val terminal = extractTerminalRejection(failure)
                if (terminal != null) {
                    connection.fail(terminal)
                    initial.completeExceptionally(CloudTerminalRejection(terminal))
                    return@connectionLoop
                }
                if (failure is Error) throw failure
                if (transport?.alive == true) throw failure
                if (!initial.isCompleted) {
                    initial.completeExceptionally(
                        IllegalStateException("Could not connect to cloud backend at $validatedUrl."),
                    )
                    return@connectionLoop
                }
            } finally {
                peer?.let(connection::detach)
                withContext(NonCancellable) { transport?.shutdown() }
            }
            if (connection.state.value == BackendConnectionState.Failed) return@connectionLoop
            delay(500)
        }
    }

    try {
        initial.await()
        block(connection)
    } finally {
        withContext(NonCancellable) {
            loop.cancelAndJoin()
            http.close()
        }
    }
}
