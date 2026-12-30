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
import io.github.stream29.kodex.rpc.client.http.httpAuthBusiness
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.AuthBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.SubjectHeader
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

public actual fun resolveBrowserBackendUrl(target: String): String {
    if (!target.startsWith("/") || target.startsWith("//") || '\\' in target || '#' in target ||
        target.any { it.isISOControl() || it.isWhitespace() }
    ) {
        throw IllegalStateException("Invalid browser backend target path: $target")
    }
    val outcome = resolveBrowserBackendUrlJs(target)
    if (outcome.startsWith("OK:")) return outcome.removePrefix("OK:")
    throw IllegalStateException(
        outcome.removePrefix("ERR:").ifEmpty { "Could not resolve browser backend URL." },
    )
}

public actual fun cloudBrowserAuthClient(protocolVersion: String): AuthBusiness =
    httpAuthBusiness(businessHttpClient(protocolVersion, BrowserBusinessTransport))

public actual fun cloudBrowserGlobalClient(protocolVersion: String): GlobalBusiness =
    httpGlobalBusiness(businessHttpClient(protocolVersion, BrowserBusinessTransport))

public actual fun copyBrowserBytes(
    source: JsAny,
    sourceOffset: Int,
    destination: ByteArray,
    destinationOffset: Int,
    count: Int,
): Unit {
    val sourceSize = requireChunkSize(source)
    require(count >= 0) { "Copy count must be non-negative: $count" }
    require(sourceOffset in 0..(sourceSize - count)) {
        "Source slice (offset=$sourceOffset, count=$count) exceeds Uint8Array length $sourceSize."
    }
    require(destinationOffset in 0..(destination.size - count)) {
        "Destination slice (offset=$destinationOffset, count=$count) exceeds ByteArray size ${destination.size}."
    }
    var position = 0
    while (position < count) {
        val sliceLength = minOf(4, count - position)
        val word = readBrowserByteWord(source, sourceOffset + position, sliceLength)
        for (j in 0 until sliceLength) {
            destination[destinationOffset + position + j] = (word ushr (j * 8)).toByte()
        }
        position += sliceLength
    }
}

private fun requireChunkSize(chunk: JsAny): Int {
    val size = chunkSize(chunk)
    require(size >= 0) { "Browser byte source must be a Uint8Array with byteLength <= Int.MAX_VALUE." }
    return size
}

private object BrowserBusinessTransport : BusinessHttpTransport {
    override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
        val controller = newAbortController()
        val abortOnExit = owner.coroutineContext.job.invokeOnCompletion { abort(controller) }
        try {
            // Browser supplies the exact Origin and Fetch Metadata. No script-supplied Origin,
            // credentials, CORS fallback, or redirects (including same-origin method-changing ones).
            val url = resolveBrowserBackendUrl(request.target)
            val response = fetchBusiness(
                url, request.method.name, request.body, request.accept, BusinessJsonContentType,
                BusinessProtocolHeader, request.protocol, request.requestId,
                BusinessCommandNonceHeader, request.commandNonce, SubjectHeader, request.expectedSubject, controller,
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
                val size = requireChunkSize(current)
                val count = minOf(length, size - cursor)
                if (count > 0) copyBrowserBytes(current, cursor, destination, offset, count)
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

@JsFun("""(target) => {
    try {
        const currentOrigin = globalThis.location?.origin;
        if (typeof currentOrigin !== 'string' || currentOrigin.length === 0 || currentOrigin === 'null') {
            return 'ERR:Browser location origin is unavailable.';
        }
        const rawBase = globalThis.kodexBrowserAuth?.baseUrl;
        if (typeof rawBase !== 'string' || rawBase.length === 0 || rawBase !== rawBase.trim() || /[\x00-\x1f\x7f\s]/.test(rawBase)) {
            return 'ERR:Browser deployment base URL (kodexBrowserAuth.baseUrl) is missing or invalid.';
        }
        if (rawBase.endsWith('/') || rawBase.includes('?') || rawBase.includes('#') || rawBase.includes('\\')) {
            return 'ERR:Browser deployment base URL must not contain a trailing slash, query, fragment, or backslash.';
        }
        let parsedBase;
        try {
            parsedBase = new URL(rawBase);
        } catch (e) {
            return 'ERR:Browser deployment base URL is malformed: ' + (e?.message ?? String(e));
        }
        if ((parsedBase.protocol !== 'http:' && parsedBase.protocol !== 'https:') ||
            parsedBase.username !== '' || parsedBase.password !== '' ||
            parsedBase.search !== '' || parsedBase.hash !== '') {
            return 'ERR:Browser deployment base URL must be a clean http(s) URL without credentials, query, or fragment.';
        }
        if (parsedBase.origin !== currentOrigin) {
            return 'ERR:Browser deployment base URL is not same-origin with current location.';
        }
        const basePrefix = parsedBase.pathname === '/' ? '' : parsedBase.pathname;
        if (basePrefix.endsWith('/')) {
            return 'ERR:Browser deployment base path must not end with a slash.';
        }
        let resolved;
        try {
            resolved = new URL(parsedBase.origin + basePrefix + target);
        } catch (e) {
            return 'ERR:Could not construct browser backend URL: ' + (e?.message ?? String(e));
        }
        if (resolved.origin !== currentOrigin ||
            resolved.username !== '' || resolved.password !== '' ||
            resolved.hash !== '') {
            return 'ERR:Resolved browser backend URL failed same-origin or syntax validation.';
        }
        if (!resolved.pathname.startsWith(basePrefix + '/')) {
            return 'ERR:Resolved browser backend URL escapes the deployment base path.';
        }
        return 'OK:' + resolved.href;
    } catch (e) {
        return 'ERR:' + (e?.message ?? String(e));
    }
}""")
private external fun resolveBrowserBackendUrlJs(target: String): String

@JsFun("""(url, method, body, accept, json, protocolHeader, protocol, id, nonceHeader, nonce, subjectHeader, subject, controller) => {
    const headers = { Accept: accept, [protocolHeader]: protocol, 'X-Request-ID': id };
    if (body !== null) headers['Content-Type'] = json;
    if (nonce !== null) headers[nonceHeader] = nonce;
    if (subject !== null) headers[subjectHeader] = subject;
    return fetch(url, {
        method, headers, body, mode: 'same-origin', credentials: 'same-origin',
        redirect: 'error', cache: 'no-store', signal: controller.signal
    });
}""")
private external fun fetchBusiness(
    url: String, method: String, body: String?, accept: String, json: String,
    protocolHeader: String, protocol: String, requestId: String, nonceHeader: String, nonce: String?,
    subjectHeader: String, subject: String?, controller: JsAny,
): Promise<JsAny>

@JsFun("(response) => response.status")
private external fun responseStatus(response: JsAny): Int

@JsFun("(response, name) => response.headers.get(name)")
private external fun responseHeader(response: JsAny, name: String): String?

@JsFun("(response) => response.body?.getReader() ?? null")
private external fun responseReader(response: JsAny): JsAny?

@JsFun("(reader) => reader.read().then(result => result.done ? null : result.value)")
private external fun nextChunk(reader: JsAny): Promise<JsAny?>

@JsFun("(chunk) => chunk instanceof Uint8Array && chunk.byteLength <= 0x7fffffff ? chunk.byteLength : -1")
private external fun chunkSize(chunk: JsAny): Int

@JsFun("""(source, offset, count) => {
    let word = 0;
    for (let j = 0; j < count; j++) {
        word |= source[offset + j] << (j * 8);
    }
    return word;
}""")
private external fun readBrowserByteWord(source: JsAny, offset: Int, count: Int): Int
