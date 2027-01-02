package io.github.stream29.kodex.app.web.diagram

import kotlin.coroutines.*
import kotlin.js.Promise
import kotlin.js.definedExternally
import kotlin.js.unsafeCast

internal class DiagramError(val code: String) : Exception(code)

@JsName("Object")
internal external class JsPlainObject

internal inline fun <T> plainObj(block: (T) -> Unit): T = JsPlainObject().unsafeCast<T>().apply(block)

@JsName("Array")
internal external object JsArrayObj { fun isArray(value: Any?): Boolean }

@JsName("Number")
internal external object JsNumberObj {
    fun isFinite(value: Any?): Boolean
    fun isSafeInteger(value: Any?): Boolean
}

@JsName("Reflect")
internal external object JsReflect {
    fun get(target: Any, key: String): Any?
    fun set(target: Any, key: String, value: Any?): Boolean
    fun apply(target: Any, thisArg: Any?, argumentsList: Array<out Any?>): Any?
}

@JsName("Proxy")
internal external class JsProxy(target: Any, handler: JsProxyApplyHandler)
internal external interface JsProxyApplyHandler { var apply: (Any, Any?, Array<out Any?>) -> Any? }

@JsName("Element")
internal external object ElementCtor { val prototype: Any }

@JsName("DOMRect")
internal external class DiagramDomRect(x: Double, y: Double, width: Double, height: Double) {
    val x: Double
    val y: Double
    val width: Double
    val height: Double
}

@JsName("CSSStyleSheet")
internal external class DiagramCssStyleSheet {
    val cssRules: DiagramIndexedList<DiagramCssRule>
    fun replaceSync(text: String)
}
internal external interface DiagramCssRule
@JsName("CSSStyleRule")
internal external class DiagramCssStyleRule : DiagramCssRule {
    val selectorText: String
    val style: DiagramCssStyle
}
internal external interface DiagramCssStyle {
    val length: Int
    var cssText: String
    var backgroundColor: String
    var width: String
    var height: String
    var transform: String
    val whiteSpace: String
    val maxWidth: String
    fun item(index: Int): String
    fun getPropertyValue(name: String): String
    fun getPropertyPriority(name: String): String
    fun removeProperty(name: String): String
}
internal external interface DiagramIndexedList<T> {
    val length: Int
    fun item(index: Int): T?
}
internal external interface DiagramAttr {
    val namespaceURI: String?
    val name: String
    val localName: String
    var value: String
}
internal external interface DiagramSvgRect {
    val x: Double
    val y: Double
    val width: Double
    val height: Double
}
internal external interface DiagramAnimatedRect { val baseVal: DiagramSvgRect? }
internal external interface DiagramNode {
    val nodeType: Int
    val localName: String?
    val namespaceURI: String?
    val parentNode: DiagramNode?
    val firstChild: DiagramNode?
    val childNodes: DiagramIndexedList<DiagramNode>
    var textContent: String?
    val id: String
    val attributes: DiagramIndexedList<DiagramAttr>
    val style: DiagramCssStyle
    val scrollWidth: Double
    val viewBox: DiagramAnimatedRect?
    val firstElementChild: DiagramNode?
    val childElementCount: Int
    var nonce: String
    var width: Int
    var height: Int
    fun insertBefore(newNode: DiagramNode, referenceNode: DiagramNode?): DiagramNode
    fun appendChild(child: DiagramNode): DiagramNode
    fun remove()
    fun getAttribute(name: String): String?
    fun setAttribute(name: String, value: String)
    fun removeAttribute(name: String)
    fun removeAttributeNode(attr: DiagramAttr): DiagramAttr
    fun closest(selector: String): DiagramNode?
    fun querySelector(selector: String): DiagramNode?
    fun querySelectorAll(selector: String): DiagramIndexedList<DiagramNode>
    fun replaceChildren(vararg nodes: DiagramNode)
    fun attachShadow(init: DiagramShadowInit): DiagramNode
    fun setPointerCapture(pointerId: Int)
    fun releasePointerCapture(pointerId: Int)
    fun hasPointerCapture(pointerId: Int): Boolean
    fun getContext(type: String, options: DiagramFlagOpt): DiagramCanvas2d?
    fun toBlob(callback: (DiagramBlob?) -> Unit, mimeType: String)
}
internal external interface DiagramShadowInit { var mode: String }
internal external interface DiagramFlagOpt {
    var fatal: Boolean
    var willReadFrequently: Boolean
    var passive: Boolean
    var foreignobject: Boolean
    var htmlLabels: Boolean
}
internal external interface DiagramTreeWalker { fun nextNode(): DiagramNode? }
internal external interface DiagramDocument {
    val currentScript: DiagramNode?
    val documentElement: DiagramNode?
    val head: DiagramNode?
    val body: DiagramNode?
    val doctype: Any?
    var adoptedStyleSheets: Array<Any>?
    fun createElement(tagName: String): DiagramNode
    fun createElementNS(namespace: String, qualifiedName: String): DiagramNode
    fun importNode(node: DiagramNode, deep: Boolean): DiagramNode
    fun createTreeWalker(root: DiagramNode, whatToShow: Int): DiagramTreeWalker
    fun querySelector(selector: String): DiagramNode?
}
@JsName("DOMParser")
internal external class DiagramDomParser { fun parseFromString(text: String, mimeType: String): DiagramDocument }
@JsName("XMLSerializer")
internal external class DiagramXmlSerializer { fun serializeToString(node: DiagramNode): String }
@JsName("TextDecoder")
internal external class DiagramTextDecoder(label: String, options: DiagramFlagOpt) { fun decode(input: Any?): String }
@JsName("Image")
internal external class DiagramImage {
    var src: String
    fun decode(): Promise<Any?>
    fun removeAttribute(name: String)
}
internal external interface DiagramBufferView {
    val buffer: Any
    val byteOffset: Int
    val byteLength: Int
}
internal external interface DiagramImageData {
    val data: DiagramBufferView
}
@JsName("DataView")
internal external class DiagramDataView(buffer: Any, byteOffset: Int, byteLength: Int) {
    val byteLength: Int
    fun getUint8(offset: Int): Int
}
internal external interface DiagramCanvas2d {
    fun drawImage(image: DiagramImage, dx: Double, dy: Double, dWidth: Double, dHeight: Double)
    fun getImageData(sx: Int, sy: Int, sw: Int, sh: Int): DiagramImageData
}
internal external interface DiagramBlob {
    val size: Double
    fun arrayBuffer(): Promise<Any>
}
@JsName("ResizeObserver")
internal external class DiagramResizeObserver(callback: () -> Unit) {
    fun observe(target: DiagramNode)
    fun disconnect()
}
internal external interface DiagramEvent {
    val target: DiagramNode?
    val source: Any?
    val data: DiagramPortMsg?
    val ports: Array<DiagramMessagePort>
    val deltaY: Double
    val deltaMode: Int
    val clientX: Double
    val clientY: Double
    val button: Int
    val pointerId: Int
    val key: String
    val isComposing: Boolean
    val keyCode: Int
    val repeat: Boolean
    val shiftKey: Boolean
    val ctrlKey: Boolean
    val altKey: Boolean
    val metaKey: Boolean
    fun preventDefault()
    fun composedPath(): Array<DiagramNode?>
}
internal external interface DiagramMessagePort {
    var onmessage: ((DiagramEvent) -> Unit)?
    fun postMessage(message: Any, transfer: Array<Any> = definedExternally)
}
internal external interface DiagramPortMsg {
    var type: String?
    var sandboxGen: Double?
    var requestId: Double?
    var source: Any?
    var dark: Boolean?
    var dprBucket: Double?
    var output: String?
    var bytes: Any?
    var phase: String?
    var code: String?
    var resetConfirmed: Boolean?
    var width: Double?
    var height: Double?
    var svg: String?
    var simplified: Boolean?
    var viewerGen: Double?
    var renderSeq: Double?
    var themeBg: String?
    var visible: Boolean?
    var showId: Double?
    var action: String?
    var scale: Double?
    var usable: Boolean?
    var minScale: Double?
    var maxScale: Double?
    var stepFactor: Double?
    var wheelDecay: Double?
    var minUsableViewportCssPx: Double?
    var wheelLinePx: Double?
}
internal external interface MermaidThemeVars {
    var fontFamily: String?
    val background: Any?
    val darkMode: Any?
}
internal external interface MermaidConfigJs {
    var secure: Array<String>?
    var startOnLoad: Boolean?
    var securityLevel: String?
    var suppressErrorRendering: Boolean?
    var maxTextSize: Double?
    var maxEdges: Double?
    var arrowMarkerAbsolute: Boolean?
    var theme: String?
    var darkMode: Boolean?
    var themeCSS: String?
    var fontFamily: String?
    var themeVariables: MermaidThemeVars?
    var dompurifyConfig: DomPurifyOptionsJs?
    var htmlLabels: Boolean?
    var flowchart: DiagramFlagOpt?
    @JsName("class") var classConfig: DiagramFlagOpt?
}
internal external interface MermaidApiJs {
    val defaultConfig: MermaidConfigJs?
    val getSiteConfig: (() -> MermaidConfigJs?)?
    val getConfig: (() -> MermaidConfigJs?)?
    val globalReset: (() -> Unit)?
    val reset: (() -> Unit)?
}
internal external interface MermaidGlobalJs {
    val initialize: ((MermaidConfigJs) -> Unit)?
    val render: ((String, String, DiagramNode) -> Promise<DiagramPortMsg>)?
    val mermaidAPI: MermaidApiJs?
}
internal external interface DomPurifyOptionsJs {
    var PARSER_MEDIA_TYPE: String
    var HTML_INTEGRATION_POINTS: DiagramFlagOpt
    var ADD_TAGS: Array<String>
    var ADD_ATTR: Array<String>
    var FORBID_TAGS: Array<String>
    var RETURN_DOM_FRAGMENT: Boolean
}
internal external interface DomPurifyGlobalJs { val sanitize: ((String, DomPurifyOptionsJs) -> DiagramNode)? }
internal external interface DiagramWindow {
    val parent: Any?
    val innerWidth: Double
    val innerHeight: Double
    val mermaid: MermaidGlobalJs?
    val DOMPurify: DomPurifyGlobalJs?
}
internal external interface JsThrownErrorLike {
    val hash: Any?
    val name: String?
}

@JsName("document") internal external val diagramDocument: DiagramDocument
@JsName("window") internal external val diagramWindow: DiagramWindow
@JsName("parseFloat") internal external fun jsParseFloat(value: String?): Double
@JsName("encodeURIComponent") internal external fun jsEncodeUriComponent(value: String): String
internal external fun addEventListener(type: String, listener: (DiagramEvent) -> Unit)
internal external fun addEventListener(type: String, listener: (DiagramEvent) -> Unit, capture: Boolean)
internal external fun addEventListener(type: String, listener: (DiagramEvent) -> Unit, options: DiagramFlagOpt)
internal external fun removeEventListener(type: String, listener: (DiagramEvent) -> Unit)

internal suspend fun <T> Promise<T>.await(): T = suspendCoroutine { c ->
    then({ v -> c.resume(v) }, { e -> c.resumeWithException(e) })
}
internal fun launchDiagramAsync(block: suspend () -> Unit) {
    block.startCoroutine(object : Continuation<Unit> {
        override val context: CoroutineContext get() = EmptyCoroutineContext
        override fun resumeWith(result: Result<Unit>) = Unit
    })
}
internal fun <T : Any> DiagramIndexedList<T>.toList(): List<T> = List(length) { item(it) }.filterNotNull()
internal fun List<DiagramNode>.containsRef(target: DiagramNode): Boolean = any { it === target }
