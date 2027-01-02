@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.decodeToImageBitmap
import io.github.stream29.kodex.app.web.renderer.ui.BrowserGlobal
import io.github.stream29.kodex.app.web.renderer.ui.JsErrorMeta
import io.github.stream29.kodex.app.web.renderer.ui.MessagePortErrorExt
import io.github.stream29.kodex.app.web.renderer.ui.jsObj
import io.github.stream29.kodex.app.web.renderer.ui.randomBase64Nonce24
import io.github.stream29.kodex.rpc.browser.copyBrowserBytes
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.suspendCancellableCoroutine
import org.khronos.webgl.ArrayBuffer
import org.khronos.webgl.DataView
import org.khronos.webgl.Uint8Array
import org.w3c.dom.HTMLIFrameElement
import org.w3c.dom.MessageChannel
import org.w3c.dom.MessageEvent
import org.w3c.dom.MessagePort
import org.w3c.dom.events.Event
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.js.JsAny
import kotlin.js.JsArray
import kotlin.js.JsBoolean
import kotlin.js.JsNumber
import kotlin.js.JsString
import kotlin.js.set
import kotlin.js.toBoolean
import kotlin.js.toDouble
import kotlin.js.unsafeCast
import kotlin.math.min

internal class MermaidRenderException(val code: String) : Exception(code)
internal data class MermaidPng(val bitmap: ImageBitmap, val width: Float, val height: Float, val simplified: Boolean)
internal data class MermaidSvg(val svg: String, val width: Float, val height: Float, val simplified: Boolean)

internal object MermaidSandbox : MermaidSandboxController(::buildMermaidRenderSrcdoc)

internal open class MermaidSandboxController(private val buildSrcdoc: (String) -> String) {
    private var bridge: MermaidRenderBridge? = null

    suspend fun renderPng(source: String, dark: Boolean, dpr: Float): MermaidPng {
        val result = submit(source, dark, dpr, "png")
        val buffer = checkNotNull(result.pngBuffer)
        val png = ByteArray(buffer.byteLength)
        copyBrowserBytes(Uint8Array(buffer), 0, png, 0, png.size)
        val bitmap = try {
            png.decodeToImageBitmap()
        } catch (_: Exception) {
            throw MermaidRenderException("INVALID_OUTPUT")
        }
        return MermaidPng(bitmap, result.width.toFloat(), result.height.toFloat(), result.simplified)
    }

    suspend fun renderSvg(source: String, dark: Boolean): MermaidSvg {
        val result = submit(source, dark, 1f, "svg")
        return MermaidSvg(checkNotNull(result.svg), result.width.toFloat(), result.height.toFloat(), result.simplified)
    }

    private suspend fun submit(source: String, dark: Boolean, dpr: Float, output: String): MermaidBridgeResult =
        suspendCancellableCoroutine { continuation ->
            val controller = bridge ?: MermaidRenderBridge(buildSrcdoc).also { bridge = it }
            val id = controller.enqueue(source, dark, dpr.toDouble(), output) { result ->
                if (continuation.isActive) {
                    val error = result.code
                    if (error == null) continuation.resume(result)
                    else continuation.resumeWithException(MermaidRenderException(error))
                }
            }
            continuation.invokeOnCancellation { controller.cancel(id) }
        }

    fun close() {
        val controller = bridge ?: return
        bridge = null
        controller.close()
    }
}

private data class MermaidBridgeResult(
    val code: String?,
    val width: Double = 0.0,
    val height: Double = 0.0,
    val pngBuffer: ArrayBuffer? = null,
    val svg: String? = null,
    val simplified: Boolean = false,
)

private class MermaidQueuedTask(
    val requestId: Double,
    val source: String,
    val dark: Boolean,
    val dprBucket: Double,
    val output: String,
    var callback: ((MermaidBridgeResult) -> Unit)?,
)

private external interface SandboxAttachMsg : JsAny {
    var type: String
    var sandboxGen: Double
}

private external interface SandboxEngineMsg : JsAny {
    var type: String
    var sandboxGen: Double
    var bytes: ArrayBuffer
}

private external interface SandboxRenderMsg : JsAny {
    var type: String
    var sandboxGen: Double
    var requestId: Double
    var source: String
    var dark: Boolean
    var dprBucket: Double
    var output: String
}

private external interface SandboxReplyJs : JsAny {
    val type: JsAny?
    val sandboxGen: JsAny?
    val requestId: JsAny?
    val output: JsAny?
    val resetConfirmed: JsAny?
    val code: JsAny?
    val width: JsAny?
    val height: JsAny?
    val svg: JsAny?
    val bytes: JsAny?
    val simplified: JsAny?
}

private val AllowedSandboxErrorCodes: Set<String> =
    setOf("SYNTAX", "INPUT_LIMIT", "RASTER_LIMIT", "RASTER", "INVALID_OUTPUT")

private const val PngMagic0: Int = 0x89504e47.toInt()
private const val PngMagic1: Int = 0x0d0a1a0a
private const val PngIhdrLength: Int = 13
private const val PngIhdrTag: Int = 0x49484452

// The queue is owned by the page. A cancelled active layout still owns the frame until its reply or destruction.
private class MermaidRenderBridge(private val buildSrcdoc: (String) -> String) {
    private val queue = mutableListOf<MermaidQueuedTask>()
    private var frame: HTMLIFrameElement? = null
    private var port: MessagePort? = null
    private var active: MermaidQueuedTask? = null
    private var timer: Int? = null
    private var generation: Double = 0.0
    private var sequence: Double = 0.0
    private var ready: Boolean = false
    private var pageHideListening: Boolean = false
    private val onPageHide: (Event) -> Unit = { close() }

    private fun clearTimer() {
        timer?.let(window::clearTimeout)
        timer = null
    }

    private fun reset() {
        generation += 1.0
        clearTimer()
        port?.close()
        frame?.remove()
        frame = null
        port = null
        ready = false
    }

    private fun finish(result: MermaidBridgeResult?, destroy: Boolean = false) {
        clearTimer()
        if (destroy) reset()
        val task = active
        active = null
        if (result != null) task?.callback?.invoke(result)
        pump()
    }

    private fun scheduleTimeout(ms: Int) {
        clearTimer()
        timer = window.setTimeout({
            finish(MermaidBridgeResult(code = "TIMEOUT"), destroy = true)
            null
        }, ms)
    }

    private fun send() {
        val task = active ?: return
        if (task.callback == null) {
            finish(null)
            return
        }
        val activePort = port ?: return finish(MermaidBridgeResult(code = "BOOT"), destroy = true)
        scheduleTimeout(3_000)
        activePort.postMessage(
            jsObj<SandboxRenderMsg> { msg ->
                msg.type = "render"
                msg.sandboxGen = generation
                msg.requestId = task.requestId
                msg.source = task.source
                msg.dark = task.dark
                msg.dprBucket = task.dprBucket
                msg.output = task.output
            },
        )
    }

    private fun validated(data: SandboxReplyJs, expectedOutput: String): MermaidBridgeResult? {
        val output = (data.output as? JsString)?.toString() ?: return null
        val width = (data.width as? JsNumber)?.toDouble() ?: return null
        val height = (data.height as? JsNumber)?.toDouble() ?: return null
        val simplified = (data.simplified as? JsBoolean)?.toBoolean() ?: return null
        if (output != expectedOutput || !width.isFinite() || width <= 0.0 || !height.isFinite() || height <= 0.0) return null
        if (output == "svg") {
            val svg = (data.svg as? JsString)?.toString() ?: return null
            if (svg.isEmpty() || data.bytes != null || simplified) return null
            return MermaidBridgeResult(code = null, width = width, height = height, svg = svg, simplified = false)
        }
        val buffer = data.bytes as? ArrayBuffer ?: return null
        if (data.svg != null) return null
        val view = DataView(buffer)
        if (view.byteLength < 33 || view.byteLength > 33_554_432 ||
            view.getUint32(0) != PngMagic0 || view.getUint32(4) != PngMagic1 ||
            view.getUint32(8) != PngIhdrLength || view.getUint32(12) != PngIhdrTag
        ) return null
        val w = view.getUint32(16)
        val h = view.getUint32(20)
        if (w !in 1..8192 || h !in 1..8192 || w.toLong() * h.toLong() > 4_194_304L) return null
        return MermaidBridgeResult(code = null, width = width, height = height, pngBuffer = buffer, simplified = simplified)
    }

    private fun boot() {
        generation += 1.0
        val sandboxGen = generation
        scheduleTimeout(10_000)
        val nonce = randomBase64Nonce24()
        val iframe = document.createElement("iframe") as HTMLIFrameElement
        frame = iframe
        iframe.style.cssText =
            "position:fixed;left:-10000px;top:0;width:1024px;height:768px;visibility:hidden;pointer-events:none;border:none"
        iframe.tabIndex = -1
        iframe.setAttribute("aria-hidden", "true")
        iframe.setAttribute("sandbox", "allow-scripts")
        iframe.setAttribute("data-kodex-mermaid", "render")
        iframe.srcdoc = buildSrcdoc(nonce)
        var phase = "bootstrap"
        iframe.onload = {
            if (sandboxGen == generation) {
                if (port != null) {
                    finish(MermaidBridgeResult(code = "BOOT"), destroy = true)
                } else {
                    val channel = MessageChannel()
                    val p1 = channel.port1
                    port = p1
                    p1.unsafeCast<MessagePortErrorExt>().onmessageerror = {
                        if (generation == sandboxGen) finish(MermaidBridgeResult(code = "INVALID_OUTPUT"), destroy = true)
                    }
                    p1.onmessage = onMessage@{ event: MessageEvent ->
                        if (sandboxGen != generation) return@onMessage
                        val currentTask = active
                        if (currentTask == null) {
                            reset()
                            return@onMessage
                        }
                        val rawData = event.data
                        if (rawData == null) {
                            finish(MermaidBridgeResult(code = "INVALID_OUTPUT"), destroy = true)
                            return@onMessage
                        }
                        val data = rawData.unsafeCast<SandboxReplyJs>()
                        val replyGen = (data.sandboxGen as? JsNumber)?.toDouble()
                        if (replyGen != sandboxGen) {
                            finish(MermaidBridgeResult(code = "INVALID_OUTPUT"), destroy = true)
                            return@onMessage
                        }
                        val msgType = (data.type as? JsString)?.toString()
                        if (phase == "bootstrap" && msgType == "bootstrapReady") {
                            phase = "loading"
                            val auth = BrowserGlobal.kodexBrowserAuth
                            if (auth == null) {
                                finish(MermaidBridgeResult(code = "ASSET_UNAVAILABLE"), destroy = true)
                                return@onMessage
                            }
                            try {
                                auth.loadMermaidEngine().then<JsAny?>(
                                    onFulfilled = { rawBytes ->
                                        if (sandboxGen == generation) {
                                            val bytes = rawBytes as? ArrayBuffer
                                            if (bytes == null) {
                                                finish(MermaidBridgeResult(code = "ASSET_UNAVAILABLE"), destroy = true)
                                            } else {
                                                phase = "engine"
                                                val transfer = JsArray<JsAny>()
                                                transfer[0] = bytes
                                                p1.postMessage(
                                                    jsObj<SandboxEngineMsg> { msg ->
                                                        msg.type = "engine"
                                                        msg.sandboxGen = sandboxGen
                                                        msg.bytes = bytes
                                                    },
                                                    transfer,
                                                )
                                            }
                                        }
                                        null
                                    },
                                    onRejected = { err ->
                                        if (sandboxGen == generation) {
                                            val errCode = (err.unsafeCast<JsErrorMeta>().code as? JsString)?.toString()
                                            val mapped = if (errCode == "INTEGRITY") "INTEGRITY" else "ASSET_UNAVAILABLE"
                                            finish(MermaidBridgeResult(code = mapped), destroy = true)
                                        }
                                        null
                                    },
                                )
                            } catch (_: Throwable) {
                                if (sandboxGen == generation) {
                                    finish(MermaidBridgeResult(code = "ASSET_UNAVAILABLE"), destroy = true)
                                }
                            }
                            return@onMessage
                        }
                        if (phase == "engine" && msgType == "engineReady") {
                            phase = "render"
                            ready = true
                            send()
                            return@onMessage
                        }
                        if (!ready) {
                            finish(MermaidBridgeResult(code = "BOOT"), destroy = true)
                            return@onMessage
                        }
                        val replyReqId = (data.requestId as? JsNumber)?.toDouble()
                        if (replyReqId != currentTask.requestId) {
                            finish(MermaidBridgeResult(code = "INVALID_OUTPUT"), destroy = true)
                            return@onMessage
                        }
                        val clean = (data.resetConfirmed as? JsBoolean)?.toBoolean() == true
                        if (msgType == "error") {
                            val rawCode = (data.code as? JsString)?.toString()
                            val mapped = rawCode?.takeIf { it in AllowedSandboxErrorCodes } ?: "RENDER"
                            finish(MermaidBridgeResult(code = mapped), destroy = !clean)
                            return@onMessage
                        }
                        val result = if (msgType == "result") validated(data, currentTask.output) else null
                        if (result != null) finish(result, destroy = !clean)
                        else finish(MermaidBridgeResult(code = "INVALID_OUTPUT"), destroy = true)
                    }
                    val contentWindow = iframe.contentWindow
                    if (contentWindow == null) {
                        finish(MermaidBridgeResult(code = "BOOT"), destroy = true)
                    } else {
                        val transfer = JsArray<JsAny>()
                        transfer[0] = channel.port2
                        contentWindow.postMessage(
                            jsObj<SandboxAttachMsg> { msg ->
                                msg.type = "attach"
                                msg.sandboxGen = sandboxGen
                            },
                            "*",
                            transfer,
                        )
                    }
                }
            }
        }
        val body = document.body ?: throw MermaidRenderException("BOOT")
        body.appendChild(iframe)
    }

    private fun pump() {
        if (active != null || queue.isEmpty()) return
        active = queue.removeAt(0)
        try {
            if (ready) send() else boot()
        } catch (_: Throwable) {
            finish(MermaidBridgeResult(code = "BOOT"), destroy = true)
        }
    }

    fun enqueue(
        source: String,
        dark: Boolean,
        dpr: Double,
        output: String,
        callback: (MermaidBridgeResult) -> Unit,
    ): Double {
        if (!pageHideListening) {
            window.addEventListener("pagehide", onPageHide)
            pageHideListening = true
        }
        sequence += 1.0
        val requestId = sequence
        val dprBucket = if (dpr.isFinite() && dpr > 0.0) min(dpr, 2.0) else 1.0
        queue.add(MermaidQueuedTask(requestId, source, dark, dprBucket, output, callback))
        pump()
        return requestId
    }

    fun cancel(id: Double) {
        val current = active
        if (current != null && current.requestId == id) current.callback = null
        val idx = queue.indexOfFirst { it.requestId == id }
        if (idx >= 0) queue.removeAt(idx)
    }

    fun close() {
        if (pageHideListening) {
            window.removeEventListener("pagehide", onPageHide)
            pageHideListening = false
        }
        val tasks = buildList {
            active?.let(::add)
            addAll(queue)
        }
        queue.clear()
        active = null
        reset()
        for (task in tasks) task.callback?.invoke(MermaidBridgeResult(code = "BOOT"))
    }
}
