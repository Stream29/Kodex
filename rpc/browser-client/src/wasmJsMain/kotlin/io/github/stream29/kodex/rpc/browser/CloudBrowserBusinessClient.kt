@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.rpc.browser

import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.BusinessHttpReply
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.client.http.BusinessHttpTransport
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.await
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlin.js.Promise

public actual suspend fun <R> withCloudBrowserBusinessClient(
    protocolVersion: String,
    block: suspend CoroutineScope.(BusinessHttpClient) -> R,
): R = coroutineScope {
    block(businessHttpClient(protocolVersion, BrowserBusinessTransport))
}

private object BrowserBusinessTransport : BusinessHttpTransport {
    override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
        val controller = newAbortController()
        val abortOnExit = owner.coroutineContext.job.invokeOnCompletion { abort(controller) }
        try {
            // Browser supplies the exact Origin and Fetch Metadata. No script-supplied Origin,
            // credentials, CORS fallback, or redirects (including same-origin method-changing ones).
            val response = fetchBusiness(
                request.target, request.method.name, request.body, request.accept, BusinessJsonContentType,
                BusinessProtocolHeader, request.protocol, request.requestId,
                BusinessCommandNonceHeader, request.commandNonce, controller,
            ).await()
            return BrowserBusinessReply(response, controller, abortOnExit)
        } catch (failure: Exception) {
            abortOnExit.dispose()
            abort(controller)
            currentCoroutineContext().ensureActive()
            if (failure is CancellationException) throw failure
            throw BusinessTransportUnavailable("Fetch ${request.method} ${request.target} failed", failure)
        }
    }
}

private class BrowserBusinessReply(
    response: JsAny,
    private val controller: JsAny,
    private val abortOnExit: DisposableHandle,
) : BusinessHttpReply {
    override val status = responseStatus(response)
    override val contentType = responseHeader(response, "Content-Type")
    override val requestId = responseHeader(response, "X-Request-ID")
    private val reader = responseReader(response)
    private var chunk: JsAny? = null
    private var cursor = 0

    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int = try {
        readChunk(destination, offset, length)
    } catch (failure: Exception) {
        currentCoroutineContext().ensureActive()
        if (failure is CancellationException) throw failure
        throw BusinessTransportUnavailable("Stream read failed (HTTP $status)", failure)
    }

    private suspend fun readChunk(destination: ByteArray, offset: Int, length: Int): Int {
        val source = reader ?: return -1
        while (true) {
            val current = chunk
            if (current != null) {
                val size = chunkSize(current)
                val count = minOf(length, size - cursor)
                for (index in 0 until count) destination[offset + index] = chunkByte(current, cursor + index).toByte()
                cursor += count
                if (cursor == size) chunk = null
                if (count > 0) return count
            }
            chunk = nextChunk(source).await() ?: return -1
            cursor = 0
        }
    }

    override fun close() {
        abortOnExit.dispose()
        abort(controller)
        chunk = null
    }
}

@JsFun("() => new AbortController()")
private external fun newAbortController(): JsAny

@JsFun("(controller) => controller.abort()")
private external fun abort(controller: JsAny)

@JsFun("""(target, method, body, accept, json, protocolHeader, protocol, id, nonceHeader, nonce, controller) => {
    const headers = { Accept: accept, [protocolHeader]: protocol, 'X-Request-ID': id };
    if (body !== null) headers['Content-Type'] = json;
    if (nonce !== null) headers[nonceHeader] = nonce;
    return fetch(new URL(target, window.location.origin), {
        method, headers, body, mode: 'same-origin', credentials: 'same-origin',
        redirect: 'error', cache: 'no-store', signal: controller.signal
    });
}""")
private external fun fetchBusiness(
    target: String, method: String, body: String?, accept: String, json: String,
    protocolHeader: String, protocol: String, requestId: String, nonceHeader: String, nonce: String?, controller: JsAny,
): Promise<JsAny>

@JsFun("(response) => response.status")
private external fun responseStatus(response: JsAny): Int

@JsFun("(response, name) => response.headers.get(name)")
private external fun responseHeader(response: JsAny, name: String): String?

@JsFun("(response) => response.body?.getReader() ?? null")
private external fun responseReader(response: JsAny): JsAny?

@JsFun("(reader) => reader.read().then(result => result.done ? null : result.value)")
private external fun nextChunk(reader: JsAny): Promise<JsAny?>

@JsFun("(chunk) => chunk.byteLength")
private external fun chunkSize(chunk: JsAny): Int

@JsFun("(chunk, i) => chunk[i]")
private external fun chunkByte(chunk: JsAny, i: Int): Int
