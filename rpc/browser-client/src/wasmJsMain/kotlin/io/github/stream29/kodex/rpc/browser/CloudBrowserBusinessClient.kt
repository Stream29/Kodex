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
import io.github.stream29.kodex.utils.browser.abortBrowserController
import io.github.stream29.kodex.utils.browser.browserAbortSignal
import io.github.stream29.kodex.utils.browser.browserUint8ArrayLength
import io.github.stream29.kodex.utils.browser.copyBrowserBytes as copyBrowserBytesPrimitive
import io.github.stream29.kodex.utils.browser.createBrowserAbortController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.await
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import org.w3c.dom.Location
import org.w3c.dom.url.URL
import org.w3c.fetch.ERROR
import org.w3c.fetch.Headers
import org.w3c.fetch.NO_STORE
import org.w3c.fetch.RequestCache
import org.w3c.fetch.RequestCredentials
import org.w3c.fetch.RequestMode
import org.w3c.fetch.RequestRedirect
import org.w3c.fetch.Response
import org.w3c.fetch.SAME_ORIGIN
import kotlin.js.JsAny
import kotlin.js.JsBoolean
import kotlin.js.JsName
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.toBoolean
import kotlin.js.toJsString
import kotlin.js.unsafeCast

@JsName("globalThis")
internal external object RpcBrowserGlobalThis : JsAny {
    val location: Location?
    val kodexBrowserAuth: RpcBrowserAuthJs?
    fun fetch(input: String, init: JsAny?): Promise<Response>
    fun setTimeout(handler: () -> JsAny?, timeout: Int): Int
    fun clearTimeout(handle: Int)
}

internal external interface RpcBrowserAuthJs : JsAny {
    val baseUrl: JsAny?
}

@JsName("Object")
internal external class RpcPlainObject : JsAny

@JsName("Reflect")
internal external object RpcReflect : JsAny {
    fun get(target: JsAny, propertyKey: String): JsAny?
}

@JsName("Function")
internal external class RpcJsFunction : JsAny

internal external interface RpcFetchInitJs : JsAny {
    var method: String
    var headers: JsAny
    var body: JsAny
    var mode: RequestMode
    var credentials: RequestCredentials
    var redirect: RequestRedirect
    var cache: RequestCache
    var signal: JsAny
}

private external interface RpcReadableStreamJs : JsAny { fun getReader(): RpcStreamReaderJs }
private external interface RpcStreamReaderJs : JsAny {
    fun read(): Promise<RpcStreamReadResultJs>
    fun cancel(): Promise<JsAny?>
    fun releaseLock()
}
private external interface RpcStreamReadResultJs : JsAny { val done: JsBoolean?; val value: JsAny? }

internal fun sameOriginNoStoreFetchInit(
    method: String,
    headers: Headers,
    body: String?,
    signal: JsAny,
): RpcFetchInitJs = RpcPlainObject().unsafeCast<RpcFetchInitJs>().apply {
    this.method = method
    this.headers = headers
    if (body != null) this.body = body.toJsString()
    this.mode = RequestMode.SAME_ORIGIN
    this.credentials = RequestCredentials.SAME_ORIGIN
    this.redirect = RequestRedirect.ERROR
    this.cache = RequestCache.NO_STORE
    this.signal = signal
}

internal data class ValidatedBrowserBackendBase(
    val rawBase: String,
    val origin: String,
    val basePrefix: String,
)

internal fun requireValidatedBrowserBackendBase(): ValidatedBrowserBackendBase {
    val location = RpcBrowserGlobalThis.location
    val currentOrigin = location?.let { (RpcReflect.get(it, "origin") as? JsString)?.toString() }
    if (currentOrigin.isNullOrEmpty() || currentOrigin == "null") {
        throw IllegalStateException("Browser location origin is unavailable.")
    }
    val rawBase = (RpcBrowserGlobalThis.kodexBrowserAuth?.baseUrl as? JsString)?.toString()
    if (rawBase.isNullOrEmpty() || rawBase != rawBase.trim() ||
        rawBase.any { it.isISOControl() || it.isWhitespace() }
    ) {
        throw IllegalStateException(
            "Browser deployment base URL (kodexBrowserAuth.baseUrl) is missing or invalid.",
        )
    }
    if (rawBase.endsWith("/") || '?' in rawBase || '#' in rawBase || '\\' in rawBase) {
        throw IllegalStateException(
            "Browser deployment base URL must not contain a trailing slash, query, fragment, or backslash.",
        )
    }
    val parsedBase = try {
        URL(rawBase)
    } catch (failure: Throwable) {
        throw IllegalStateException(
            "Browser deployment base URL is malformed: ${failure.message ?: failure}",
            failure,
        )
    }
    if ((parsedBase.protocol != "http:" && parsedBase.protocol != "https:") ||
        parsedBase.username.isNotEmpty() || parsedBase.password.isNotEmpty() ||
        parsedBase.search.isNotEmpty() || parsedBase.hash.isNotEmpty()
    ) {
        throw IllegalStateException(
            "Browser deployment base URL must be a clean http(s) URL without credentials, query, or fragment.",
        )
    }
    if (parsedBase.origin != currentOrigin) {
        throw IllegalStateException(
            "Browser deployment base URL is not same-origin with current location.",
        )
    }
    val basePrefix = if (parsedBase.pathname == "/") "" else parsedBase.pathname
    if (basePrefix.endsWith("/")) {
        throw IllegalStateException("Browser deployment base path must not end with a slash.")
    }
    return ValidatedBrowserBackendBase(
        rawBase = rawBase,
        origin = currentOrigin,
        basePrefix = basePrefix,
    )
}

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
    val base = requireValidatedBrowserBackendBase()
    val resolved = try {
        URL(base.origin + base.basePrefix + target)
    } catch (failure: Throwable) {
        throw IllegalStateException(
            "Could not construct browser backend URL: ${failure.message ?: failure}",
            failure,
        )
    }
    if (resolved.origin != base.origin ||
        resolved.username.isNotEmpty() || resolved.password.isNotEmpty() ||
        resolved.hash.isNotEmpty()
    ) {
        throw IllegalStateException("Resolved browser backend URL failed same-origin or syntax validation.")
    }
    if (!resolved.pathname.startsWith("${base.basePrefix}/")) {
        throw IllegalStateException("Resolved browser backend URL escapes the deployment base path.")
    }
    return resolved.href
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
    copyBrowserBytesPrimitive(source, sourceOffset, destination, destinationOffset, count)
}

private fun requireChunkSize(chunk: JsAny): Int {
    val size = browserUint8ArrayLength(chunk)
    require(size >= 0) { "Browser byte source must be a Uint8Array with byteLength <= Int.MAX_VALUE." }
    return size
}

private fun openRpcStreamReader(body: JsAny?): RpcStreamReaderJs? {
    if (body == null || RpcReflect.get(body, "getReader") !is RpcJsFunction) return null
    return body.unsafeCast<RpcReadableStreamJs>().getReader()
}

private object BrowserBusinessTransport : BusinessHttpTransport {
    override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply {
        val controller = createBrowserAbortController()
        val abortOnExit = owner.coroutineContext.job.invokeOnCompletion { abortBrowserController(controller) }
        try {
            // Browser supplies the exact Origin and Fetch Metadata. No script-supplied Origin,
            // credentials, CORS fallback, or redirects (including same-origin method-changing ones).
            val url = resolveBrowserBackendUrl(request.target)
            val headers = Headers()
            headers.set("Accept", request.accept)
            headers.set(BusinessProtocolHeader, request.protocol)
            headers.set("X-Request-ID", request.requestId)
            if (request.body != null) headers.set("Content-Type", BusinessJsonContentType)
            request.commandNonce?.let { headers.set(BusinessCommandNonceHeader, it) }
            request.expectedSubject?.let { headers.set(SubjectHeader, it) }
            val init = sameOriginNoStoreFetchInit(
                method = request.method.name,
                headers = headers,
                body = request.body,
                signal = browserAbortSignal(controller),
            )
            val response = RpcBrowserGlobalThis.fetch(url, init).await()
            return BrowserBusinessReply(response, controller, abortOnExit)
        } catch (failure: Throwable) {
            abortOnExit.dispose()
            abortBrowserController(controller)
            currentCoroutineContext().ensureActive()
            if (failure is CancellationException) throw failure
            throw BusinessTransportUnavailable("Fetch ${request.method} ${request.target} failed", failure)
        }
    }
}

private class BrowserBusinessReply(
    response: Response,
    private val controller: JsAny,
    private val abortOnExit: DisposableHandle,
) : BusinessHttpReply {
    override val status: Int = response.status.toInt() and 0xFFFF
    override val contentType: String? = response.headers.get("Content-Type")
    override val requestId: String? = response.headers.get("X-Request-ID")
    private val reader: RpcStreamReaderJs? = openRpcStreamReader(response.body)
    private var chunk: JsAny? = null
    private var cursor = 0

    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int = try {
        readChunk(destination, offset, length)
    } catch (failure: Throwable) {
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
            val step = source.read().await()
            if (step.done?.toBoolean() == true) return -1
            val next = step.value ?: continue
            chunk = next
            cursor = 0
        }
    }

    override fun close() {
        abortOnExit.dispose()
        abortBrowserController(controller)
        reader?.let { activeReader ->
            runCatching { activeReader.cancel().then(onFulfilled = { null }, onRejected = { null }) }
            runCatching { activeReader.releaseLock() }
        }
        chunk = null
    }
}
