@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.rpc.browser

import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.client.http.WebPushClient
import io.github.stream29.kodex.rpc.client.http.WebPushRequestException
import io.github.stream29.kodex.rpc.client.http.WebPushRequestException.Reason
import io.github.stream29.kodex.rpc.contract.http.WebPushScopeHeader
import io.github.stream29.kodex.rpc.contract.http.WebPushStatus
import io.github.stream29.kodex.rpc.contract.http.WebPushSubscriptionPath
import io.github.stream29.kodex.rpc.contract.http.WebPushUpdate
import io.github.stream29.kodex.utils.browser.BrowserStreamLimitExceededException
import io.github.stream29.kodex.utils.browser.abortBrowserController
import io.github.stream29.kodex.utils.browser.browserAbortSignal
import io.github.stream29.kodex.utils.browser.createBrowserAbortController
import io.github.stream29.kodex.utils.browser.readBoundedBrowserStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import org.w3c.fetch.Headers
import kotlin.js.JsAny
import kotlin.js.JsName
import kotlin.js.unsafeCast

private const val PushRequestTimeoutMs: Int = 10_000
private const val PushMaxResponseBytes: Int = 4_096

private class PushInvalidUtf8Exception(cause: Throwable) : IllegalStateException(cause)

private external interface PushTextDecoderOptionsJs : JsAny { var fatal: Boolean }
private external interface PushTextDecodeOptionsJs : JsAny { var stream: Boolean }

@JsName("TextDecoder")
private external class PushTextDecoder(label: String, options: PushTextDecoderOptionsJs) : JsAny {
    fun decode(): String
    fun decode(input: JsAny, options: PushTextDecodeOptionsJs): String
}

private data class PushFetchReply(
    val status: Int?,
    val text: String,
    val failure: Reason?,
    val interrupted: Boolean,
)

public actual fun browserWebPushClient(protocolVersion: String): WebPushClient = object : WebPushClient {
    override suspend fun current(root: Int?): WebPushStatus = request(root, null)

    override suspend fun change(update: WebPushUpdate): WebPushStatus = request(null, update)

    /**
     * @param root Null for settings; only a root read can retain a click across transport loss.
     * @param update Null for a read; otherwise the single update to send.
     */
    private suspend fun request(root: Int?, update: WebPushUpdate?): WebPushStatus {
        currentCoroutineContext().ensureActive()
        val url: String
        val scopeHeaderValue: String
        val body: String?
        try {
            val query = root?.let { "?root=$it" }.orEmpty()
            val base = requireValidatedBrowserBackendBase()
            url = resolveBrowserBackendUrl(WebPushSubscriptionPath + query)
            scopeHeaderValue = "${base.rawBase}/"
            body = update?.let { Json.encodeToString(WebPushUpdate.serializer(), it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            throw WebPushRequestException(null, Reason.Request)
        }
        val reply = executePushFetch(url, protocolVersion, scopeHeaderValue, body)
        val status = reply.status
        reply.failure?.let { reason ->
            if (root != null && (reply.interrupted || status == 502 || status == 503 || status == 504)) {
                throw BusinessTransportUnavailable()
            }
            val failure = WebPushRequestException(status, reason)
            if (root == null && update == null && reply.interrupted) {
                currentCoroutineContext().ensureActive()
                throw BusinessTransportUnavailable(cause = failure)
            }
            throw failure
        }
        return try {
            Json.decodeFromString(WebPushStatus.serializer(), reply.text)
        } catch (_: IllegalArgumentException) {
            throw WebPushRequestException(status, Reason.InvalidJson)
        }
    }
}

private suspend fun executePushFetch(
    url: String,
    protocolVersion: String,
    scopeHeaderValue: String,
    body: String?,
): PushFetchReply {
    val controller = createBrowserAbortController()
    val signal = browserAbortSignal(controller)
    var timedOut = false
    val timer = RpcBrowserGlobalThis.setTimeout(
        {
            timedOut = true
            abortBrowserController(controller)
            null
        },
        PushRequestTimeoutMs,
    )
    var status: Int? = null
    fun failed(reason: Reason, interrupted: Boolean = false): PushFetchReply =
        PushFetchReply(status = status, text = "", failure = reason, interrupted = interrupted)
    fun interrupted(reason: Reason): PushFetchReply =
        failed(if (timedOut) Reason.Timeout else reason, interrupted = true)

    try {
        val headers = Headers()
        headers.set(BusinessProtocolHeader, protocolVersion)
        headers.set(WebPushScopeHeader, scopeHeaderValue)
        if (body != null) headers.set("Content-Type", "application/json")
        val init = sameOriginNoStoreFetchInit(
            method = if (body == null) "GET" else "PUT",
            headers = headers,
            body = body,
            signal = signal,
        )
        val response = try {
            RpcBrowserGlobalThis.fetch(url, init).await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            return interrupted(Reason.Request)
        }
        status = (response.status.toInt() and 0xFFFF).takeIf { it != 0 }
        if (!response.ok) return failed(Reason.Http)
        val stream = response.body
        if (stream == null || RpcReflect.get(stream, "getReader") !is RpcJsFunction) {
            return if (timedOut) {
                failed(Reason.Timeout)
            } else {
                failed(Reason.Read)
            }
        }
        val decoderOpts = RpcPlainObject().unsafeCast<PushTextDecoderOptionsJs>()
        decoderOpts.fatal = true
        val decoder = PushTextDecoder("utf-8", decoderOpts)
        val streamOpts = RpcPlainObject().unsafeCast<PushTextDecodeOptionsJs>()
        streamOpts.stream = true
        val raw = StringBuilder()
        try {
            readBoundedBrowserStream(
                stream = stream,
                maxBytes = PushMaxResponseBytes,
                abortController = controller,
            ) { chunk, _, _ ->
                try {
                    raw.append(decoder.decode(chunk, streamOpts))
                } catch (cause: Throwable) {
                    throw PushInvalidUtf8Exception(cause)
                }
            }
            try {
                raw.append(decoder.decode())
            } catch (cause: Throwable) {
                throw PushInvalidUtf8Exception(cause)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: BrowserStreamLimitExceededException) {
            return failed(Reason.TooLarge)
        } catch (_: PushInvalidUtf8Exception) {
            return failed(Reason.InvalidUtf8)
        } catch (_: Throwable) {
            return interrupted(Reason.Read)
        }
        return PushFetchReply(status = status, text = raw.toString(), failure = null, interrupted = false)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        if (timedOut) return failed(Reason.Timeout)
        return failed(if (status != null) Reason.Read else Reason.Request)
    } finally {
        RpcBrowserGlobalThis.clearTimeout(timer)
        abortBrowserController(controller)
    }
}
