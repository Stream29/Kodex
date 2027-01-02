@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.HtmlElementView
import io.github.stream29.kodex.app.web.renderer.ui.BrowserFocusHost
import io.github.stream29.kodex.app.web.renderer.ui.LocalBrowserFocusHost
import io.github.stream29.kodex.app.web.renderer.ui.ActiveElementRoot
import io.github.stream29.kodex.app.web.renderer.ui.MessagePortErrorExt
import io.github.stream29.kodex.app.web.renderer.ui.deepActiveElement
import io.github.stream29.kodex.app.web.renderer.ui.jsObj
import io.github.stream29.kodex.app.web.renderer.ui.randomBase64Nonce24
import io.github.stream29.kodex.app.web.renderer.ui.randomPositive52BitDouble
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.app.web.renderer.ui.isDarkSurface
import kotlin.js.JsAny
import kotlin.js.JsArray
import kotlin.js.JsBoolean
import kotlin.js.JsNumber
import kotlin.js.JsString
import kotlin.js.get
import kotlin.js.set
import kotlin.js.toBoolean
import kotlin.js.toDouble
import kotlin.js.unsafeCast
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import org.w3c.dom.HTMLCanvasElement
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLIFrameElement
import org.w3c.dom.MessageChannel
import org.w3c.dom.MessageEvent
import org.w3c.dom.MessagePort
import org.w3c.dom.PageTransitionEvent
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent

/** Source and origin are snapshots of one fence, independent of cache entries and drawer layout. */
internal class EnlargedMermaid(
    val source: String,
    override val triggerFocus: FocusRequester,
    override val origin: EnlargedPreviewOrigin,
) : EnlargedMedia {
    val placement = EnvironmentHtmlPlacement()
    var sourceMode by mutableStateOf(false)
    override var needsFocus by mutableStateOf(true)
    var error by mutableStateOf<String?>(null)
    var displayed by mutableStateOf(false)
        private set
    var actionPort by mutableStateOf<MermaidViewerPort?>(null)
    var bridge: MermaidViewerPort? = null
    var focusHost: BrowserFocusHost? = null
    val diagramVisible get() = !sourceMode && error == null

    fun begin(port: MermaidViewerPort, background: String): Double {
        // Keep the previous picture and its Escape handler until the new display is acknowledged.
        actionPort = null
        return port.begin(background)
    }

    fun rendered(code: String?) {
        if (code != null) {
            actionPort = null
            dismiss()
        }
        displayed = code == null
        error = code
    }

    override fun dismiss() {
        bridge?.frame?.releaseEnvironmentFocus(focusHost)
    }
}

@Composable
internal fun MermaidViewer(viewer: EnlargedMermaid, enabled: Boolean, onClose: () -> Unit, canView: () -> Boolean) {
    val (copy, feedback) = key(viewer) { rememberMermaidCopy(viewer.source, "Clipboard unavailable") }
    val port = viewer.actionPort
    fun dispatch(action: String) {
        if (enabled && port != null && port === viewer.actionPort && port === viewer.bridge &&
            viewer.diagramVisible && viewer.placement.bounds() != null && canView()
        ) port.view(action)
    }
    Column(Modifier.fillMaxSize()) {
        MediaViewerToolbar(
            viewer = viewer,
            enabled = enabled,
            showViewportActions = viewer.diagramVisible,
            viewportActionsEnabled = port != null && viewer.placement.bounds() != null,
            onClose = onClose,
            onFit = { dispatch("fit") },
            onActualSize = { dispatch("actual") },
            onZoomOut = { dispatch("zoomOut") },
            onZoomIn = { dispatch("zoomIn") },
        ) {
            val diagram = viewer.diagramVisible
            if (viewer.error == null) {
                CompactTextButton({
                    viewer.sourceMode = diagram
                    if (diagram) viewer.dismiss()
                }) { Text(if (diagram) "Source" else "Diagram") }
            }
            CompactTextButton(copy) { Text("Copy source") }
        }
        feedback?.let {
            Text(it, Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.labelSmall)
        }
        HorizontalDivider()
        val failure = viewer.error
        if (failure != null) {
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(mermaidErrorMessage(failure), color = MaterialTheme.colorScheme.error)
                if (isMermaidRetryableError(failure)) {
                    CompactTextButton({
                        if (viewer.bridge == null && viewer.error == failure) {
                            viewer.sourceMode = false
                            viewer.error = null
                        }
                    }) { Text("Retry") }
                }
            }
        }
        if (viewer.diagramVisible) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                EnvironmentHtmlPlaceholder(viewer.placement, Modifier.fillMaxSize())
                if (!viewer.displayed) Text("Rendering diagram…", style = MaterialTheme.typography.bodySmall)
            }
        } else {
            KodexSelectionContainer {
                Text(
                    viewer.source,
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
                    style = MaterialTheme.typography.bodyMedium.copy(fontFamily = browserMonospaceFontFamily()),
                )
            }
        }
    }
}

/** Kept outside the drawer key so relocating the toolbar never detaches the live vector document. */
@Composable
internal fun MermaidViewerFrame(viewer: EnlargedMermaid, origin: Offset, uncovered: Boolean, onClose: () -> Unit) {
    if (viewer.error != null) return
    val host = LocalBrowserFocusHost.current
    val colors = MaterialTheme.colorScheme
    val dark = colors.isDarkSurface
    val background = "#" + (colors.surface.toArgb() and 0xffffff).toString(16).padStart(6, '0')
    val bounds = viewer.placement.bounds().takeIf { uncovered && viewer.diagramVisible }
    val latestClose by rememberUpdatedState(onClose)
    val visible by rememberUpdatedState(bounds != null)
    key(viewer) {
        val port = remember {
            lateinit var mounted: MermaidViewerPort
            fun active() = viewer.bridge === mounted && viewer.error == null
            mounted = createMermaidViewerPort(::buildMermaidViewerSrcdoc, background, {
                if (active() && visible && viewer.diagramVisible && viewer.placement.bounds() != null) latestClose()
            }, { code ->
                if (active()) viewer.rendered(code)
            }, { usable ->
                if (active()) viewer.actionPort = if (usable) mounted else null
            })
            mounted
        }
        DisposableEffect(port) {
            viewer.bridge = port
            onDispose {
                if (viewer.bridge === port) {
                    viewer.actionPort = null
                    viewer.bridge = null
                    viewer.focusHost = null
                }
                port.close()
            }
        }
        SideEffect { if (viewer.bridge === port) viewer.focusHost = host }
        LaunchedEffect(port, dark, background) {
            if (viewer.bridge !== port || viewer.error != null) return@LaunchedEffect
            val seq = viewer.begin(port, background)
            try {
                val result = MermaidSandbox.renderSvg(viewer.source, dark)
                port.display(seq, result.svg)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (viewer.bridge === port && viewer.error == null) {
                    viewer.rendered((failure as? MermaidRenderException)?.code ?: "RENDER")
                }
            }
        }
        HtmlElementView(
            factory = { port.frame },
            modifier = environmentFrameModifier(bounds, origin),
            update = { frame ->
                frame.showEnvironmentFrame(bounds != null && viewer.displayed, host)
                port.setVisible(bounds != null)
            },
            onRelease = { it.releaseEnvironmentFocus(host) },
        )
    }
}

internal interface MermaidViewerPort {
    val frame: HTMLIFrameElement
    fun begin(background: String): Double
    fun display(sequence: Double, svg: String)
    fun setVisible(visible: Boolean)
    fun view(action: String)
    fun close()
}

private external interface ViewerAttachMsg : JsAny {
    var type: String
    var viewerGen: Double
    var renderSeq: Double
    var themeBg: String
    var minScale: Double
    var maxScale: Double
    var stepFactor: Double
    var wheelDecay: Double
    var minUsableViewportCssPx: Double
    var wheelLinePx: Double
}

private external interface ViewerSetVisibleMsg : JsAny {
    var type: String
    var viewerGen: Double
    var renderSeq: Double
    var themeBg: String
    var visible: Boolean
    var showId: Double
}

private external interface ViewerDisplayMsg : JsAny {
    var type: String
    var viewerGen: Double
    var renderSeq: Double
    var themeBg: String
    var svg: String
}

private external interface ViewerActionMsg : JsAny {
    var type: String
    var viewerGen: Double
    var renderSeq: Double
    var themeBg: String
    var action: String
}

private external interface ViewerReplyJs : JsAny {
    val type: JsAny?
    val viewerGen: JsAny?
    val renderSeq: JsAny?
    val themeBg: JsAny?
    val showId: JsAny?
    val usable: JsAny?
    val scale: JsAny?
}

// One port per mounting. A newer render invalidates a pending display but not Escape on the old picture.
internal fun createMermaidViewerPort(
    buildSrcdoc: (String) -> String,
    background: String,
    requestClose: () -> Unit,
    result: (String?) -> Unit,
    viewport: (Boolean) -> Unit,
): MermaidViewerPort = BrowserMermaidViewerPort(buildSrcdoc, background, requestClose, result, viewport)

private class BrowserMermaidViewerPort(
    buildSrcdoc: (String) -> String,
    initialBackground: String,
    private val requestClose: () -> Unit,
    private val result: (String?) -> Unit,
    private val viewport: (Boolean) -> Unit,
) : MermaidViewerPort {
    override val frame: HTMLIFrameElement = (document.createElement("iframe") as HTMLIFrameElement).apply {
        setAttribute("sandbox", "allow-scripts")
        setAttribute("data-kodex-mermaid", "viewer")
        setAttribute("referrerpolicy", "no-referrer")
        title = "Mermaid diagram"
        style.cssText = "display:block;width:100%;height:100%;border:0;visibility:hidden"
        style.backgroundColor = initialBackground
        tabIndex = -1
    }

    private val viewerGen: Double = randomPositive52BitDouble()
    private var port: MessagePort? = null
    private var ready: Boolean = false
    private var closed: Boolean = false
    private var visible: Boolean = false
    private var pending: String? = null
    private var displayed: Double = 0.0
    private var timer: Int? = null
    private var deadlineActive: Boolean = false
    private var frozen: Boolean = false
    private var sequence: Double = 0.0
    private var showId: Double = 0.0
    private var versionRenderSeq: Double = 1.0
    private var versionThemeBg: String = initialBackground
    private var lifecycleListening: Boolean = false

    private val onHide: (Event) -> Unit = { event ->
        val persisted = (event as? PageTransitionEvent)?.persisted == true
        if (!persisted) {
            close()
        } else {
            // Both ends of the channel survive in bfcache. Suspend only the outstanding deadline.
            frozen = true
            timer?.let(window::clearTimeout)
            timer = null
        }
    }

    private val onShow: (Event) -> Unit = { event ->
        val persisted = (event as? PageTransitionEvent)?.persisted == true
        if (persisted && frozen) {
            frozen = false
            if (deadlineActive) scheduleTimeout()
        }
    }

    init {
        val nonce = randomBase64Nonce24()
        frame.onload = {
            if (!closed) {
                if (port != null) {
                    fail("BOOT")
                } else {
                    val channel = MessageChannel()
                    val p1 = channel.port1
                    port = p1
                    p1.unsafeCast<MessagePortErrorExt>().onmessageerror = { fail("INVALID_OUTPUT") }
                    p1.onmessage = onMessage@{ event: MessageEvent ->
                        if (closed) return@onMessage
                        val rawData = event.data ?: return@onMessage
                        val data = rawData.unsafeCast<ViewerReplyJs>()
                        val replyGen = (data.viewerGen as? JsNumber)?.toDouble()
                        if (replyGen != viewerGen) return@onMessage
                        val msgType = (data.type as? JsString)?.toString()
                        if (!ready && msgType == "viewerReady") {
                            cancelTimeout()
                            ready = true
                            flush()
                            return@onMessage
                        }
                        if (!ready) return@onMessage
                        if (msgType == "requestClose") {
                            if (visible && frame.isConnected && frame.getRootNode().unsafeCast<ActiveElementRoot>().activeElement === frame) {
                                requestClose()
                            }
                            return@onMessage
                        }
                        val replySeq = (data.renderSeq as? JsNumber)?.toDouble()
                        val replyBg = (data.themeBg as? JsString)?.toString()
                        if (replySeq != versionRenderSeq || replyBg != versionThemeBg) return@onMessage
                        if (msgType == "viewerError") {
                            fail("INVALID_OUTPUT")
                            return@onMessage
                        }
                        if (msgType == "viewport" && visible &&
                            (data.showId as? JsNumber)?.toDouble() == showId &&
                            displayed > 0.0 && displayed == sequence
                        ) {
                            val usable = (data.usable as? JsBoolean)?.toBoolean()
                            if (usable != null) viewport(usable)
                            return@onMessage
                        }
                        val scale = (data.scale as? JsNumber)?.toDouble()
                        if (msgType == "displayed" && scale != null && scale.isFinite() && scale > 0.0) {
                            cancelTimeout()
                            displayed = versionRenderSeq
                            result(null)
                        }
                    }
                    val contentWindow = frame.contentWindow
                    if (contentWindow == null) {
                        fail("BOOT")
                    } else {
                        val transfer = JsArray<JsAny>()
                        transfer[0] = channel.port2
                        contentWindow.postMessage(
                            jsObj<ViewerAttachMsg> { msg ->
                                msg.type = "attach"
                                msg.viewerGen = viewerGen
                                msg.renderSeq = versionRenderSeq
                                msg.themeBg = versionThemeBg
                                msg.minScale = MediaViewportConstants.MinScale
                                msg.maxScale = MediaViewportConstants.MaxScale
                                msg.stepFactor = MediaViewportConstants.StepFactor
                                msg.wheelDecay = MediaViewportConstants.WheelDecay
                                msg.minUsableViewportCssPx = MediaViewportConstants.MinUsableViewportCssPx
                                msg.wheelLinePx = MediaViewportConstants.WheelLinePx
                            },
                            "*",
                            transfer,
                        )
                    }
                }
            }
        }
        frame.srcdoc = buildSrcdoc(nonce)
    }

    private fun cancelTimeout() {
        timer?.let(window::clearTimeout)
        timer = null
        deadlineActive = false
    }

    private fun scheduleTimeout() {
        timer?.let(window::clearTimeout)
        timer = null
        deadlineActive = true
        if (!frozen) {
            timer = window.setTimeout({
                fail("TIMEOUT")
                null
            }, 10_000)
        }
    }

    private fun fail(code: String) {
        if (closed) return
        close()
        result(code)
    }

    private fun flush() {
        val activePort = port
        if (!ready || closed || activePort == null) return
        activePort.postMessage(
            jsObj<ViewerSetVisibleMsg> { msg ->
                msg.type = "setVisible"
                msg.viewerGen = viewerGen
                msg.renderSeq = versionRenderSeq
                msg.themeBg = versionThemeBg
                msg.visible = visible
                msg.showId = showId
            },
        )
        val pendingSvg = pending
        if (pendingSvg != null) {
            scheduleTimeout()
            activePort.postMessage(
                jsObj<ViewerDisplayMsg> { msg ->
                    msg.type = "display"
                    msg.viewerGen = viewerGen
                    msg.renderSeq = versionRenderSeq
                    msg.themeBg = versionThemeBg
                    msg.svg = pendingSvg
                },
            )
            pending = null
        }
    }

    override fun begin(background: String): Double {
        if (closed) return 0.0
        if (sequence == 0.0) {
            window.addEventListener("pagehide", onHide)
            window.addEventListener("pageshow", onShow)
            lifecycleListening = true
            if (!ready) scheduleTimeout()
        }
        if (ready) cancelTimeout()
        pending = null
        sequence += 1.0
        versionRenderSeq = sequence
        versionThemeBg = background
        return sequence
    }

    override fun display(sequence: Double, svg: String) {
        if (closed || sequence != this.sequence || sequence <= displayed) return
        pending = svg
        flush()
    }

    override fun setVisible(visible: Boolean) {
        if (closed || visible == this.visible) return
        this.visible = visible
        if (visible) showId += 1.0
        else viewport(false)
        flush()
    }

    override fun view(action: String) {
        val activePort = port
        if (!closed && ready && visible && frame.isConnected && displayed > 0.0 && displayed == sequence && activePort != null) {
            activePort.postMessage(
                jsObj<ViewerActionMsg> { msg ->
                    msg.type = "view"
                    msg.viewerGen = viewerGen
                    msg.renderSeq = versionRenderSeq
                    msg.themeBg = versionThemeBg
                    msg.action = action
                },
            )
        }
    }

    override fun close() {
        closed = true
        pending = null
        cancelTimeout()
        frame.onload = null
        port?.close()
        if (lifecycleListening) {
            window.removeEventListener("pagehide", onHide)
            window.removeEventListener("pageshow", onShow)
            lifecycleListening = false
        }
    }
}

internal fun isEnvironmentCanvasKey(event: KeyboardEvent): Boolean {
    val path = event.composedPath()
    return path.length > 0 && path[0] is HTMLCanvasElement
}

internal fun environmentFocusHost(): HTMLElement? {
    if (!document.hasFocus()) return null
    val focused = deepActiveElement() ?: return null
    return if (focused === document.body || focused is HTMLCanvasElement) focused else null
}
