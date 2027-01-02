package io.github.stream29.kodex.app.browserboot

import kotlin.js.Json
import kotlin.js.definedExternally
import kotlin.js.jsTypeOf
import kotlin.js.unsafeCast

@JsName("Object") internal external object BootObject {
    fun <T> freeze(target: T): T
}

@JsName("String") internal external fun bootJsString(value: Any?): String

@JsName("URL") internal external class BootUrl(url: String, base: String = definedExternally) {
    val href: String
    val pathname: String
    var hash: String
    val searchParams: BootUrlSearchParams
}

internal external interface BootUrlSearchParams {
    fun get(name: String): String?
    fun has(name: String): Boolean
    fun set(name: String, value: String)
}

internal external interface BootCssStyleDeclaration {
    fun setProperty(property: String, value: String)
}

internal external interface BootEventTarget {
    val id: String?
    val src: String?
    fun addEventListener(type: String, listener: (BootEvent) -> Unit, options: Any? = definedExternally)
    fun removeEventListener(type: String, listener: (BootEvent) -> Unit, options: Any? = definedExternally)
}

internal external interface BootEvent {
    val target: BootEventTarget?
    val message: String?
    val filename: String?
    val reason: Any?
    val persisted: Boolean?
}

internal external interface BootElement : BootEventTarget {
    var hidden: Boolean
    var textContent: String?
    var href: String
    val style: BootCssStyleDeclaration
    fun setAttribute(name: String, value: String)
}

internal external interface BootDocument : BootEventTarget {
    fun getElementById(id: String): BootElement?
}

internal external interface BootLocation {
    val href: String
    fun reload()
    fun replace(url: String)
}

internal external interface BootPerformance {
    fun now(): Double
}

internal external interface BootServiceWorker {
    fun postMessage(message: Any?, transfer: Array<Any> = definedExternally)
}

internal external interface BootServiceWorkerContainer {
    val controller: BootServiceWorker?
}

internal external interface BootNavigator {
    val serviceWorker: BootServiceWorkerContainer?
}

internal external interface BootMessagePort {
    var onmessage: ((Any?) -> Unit)?
    var onmessageerror: ((Any?) -> Unit)?
    fun close()
}

@JsName("MessageChannel") internal external class BootMessageChannel {
    val port1: BootMessagePort
    val port2: BootMessagePort
}

internal external interface BootNumberLike {
    fun toFixed(digits: Int): String
}

@JsName("globalThis") internal external object BootGlobal {
    val document: BootDocument?
    val window: BootEventTarget?
    val location: BootLocation?
    val navigator: BootNavigator?
    val performance: BootPerformance?
    val MessageChannel: Any?
    var __kodexAdminBoot: Json?
    var __kodexBootGuard: Json?
    fun setTimeout(handler: () -> Unit, timeout: Int): Int
    fun clearTimeout(id: Int)
    fun requestAnimationFrame(callback: () -> Unit): Int
    fun cancelAnimationFrame(id: Int)
}

internal fun hasBootFunction(target: Any?, propertyName: String): Boolean {
    if (target == null) return false
    val type = jsTypeOf(target)
    return (type == "object" || type == "function") && jsTypeOf(target.unsafeCast<Json>()[propertyName]) == "function"
}

internal fun isHex64(value: String): Boolean {
    if (value.length != 64) return false
    for (i in 0 until 64) {
        val c = value[i]
        if (c !in '0'..'9' && c !in 'a'..'f') return false
    }
    return true
}

internal fun optionalNonEmptyString(raw: Any?): String? = if (raw is String && raw.isNotEmpty()) raw else null

internal fun toFixedTenths(value: Double): String = value.unsafeCast<BootNumberLike>().toFixed(1)

internal fun onPageHide(win: BootEventTarget?, onHide: (persisted: Boolean) -> Unit) {
    if (win == null) return
    var ref: ((BootEvent) -> Unit)? = null
    val listener: (BootEvent) -> Unit = { event ->
        val persisted = event.persisted == true
        onHide(persisted)
        if (!persisted) ref?.let { win.removeEventListener("pagehide", it) }
    }
    ref = listener
    win.addEventListener("pagehide", listener)
}
