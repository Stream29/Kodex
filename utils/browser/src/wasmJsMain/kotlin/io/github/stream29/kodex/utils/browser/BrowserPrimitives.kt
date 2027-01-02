@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.utils.browser

import kotlinx.coroutines.await
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.DataView
import org.khronos.webgl.Uint8Array
import org.khronos.webgl.get
import org.khronos.webgl.set
import org.w3c.dom.AddEventListenerOptions
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.ShadowRoot
import org.w3c.dom.Window
import org.w3c.dom.events.Event
import org.w3c.dom.events.EventListener
import org.w3c.dom.events.EventTarget
import org.w3c.performance.Performance
import kotlin.js.JsAny
import kotlin.js.JsBoolean
import kotlin.js.JsName
import kotlin.js.JsString
import kotlin.js.Promise
import kotlin.js.toBoolean
import kotlin.js.unsafeCast

@JsName("globalThis")
private external object BrowserGlobalThis : JsAny {
    val window: Window?
    val document: Document?
    val performance: Performance?
}

@JsName("Object")
private external class JsPlainObject : JsAny

@JsName("Object")
private external object JsObjectStatics : JsAny {
    @JsName("is")
    fun isSame(a: JsAny?, b: JsAny?): Boolean
}

@JsName("Reflect")
private external object JsReflect : JsAny {
    fun get(target: JsAny, propertyKey: String): JsAny?
}

@JsName("Function")
private external class JsFunction : JsAny

@JsName("Date")
private external object JsDateStatics : JsAny {
    fun now(): Double
}

@JsName("AbortController")
private external class BrowserAbortController : JsAny {
    val signal: BrowserAbortSignal
    fun abort()
}

private external interface BrowserAbortSignal : JsAny { val aborted: JsBoolean? }
private external interface JsSizedBufferView : JsAny { val byteLength: Double; val byteOffset: Double }
private external interface JsSizedArrayBuffer : JsAny { val byteLength: Double }
private external interface JsReadableStream : JsAny { fun getReader(): JsStreamReader }
private external interface JsStreamReader : JsAny {
    fun read(): Promise<JsStreamReadResult>
    fun cancel(): Promise<JsAny?>
    fun releaseLock()
}
private external interface JsStreamReadResult : JsAny { val done: JsBoolean?; val value: JsAny? }
private external interface JsEventListenerObject : JsAny { var handleEvent: (Event) -> Unit }
private external interface JsThenable : JsAny {
    fun then(onFulfilled: (JsAny?) -> JsAny?, onRejected: (JsAny?) -> JsAny?): JsAny?
}
private external interface JsShadowRootActive : JsAny { val activeElement: Element? }
private external interface JsDocumentVisibility : JsAny { val hidden: JsBoolean?; val visibilityState: JsString? }

private fun toValidatedIntLength(raw: Double): Int {
    if (!raw.isFinite() || raw < 0.0 || raw > Int.MAX_VALUE.toDouble() || raw % 1.0 != 0.0) {
        return -1
    }
    return raw.toInt()
}

public actual fun browserUint8ArrayLength(source: JsAny?): Int {
    if (source !is Uint8Array) return -1
    return toValidatedIntLength(source.unsafeCast<JsSizedBufferView>().byteLength)
}

public actual fun copyBrowserBytes(
    source: JsAny,
    sourceOffset: Int,
    destination: ByteArray,
    destinationOffset: Int,
    count: Int,
): Unit {
    val sourceSize = browserUint8ArrayLength(source)
    require(sourceSize >= 0) {
        "Browser byte source must be a Uint8Array with byteLength <= Int.MAX_VALUE."
    }
    require(count >= 0) { "Copy count must be non-negative: $count" }
    require(sourceOffset in 0..(sourceSize - count)) {
        "Source slice (offset=$sourceOffset, count=$count) exceeds Uint8Array length $sourceSize."
    }
    require(destinationOffset in 0..(destination.size - count)) {
        "Destination slice (offset=$destinationOffset, count=$count) exceeds ByteArray size ${destination.size}."
    }
    if (count == 0) return
    val view = source.unsafeCast<Uint8Array>()
    val rawOffset = view.unsafeCast<JsSizedBufferView>().byteOffset
    val viewByteOffset = toValidatedIntLength(rawOffset)
    if (count >= 4 && viewByteOffset >= 0) {
        val dataView = DataView(view.buffer, viewByteOffset, sourceSize)
        var pos = 0
        val wordLimit = count - 3
        while (pos < wordLimit) {
            val word = dataView.getInt32(sourceOffset + pos, true)
            val dst = destinationOffset + pos
            destination[dst] = word.toByte()
            destination[dst + 1] = (word ushr 8).toByte()
            destination[dst + 2] = (word ushr 16).toByte()
            destination[dst + 3] = (word ushr 24).toByte()
            pos += 4
        }
        while (pos < count) {
            destination[destinationOffset + pos] = view[sourceOffset + pos]
            pos++
        }
    } else {
        for (i in 0 until count) {
            destination[destinationOffset + i] = view[sourceOffset + i]
        }
    }
}

public actual fun browserUint8ArrayFromByteArray(source: ByteArray, offset: Int, count: Int): JsAny {
    require(count >= 0) { "Byte count must be non-negative: $count" }
    require(offset in 0..(source.size - count)) {
        "Source slice (offset=$offset, count=$count) exceeds ByteArray size ${source.size}."
    }
    val result = Uint8Array(count)
    if (count == 0) return result
    if (count >= 4) {
        val dataView = DataView(result.buffer, 0, count)
        var pos = 0
        val wordLimit = count - 3
        while (pos < wordLimit) {
            val src = offset + pos
            val word = (source[src].toInt() and 0xFF) or
                ((source[src + 1].toInt() and 0xFF) shl 8) or
                ((source[src + 2].toInt() and 0xFF) shl 16) or
                ((source[src + 3].toInt() and 0xFF) shl 24)
            dataView.setInt32(pos, word, true)
            pos += 4
        }
        while (pos < count) {
            result[pos] = source[offset + pos]
            pos++
        }
    } else {
        for (i in 0 until count) {
            result[i] = source[offset + i]
        }
    }
    return result
}

public actual fun browserArrayBufferLength(buffer: JsAny?): Int {
    if (buffer !is ArrayBuffer) return -1
    return toValidatedIntLength(buffer.unsafeCast<JsSizedArrayBuffer>().byteLength)
}

public actual fun browserUint8ArrayView(buffer: JsAny, byteOffset: Int, length: Int): JsAny {
    val bufferSize = browserArrayBufferLength(buffer)
    require(bufferSize >= 0) {
        "Browser buffer must be an ArrayBuffer with byteLength <= Int.MAX_VALUE."
    }
    require(byteOffset in 0..bufferSize) {
        "Byte offset $byteOffset is outside ArrayBuffer length $bufferSize."
    }
    val effectiveLength = if (length < 0) bufferSize - byteOffset else length
    require(effectiveLength >= 0 && byteOffset <= bufferSize - effectiveLength) {
        "Slice (offset=$byteOffset, length=$effectiveLength) exceeds ArrayBuffer length $bufferSize."
    }
    return Uint8Array(buffer.unsafeCast<ArrayBuffer>(), byteOffset, effectiveLength)
}

public actual fun createBrowserAbortController(): JsAny = BrowserAbortController()

public actual fun browserAbortSignal(controller: JsAny): JsAny {
    val signal = JsReflect.get(controller, "signal")
    require(signal != null) { "Browser AbortController does not expose a signal." }
    return signal
}

public actual fun isBrowserAbortSignalAborted(signal: JsAny): Boolean =
    (JsReflect.get(signal, "aborted") as? JsBoolean)?.toBoolean() == true

public actual fun abortBrowserController(controller: JsAny): Unit {
    runCatching {
        if (JsReflect.get(controller, "abort") is JsFunction) {
            controller.unsafeCast<BrowserAbortController>().abort()
        }
    }
}

public actual suspend fun readBoundedBrowserStream(
    stream: JsAny,
    maxBytes: Int,
    abortController: JsAny?,
    onChunk: (chunk: JsAny, chunkByteLength: Int, totalReceived: Int) -> Unit,
): Int {
    require(maxBytes >= 0) { "Stream byte limit must be non-negative: $maxBytes" }
    currentCoroutineContext().ensureActive()
    require(JsReflect.get(stream, "getReader") is JsFunction) {
        "Browser stream does not provide getReader()."
    }
    val reader = stream.unsafeCast<JsReadableStream>().getReader()
    var received = 0
    try {
        while (true) {
            currentCoroutineContext().ensureActive()
            val step = reader.read().await()
            if ((JsReflect.get(step, "done") as? JsBoolean)?.toBoolean() == true) break
            val chunk = step.value ?: continue
            val chunkLen = browserUint8ArrayLength(chunk)
            if (chunkLen < 0) {
                throw IllegalStateException("Browser stream yielded a non-Uint8Array chunk.")
            }
            if (chunkLen == 0) continue
            val nextTotal = received.toLong() + chunkLen.toLong()
            if (nextTotal > maxBytes.toLong()) {
                throw BrowserStreamLimitExceededException(maxBytes, nextTotal)
            }
            received = nextTotal.toInt()
            onChunk(chunk, chunkLen, received)
        }
        return received
    } catch (failure: Throwable) {
        if (abortController != null) abortBrowserController(abortController)
        runCatching { reader.cancel().then(onFulfilled = { null }, onRejected = { null }) }
        throw failure
    } finally {
        runCatching { reader.releaseLock() }
    }
}

public actual suspend fun readBoundedBrowserStreamBytes(
    stream: JsAny,
    maxBytes: Int,
    abortController: JsAny?,
    initialCapacity: Int,
    onProgress: ((Int) -> Unit)?,
): ByteArray {
    require(maxBytes >= 0) { "Stream byte limit must be non-negative: $maxBytes" }
    require(initialCapacity >= 0) { "Initial capacity must be non-negative: $initialCapacity" }
    var buffer = ByteArray(minOf(initialCapacity, maxBytes))
    var written = 0
    val total = readBoundedBrowserStream(
        stream = stream,
        maxBytes = maxBytes,
        abortController = abortController,
    ) { chunk, chunkLen, nextTotal ->
        if (nextTotal > buffer.size) {
            var cap = buffer.size.toLong().coerceAtLeast(4_096L)
            while (cap < nextTotal.toLong()) {
                cap = minOf(maxOf(cap * 2L, nextTotal.toLong()), maxBytes.toLong())
            }
            buffer = buffer.copyOf(cap.toInt())
        }
        copyBrowserBytes(chunk, 0, buffer, written, chunkLen)
        written = nextTotal
        onProgress?.invoke(nextTotal)
    }
    return if (total == buffer.size) buffer else buffer.copyOf(total)
}

public actual fun addBrowserEventListener(
    target: JsAny,
    type: String,
    capture: Boolean,
    passive: Boolean,
    once: Boolean,
    listener: (JsAny) -> Unit,
): BrowserSubscription {
    require(target is EventTarget) { "Browser event target is not an EventTarget." }
    val listenerObj = JsPlainObject().unsafeCast<JsEventListenerObject>()
    listenerObj.handleEvent = { event -> listener(event) }
    val eventListener = listenerObj.unsafeCast<EventListener>()
    target.addEventListener(
        type = type,
        callback = eventListener,
        options = AddEventListenerOptions(passive = passive, once = once, capture = capture),
    )
    var disposed = false
    return BrowserSubscription {
        if (disposed) return@BrowserSubscription
        disposed = true
        target.removeEventListener(type, eventListener, capture)
    }
}

private class PageHideFlushHookEntry(val hook: () -> JsAny?)

private class DocumentPageHideFlushRound(
    val event: JsAny?,
    override val epoch: Long,
    override val startedAtMillis: Double,
) : BrowserPageHideFlushRound {
    override var settled: Boolean = false
        private set

    private val waiters: MutableList<() -> Unit> = mutableListOf()

    override fun awaitSettled(callback: () -> Unit) {
        if (settled) callback() else waiters += callback
    }

    fun markSettled() {
        if (settled) return
        settled = true
        if (waiters.isEmpty()) return
        val snapshot = waiters.toList()
        waiters.clear()
        for (waiter in snapshot) runCatching { waiter() }
    }
}

private val registeredPageHideHooks: LinkedHashSet<PageHideFlushHookEntry> = LinkedHashSet()
private var activePageHideRound: DocumentPageHideFlushRound? = null
private var pageHideEpochCounter: Long = 0L
private var pageHideInFlightCount: Int = 0
private var pageHideLifecycleInstalled: Boolean = false

public actual fun ensureBrowserPageHideRoundLifecycle(): Unit {
    if (pageHideLifecycleInstalled) return
    val win = BrowserGlobalThis.window ?: return
    addBrowserEventListener(win, "pageshow", capture = true) {
        activePageHideRound = null
    }
    pageHideLifecycleInstalled = true
}

public actual fun registerBeforePageHideFlush(hook: () -> JsAny?): BrowserSubscription {
    val entry = PageHideFlushHookEntry(hook)
    registeredPageHideHooks.add(entry)
    var disposed = false
    return BrowserSubscription {
        if (disposed) return@BrowserSubscription
        disposed = true
        registeredPageHideHooks.remove(entry)
    }
}

public actual fun beginBrowserPageHideFlushRound(event: JsAny?): BrowserPageHideFlushRound {
    if (event != null) {
        val existing = activePageHideRound
        if (existing != null && existing.event != null && JsObjectStatics.isSame(existing.event, event)) {
            return existing
        }
    }
    ensureBrowserPageHideRoundLifecycle()
    val startedAt = browserMonotonicNowMs()
    val hooks = registeredPageHideHooks.toList()
    val round = DocumentPageHideFlushRound(
        event = event,
        epoch = ++pageHideEpochCounter,
        startedAtMillis = startedAt,
    )
    // Publish the round before invoking hooks so synchronous UNDISPATCHED SQLite entry joins it.
    activePageHideRound = round
    if (hooks.isEmpty()) {
        round.markSettled()
        return round
    }
    var remaining = hooks.size
    for (entry in hooks) {
        var hookSettled = false
        pageHideInFlightCount++
        fun settleHook() {
            if (hookSettled) return
            hookSettled = true
            pageHideInFlightCount--
            remaining--
            if (remaining == 0) {
                round.markSettled()
            }
        }
        val result = try {
            entry.hook()
        } catch (_: Throwable) {
            settleHook()
            continue
        }
        if (result == null) {
            settleHook()
            continue
        }
        val thenFn = runCatching { JsReflect.get(result, "then") }.getOrNull()
        if (thenFn !is JsFunction) {
            settleHook()
            continue
        }
        try {
            result.unsafeCast<JsThenable>().then({ settleHook(); null }, { settleHook(); null })
        } catch (_: Throwable) {
            settleHook()
        }
    }
    return round
}

public actual fun currentBrowserPageHideFlushRound(): BrowserPageHideFlushRound? = activePageHideRound

public actual fun browserPageHideEpoch(): Long = pageHideEpochCounter

public actual fun browserPageHideInFlightFlushCount(): Int = pageHideInFlightCount

public actual fun browserDeepActiveElement(): JsAny? {
    val doc = BrowserGlobalThis.document ?: return null
    var active: Element? = doc.activeElement
    while (active != null) {
        val shadow = active.shadowRoot ?: break
        val next = shadow.unsafeCast<JsShadowRootActive>().activeElement ?: break
        if (JsObjectStatics.isSame(next, active)) break
        active = next
    }
    return active
}

public actual fun browserShadowRootOf(node: JsAny): JsAny? {
    val domNode = node as? Node ?: return null
    return domNode.getRootNode() as? ShadowRoot
}

public actual fun browserRootActiveElement(node: JsAny): JsAny? {
    val domNode = node as? Node ?: return null
    return when (val root = domNode.getRootNode()) {
        is Document -> root.activeElement
        is ShadowRoot -> root.unsafeCast<JsShadowRootActive>().activeElement
        else -> null
    }
}

public actual fun isBrowserDocumentHidden(): Boolean {
    val doc = BrowserGlobalThis.document ?: return false
    if ((JsReflect.get(doc, "visibilityState") as? JsString)?.toString() == "hidden") return true
    return (JsReflect.get(doc, "hidden") as? JsBoolean)?.toBoolean() == true
}

public actual fun browserMonotonicNowMs(): Double {
    val perf = BrowserGlobalThis.performance
    if (perf != null && JsReflect.get(perf, "now") is JsFunction) {
        return perf.now()
    }
    return JsDateStatics.now()
}
