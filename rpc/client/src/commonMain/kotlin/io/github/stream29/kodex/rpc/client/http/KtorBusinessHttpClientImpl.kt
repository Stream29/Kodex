package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessHttpConnectTimeout
import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.env.protocol.validateBackendEndpoint
import io.github.stream29.kodex.rpc.contract.http.AuthBusiness
import io.github.stream29.kodex.rpc.contract.http.AuthRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpMethod
import io.github.stream29.kodex.rpc.contract.http.SubjectHeader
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

public actual suspend fun <R> withBearerBusinessHttpClient(
    baseUrl: String,
    token: String,
    protocolVersion: String,
    createClient: (HttpClientConfig<*>.() -> Unit) -> HttpClient,
    allowInsecureLoopback: Boolean,
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R {
    require(token.isNotBlank() && token.all { it.code in 33..126 }) { "Invalid bearer credential" }
    return withKtorClient(baseUrl, token, protocolVersion, createClient, allowInsecureLoopback, block)
}

public actual suspend fun <R> withAnonymousAuthClient(
    baseUrl: String,
    protocolVersion: String,
    createClient: (HttpClientConfig<*>.() -> Unit) -> HttpClient,
    allowInsecureLoopback: Boolean,
    block: suspend CoroutineScope.(AuthBusiness) -> R,
): R = withKtorClient(baseUrl, null, protocolVersion, createClient, allowInsecureLoopback) { block(httpAuthBusiness(it)) }

private suspend fun <R> withKtorClient(
    baseUrl: String,
    token: String?,
    protocolVersion: String,
    createClient: (HttpClientConfig<*>.() -> Unit) -> HttpClient,
    allowInsecureLoopback: Boolean,
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R = coroutineScope {
    val endpoint = validateBackendEndpoint(baseUrl, allowInsecureLoopback = allowInsecureLoopback)
    val newClient = {
        createClient {
            followRedirects = false
            expectSuccess = false
            install(HttpSend) { maxSendCount = 1 }
            install(HttpTimeout) { connectTimeoutMillis = BusinessHttpConnectTimeout.inWholeMilliseconds }
        }
    }
    newClient().useOwnedHttpClient { shared ->
        val transport = KtorBusinessTransport(
            endpoint.httpBaseUrl,
            token,
            endpoint.origin.takeIf { token == null },
            shared,
            newClient,
        )
        coroutineScope { block(businessHttpClient(protocolVersion, transport)) }
    }
}

private val OwnedHttpClientCloseTimeout = 2.seconds

private suspend fun <R> HttpClient.useOwnedHttpClient(block: suspend (HttpClient) -> R): R {
    var primaryFailure: Throwable? = null
    try {
        return block(this)
    } catch (failure: Throwable) {
        primaryFailure = failure
        throw failure
    } finally {
        try {
            closeOwnedHttpClient(this)
        } catch (closeFailure: Throwable) {
            val originalFailure = primaryFailure
            if (originalFailure == null) throw closeFailure
            if (originalFailure !== closeFailure) originalFailure.addSuppressed(closeFailure)
        }
    }
}

private suspend fun closeOwnedHttpClient(client: HttpClient) {
    val clientJob = client.coroutineContext[Job]
    val engineJob = client.engine.coroutineContext[Job]
    withContext(NonCancellable) {
        var closeFailure: Throwable? = null
        try {
            client.close()
        } catch (failure: Throwable) {
            closeFailure = failure
            client.cancel()
            engineJob?.cancel()
        }
        val drained = withTimeoutOrNull(OwnedHttpClientCloseTimeout) {
            clientJob?.join()
            engineJob?.join()
            Unit
        }
        if (drained == null) {
            client.cancel()
            engineJob?.cancel()
        }
        if (closeFailure != null) throw closeFailure
    }
}

private val InvitationOriginTargets: Set<String> = setOf(
    AuthRoutes.lookupTenantInvitation.pathTemplate,
    AuthRoutes.sendInvitationEmailCode.pathTemplate,
    AuthRoutes.acceptTenantInvitation.pathTemplate,
)

private class KtorBusinessTransport(
    private val baseUrl: String,
    private val token: String?,
    private val anonymousOrigin: String?,
    private val shared: HttpClient,
    private val newClient: () -> HttpClient,
) : BusinessHttpTransport {
    override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
        val headers = CompletableDeferred<BusinessHttpReply>()
        val reader = owner.launch {
            // Curl can retry a stale socket below Ktor's send pipeline. Only NeverReplay
            // needs a fresh engine; turn controls are deduplicated by their command ID.
            val client = if (request.nonReplayable) newClient() else shared
            val readerJob = coroutineContext.job
            var primaryFailure: Throwable? = null
            try {
                client.prepareRequest(baseUrl + request.target) {
                    method = when (request.method) {
                        BusinessHttpMethod.GET -> HttpMethod.Get
                        BusinessHttpMethod.POST -> HttpMethod.Post
                    }
                    header(HttpHeaders.Accept, request.accept)
                    if (token != null) header(HttpHeaders.Authorization, "Bearer $token")
                    if (anonymousOrigin != null && request.method == BusinessHttpMethod.POST && request.target in InvitationOriginTargets) {
                        header(HttpHeaders.Origin, anonymousOrigin)
                    }
                    header(HttpHeaders.XRequestId, request.requestId)
                    this.headers.remove(BusinessProtocolHeader)
                    header(BusinessProtocolHeader, request.protocol)
                    request.commandNonce?.let { header(BusinessCommandNonceHeader, it) }
                    request.expectedSubject?.let { header(SubjectHeader, it) }
                    request.body?.let {
                        contentType(ContentType.parse(BusinessJsonContentType))
                        setBody(it)
                    }
                }.execute { response ->
                    headers.complete(KtorBusinessReply(
                        response.status.value, response.headers.getAll(HttpHeaders.ContentType)?.singleOrNull(),
                        response.headers.getAll(HttpHeaders.XRequestId)?.singleOrNull(), response.bodyAsChannel(),
                        readerJob,
                    ))
                    // HttpStatement owns the engine response. The caller consumes the shared channel
                    // in its own context (important for Flow invariants), then closes just this call.
                    awaitCancellation()
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) {
                    primaryFailure = failure
                    headers.completeExceptionally(failure)
                    currentCoroutineContext().ensureActive()
                    throw failure
                } else {
                    val transportFailure = BusinessTransportUnavailable("${request.method} ${request.target} failed", failure)
                    primaryFailure = transportFailure
                    headers.completeExceptionally(transportFailure)
                    currentCoroutineContext().ensureActive()
                }
            } catch (failure: Throwable) {
                primaryFailure = failure
                throw failure
            } finally {
                if (request.nonReplayable) {
                    try {
                        closeOwnedHttpClient(client)
                    } catch (closeFailure: Throwable) {
                        val originalFailure = primaryFailure
                        if (originalFailure == null) throw closeFailure
                        if (originalFailure !== closeFailure) originalFailure.addSuppressed(closeFailure)
                    }
                }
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
