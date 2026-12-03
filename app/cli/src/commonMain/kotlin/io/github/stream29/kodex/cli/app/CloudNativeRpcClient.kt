package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.env.protocol.HttpUpgradeRejection
import io.github.stream29.kodex.env.protocol.classifyHttpUpgradeFailure
import io.github.stream29.kodex.env.protocol.classifyHttpUpgradeStatus
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.rpc.client.RpcWireSerializers
import io.github.stream29.kodex.rpc.local.ActiveRpcPeer
import io.github.stream29.kodex.rpc.local.BackendConnectionState
import io.github.stream29.kodex.rpc.local.FrontendRpcConnection
import io.github.stream29.kodex.rpc.local.ManagedFrontendRpcConnection
import io.github.stream29.kodex.rpc.websocket.WebSocketRpcTransport
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.environmentVariable
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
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

internal class MissingCloudBackendConfigurationException(message: String) : IllegalStateException(message)
internal class CloudBackendAuthenticationRequiredException(message: String) : IllegalStateException(message)

internal suspend fun resolveCloudBackendConfig(
    target: CliBackendTarget?,
    env: (String) -> String? = ::environmentVariable,
    defaultHome: () -> Path = { KodexHome },
    fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
): CloudBackendConfig {
    val explicitUrl = target?.backendUrl?.trim()?.takeIf { it.isNotEmpty() }
    val envUrl = env(KodexBackendUrlEnvironmentVariable)?.trim()?.takeIf { it.isNotEmpty() }
    val explicitToken = target?.token?.trim()?.takeIf { it.isNotEmpty() }
    val envToken = env(KodexBackendTokenEnvironmentVariable)?.trim()?.takeIf { it.isNotEmpty() }

    val savedConfig = if (explicitUrl == null && envUrl == null || explicitToken == null) {
        val configPath = resolveClientConfigPath(explicitPath = null, env = env, defaultHome = defaultHome)
        if (fileSystem.exists(configPath)) {
            ClientConfigStore.load(configPath, fileSystem)
        } else {
            null
        }
    } else {
        null
    }

    val rawUrl = explicitUrl
        ?: envUrl
        ?: savedConfig?.backendUrl
        ?: throw MissingCloudBackendConfigurationException(
            "Missing cloud backend URL: run 'kodex config login --backend-url <url>', " +
                "pass --backend-url <url>, or set $KodexBackendUrlEnvironmentVariable.",
        )
    val url = parseCloudBackendUrl(rawUrl)
    val resolvedEndpoint = parseNormalizedBackendEndpoint(url)

    // Match implicit KODEX_BACKEND_TOKEN ONLY when normalized (origin, basePath) matches.
    val matchedEnvToken = if (envToken != null) {
        val envEndpoint = envUrl?.let { runCatching { parseNormalizedBackendEndpoint(it) }.getOrNull() }
        if (envEndpoint == null || envEndpoint == resolvedEndpoint) {
            envToken
        } else {
            null
        }
    } else {
        null
    }

    val matchedSavedToken = savedConfig?.let { saved ->
        val savedEndpoint = saved.backendUrl?.let { runCatching { parseNormalizedBackendEndpoint(it) }.getOrNull() }
        if (savedEndpoint == resolvedEndpoint) saved.token else null
    }

    val rawToken = explicitToken
        ?: matchedEnvToken
        ?: matchedSavedToken
        ?: throw MissingCloudBackendConfigurationException(
            "Missing cloud backend token for $url: run 'kodex config login --backend-url <url>', " +
                "pass --token <token>, or set $KodexBackendTokenEnvironmentVariable.",
        )
    val token = validateBackendTokenValue(rawToken)
    return CloudBackendConfig(backendUrl = url, token = token)
}

internal fun normalizeCloudBackendUrl(value: String): String {
    val trimmed = value.trim()
    require(trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
        "Cloud backend URL must use https:// or http:// (e.g. https://kodex.example.com)."
    }
    return parseNormalizedBackendEndpoint(trimmed).httpBaseUrl
}

internal fun cloudBackendDisplayLabel(backendUrl: String): String =
    parseNormalizedBackendEndpoint(backendUrl).authority

internal fun cloudBackendWebSocketUrl(
    backendUrl: String,
    protocol: String = BackendBusinessProtocol,
): String = parseNormalizedBackendEndpoint(normalizeCloudBackendUrl(backendUrl))
    .wsUrl("$CloudRpcEndpointPath?protocol=$protocol")

private class CloudTerminalRejection(message: String) : IllegalStateException(message)
private class CloudRecoveryFailed(val failure: Throwable) : IllegalStateException()

internal fun terminalRejectionMessageForStatus(statusCode: Int): String? =
    when (classifyHttpUpgradeStatus(statusCode)) {
        HttpUpgradeRejection.Unauthorized -> "Cloud backend rejected authentication (HTTP 401). Check your device token."
        HttpUpgradeRejection.Forbidden -> "Cloud backend refused access (HTTP 403)."
        HttpUpgradeRejection.UpgradeRequired -> "Cloud backend protocol mismatch (HTTP 426). Expected protocol $BackendBusinessProtocol."
        null -> null
    }

private fun extractTerminalRejection(failure: Throwable): String? =
    classifyHttpUpgradeFailure(failure) { (it as? ResponseException)?.response?.status?.value }
        ?.let { terminalRejectionMessageForStatus(it.statusCode) }

internal fun createCloudRpcHttpClient(): HttpClient = HttpClient {
    followRedirects = false
    install(WebSockets)
    install(HttpTimeout) {
        connectTimeoutMillis = 10_000
        requestTimeoutMillis = 30_000
    }
}

/**
 * Verifies authentication and the business protocol via `GET <backendUrl>/api/v1/auth/session`.
 */
internal suspend fun preflightCloudBackendSession(
    backendUrl: String,
    token: String,
) {
    val endpoint = parseNormalizedBackendEndpoint(normalizeCloudBackendUrl(backendUrl))
    val validatedToken = validateBackendTokenValue(token)
    val http = HttpClient {
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            requestTimeoutMillis = 15_000
        }
    }
    try {
        val response = withContext(Dispatchers.Default) {
            try {
                http.get("${endpoint.httpBaseUrl}/api/v1/auth/session") {
                    header(HttpHeaders.Authorization, "Bearer $validatedToken")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                throw IllegalStateException("Could not reach cloud backend at ${endpoint.httpBaseUrl}.", failure)
            }
        }
        checkCloudBackendSessionResponse(response.status.value) { response.bodyAsText() }
    } finally {
        withContext(NonCancellable) { http.close() }
    }
}

internal suspend fun checkCloudBackendSessionResponse(statusCode: Int, readBody: suspend () -> String) {
    if (statusCode == 401) {
        throw CloudBackendAuthenticationRequiredException("Cloud backend rejected authentication (HTTP 401). Check your device token.")
    }
    terminalRejectionMessageForStatus(statusCode)?.let { throw CloudTerminalRejection(it) }
    check(statusCode in 200..299) { "Cloud backend session preflight failed (HTTP $statusCode)." }
    val body = readBody()
    val root = (runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject)
        ?: error("Cloud backend returned an invalid session payload.")
    val authenticated = (root["authenticated"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        ?: error("Cloud backend returned an invalid session payload.")
    if (!authenticated) {
        throw CloudBackendAuthenticationRequiredException("Cloud backend rejected authentication. Check your device token.")
    }
    val protocol = (root["business_protocol"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
    check(protocol == BackendBusinessProtocol) {
        "Cloud backend business protocol is missing or incompatible with this client ($BackendBusinessProtocol)."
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
