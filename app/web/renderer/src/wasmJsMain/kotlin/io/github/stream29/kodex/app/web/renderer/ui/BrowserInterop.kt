@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.web.renderer.ui

import kotlinx.browser.document
import kotlinx.browser.window
import org.khronos.webgl.Uint32Array
import org.khronos.webgl.Uint8Array
import org.khronos.webgl.get
import org.w3c.dom.Element
import org.w3c.dom.events.Event
import org.w3c.dom.events.EventTarget
import org.w3c.fetch.Response
import kotlin.js.JsAny
import kotlin.js.JsName
import kotlin.js.Promise
import kotlin.js.unsafeCast

@JsName("Object")
internal external class JsPlainObject : JsAny

@JsName("Function")
internal external class JsFunctionClass : JsAny

@JsName("Date")
internal external object JsDateGlobal : JsAny {
    fun now(): Double
}

@JsName("AbortController")
internal external class BrowserAbortController : JsAny {
    val signal: JsAny
    fun abort()
}

@JsName("crypto")
internal external object BrowserCrypto : JsAny {
    fun getRandomValues(array: Uint8Array): Uint8Array
    fun getRandomValues(array: Uint32Array): Uint32Array
}

@JsName("queueMicrotask")
internal external fun browserQueueMicrotask(callback: () -> Unit)

internal external interface BrowserFetchInit : JsAny {
    var mode: String
    var credentials: String
    var referrerPolicy: String
    var redirect: String
    var signal: JsAny
}

@JsName("fetch")
internal external fun browserFetch(url: String, init: BrowserFetchInit): Promise<Response>

internal external interface ActiveElementRoot : JsAny {
    val activeElement: Element?
}

internal external interface FocusOptionsJs : JsAny {
    var preventScroll: Boolean
}

internal external interface FocusableElementExt : JsAny {
    fun focus(options: FocusOptionsJs)
}

internal external interface BrowserDocumentExt : JsAny {
    val hidden: Boolean
    val fonts: EventTarget?
    @JsName("hasFocus")
    val hasFocusRef: JsAny?
}

internal external interface EventTargetAddExt : JsAny {
    @JsName("addEventListener")
    val addEventListenerRef: JsAny?
}

internal external interface ComposingEventExt : JsAny {
    val isComposing: JsAny?
}

internal external interface PointerCoordsExt : JsAny {
    val clientX: Double
}

internal external interface MessagePortErrorExt : JsAny {
    var onmessageerror: ((Event) -> Unit)?
}

internal external interface BrowserClipboardExt : JsAny {
    @JsName("writeText")
    val writeTextRef: JsAny?
    fun writeText(value: String): Promise<JsAny?>
}

internal external interface BrowserNavigatorExt : JsAny {
    val clipboard: BrowserClipboardExt?
}

internal external interface BrowserPerformanceExt : JsAny {
    @JsName("now")
    val nowRef: JsAny?
    fun now(): Double
}

internal external interface BrowserAuthGlobalExt : JsAny {
    fun loadMermaidEngine(): Promise<JsAny?>
}

internal external interface JsErrorMeta : JsAny {
    val constructor: JsConstructorMeta?
    val message: JsAny?
    val code: JsAny?
}

internal external interface JsConstructorMeta : JsAny {
    val name: JsAny?
}

@JsName("globalThis")
internal external object BrowserGlobal : JsAny {
    val kodexBrowserAuth: BrowserAuthGlobalExt?
    @JsName("kodexRegisterPasskey")
    val kodexRegisterPasskeyRef: JsAny?
    fun kodexRegisterPasskey(label: String): JsAny?
    val performance: BrowserPerformanceExt?
    val navigator: BrowserNavigatorExt?
    val window: JsAny?
    @JsName("matchMedia")
    val matchMediaRef: JsAny?
    val document: JsAny?
}

internal inline fun <T : JsAny> jsObj(block: (T) -> Unit): T =
    JsPlainObject().unsafeCast<T>().apply(block)

internal fun isBrowserDocumentHidden(): Boolean =
    document.unsafeCast<BrowserDocumentExt>().hidden

internal fun randomBase64Nonce24(): String {
    val bytes = Uint8Array(24)
    BrowserCrypto.getRandomValues(bytes)
    val chars = CharArray(24) { i -> (bytes[i].toInt() and 0xFF).toChar() }
    return window.btoa(chars.concatToString())
}

internal fun randomPositive52BitDouble(): Double {
    val random = Uint32Array(2)
    BrowserCrypto.getRandomValues(random)
    val high = random[0].toLong() and 0xFFFFFL
    val low = random[1].toLong() and 0xFFFFFFFFL
    return (high * 4_294_967_296L + low + 1L).toDouble()
}
