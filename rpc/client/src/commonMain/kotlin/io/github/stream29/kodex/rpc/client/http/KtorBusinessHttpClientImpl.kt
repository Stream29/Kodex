package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessHttpConnectTimeout
import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpSend
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

public actual suspend fun <R> withBearerBusinessHttpClient(
    baseUrl: String,
    token: String,
    protocolVersion: String,
    createClient: (HttpClientConfig<*>.() -> Unit) -> HttpClient,
    multiplexSubscriptions: Boolean,
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R = coroutineScope {
    val endpoint = parseNormalizedBackendEndpoint(baseUrl).httpBaseUrl
    require(token.isNotBlank() && token.all { it.code in 33..126 }) { "Invalid bearer credential" }
    val newClient = {
        createClient {
            followRedirects = false
            expectSuccess = false
            install(HttpSend) { maxSendCount = 1 }
            install(HttpTimeout) { connectTimeoutMillis = BusinessHttpConnectTimeout.inWholeMilliseconds }
        }
    }
    val shared = newClient()
    try {
        val transport = KtorBusinessTransport(endpoint, token, shared, newClient)
        if (multiplexSubscriptions) {
            withMultiplexedBusinessHttpClient(protocolVersion, transport, block)
        } else {
            coroutineScope { block(businessHttpClient(protocolVersion, transport)) }
        }
    } finally {
        closeAndJoinHttpClient(shared)
    }
}

private suspend fun closeAndJoinHttpClient(client: HttpClient) {
    withContext(NonCancellable) {
        client.close()
        client.coroutineContext[Job]?.join()
        val engineJob = client.engine.coroutineContext[Job]
        if (engineJob != null && (engineJob.isCancelled || engineJob.isCompleted)) {
            engineJob.join()
        }
    }
}

private class KtorBusinessTransport(
    private val baseUrl: String,
    private val token: String,
    private val shared: HttpClient,
    private val newClient: () -> HttpClient,
) : BusinessHttpTransport {
    override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
        val headers = CompletableDeferred<BusinessHttpReply>()
        val reader = owner.launch {
            // Curl can retry a reused stale socket below Ktor's send pipeline. A command gets a
            // fresh engine/session, with no previous connection and no authorization/redirect retry.
            val client = if (request.nonReplayable) newClient() else shared
            try {
                client.prepareRequest(baseUrl + request.target) {
                    method = when (request.method) {
                        BusinessHttpMethod.GET -> HttpMethod.Get
                        BusinessHttpMethod.POST -> HttpMethod.Post
                    }
                    header(HttpHeaders.Accept, request.accept)
                    header(HttpHeaders.Authorization, "Bearer $token")
                    header(HttpHeaders.XRequestId, request.requestId)
                    header(BusinessProtocolHeader, request.protocol)
                    request.commandNonce?.let { header(BusinessCommandNonceHeader, it) }
                    request.body?.let {
                        contentType(ContentType.parse(BusinessJsonContentType))
                        setBody(it)
                    }
                }.execute { response ->
                    headers.complete(KtorBusinessReply(
                        response.status.value, response.headers.getAll(HttpHeaders.ContentType)?.singleOrNull(),
                        response.headers.getAll(HttpHeaders.XRequestId)?.singleOrNull(), response.bodyAsChannel(),
                        coroutineContext.job,
                    ))
                    // HttpStatement owns the engine response. The caller consumes the shared channel
                    // in its own context (important for Flow invariants), then closes just this call.
                    awaitCancellation()
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) headers.completeExceptionally(failure)
                else headers.completeExceptionally(BusinessTransportUnavailable("${request.method} ${request.target} failed", failure))
                currentCoroutineContext().ensureActive()
                if (failure is CancellationException) throw failure
            } finally {
                if (request.nonReplayable) closeAndJoinHttpClient(client)
            }
        }
        return try {
            headers.await()
        } catch (failure: Throwable) {
            reader.cancel()
            throw failure
        }
    }
}

private class KtorBusinessReply(
    override val status: Int,
    override val contentType: String?,
    override val requestId: String?,
    private val body: ByteReadChannel,
    private val reader: Job,
) : BusinessHttpReply {
    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int = try {
        var count: Int
        do { count = body.readAvailable(destination, offset, length) } while (count == 0)
        count
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        if (failure is CancellationException) throw failure
        throw BusinessTransportUnavailable("Stream read failed (HTTP $status)", failure)
    }

    override fun close() {
        reader.cancel()
    }
}
