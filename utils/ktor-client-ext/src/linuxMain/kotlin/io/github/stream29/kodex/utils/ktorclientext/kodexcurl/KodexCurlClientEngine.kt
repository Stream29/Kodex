/*
 * Derived from Ktor's Curl client engine.
 * Copyright 2014-2026 JetBrains s.r.o and contributors.
 * Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexcurl

import io.ktor.client.HttpClient
import io.ktor.client.engine.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.sse.*
import io.ktor.client.plugins.websocket.*
import io.ktor.client.request.*
import io.ktor.client.statement.HttpResponsePipeline
import io.ktor.client.utils.*
import io.ktor.http.*
import io.ktor.http.cio.*
import io.ktor.util.date.*
import io.ktor.utils.io.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.io.Source

internal class KodexCurlClientEngine(
    override val config: KodexCurlEngineConfig,
) : HttpClientEngineBase("kodex-curl") {
    override val supportedCapabilities = setOf(HttpTimeoutCapability, WebSocketCapability, SSECapability)

    private val curlProcessor = KodexCurlProcessor(coroutineContext)

    @OptIn(InternalAPI::class)
    override fun install(client: HttpClient) {
        super.install(client)
        client.responsePipeline.intercept(HttpResponsePipeline.Transform) { container ->
            val body = container.response
            if (container.expectedType.type == ByteReadChannel::class && body is ByteReadChannel) {
                proceedWith(container.copy(response = CurlReadChannel(body)))
            }
        }
    }

    @OptIn(InternalAPI::class)
    override suspend fun execute(data: HttpRequestData): HttpResponseData {
        val callContext = callContext()
        val requestTime = GMTDate()
        val request = data.toKodexCurlRequest(config, callContext.job)
        return try {
            val responseData = curlProcessor.executeRequest(request)

            with(responseData) {
                val headerBytes = ByteReadChannel(headersBytes).apply {
                    readLineStrict()
                }
                val rawHeaders = parseHeaders(headerBytes)
                val headers = rawHeaders.toBuilder().apply {
                    dropCompressionHeaders(data.method, data.attributes)
                }.build()
                rawHeaders.release()

                val status = HttpStatusCode.fromValue(status)
                val adaptedResponseBody: Any = when {
                    data.isUpgradeRequest() && status == HttpStatusCode.SwitchingProtocols -> {
                        val websocket = responseBody as KodexCurlWebSocketResponseBody
                        val webSocketConfig = data.attributes[WEBSOCKETS_KEY]
                        KodexCurlWebSocketSession(
                            websocket = websocket,
                            callContext = callContext,
                            outgoingFramesConfig = webSocketConfig.channelsConfig.outgoing,
                            curlProcessor = curlProcessor,
                        )
                    }

                    data.isUpgradeRequest() -> ByteReadChannel.Empty
                    else -> {
                        val httpResponse = responseBody as KodexCurlHttpResponseBody
                        data.attributes.getOrNull(ResponseAdapterAttributeKey)
                            ?.adapt(data, status, headers, httpResponse.bodyChannel, data.body, callContext)
                            ?: httpResponse.bodyChannel
                    }
                }

                HttpResponseData(
                    status,
                    requestTime,
                    headers,
                    version.fromKodexCurl(),
                    adaptedResponseBody,
                    callContext,
                )
            }
        } catch (cause: Throwable) {
            withContext(NonCancellable) { request.cancelWriterAndJoin(cause) }
            throw cause
        }
    }

    override fun close() {
        super.close()
        curlProcessor.close()
    }
}

// Ktor's channel transformer cancels the response before its copy job rethrows
// a transport error. The output channel can therefore publish cancellation first.
private class CurlReadChannel(private val channel: ByteReadChannel) : ByteReadChannel by channel {
    override val closedCause: Throwable?
        get() = channel.closedCause?.let { if (it is CancellationException) it.ioFailure() else it }

    @OptIn(InternalAPI::class)
    override val readBuffer: Source
        get() = try {
            channel.readBuffer
        } catch (failure: CancellationException) {
            throw failure.ioFailure()
        }

    override suspend fun awaitContent(min: Int): Boolean = try {
        channel.awaitContent(min)
    } catch (failure: CancellationException) {
        currentCoroutineContext().ensureActive()
        throw failure.ioFailure()
    }

    private fun CancellationException.ioFailure(): Throwable {
        // ByteChannel copies cancellation when exposing the close token.
        var origin: Throwable? = cause
        while (origin is CancellationException) origin = origin.cause
        return origin as? IOException ?: this
    }
}
