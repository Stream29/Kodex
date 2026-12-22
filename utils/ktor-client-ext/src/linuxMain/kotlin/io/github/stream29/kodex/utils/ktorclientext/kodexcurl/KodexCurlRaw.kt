/*
 * Derived from Ktor's Curl client engine.
 * Copyright 2014-2026 JetBrains s.r.o and contributors.
 * Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexcurl

import io.ktor.client.call.*
import io.ktor.client.engine.*
import io.ktor.client.plugins.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.util.*
import io.ktor.utils.io.*
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.io.Buffer
import libcurl.curl_slist
import libcurl.curl_slist_free_all
import kotlin.coroutines.coroutineContext

@OptIn(ExperimentalForeignApi::class, InternalAPI::class)
internal suspend fun HttpRequestData.toKodexCurlRequest(
    config: KodexCurlEngineConfig,
    callContext: Job,
): KodexCurlRequestData {
    val protocol = url.protocol.name
    val urlString = url.toString()
    val methodValue = method.value
    val contentLength = body.contentLength ?: headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: -1L
    val timeoutCapability = getCapabilityOrNull(HttpTimeoutCapability)
    val connectTimeout = timeoutCapability?.connectTimeoutMillis
    val socketTimeout = timeoutCapability?.socketTimeoutMillis
    val isUpgrade = isUpgradeRequest()
    val headers = headersToKodexCurl()
    val (content, contentJob) = try {
        body.toKodexCurlContent(callContext)
    } catch (cause: Throwable) {
        curl_slist_free_all(headers)
        throw cause
    }
    return KodexCurlRequestData(
        protocol = protocol,
        url = urlString,
        method = methodValue,
        headers = headers,
        proxy = config.proxy,
        content = content,
        contentJob = contentJob,
        contentLength = contentLength,
        connectTimeout = connectTimeout,
        socketTimeout = socketTimeout,
        callContext = callContext,
        isUpgradeRequest = isUpgrade,
        forceProxyTunneling = config.forceProxyTunneling,
        sslVerify = config.sslVerify,
        caInfo = config.caInfo,
        caPath = config.caPath,
        attributes = attributes,
    )
}

@OptIn(ExperimentalForeignApi::class)
internal class KodexCurlRequestData(
    val protocol: String,
    val url: String,
    val method: String,
    headers: CPointer<curl_slist>,
    val proxy: ProxyConfig?,
    val content: ByteReadChannel,
    private val contentJob: Job?,
    val contentLength: Long,
    val connectTimeout: Long?,
    val socketTimeout: Long?,
    val callContext: Job,
    val isUpgradeRequest: Boolean,
    val forceProxyTunneling: Boolean,
    val sslVerify: Boolean,
    val caInfo: String?,
    val caPath: String?,
    val attributes: Attributes,
) {
    private var requestHeaders: CPointer<curl_slist>? = headers
    private val contentDisposed = atomic(false)

    fun takeHeaders(): CPointer<curl_slist> = checkNotNull(requestHeaders).also {
        requestHeaders = null
    }

    fun cancelContent(cause: Throwable? = null) {
        if (content === ByteReadChannel.Empty) return
        if (!contentDisposed.compareAndSet(false, true)) return
        val cancellation = cause as? CancellationException
            ?: CancellationException("Kodex Curl request content cancelled", cause)
        var firstFailure: Throwable? = null
        try {
            content.cancel(cause ?: cancellation)
        } catch (failure: Throwable) {
            firstFailure = failure
        }
        try {
            contentJob?.cancel(cancellation)
        } catch (failure: Throwable) {
            val first = firstFailure
            if (first == null) firstFailure = failure
            else if (first !== failure && first.suppressedExceptions.none { it === failure }) {
                first.addSuppressed(failure)
            }
        }
        firstFailure?.let { throw it }
    }

    suspend fun cancelWriterAndJoin(cause: Throwable) {
        val job = contentJob ?: return
        val cancellation = cause as? CancellationException
            ?: CancellationException("Kodex Curl request content cancelled", cause)
        job.cancel(cancellation)
        job.join()
    }

    fun dispose(cause: Throwable? = null) {
        val headers = requestHeaders
        requestHeaders = null
        if (headers != null) curl_slist_free_all(headers)
        cancelContent(cause)
    }

    override fun toString(): String =
        "KodexCurlRequestData(url='$url', method='$method', content: $contentLength bytes)"
}

internal class KodexCurlResponseBuilder(
    val request: KodexCurlRequestData,
    val responseBody: KodexCurlResponseBodyData,
    val onHeaderBlockEnd: (KodexCurlResponseBuilder) -> Unit,
) {
    val headersBytes: Buffer = Buffer()
    var finalResponse: KodexCurlSuccess? = null
    var headerFailure: Throwable? = null
}

internal sealed class KodexCurlResponseData

internal class KodexCurlSuccess(
    val status: Int,
    val version: Long,
    val headersBytes: ByteArray,
    val responseBody: KodexCurlResponseBodyData,
) : KodexCurlResponseData() {
    override fun toString(): String = "KodexCurlSuccess($status)"
}

internal class KodexCurlFail(
    val cause: Throwable,
) : KodexCurlResponseData() {
    override fun toString(): String = "KodexCurlFail($cause)"
}

private suspend fun OutgoingContent.toKodexCurlContent(callContext: Job): Pair<ByteReadChannel, Job?> = when (this) {
    is OutgoingContent.ByteArrayContent -> {
        val bytes = bytes()
        ByteReadChannel(bytes, 0, bytes.size) to null
    }

    is OutgoingContent.WriteChannelContent -> CoroutineScope(coroutineContext + callContext).writer {
        writeTo(channel)
    }.let { it.channel to it.job }

    is OutgoingContent.ReadChannelContent -> readFrom() to null
    is OutgoingContent.NoContent -> ByteReadChannel.Empty to null
    is OutgoingContent.ContentWrapper -> delegate().toKodexCurlContent(callContext)
    is OutgoingContent.ProtocolUpgrade -> throw UnsupportedContentTypeException(this)
}
