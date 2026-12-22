/*
 * Derived from Ktor's Curl client engine.
 * Copyright 2014-2026 JetBrains s.r.o and contributors.
 * Use of this source code is governed by the Apache 2.0 license.
 */

package io.github.stream29.kodex.utils.ktorclientext.kodexcurl

import io.ktor.client.engine.*
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.*
import io.ktor.client.plugins.websocket.*
import io.ktor.utils.io.*
import io.ktor.utils.io.core.*
import io.ktor.utils.io.locks.*
import kotlinx.atomicfu.atomic
import kotlinx.cinterop.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DisposableHandle
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import libcurl.*
import platform.posix.getenv
import platform.posix.size_tVar
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

// Local to Curl release. Identity traversal is bounded even for a supplied
// exception graph that already contains a cycle.
private fun curlFailureGraph(root: Throwable): List<Throwable> {
    val visited = mutableListOf<Throwable>()
    val pending = mutableListOf(root)
    while (pending.isNotEmpty()) {
        val current = pending.removeAt(pending.lastIndex)
        if (visited.any { it === current }) continue
        visited += current
        current.cause?.let { pending += it }
        pending.addAll(current.suppressedExceptions)
    }
    return visited
}

private fun attachCurlCleanup(
    primary: Throwable,
    cleanup: Throwable,
    recorded: MutableList<Pair<Throwable, Throwable>>,
    parent: Throwable = primary,
): Throwable {
    val existing = curlFailureGraph(primary)
    if (existing.any { it === cleanup }) return cleanup
    val remembered = recorded.firstOrNull { it.first === cleanup }?.second
    if (remembered != null && existing.any { it === remembered }) return remembered
    val candidate = remembered ?: cleanup
    val incoming = curlFailureGraph(candidate)
    // An exception whose cause already reaches the primary cannot be attached
    // by identity without a cycle. Preserve its diagnostic context without
    // linking that unsafe graph (or duplicating an already-reachable secondary).
    val secondary = if (incoming.any { node -> existing.any { it === node } }) {
        IOException("Curl cleanup graph overlaps the primary: $cleanup")
    } else candidate
    recorded.removeAll { it.first === cleanup }
    recorded += cleanup to secondary
    parent.addSuppressed(secondary)
    return secondary
}

@OptIn(ExperimentalForeignApi::class)
private class RequestHolder(
    val token: Any,
    val responseCompletable: CompletableDeferred<KodexCurlSuccess>,
    val requestHeaders: CPointer<curl_slist>,
    val responseDataRef: StableRef<KodexCurlResponseBuilder>,
    val requestWrapper: StableRef<KodexCurlRequestBodyData>,
    val responseWrapper: StableRef<KodexCurlResponseBodyData>,
) {
    var cancellationHandler: DisposableHandle? = null

    fun dispose(onFailure: (Throwable) -> Unit) {
        fun attempt(block: () -> Unit) {
            try {
                block()
            } catch (failure: Throwable) {
                onFailure(failure)
            }
        }
        attempt { cancellationHandler?.dispose() }
        attempt { curl_slist_free_all(requestHeaders) }
        attempt { responseDataRef.dispose() }
        attempt { requestWrapper.dispose() }
        attempt { responseWrapper.dispose() }
    }
}

@OptIn(ExperimentalForeignApi::class)
internal class KodexCurlRequestHandle(
    val easyHandle: EasyHandle,
    val token: Any,
)

@OptIn(InternalAPI::class, ExperimentalForeignApi::class)
internal class KodexCurlMultiApiHandler : Closeable {
    private val activeHandles: MutableMap<EasyHandle, RequestHolder> = mutableMapOf()
    private val pendingWebSocketSends: MutableMap<EasyHandle, PendingWebSocketFrame> = linkedMapOf()
    private val closed = atomic(false)
    private val nativeLifecycleLock = SynchronizedObject()

    private val multiHandle: MultiHandle = curl_multi_init()
        ?: error("Could not initialize a Curl multi handle")

    init {
        try {
            curl_multi_setopt(multiHandle, CURLMOPT_PIPELINING, CURLPIPE_MULTIPLEX).verify()
        } catch (primary: Throwable) {
            try {
                curl_multi_cleanup(multiHandle).verify()
            } catch (cleanup: Throwable) {
                attachCurlCleanup(primary, cleanup, mutableListOf())
            }
            throw primary
        }
    }

    private val easyHandlesToUnpauseLock = SynchronizedObject()
    private val easyHandlesToUnpause: MutableList<UnpauseRequest> = mutableListOf()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val closeCause = CancellationException("Kodex Curl client engine closed")
        var firstFailure: Throwable? = null
        val recorded = mutableListOf<Pair<Throwable, Throwable>>()
        var holderCleanup: Throwable? = null
        fun attempt(block: () -> Unit) {
            try {
                block()
            } catch (cause: Throwable) {
                val first = firstFailure
                if (first == null) firstFailure = cause
                else attachCurlCleanup(first, cause, recorded)
            }
        }
        attempt {
            if (activeHandles.isNotEmpty()) memScoped { drainCompletedTransfers(alloc(), recorded) }
        }
        for ((handle, holder) in activeHandles.toList()) {
            attempt {
                finishRequest(
                    handle, holder, null, closeCause,
                    recorded = recorded, cleanupRoot = holderCleanup,
                )?.let { holderCleanup = it; throw it }
            }
        }

        activeHandles.clear()
        attempt {
            synchronized(nativeLifecycleLock) {
                curl_multi_cleanup(multiHandle).verify()
            }
        }
        firstFailure?.let { throw it }
    }

    fun scheduleRequest(
        request: KodexCurlRequestData,
        deferred: CompletableDeferred<KodexCurlSuccess>,
        onCancellation: (KodexCurlRequestHandle, Throwable) -> Unit,
    ) {
        var easyHandle: EasyHandle? = null
        var responseBody: KodexCurlResponseBodyData? = null
        var responseDataRef: StableRef<KodexCurlResponseBuilder>? = null
        var requestWrapperRef: StableRef<KodexCurlRequestBodyData>? = null
        var responseWrapperRef: StableRef<KodexCurlResponseBodyData>? = null
        var requestHeaders: CPointer<curl_slist>? = null
        var requestHolder: RequestHolder? = null
        var addFailed = false

        try {
            val handle = curl_easy_init() ?: error("Could not initialize a Curl easy handle")
            easyHandle = handle
            val requestHandle = KodexCurlRequestHandle(handle, Any())
            val body = if (request.isUpgradeRequest) {
                val webSocketConfig = request.attributes[WEBSOCKETS_KEY]
                KodexCurlWebSocketResponseBody(
                    easyHandle = handle,
                    incomingFramesConfig = webSocketConfig.channelsConfig.incoming,
                    maxFrameSize = webSocketConfig.maxFrameSize,
                )
            } else {
                KodexCurlHttpResponseBody(request.callContext) {
                    unpauseEasyHandle(requestHandle, UnpauseDirection.Recv)
                }
            }
            responseBody = body
            val responseData = KodexCurlResponseBuilder(request, body) { handleHeaderBlockEnd(handle, it) }
            responseDataRef = StableRef.create(responseData)
            val responseDataPointer = checkNotNull(responseDataRef).asCPointer()
            responseWrapperRef = StableRef.create(body)
            val responseWrapperPointer = checkNotNull(responseWrapperRef).asCPointer()
            val requestBody = KodexCurlRequestBodyData(
                body = request.content,
                callContext = request.callContext,
                onUnpause = { unpauseEasyHandle(requestHandle, UnpauseDirection.Send) },
                onNetworkActivity = body::onNetworkActivity,
            )
            requestWrapperRef = StableRef.create(requestBody)
            val requestWrapperPointer = checkNotNull(requestWrapperRef).asCPointer()
            requestHeaders = request.takeHeaders()
            val requestHeadersPointer = checkNotNull(requestHeaders)
            val holder = RequestHolder(
                token = requestHandle.token,
                responseCompletable = deferred,
                requestHeaders = requestHeadersPointer,
                responseDataRef = checkNotNull(responseDataRef),
                requestWrapper = checkNotNull(requestWrapperRef),
                responseWrapper = checkNotNull(responseWrapperRef),
            )
            requestHolder = holder
            responseDataRef = null
            requestWrapperRef = null
            responseWrapperRef = null
            requestHeaders = null

            setupMethod(handle, request.method, request.contentLength)
            handle.apply {
                option(CURLOPT_READDATA, requestWrapperPointer)
                option(CURLOPT_READFUNCTION, staticCFunction(::onKodexCurlBodyChunkRequested))
                option(CURLOPT_URL, request.url)
                if (!request.isUpgradeRequest && request.protocol in HTTP_PROTOCOLS) {
                    // Wait for a pending TLS handshake before opening another connection.
                    option(CURLOPT_HTTP_VERSION, CURL_HTTP_VERSION_2TLS)
                    option(CURLOPT_PIPEWAIT, 1L)
                }
                option(CURLOPT_HTTPHEADER, requestHeadersPointer)
                option(CURLOPT_HEADERFUNCTION, staticCFunction(::onKodexCurlHeadersReceived))
                option(CURLOPT_HEADERDATA, responseDataPointer)
                option(CURLOPT_WRITEFUNCTION, staticCFunction(::onKodexCurlBodyChunkReceived))
                option(CURLOPT_WRITEDATA, responseWrapperPointer)
                option(CURLOPT_ACCEPT_ENCODING, "")
                request.connectTimeout?.let { timeout ->
                    option(
                        CURLOPT_CONNECTTIMEOUT_MS,
                        if (timeout == HttpTimeoutConfig.INFINITE_TIMEOUT_MS) Long.MAX_VALUE else timeout,
                    )
                }
                option(CURLOPT_SUPPRESS_CONNECT_HEADERS, 1L)
                if (!request.isUpgradeRequest) {
                    option(CURLOPT_PREREQDATA, responseWrapperPointer)
                    option(CURLOPT_PREREQFUNCTION, staticCFunction(::onKodexCurlPrereq))
                }
                request.proxy?.let { proxy ->
                    option(CURLOPT_PROXY, fixProxyUrl(proxy.toString(), proxy.type))
                    if (request.forceProxyTunneling) option(CURLOPT_HTTPPROXYTUNNEL, 1L)
                }
                if (!request.sslVerify) {
                    option(CURLOPT_SSL_VERIFYPEER, 0L)
                    option(CURLOPT_SSL_VERIFYHOST, 0L)
                }
                request.caPath?.let { option(CURLOPT_CAPATH, it) }
                request.caInfo?.let { option(CURLOPT_CAINFO, it) }
            }

            activeHandles[handle] = holder
            holder.cancellationHandler = request.callContext.invokeOnCompletion { cause ->
                if (cause != null) onCancellation(requestHandle, cause)
            }

            val addStatus = curl_multi_add_handle(multiHandle, handle)
            if (addStatus != CURLM_OK) {
                addFailed = true
                addStatus.verify()
            }
        } catch (cause: Throwable) {
            val recorded = mutableListOf<Pair<Throwable, Throwable>>()
            fun release(block: () -> Unit) {
                try {
                    block()
                } catch (cleanup: Throwable) {
                    attachCurlCleanup(cause, cleanup, recorded)
                }
            }
            easyHandle?.let { handle ->
                activeHandles.remove(handle)
                release { curl_easy_cleanup(handle) }
            }
            val holder = requestHolder
            if (holder != null) {
                release {
                    holder.dispose(onFailure = { cleanup -> attachCurlCleanup(cause, cleanup, recorded) })
                }
            } else {
                release { requestHeaders?.let(::curl_slist_free_all) }
                release { responseDataRef?.dispose() }
                release { requestWrapperRef?.dispose() }
                release { responseWrapperRef?.dispose() }
            }
            release { responseBody?.close(cause) }
            release { request.dispose(cause) }
            release { deferred.completeExceptionally(cause) }
            if (addFailed) throw cause
        }
    }

    fun cancelRequest(request: KodexCurlRequestHandle, cause: Throwable) {
        if (closed.value) return
        val holder = activeHandles[request.easyHandle] ?: return
        if (holder.token !== request.token) return
        removeEasyHandle(request.easyHandle, cause)
    }

    fun cancelWebSocket(websocket: KodexCurlWebSocketResponseBody, cause: Throwable) {
        val easyHandle = websocket.easyHandle
        val holder = activeHandles[easyHandle] ?: return
        if (holder.responseWrapper.get() !== websocket) return
        removeEasyHandle(easyHandle, cause)
    }

    fun perform(transfersRunning: IntVarOf<Int>) {
        if (activeHandles.isEmpty()) return

        val pendingUnpauses = synchronized(easyHandlesToUnpauseLock) {
            if (easyHandlesToUnpause.isEmpty()) {
                null
            } else {
                easyHandlesToUnpause.toList().also { easyHandlesToUnpause.clear() }
            }
        }
        if (pendingUnpauses != null) {
            for (request in pendingUnpauses) {
                val handle = request.handle
                val holder = activeHandles[handle.easyHandle] ?: continue
                if (holder.token !== handle.token) continue
                val requestBody = holder.requestWrapper.get()
                val httpBody = holder.responseWrapper.get() as? KodexCurlHttpResponseBody
                when (request.direction) {
                    UnpauseDirection.Recv -> {
                        if (httpBody == null) continue
                        if (httpBody.bodyChannel.isClosedForWrite) {
                            removeEasyHandle(
                                handle.easyHandle,
                                httpBody.bodyChannel.closedCause
                                    ?: CancellationException("Response body channel was cancelled"),
                            )
                            continue
                        }
                        if (!httpBody.onRecvResumed()) continue
                        val mask = if (requestBody.sendPaused) CURLPAUSE_SEND else CURLPAUSE_CONT
                        val pauseStatus = curl_easy_pause(handle.easyHandle, mask)
                        if (pauseStatus != CURLE_OK) {
                            val cause = if (httpBody.bodyChannel.isClosedForWrite) {
                                httpBody.bodyChannel.closedCause
                                    ?: CancellationException("Response body channel was cancelled")
                            } else {
                                IOException("Curl unpause failed: ${pauseStatus.errorMessage}")
                            }
                            removeEasyHandle(handle.easyHandle, cause)
                        }
                    }

                    UnpauseDirection.Send -> {
                        if (!requestBody.sendPaused) continue
                        requestBody.sendPaused = false
                        val mask = if (httpBody?.paused == true) CURLPAUSE_RECV else CURLPAUSE_CONT
                        val pauseStatus = curl_easy_pause(handle.easyHandle, mask)
                        if (pauseStatus != CURLE_OK) {
                            removeEasyHandle(
                                handle.easyHandle,
                                requestBody.body.closedCause
                                    ?: IOException("Curl unpause failed: ${pauseStatus.errorMessage}"),
                            )
                        }
                    }
                }
            }
            if (activeHandles.isEmpty()) return
        }
        curl_multi_perform(multiHandle, transfersRunning.ptr).verify()
        drainCompletedTransfers(transfersRunning)
        if (activeHandles.isEmpty()) return
        handleSocketTimeouts()
        if (activeHandles.isEmpty()) return
        flushPendingWebSocketFrames()
        if (activeHandles.isEmpty()) return
        curl_multi_poll(multiHandle, null, 0.toUInt(), effectivePollTimeoutMs(), null).verify()
        handleSocketTimeouts()
    }

    private fun effectivePollTimeoutMs(): Int =
        if (pendingWebSocketSends.isEmpty()) {
            pollTimeout
        } else {
            minOf(pollTimeout, WebSocketSendRetryIntervalMs).coerceAtLeast(0)
        }

    fun hasHandlers(): Boolean = activeHandles.isNotEmpty()

    fun wakeup() {
        synchronized(nativeLifecycleLock) {
            if (!closed.value) curl_multi_wakeup(multiHandle)
        }
    }

    fun sendWebSocketFrame(
        websocket: KodexCurlWebSocketResponseBody,
        flags: Int,
        data: ByteArray,
        completionHandler: CompletableDeferred<Unit>,
    ) {
        val easyHandle = websocket.easyHandle
        // A queued frame can outlive its native handle, or the pointer can be reused.
        if (activeHandles[easyHandle]?.responseWrapper?.get() !== websocket) {
            completionHandler.completeExceptionally(IOException("WebSocket connection is no longer active"))
            return
        }
        if (easyHandle in pendingWebSocketSends) {
            completionHandler.completeExceptionally(
                IllegalStateException("WebSocket already has an in-flight frame send"),
            )
            return
        }
        pendingWebSocketSends[easyHandle] = PendingWebSocketFrame(flags, data, completionHandler)
    }

    private fun flushPendingWebSocketFrames() {
        if (pendingWebSocketSends.isEmpty()) return
        val snapshot = pendingWebSocketSends.entries.map { it.key to it.value }
        for ((easyHandle, frame) in snapshot) {
            if (pendingWebSocketSends[easyHandle] !== frame) continue
            val completed = try {
                trySendWebSocketFrameStep(easyHandle, frame)
            } catch (cause: Throwable) {
                removeEasyHandle(easyHandle, cause)
                continue
            }
            if (completed) {
                pendingWebSocketSends.remove(easyHandle)
                frame.completionHandler.complete(Unit)
            }
        }
    }

    private fun trySendWebSocketFrameStep(
        easyHandle: EasyHandle,
        frame: PendingWebSocketFrame,
    ): Boolean = memScoped {
        val sent = alloc<size_tVar>()
        val data = frame.data
        data.usePinned { pinned ->
            while (!frame.deadline.hasPassedNow()) {
                val remaining = data.size - frame.offset
                val bufferStart = if (remaining > 0) pinned.addressOf(frame.offset) else null
                val sendFlags = when {
                    data.isEmpty() -> frame.flags
                    frame.offset > 0 -> CURLWS_OFFSET
                    else -> frame.flags or CURLWS_OFFSET
                }
                val fragSize = if (frame.offset > 0 || data.isEmpty()) 0L else data.size.toLong()
                sent.value = 0.convert()
                val status = curl_ws_send(
                    curl = easyHandle,
                    buffer_arg = bufferStart,
                    buflen = remaining.convert(),
                    sent = sent.ptr,
                    fragsize = fragSize.convert(),
                    flags = sendFlags.convert(),
                )
                when (status) {
                    CURLE_OK -> {
                        val written = sent.value.toInt()
                        frame.offset += written
                        if (data.isEmpty() || frame.offset >= data.size) return@usePinned true
                        if (written == 0) return@usePinned false
                    }

                    CURLE_AGAIN -> return@usePinned false

                    else -> status.verify()
                }
            }
            throw SocketTimeoutException("Timed out waiting for WebSocket socket to become writable")
        }
    }

    private fun drainCompletedTransfers(
        messagesLeft: IntVarOf<Int>,
        sharedRecorded: MutableList<Pair<Throwable, Throwable>>? = null,
    ) {
        var firstFailure: Throwable? = null
        var recorded = sharedRecorded
        do {
            val message = curl_multi_info_read(multiHandle, messagesLeft.ptr)?.pointed ?: break
            try {
                val easyHandle = message.easy_handle ?: error("Curl completed a null easy handle")
                val holder = activeHandles[easyHandle] ?: continue
                val result = processCompletedEasyHandle(
                    message = message.msg,
                    easyHandle = easyHandle,
                    result = message.data.result,
                    holder = holder,
                )
                val cause = (result as? KodexCurlFail)?.cause
                if (sharedRecorded != null) {
                    finishRequest(easyHandle, holder, result, cause, recorded = sharedRecorded)
                } else {
                    finishRequest(easyHandle, holder, result, cause)
                }
            } catch (failure: Throwable) {
                val first = firstFailure
                if (first == null) {
                    firstFailure = failure
                } else {
                    val shared = recorded ?: mutableListOf<Pair<Throwable, Throwable>>().also { recorded = it }
                    attachCurlCleanup(first, failure, shared)
                }
            }
        } while (messagesLeft.value != 0)
        firstFailure?.let { throw it }
    }

    private fun removeEasyHandle(easyHandle: EasyHandle, cause: Throwable) {
        val holder = activeHandles[easyHandle] ?: return
        finishRequest(easyHandle, holder, null, cause)
    }

    private fun finishRequest(
        easyHandle: EasyHandle,
        holder: RequestHolder,
        result: KodexCurlResponseData?,
        cause: Throwable?,
        recorded: MutableList<Pair<Throwable, Throwable>> = mutableListOf(),
        cleanupRoot: Throwable? = null,
    ): Throwable? {
        // Keep this actual holder reachable until its promise has a terminal
        // outcome. A returned CurlFail is just as primary as a thrown getInfo.
        var primary = cause
        var cleanupFailed = false
        var firstCleanup = cleanupRoot
        fun recordCleanup(cleanup: Throwable) {
            cleanupFailed = true
            val original = primary
            if (original == null) {
                primary = cleanup
                firstCleanup = cleanup
            } else {
                val attached = attachCurlCleanup(original, cleanup, recorded, firstCleanup ?: original)
                if (firstCleanup == null) firstCleanup = attached
            }
        }
        fun attempt(block: () -> Unit) {
            try {
                block()
            } catch (cleanup: Throwable) {
                recordCleanup(cleanup)
            }
        }
        val builder = holder.responseDataRef.get()
        val requestBodyData = holder.requestWrapper.get()
        if (result == null && !closed.value) {
            // An unanswered stream may already share an H2 connection. Only discard
            // a known HTTP/1 transport; closing the multi releases the pool itself.
            var discard = false
            attempt {
                memScoped {
                    val version = alloc<LongVar>()
                    easyHandle.getInfo(CURLINFO_HTTP_VERSION, version.ptr)
                    discard = version.value == CURL_HTTP_VERSION_1_0 || version.value == CURL_HTTP_VERSION_1_1
                }
            }
            if (discard) attempt { easyHandle.option(CURLOPT_FORBID_REUSE, 1L) }
        }
        attempt { curl_multi_remove_handle(multiHandle, easyHandle).verify() }
        attempt { curl_easy_cleanup(easyHandle) }
        attempt { builder.headersBytes.clear() }
        // StableRefs and request headers remain alive through easy cleanup.
        attempt { holder.dispose(::recordCleanup) }
        requestBodyData.cancelAwaitContent(primary)
        try {
            builder.request.cancelContent(primary)
        } catch (cleanup: Throwable) {
            primary?.let { original ->
                attachCurlCleanup(original, cleanup, recorded, firstCleanup ?: original)
            }
        }
        // Do not publish successful EOF before a native release failure is known.
        attempt { builder.responseBody.close(primary) }
        try {
            val failure = primary
            if (failure != null) holder.responseCompletable.completeExceptionally(failure)
            else holder.responseCompletable.complete(checkNotNull(result) as KodexCurlSuccess)
        } catch (completionFailure: Throwable) {
            // Completion handlers can throw after the Deferred has settled.
            // Do not leave disposed references reachable for a second release.
            recordCleanup(completionFailure)
            if (!holder.responseCompletable.isCompleted) {
                holder.responseCompletable.completeExceptionally(checkNotNull(primary))
            }
        } finally {
            activeHandles.remove(easyHandle)
            val pendingFrame = pendingWebSocketSends.remove(easyHandle)
            if (pendingFrame != null) {
                val frameFailure = primary ?: if (closed.value) {
                    CancellationException("Kodex Curl client engine closed")
                } else {
                    IOException("WebSocket connection is no longer active")
                }
                try {
                    pendingFrame.completionHandler.completeExceptionally(frameFailure)
                } catch (cleanup: Throwable) {
                    recordCleanup(cleanup)
                }
            }
        }
        val failure = primary
        // Failure results/cancellation belong to this request, not the loop.
        // A previously successful operation's cleanup must remain observable.
        if (cause == null && failure != null) throw failure
        // One cleanup subtree is shared with API close. Later failures attach
        // only there, never both there and directly on the admitted primary.
        return if (cleanupFailed) firstCleanup else null
    }

    private fun handleHeaderBlockEnd(
        easyHandle: EasyHandle,
        responseBuilder: KodexCurlResponseBuilder,
    ) {
        val activeHolder = activeHandles[easyHandle] ?: return
        val statusCode = memScoped {
            val code = alloc<LongVar>()
            easyHandle.getInfo(CURLINFO_RESPONSE_CODE, code.ptr)
            code.value
        }
        if (statusCode != 101L && statusCode < 200L) {
            responseBuilder.headersBytes.clear()
            return
        }
        val result = collectSuccessResponse(easyHandle, responseBuilder, statusCode)
        responseBuilder.finalResponse = result
        activeHolder.responseCompletable.complete(result)
    }

    private fun processCompletedEasyHandle(
        message: CURLMSG?,
        easyHandle: EasyHandle,
        result: CURLcode,
        holder: RequestHolder,
    ): KodexCurlResponseData {
        val responseBuilder = holder.responseDataRef.get()
        val headerFailure = responseBuilder.headerFailure
        if (message == CURLMSG.CURLMSG_DONE &&
            headerFailure != null &&
            (result == CURLE_WRITE_ERROR || result == CURLE_OK)
        ) {
            return KodexCurlFail(headerFailure)
        }
        try {
            val completed = memScoped {
                val httpStatusCode = alloc<LongVar>()
                val proxyCode = alloc<CURLproxycode.Var>()
                easyHandle.apply {
                    getInfo(CURLINFO_RESPONSE_CODE, httpStatusCode.ptr)
                    getInfo(CURLINFO_PROXY_ERROR, proxyCode.ptr)
                }
                collectFailedResponse(
                    message = message,
                    request = responseBuilder.request,
                    result = result,
                    httpStatusCode = httpStatusCode.value,
                    proxyCode = proxyCode.value,
                ) ?: responseBuilder.finalResponse ?: KodexCurlFail(
                    IOException(
                        "No final HTTP response headers received for request: " +
                            "${responseBuilder.request} (status=${httpStatusCode.value})",
                    ),
                )
            }
            return completed
        } catch (failure: Throwable) {
            return KodexCurlFail(failure)
        }
    }

    private fun collectFailedResponse(
        message: CURLMSG?,
        request: KodexCurlRequestData,
        result: CURLcode,
        httpStatusCode: Long,
        proxyCode: CURLproxycode,
    ): KodexCurlFail? {
        if (message != CURLMSG.CURLMSG_DONE) {
            return KodexCurlFail(IllegalStateException("Request $request failed: $message"))
        }
        if (result == CURLE_OK) return null
        if (result == CURLE_OPERATION_TIMEDOUT) {
            return KodexCurlFail(if (httpStatusCode == 0L) {
                ConnectTimeoutException(request.url, request.connectTimeout)
            } else {
                SocketTimeoutException(
                    message = "Socket timeout has expired [url=${request.url}, socket_timeout=${request.socketTimeout} ms]",
                    cause = null,
                )
            })
        }

        val errorMessage = result.errorMessage
        if (result == CURLE_PEER_FAILED_VERIFICATION) {
            return KodexCurlFail(
                IllegalStateException(
                    "TLS verification failed for request: $request. Reason: $errorMessage",
                ),
            )
        }
        if (result == CURLE_PROXY && proxyCode != CURLproxycode.CURLPX_OK) {
            return KodexCurlFail(
                IllegalStateException("Proxy handshake error for request: $request. Reason: $proxyCode"),
            )
        }
        return KodexCurlFail(
            IOException("Connection failed for request: $request. Reason: $errorMessage"),
        )
    }

    private fun collectSuccessResponse(
        easyHandle: EasyHandle,
        responseBuilder: KodexCurlResponseBuilder,
        httpStatusCode: Long,
    ): KodexCurlSuccess = memScoped {
        val httpProtocolVersion = alloc<LongVar>()
        easyHandle.getInfo(CURLINFO_HTTP_VERSION, httpProtocolVersion.ptr)

        KodexCurlSuccess(
            status = httpStatusCode.toInt(),
            version = httpProtocolVersion.value,
            headersBytes = responseBuilder.headersBytes.readByteArray(),
            responseBody = responseBuilder.responseBody,
        )
    }

    private fun handleSocketTimeouts() {
        val timedOut = activeHandles.mapNotNull { (easyHandle, holder) ->
            val request = holder.responseDataRef.get().request
            val timeout = request.socketTimeout ?: return@mapNotNull null
            val responseBody = holder.responseWrapper.get() as? KodexCurlHttpResponseBody
                ?: return@mapNotNull null
            if (!responseBody.isSocketTimeoutExpired(timeout)) return@mapNotNull null
            easyHandle to SocketTimeoutException(
                message = "Socket timeout has expired [url=${request.url}, socket_timeout=${timeout} ms]",
                cause = null,
            )
        }
        for ((easyHandle, cause) in timedOut) {
            removeEasyHandle(easyHandle, cause)
        }
    }

    private fun setupMethod(easyHandle: EasyHandle, method: String, size: Long) {
        easyHandle.apply {
            when (method) {
                "GET" -> option(CURLOPT_HTTPGET, 1L)
                "PUT" -> {
                    option(CURLOPT_PUT, 1L)
                    option(CURLOPT_INFILESIZE_LARGE, size)
                }

                "POST" -> {
                    option(CURLOPT_POST, 1L)
                    option(CURLOPT_POSTFIELDSIZE_LARGE, size)
                }

                "HEAD" -> option(CURLOPT_NOBODY, 1L)
                else -> {
                    if (size > 0) {
                        option(CURLOPT_POST, 1L)
                        option(CURLOPT_POSTFIELDSIZE_LARGE, size)
                    }
                    option(CURLOPT_CUSTOMREQUEST, method)
                }
            }
        }
    }

    private fun fixProxyUrl(url: String, proxyType: ProxyType): String =
        if (proxyType == ProxyType.SOCKS) url.replaceFirst("socks://", "socks5h://") else url

    private fun unpauseEasyHandle(request: KodexCurlRequestHandle, direction: UnpauseDirection) {
        if (closed.value) return
        synchronized(easyHandlesToUnpauseLock) {
            if (!closed.value) easyHandlesToUnpause.add(UnpauseRequest(request, direction))
        }
        wakeup()
    }

    private enum class UnpauseDirection {
        Recv,
        Send,
    }

    private class UnpauseRequest(
        val handle: KodexCurlRequestHandle,
        val direction: UnpauseDirection,
    )

    private class PendingWebSocketFrame(
        val flags: Int,
        val data: ByteArray,
        val completionHandler: CompletableDeferred<Unit>,
        val deadline: TimeMark = TimeSource.Monotonic.markNow() + WebSocketSendTimeout,
        var offset: Int = 0,
    )

    private companion object {
        private val HTTP_PROTOCOLS = setOf("http", "https")
        private const val DefaultPollTimeoutMs: Int = 100
        private const val WebSocketSendRetryIntervalMs: Int = 5
        private val WebSocketSendTimeout = 15.seconds
        val pollTimeout: Int by lazy {
            getenv("KTOR_CURL_POLL_TIMEOUT")?.toKString()?.toInt() ?: DefaultPollTimeoutMs
        }
    }
}
