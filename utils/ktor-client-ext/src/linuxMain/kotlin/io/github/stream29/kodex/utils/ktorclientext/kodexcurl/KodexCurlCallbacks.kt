/*
 * Derived from Ktor's Curl client engine.
 * Copyright 2014-2026 JetBrains s.r.o and contributors.
 * Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexcurl

import io.ktor.utils.io.*
import io.ktor.utils.io.core.*
import kotlinx.cinterop.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.io.Buffer
import libcurl.CURL_PREREQFUNC_ABORT
import libcurl.CURL_PREREQFUNC_OK
import platform.posix.size_t

@OptIn(ExperimentalForeignApi::class)
internal fun onKodexCurlPrereq(
    clientp: COpaquePointer?,
    connPrimaryIp: CPointer<ByteVar>?,
    connLocalIp: CPointer<ByteVar>?,
    connPrimaryPort: Int,
    connLocalPort: Int,
): Int = try {
    (clientp?.fromCPointer<KodexCurlResponseBodyData>() as? KodexCurlHttpResponseBody)?.onConnected()
    CURL_PREREQFUNC_OK
} catch (_: Throwable) {
    CURL_PREREQFUNC_ABORT
}

@OptIn(ExperimentalForeignApi::class)
internal fun onKodexCurlHeadersReceived(
    buffer: CPointer<ByteVar>,
    size: size_t,
    count: size_t,
    userdata: COpaquePointer,
): size_t {
    var response: KodexCurlResponseBuilder? = null
    return try {
        val builder = userdata.fromCPointer<KodexCurlResponseBuilder>()
        response = builder
        val chunkSize = (size * count).toLong()
        if (chunkSize > 0L) {
            builder.responseBody.onNetworkActivity()
            if (builder.finalResponse == null) {
                builder.headersBytes.writeFully(buffer, 0L, chunkSize)
                if (isHeaderBlockEnd(chunkSize, buffer)) {
                    builder.onHeaderBlockEnd(builder)
                }
            }
        }
        chunkSize.convert()
    } catch (cause: Throwable) {
        response?.let { if (it.headerFailure == null) it.headerFailure = cause }
        KodexLibcurl.WRITEFUNC_ERROR
    }
}

@OptIn(ExperimentalForeignApi::class)
private fun isHeaderBlockEnd(chunkSize: Long, buffer: CPointer<ByteVar>): Boolean =
    (chunkSize == 2L && buffer[0] == 0x0D.toByte() && buffer[1] == 0x0A.toByte()) ||
        (chunkSize == 1L && buffer[0] == 0x0A.toByte())

@OptIn(ExperimentalForeignApi::class)
internal fun onKodexCurlBodyChunkReceived(
    buffer: CPointer<ByteVar>,
    size: size_t,
    count: size_t,
    userdata: COpaquePointer,
): size_t {
    val wrapper = userdata.fromCPointer<KodexCurlResponseBodyData>()
    return wrapper.onBodyChunkReceived(buffer, size, count)
}

@OptIn(ExperimentalForeignApi::class)
internal fun onKodexCurlBodyChunkRequested(
    buffer: CPointer<ByteVar>,
    size: size_t,
    count: size_t,
    dataRef: COpaquePointer,
): size_t {
    val wrapper: KodexCurlRequestBodyData = dataRef.fromCPointer()
    if (wrapper.isAwaitingContent()) {
        wrapper.sendPaused = true
        return KodexLibcurl.READFUNC_PAUSE
    }
    val body = wrapper.body
    val requested = (size * count).toInt()

    if (body.isClosedForRead) {
        return if (body.closedCause != null) KodexLibcurl.READFUNC_ABORT else 0.convert()
    }
    val readCount = try {
        body.readAvailable(1) { source: Buffer ->
            source.readAvailable(buffer, 0, requested)
        }
    } catch (_: Throwable) {
        return KodexLibcurl.READFUNC_ABORT
    }
    if (readCount > 0) {
        wrapper.onNetworkActivity()
        return readCount.convert()
    }

    wrapper.sendPaused = true
    wrapper.scheduleAwaitContent()
    return KodexLibcurl.READFUNC_PAUSE
}

internal class KodexCurlRequestBodyData(
    val body: ByteReadChannel,
    val callContext: Job,
    val onUnpause: () -> Unit,
    val onNetworkActivity: () -> Unit,
) {
    var sendPaused: Boolean = false
    private var awaitContentJob: Job? = null

    fun isAwaitingContent(): Boolean = awaitContentJob?.isCompleted == false

    fun scheduleAwaitContent() {
        if (isAwaitingContent()) return
        val job = CoroutineScope(callContext).launch {
            try {
                body.awaitContent()
            } catch (_: Throwable) {
                // The next Curl callback observes the read failure.
            }
        }
        awaitContentJob = job
        job.invokeOnCompletion { cause -> if (cause == null) onUnpause() }
    }

    fun cancelAwaitContent(cause: Throwable? = null) {
        val job = awaitContentJob ?: return
        awaitContentJob = null
        val cancellation = cause as? CancellationException
            ?: CancellationException("Kodex Curl request content wait cancelled", cause)
        job.cancel(cancellation)
    }
}

internal interface KodexCurlResponseBodyData {
    @OptIn(ExperimentalForeignApi::class)
    fun onBodyChunkReceived(buffer: CPointer<ByteVar>, size: size_t, count: size_t): size_t

    fun onNetworkActivity() {}

    fun close(cause: Throwable? = null)
}
