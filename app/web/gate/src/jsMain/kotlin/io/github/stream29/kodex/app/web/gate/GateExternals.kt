package io.github.stream29.kodex.app.web.gate

import kotlin.coroutines.*
import kotlin.js.*

@JsName("globalThis") internal external val jsGlobal: dynamic
internal external val document: dynamic
internal external val location: dynamic
internal external val history: dynamic
internal external val navigator: dynamic
internal external val sessionStorage: dynamic
internal external fun fetch(input: Any, init: Json = definedExternally): Promise<JsResponse>
internal external fun setTimeout(handler: () -> Unit, timeout: Int): Int
internal external fun clearTimeout(handle: Int)
internal external fun setInterval(handler: () -> Unit, timeout: Int): Int
internal external fun clearInterval(handle: Int)
internal external fun requestAnimationFrame(callback: () -> Unit): Int
internal external fun cancelAnimationFrame(handle: Int)
internal external fun queueMicrotask(callback: () -> Unit)
internal external fun atob(data: String): String
internal external fun btoa(data: String): String

@JsName("Reflect")
internal external object JsReflect {
    fun apply(target: Any, thisArgument: Any?, argumentsList: Array<out Any?>): dynamic
    fun deleteProperty(target: Any, propertyKey: String): Boolean
    fun get(target: Any, propertyKey: String): dynamic
    fun set(target: Any, propertyKey: String, value: Any?): Boolean
}
@JsName("Object")
internal external object JsObject {
    val prototype: dynamic
    fun assign(target: Any, vararg sources: Any?): dynamic
    fun entries(obj: Any): Array<Array<dynamic>>
    fun <T> freeze(obj: T): T
}
@JsName("Array") internal external object JsArrayStatics { fun isArray(value: Any?): Boolean }
@JsName("Number")
internal external object JsNumberStatics {
    fun isFinite(value: Any?): Boolean
    fun isSafeInteger(value: Any?): Boolean
}

@JsName("Proxy") internal external class JsProxy(target: Any, handler: Json)
@JsName("Error") internal external open class JsError(message: String = definedExternally, options: Json = definedExternally)
@JsName("RangeError") internal external class JsRangeError(message: String = definedExternally) : JsError
@JsName("DOMException") internal external class JsDomException(message: String = definedExternally, name: String = definedExternally) : JsError
@JsName("Blob") internal external class JsBlob(parts: Array<Any>, options: Json = definedExternally)
@JsName("TextDecoder") internal external class JsTextDecoder(label: String = definedExternally, options: Json = definedExternally) { fun decode(input: Any = definedExternally, options: Json = definedExternally): String }
@JsName("TextEncoder") internal external class JsTextEncoder { fun encode(input: String): JsUint8Array }
@JsName("TransformStream") internal external class JsTransformStream(transformer: Json)
@JsName("MessageChannel") internal external class JsMessageChannel {
    val port1: dynamic
    val port2: dynamic
}
@JsName("BroadcastChannel") internal external class JsBroadcastChannel(name: String) {
    var onmessage: ((dynamic) -> Unit)?
    fun postMessage(message: Any?)
}
@JsName("ResizeObserver") internal external class JsResizeObserver(callback: () -> Unit) {
    fun observe(target: Any)
    fun disconnect()
}
@JsName("AbortController") internal external class JsAbortController {
    val signal: JsAbortSignal
    fun abort()
}
@JsName("AbortSignal") internal external class JsAbortSignal {
    val aborted: Boolean
    fun throwIfAborted()
    fun addEventListener(type: String, listener: () -> Unit, options: Json = definedExternally)
    fun removeEventListener(type: String, listener: () -> Unit)
}
@JsName("Event") internal external open class JsEvent(type: String) {
    val target: dynamic
    val persisted: Boolean
    val detail: dynamic
    val submitter: dynamic
    val data: dynamic
    val source: dynamic
    val ports: dynamic
    fun preventDefault()
    fun composedPath(): Array<dynamic>
}
@JsName("URL") internal external class JsUrl(url: String, base: String = definedExternally) {
    val href: String
    val origin: String
    val pathname: String
    val search: String
    val searchParams: JsUrlSearchParams
    companion object {
        fun createObjectURL(blob: JsBlob): String
        fun revokeObjectURL(url: String)
    }
}
@JsName("URLSearchParams") internal external class JsUrlSearchParams(init: String = definedExternally) {
    fun get(name: String): String?
    fun getAll(name: String): Array<String>
    fun has(name: String): Boolean
    fun set(name: String, value: String)
    fun delete(name: String)
}
@JsName("ArrayBuffer") internal external class JsArrayBuffer(length: Int = definedExternally) {
    val byteLength: Int
    fun slice(begin: Int, end: Int = definedExternally): JsArrayBuffer
    companion object { fun isView(value: Any?): Boolean }
}
@JsName("Uint8Array") internal external class JsUint8Array {
    constructor(length: Int)
    constructor(buffer: JsArrayBuffer, byteOffset: Int = definedExternally, length: Int = definedExternally)
    val buffer: JsArrayBuffer
    val byteLength: Int
    fun set(source: JsUint8Array, offset: Int = definedExternally)
}
@JsName("Response") internal external class JsResponse(body: Any? = definedExternally, init: Any? = definedExternally) {
    val ok: Boolean
    val status: Int
    val redirected: Boolean
    val type: String
    val url: String
    val headers: dynamic
    val body: dynamic
    fun arrayBuffer(): Promise<JsArrayBuffer>
    fun json(): Promise<dynamic>
    fun text(): Promise<String>
}
@JsName("HTMLCanvasElement") internal external class JsCanvasElement {
    var id: String
    var width: Int
    var height: Int
    val isConnected: Boolean
    val style: dynamic
    fun getContext(contextId: String, options: Any? = definedExternally): dynamic
    fun getRootNode(): dynamic
    fun setAttribute(name: String, value: String)
    fun addEventListener(type: String, listener: (JsEvent) -> Unit)
    fun removeEventListener(type: String, listener: (JsEvent) -> Unit)
    fun remove()
}

internal inline fun ignoreErrors(block: () -> Unit) = try { block() } catch (_: Throwable) {}
internal inline fun <T> tryOrNull(block: () -> T): T? = try { block() } catch (_: Throwable) { null }
internal inline fun withDom(el: Any?, block: (dynamic) -> Unit) { if (el != null) block(el.asDynamic()) }
internal fun hasFn(target: Any?, name: String): Boolean = target != null && jsTypeOf(JsReflect.get(target, name)) == "function"
internal fun callMethod(target: Any, name: String, vararg args: Any?): dynamic = JsReflect.apply(JsReflect.get(target, name), target, args)
internal fun hasOwn(target: Any?, key: String): Boolean = target != null && JsReflect.apply(JsReflect.get(JsObject.prototype, "hasOwnProperty"), target, arrayOf(key)) == true
internal fun isPlainObject(value: Any?): Boolean = value != null && jsTypeOf(value) == "object" && !JsArrayStatics.isArray(value)
internal fun propStr(obj: Any?, key: String): String? {
    if (obj == null) return null
    val kind = jsTypeOf(obj)
    if (kind != "object" && kind != "function") return null
    val v: Any? = JsReflect.get(obj, key)
    return if (jsTypeOf(v) == "string") v.unsafeCast<String>() else null
}
internal fun optStr(obj: Any?, key: String): String? = if (isPlainObject(obj)) propStr(obj, key) else null
private fun optField(obj: Any?, key: String): Any? = if (obj != null && isPlainObject(obj)) JsReflect.get(obj, key) else null
internal fun optBool(obj: Any?, key: String): Boolean? = optField(obj, key)?.takeIf { jsTypeOf(it) == "boolean" }?.unsafeCast<Boolean>()
internal fun optSafeLong(obj: Any?, key: String): Long? = optField(obj, key)?.takeIf { JsNumberStatics.isSafeInteger(it) }?.unsafeCast<Double>()?.toLong()
internal fun optInt(obj: Any?, key: String): Int? = optSafeLong(obj, key)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
internal fun headerGet(r: JsResponse, name: String): String? {
    if (!hasFn(r.headers, "get")) return null
    val v: Any? = callMethod(r.headers, "get", name)
    return if (jsTypeOf(v) == "string") v.unsafeCast<String>() else null
}
internal fun cancelBody(r: JsResponse) { if (hasFn(r.body, "cancel")) callMethod(r.body, "cancel").unsafeCast<Promise<dynamic>>().catch { Unit } }
internal fun cryptoSubtle(): Any? {
    val crypto: Any? = JsReflect.get(jsGlobal, "crypto")
    return if (crypto != null) JsReflect.get(crypto, "subtle") else null
}
internal fun getById(id: String): dynamic = if (hasFn(document, "getElementById")) document.getElementById(id) else null
internal fun formItem(form: dynamic, name: String): dynamic = if (hasFn(form?.elements, "namedItem")) form.elements.namedItem(name) else null
internal fun JsError.asThrowable(): Throwable = unsafeCast<Throwable>()
internal fun nativeErrorWithCode(msg: String, code: String, cause: Any? = null): JsError =
    (if (cause != null) JsError(msg, json("cause" to cause)) else JsError(msg)).also { JsReflect.set(it, "code", code) }
internal fun timeoutSignalOrNull(ms: Int): JsAbortSignal? {
    val ctor: Any? = JsReflect.get(jsGlobal, "AbortSignal")
    return if (hasFn(ctor, "timeout")) callMethod(ctor!!, "timeout", ms).unsafeCast<JsAbortSignal>() else null
}
internal fun combineSignals(a: JsAbortSignal?, b: JsAbortSignal?): JsAbortSignal? =
    if (a != null && b != null && hasFn(JsReflect.get(jsGlobal, "AbortSignal"), "any")) {
        callMethod(JsReflect.get(jsGlobal, "AbortSignal"), "any", arrayOf(a, b)).unsafeCast<JsAbortSignal>()
    } else a ?: b
internal suspend fun <T> Promise<T>.await(): T = suspendCoroutine { c -> then({ c.resume(it) }, { c.resumeWithException(it) }) }
internal fun <T> jsPromise(block: suspend () -> T): Promise<T> = Promise { res, rej ->
    block.startCoroutine(object : Continuation<T> {
        override val context: CoroutineContext = EmptyCoroutineContext
        override fun resumeWith(result: Result<T>) { result.fold(res, rej) }
    })
}
internal fun launchAsync(block: suspend () -> Unit) { jsPromise(block).catch { Unit } }
internal fun addEventListener(target: Any?, type: String, listener: (JsEvent) -> Unit) { if (hasFn(target, "addEventListener")) callMethod(target!!, "addEventListener", type, listener) }
internal fun addGlobalListener(type: String, listener: (JsEvent) -> Unit) = addEventListener(jsGlobal, type, listener)
internal fun removeGlobalListener(type: String, listener: (JsEvent) -> Unit) { if (hasFn(jsGlobal, "removeEventListener")) callMethod(jsGlobal, "removeEventListener", type, listener) }
internal fun scheduleOnlineWake(delayMs: Int, onWake: () -> Unit): () -> Unit {
    val wakeListener: (JsEvent) -> Unit = { onWake() }
    val timer = setTimeout(onWake, delayMs)
    addGlobalListener("online", wakeListener)
    return {
        clearTimeout(timer)
        removeGlobalListener("online", wakeListener)
    }
}
internal fun checkNotAborted(signal: JsAbortSignal?) { if (signal?.aborted == true) throw JsDomException("Aborted", "AbortError").asThrowable() }
internal fun queryElements(root: dynamic, selector: String): List<dynamic> {
    if (!hasFn(root, "querySelectorAll")) return emptyList()
    val raw = callMethod(root, "querySelectorAll", selector)
    return List((JsReflect.get(raw, "length") as? Number)?.toInt() ?: 0) { raw[it] }
}
internal fun callBootGuard(name: String, vararg args: Any?): dynamic {
    val guard: Any? = JsReflect.get(jsGlobal, "__kodexBootGuard")
    return if (hasFn(guard, name)) JsReflect.apply(JsReflect.get(guard!!, name), guard, args) else null
}
internal fun joinLines(vararg parts: String?): String = parts.filterNotNull().filter { it.isNotEmpty() }.joinToString("\n")

internal suspend fun readBodyStream(body: dynamic, onChunk: (JsUint8Array) -> Unit) {
    val reader = callMethod(body, "getReader")
    try {
        while (true) {
            val step = callMethod(reader, "read").unsafeCast<Promise<dynamic>>().await()
            if (JsReflect.get(step, "done") == true) break
            JsReflect.get(step, "value").unsafeCast<JsUint8Array?>()?.let(onChunk)
        }
    } catch (e: Throwable) {
        if (hasFn(reader, "cancel")) callMethod(reader, "cancel").unsafeCast<Promise<dynamic>>().catch { Unit }
        throw e
    } finally {
        if (hasFn(reader, "releaseLock")) callMethod(reader, "releaseLock")
    }
}
