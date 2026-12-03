package io.github.stream29.kodex.rpc.browser

import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.rpc.client.RpcWireSerializers
import io.github.stream29.kodex.rpc.local.ActiveRpcPeer
import io.github.stream29.kodex.rpc.local.BackendConnectionState
import io.github.stream29.kodex.rpc.local.FrontendRpcConnection
import io.github.stream29.kodex.rpc.local.ManagedFrontendRpcConnection
import io.github.stream29.kodex.rpc.websocket.WebSocketRpcTransport
import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js
import io.ktor.client.engine.js.JsError
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.utils.io.readRemaining
import io.ktor.websocket.close
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.readByteArray
import kotlinx.rpc.krpc.client.InitializedKrpcClient
import kotlinx.rpc.krpc.rpcClientConfig
import kotlinx.rpc.krpc.serialization.json.json

private class CloudSessionRejected(
    message: String,
    hostManagedAuth: Boolean = false,
) : CloudSessionException(message, hostManagedAuth = hostManagedAuth)

private class CloudProtocolRejected(message: String) : IllegalArgumentException(message)

private class CloudHttpRejected(
    message: String,
    hostManagedAuth: Boolean = false,
) : CloudSessionException(message, hostManagedAuth = hostManagedAuth)

private class CloudTransientFailure(
    message: String,
    hostManagedAuth: Boolean = false,
    cause: Throwable? = null,
) : CloudSessionException(message, hostManagedAuth = hostManagedAuth, cause = cause)

private class CloudRecoveryFailed(val failure: Throwable) : IllegalStateException()

// Ktor Wasm wraps a rejected fetch in Error(cause = JsError), outside Exception.
private fun isBrowserNetworkFailure(failure: Throwable): Boolean =
    failure is Exception || failure is JsError || failure.cause is JsError

private fun newCloudHttpClient(webSockets: Boolean): HttpClient = HttpClient(Js) {
    followRedirects = false
    if (webSockets) install(WebSockets)
    install(HttpTimeout) {
        requestTimeoutMillis = 10_000
        connectTimeoutMillis = 5_000
    }
}

private suspend fun readCloudResponseText(response: HttpResponse): String {
    val channel = response.bodyAsChannel()
    val bytes = try {
        channel.readRemaining(CloudResponseMaxBytes.toLong() + 1).use { it.readByteArray() }
    } finally {
        channel.cancel(null)
    }
    check(bytes.size <= CloudResponseMaxBytes) { "Cloud backend response is too large." }
    return try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: Exception) {
        error("Invalid cloud backend response encoding.")
    }
}

private suspend fun readOptionalCloudErrorDetails(response: HttpResponse): CloudErrorDetails = try {
    parseCloudErrorDetails(readCloudResponseText(response))
} catch (_: Exception) {
    CloudErrorDetails(message = null, hostManagedAuth = false)
}

private suspend fun readOptionalCloudError(response: HttpResponse): String? =
    readOptionalCloudErrorDetails(response).message

private suspend fun fetchCloudSessionWithClient(http: HttpClient, baseOrigin: String): CloudSessionStatus {
    return try {
        http.prepareGet("$baseOrigin$CloudSessionPath").execute { reply ->
            when (val status = reply.status.value) {
                in 200..299 -> parseCloudSessionStatus(readCloudResponseText(reply))
                401 -> {
                    val body = try { readCloudResponseText(reply) } catch (_: Exception) { "" }
                    val details = parseCloudErrorDetails(body)
                    val parsed = try { parseCloudSessionStatus(body) } catch (_: Exception) { null }
                    if (details.hostManagedAuth && parsed == null) {
                        throw CloudHttpRejected(
                            details.message ?: "Desktop host session is no longer valid.",
                            hostManagedAuth = true,
                        )
                    }
                    parsed?.copy(authenticated = false, hostManagedAuth = parsed.hostManagedAuth || details.hostManagedAuth)
                        ?: CloudSessionStatus(
                            authenticated = false,
                            businessProtocol = BackendBusinessProtocol,
                            workingDirectory = null,
                            tokenLabel = null,
                            hostManagedAuth = details.hostManagedAuth,
                        )
                }
                in 400..499 -> {
                    val details = readOptionalCloudErrorDetails(reply)
                    val message = details.message ?: "Cloud session request rejected (HTTP $status)."
                    throw CloudHttpRejected(message, hostManagedAuth = details.hostManagedAuth)
                }
                else -> {
                    val details = readOptionalCloudErrorDetails(reply)
                    val message = details.message ?: "Cloud backend unavailable (HTTP $status)."
                    throw CloudTransientFailure(message, hostManagedAuth = details.hostManagedAuth)
                }
            }
        }
    } catch (failure: CloudHttpRejected) {
        throw failure
    } catch (failure: CloudTransientFailure) {
        throw failure
    } catch (failure: IllegalStateException) {
        throw failure
    } catch (failure: IllegalArgumentException) {
        throw failure
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        if (!isBrowserNetworkFailure(failure)) throw failure
        throw CloudTransientFailure("Unable to reach the cloud backend.", cause = failure)
    }
}

public actual suspend fun fetchCloudSession(origin: String): CloudSessionStatus {
    val baseOrigin = canonicalCloudOrigin(origin)
    val http = newCloudHttpClient(webSockets = false)
    return try {
        fetchCloudSessionWithClient(http, baseOrigin)
    } finally {
        http.close()
    }
}

public actual suspend fun loginCloudSession(origin: String, token: String): CloudSessionStatus {
    val baseOrigin = canonicalCloudOrigin(origin)
    require(token.isNotBlank()) { "Device token is required." }
    val http = newCloudHttpClient(webSockets = false)
    return try {
        http.preparePost("$baseOrigin$CloudLoginPath") {
            contentType(ContentType.Application.Json)
            setBody(encodeCloudLoginRequest(token))
        }.execute { reply ->
            when (val status = reply.status.value) {
                in 200..299 -> {
                    val session = parseCloudSessionStatus(readCloudResponseText(reply))
                    check(session.authenticated) { "Sign-in was not accepted by the cloud backend." }
                    session
                }
                401, 403 -> {
                    val message = readOptionalCloudError(reply) ?: "Invalid device token."
                    throw CloudHttpRejected(message)
                }
                else -> {
                    val message = readOptionalCloudError(reply) ?: "Sign-in failed (HTTP $status)."
                    throw CloudHttpRejected(message)
                }
            }
        }
    } catch (failure: CloudHttpRejected) {
        throw failure
    } catch (failure: IllegalStateException) {
        throw failure
    } catch (failure: IllegalArgumentException) {
        throw failure
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        if (!isBrowserNetworkFailure(failure)) throw failure
        throw IllegalStateException("Unable to reach the cloud backend.", failure)
    } finally {
        http.close()
    }
}

public actual suspend fun logoutCloudSession(origin: String): Unit {
    val baseOrigin = canonicalCloudOrigin(origin)
    val http = newCloudHttpClient(webSockets = false)
    try {
        http.preparePost("$baseOrigin$CloudLogoutPath").execute { reply ->
            val status = reply.status.value
            if (status !in 200..299) {
                val message = readOptionalCloudError(reply) ?: "Sign-out failed (HTTP $status)."
                throw CloudHttpRejected(message)
            }
        }
    } catch (failure: CloudHttpRejected) {
        throw failure
    } catch (failure: Throwable) {
        currentCoroutineContext().ensureActive()
        if (!isBrowserNetworkFailure(failure)) throw failure
        throw IllegalStateException("Unable to reach the cloud backend.", failure)
    } finally {
        http.close()
    }
}

public actual suspend fun <R> withCloudBrowserClient(
    origin: String,
    block: suspend CoroutineScope.(workingDirectory: String, FrontendRpcConnection) -> R,
): R = coroutineScope {
    val baseOrigin = canonicalCloudOrigin(origin)
    val http = newCloudHttpClient(webSockets = true)
    val connection = ManagedFrontendRpcConnection()
    val initial = CompletableDeferred<String>()
    var canonicalDirectory: String? = null

    suspend fun probeSessionForRpc(): Pair<String, String> {
        val status = fetchCloudSessionWithClient(http, baseOrigin)
        if (!status.authenticated) throw CloudSessionRejected(CloudSessionRejectedMessage)
        if (status.businessProtocol != BackendBusinessProtocol) {
            throw CloudProtocolRejected(CloudProtocolMismatchMessage)
        }
        val directory = status.workingDirectory
        if (directory.isNullOrBlank() || '\u0000' in directory) {
            throw CloudSessionRejected("Invalid cloud backend working directory.")
        }
        if (canonicalDirectory != null && canonicalDirectory != directory) {
            throw CloudSessionRejected("Cloud backend working directory changed.")
        }
        return directory to cloudWebSocketUrl(baseOrigin, status.businessProtocol)
    }

    val loop = launch connectionLoop@ {
        while (true) {
            if (connection.state.value == BackendConnectionState.Failed) return@connectionLoop
            var transport: WebSocketRpcTransport? = null
            var peer: ActiveRpcPeer? = null
            try {
                val (directory, wsUrl) = probeSessionForRpc()
                val socket = withTimeout(10_000) { http.webSocketSession(wsUrl) }
                try {
                    val opened = WebSocketRpcTransport(socket, currentCoroutineContext()).also {
                        transport = it
                    }
                    val client = object : InitializedKrpcClient(
                        rpcClientConfig { serialization { json { serializersModule = RpcWireSerializers } } },
                        opened,
                    ) {}
                    val replacement = ActiveRpcPeer(client) { opened.alive }.also { peer = it }
                    // A recovery business failure on a live replacement is never a network retry.
                    try {
                        connection.install(replacement)
                    } catch (failure: Throwable) {
                        currentCoroutineContext().ensureActive()
                        if (connection.state.value == BackendConnectionState.Failed) return@connectionLoop
                        if (opened.alive) throw CloudRecoveryFailed(failure)
                    }
                    if (opened.alive) {
                        if (canonicalDirectory == null) canonicalDirectory = directory
                        initial.complete(directory)
                        opened.awaitClosed()
                    }
                } finally {
                    withContext(NonCancellable) { socket.close() }
                }
            } catch (recovery: CloudRecoveryFailed) {
                throw recovery.failure
            } catch (rejected: CloudProtocolRejected) {
                connection.fail(rejected.message)
                initial.completeExceptionally(rejected)
                return@connectionLoop
            } catch (rejected: CloudSessionRejected) {
                connection.fail(rejected.message)
                initial.completeExceptionally(rejected)
                return@connectionLoop
            } catch (rejected: CloudHttpRejected) {
                connection.fail(rejected.message)
                initial.completeExceptionally(rejected)
                return@connectionLoop
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                if (!isBrowserNetworkFailure(failure)) throw failure
                // Recovery failed while alive: surface it rather than silently replacing business state.
                if (transport?.alive == true) throw failure
                if (!initial.isCompleted) {
                    initial.completeExceptionally(
                        IllegalStateException("Unable to connect to the cloud backend.", failure),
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
        block(initial.await(), connection)
    } finally {
        withContext(NonCancellable) {
            loop.cancelAndJoin()
            http.close()
        }
    }
}
