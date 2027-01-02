package io.github.stream29.kodex.app.web.worker

import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine
import kotlin.js.Json
import kotlin.js.Promise
import kotlin.js.definedExternally
import kotlin.js.json
import kotlin.js.jsTypeOf
import kotlin.js.unsafeCast

@JsName("Object") internal external object SwObject { fun keys(target: Any): Array<String> }
@JsName("Array") internal external object SwArray { fun isArray(value: Any?): Boolean }
@JsName("Number") internal external object SwNumber {
    fun isInteger(value: Any?): Boolean
    fun isSafeInteger(value: Any?): Boolean
}
@JsName("String") internal external fun swJsString(value: Any?): String

@JsName("URL") internal external class SwUrl(url: String, base: String = definedExternally) {
    val href: String
    val origin: String
    val pathname: String
    val search: String
    var hash: String
    val searchParams: SwUrlSearchParams
}
internal external interface SwUrlSearchParams { fun has(name: String): Boolean }

@JsName("ArrayBuffer") internal external class SwArrayBuffer { val byteLength: Int }
@JsName("Uint8Array") internal external class SwUint8Array(lengthOrBuffer: Any) {
    val byteLength: Int
    fun set(array: SwUint8Array, offset: Int = definedExternally)
}
@JsName("DataView") internal external class SwDataView(buffer: SwArrayBuffer) {
    val byteLength: Int
    fun getInt8(byteOffset: Int): Byte
}
@JsName("TextEncoder") internal external class SwTextEncoder { fun encode(input: String): SwUint8Array }
@JsName("TextDecoder") internal external class SwTextDecoder(
    label: String = definedExternally,
    options: Json = definedExternally,
) { fun decode(input: Any): String }

internal external interface SwAbortSignal
internal external interface SwAbortSignalStatics { fun timeout(milliseconds: Int): SwAbortSignal }
@JsName("AbortController") internal external class SwAbortController {
    val signal: SwAbortSignal
    fun abort()
}

internal external interface SwHeaders {
    fun get(name: String): String?
    fun has(name: String): Boolean
}
internal external interface SwStreamReadResult {
    val done: Boolean?
    val value: SwUint8Array?
}
internal external interface SwStreamReader {
    fun read(): Promise<SwStreamReadResult>
    fun cancel(): Promise<Any?>
    fun releaseLock()
}
internal external interface SwReadableStream {
    fun getReader(): SwStreamReader
    fun cancel(): Promise<Any?>
}
internal external interface SwRequest {
    val url: String
    val method: String?
    val mode: String?
    val cache: String?
    val referrer: String?
    val headers: SwHeaders
}
@JsName("Response") internal external class SwResponse(
    body: Any? = definedExternally,
    init: Json = definedExternally,
) {
    val ok: Boolean?
    val status: Int
    val redirected: Boolean?
    val type: String?
    val url: String?
    val headers: SwHeaders
    val body: SwReadableStream?
    fun arrayBuffer(): Promise<SwArrayBuffer>
    fun text(): Promise<String>
    fun json(): Promise<Any?>
}
internal external interface SwCache {
    fun match(request: Any, options: Json = definedExternally): Promise<SwResponse?>
    fun put(request: Any, response: SwResponse): Promise<Unit>
    fun delete(request: Any, options: Json = definedExternally): Promise<Boolean>
    fun keys(): Promise<Array<SwRequest>>
}
internal external interface SwCacheStorage {
    fun has(cacheName: String): Promise<Boolean>
    fun open(cacheName: String): Promise<SwCache>
    fun keys(): Promise<Array<String>>
    fun delete(cacheName: String): Promise<Boolean>
    fun match(request: Any, options: Json = definedExternally): Promise<SwResponse?>
}
internal external interface SwSubtleCrypto { fun digest(algorithm: String, data: Any): Promise<SwArrayBuffer> }
internal external interface SwCrypto { val subtle: SwSubtleCrypto? }
internal external interface SwStorageEstimate { val quota: Any?; val usage: Any? }
internal external interface SwStorageManager { fun estimate(): Promise<SwStorageEstimate?> }
internal external interface SwNavigator { val storage: SwStorageManager? }
internal external interface SwMessageEvent { val data: Any? }
internal external interface SwMessagePort {
    var onmessage: ((SwMessageEvent) -> Unit)?
    var onmessageerror: ((Any?) -> Unit)?
    fun postMessage(message: Any?)
    fun close()
}
@JsName("MessageChannel") internal external class SwMessageChannel {
    val port1: SwMessagePort
    val port2: SwMessagePort
}
internal external interface SwClient {
    val id: String?
    val url: String?
    fun postMessage(message: Any?, transfer: Array<Any> = definedExternally)
    fun focus(): Promise<Any?>
}
internal external interface SwClients {
    fun matchAll(options: Json = definedExternally): Promise<Array<SwClient>>
    fun openWindow(url: String): Promise<Any?>
}
internal external interface SwNotification {
    val data: Any?
    fun close()
}
internal external interface SwPushMessageData { fun json(): Any? }
internal external interface SwRegistration {
    val scope: String?
    fun showNotification(title: String, options: Json = definedExternally): Promise<Unit>
}
internal external interface SwLocation { val href: String }
internal external interface SwEvent {
    val request: SwRequest?
    val data: Any?
    val source: SwClient?
    val ports: Array<SwMessagePort>?
    val notification: SwNotification?
    fun waitUntil(promise: Promise<Any?>)
    fun respondWith(response: Promise<SwResponse>)
}

@JsName("self") internal external object SwSelf {
    val registration: SwRegistration?
    val location: SwLocation
    val clients: SwClients
    fun addEventListener(type: String, listener: (SwEvent) -> Unit)
}
@JsName("globalThis") internal external object SwGlobalThis {
    val isSecureContext: Boolean?
    val crypto: SwCrypto?
    val caches: SwCacheStorage?
    val navigator: SwNavigator?
    val AbortSignal: SwAbortSignalStatics?
}

internal external fun fetch(input: Any, init: Json = definedExternally): Promise<SwResponse>
internal external fun setTimeout(handler: () -> Unit, timeout: Int): Int
internal external fun clearTimeout(id: Int)

internal suspend fun <T> Promise<T>.await(): T = suspendCoroutine { cont ->
    then({ value -> cont.resume(value) }, { error -> cont.resumeWithException(error) })
}

internal fun <T> swPromise(block: suspend () -> T): Promise<T> = Promise { resolve, reject ->
    block.startCoroutine(
        object : Continuation<T> {
            override val context: CoroutineContext = EmptyCoroutineContext
            override fun resumeWith(result: Result<T>) = result.fold(resolve, reject)
        },
    )
}

internal fun Promise<*>.ignoreErrors(): Promise<Unit> = then({ _ -> }, { _ -> })

internal inline fun <T> tryOrNull(block: () -> T): T? = try { block() } catch (_: Throwable) { null }

internal inline fun runIgnoring(block: () -> Unit) {
    try { block() } catch (_: Throwable) {}
}

internal fun MutableMap<String, Int>.retainKey(key: String) {
    this[key] = (this[key] ?: 0) + 1
}

internal fun MutableMap<String, Int>.releaseKey(key: String) {
    val next = (this[key] ?: 0) - 1
    if (next <= 0) remove(key) else this[key] = next
}

internal fun hasJsFunction(target: Any?, propertyName: String): Boolean {
    if (target == null) return false
    val type = jsTypeOf(target)
    return (type == "object" || type == "function") && jsTypeOf(target.unsafeCast<Json>()[propertyName]) == "function"
}

internal fun asJsObjectOrNull(value: Any?): Json? =
    if (value != null && jsTypeOf(value) == "object" && !SwArray.isArray(value)) value.unsafeCast<Json>() else null

internal fun parseSafeNonNegativeInt(value: Any?): Int? {
    if (jsTypeOf(value) != "number" || !SwNumber.isInteger(value)) return null
    val num = value.unsafeCast<Double>()
    return if (num in 0.0..Int.MAX_VALUE.toDouble()) num.toInt() else null
}

internal fun parseSafePositiveLong(value: Any?): Long? {
    if (jsTypeOf(value) != "number" || !SwNumber.isInteger(value) || !SwNumber.isSafeInteger(value)) return null
    val num = value.unsafeCast<Double>()
    return if (num > 0.0) num.toLong() else null
}

internal fun isQuotaError(error: Throwable): Boolean {
    val obj = asJsObjectOrNull(error)
    if (obj?.get("name") as? String == "QuotaExceededError") return true
    val code = obj?.get("code")
    if (jsTypeOf(code) == "number" && code.unsafeCast<Double>() == 22.0) return true
    val message = (obj?.get("message") ?: error.message)?.let { tryOrNull { swJsString(it) } } ?: ""
    return message.contains("quota", ignoreCase = true)
}

internal fun parseUrlOrNull(url: String, base: String? = null): SwUrl? =
    tryOrNull { if (base == null) SwUrl(url) else SwUrl(url, base) }

internal fun mergeType(type: String, payload: Json): Json {
    val out = json("type" to type)
    for (key in SwObject.keys(payload)) out[key] = payload[key]
    return out
}

internal suspend fun <T> withFetchTimeout(timeoutMs: Int, block: suspend (SwAbortSignal) -> T): T {
    val statics = SwGlobalThis.AbortSignal
    if (statics != null && hasJsFunction(statics, "timeout")) return block(statics.timeout(timeoutMs))
    val controller = SwAbortController()
    val timer = setTimeout({ controller.abort() }, timeoutMs)
    return try { block(controller.signal) } finally { clearTimeout(timer) }
}

internal suspend fun <T, R> runWithConcurrency(items: List<T>, limit: Int, worker: suspend (T, Int) -> R): List<R> {
    if (items.isEmpty()) return emptyList()
    val results = arrayOfNulls<Any?>(items.size)
    var nextIndex = 0
    val workers = Array(minOf(limit, items.size)) {
        swPromise {
            while (nextIndex < items.size) {
                val idx = nextIndex++
                results[idx] = worker(items[idx], idx)
            }
        }
    }
    Promise.all(workers).await()
    return List(items.size) { results[it].unsafeCast<R>() }
}
