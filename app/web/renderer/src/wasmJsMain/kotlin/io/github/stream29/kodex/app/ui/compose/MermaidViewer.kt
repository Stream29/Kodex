@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.HtmlElementView
import io.github.stream29.kodex.app.application.contract.DocumentPreviewMode
import io.github.stream29.kodex.app.application.contract.WorkspaceFileTarget
import io.github.stream29.kodex.app.application.contract.WorkspacePreviewState
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import kotlin.js.JsAny
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLIFrameElement
import org.w3c.dom.events.KeyboardEvent

internal sealed interface EnlargedPreview
internal object EnlargedHtml : EnlargedPreview

internal class MermaidPreviewOrigin(private val target: WorkspaceFileTarget, private val activation: Long) {
    fun isCurrent(file: WorkspacePreviewState.File?, currentActivation: Long?): Boolean =
        file != null && file.target == target && file.documentMode == DocumentPreviewMode.Render &&
            currentActivation == activation
}

/** Source and origin are snapshots of one fence, independent of cache entries and drawer layout. */
internal class EnlargedMermaid(
    val source: String,
    val origin: FocusRequester,
    val previewOrigin: MermaidPreviewOrigin?,
) : EnlargedPreview {
    val placement = WorkspaceHtmlPlacement()
    var sourceMode by mutableStateOf(false)
    var needsFocus by mutableStateOf(true)
    var retry by mutableIntStateOf(0)
    var error by mutableStateOf<String?>(null)
    var displayed by mutableStateOf(false)
        private set
    var actionsReady by mutableStateOf(false)
        private set
    var bridge: MermaidViewerPort? = null
    val diagramVisible get() = !sourceMode && error == null

    fun begin(port: MermaidViewerPort, background: String): Double {
        // Keep the previous picture and its Escape handler until the new display is acknowledged.
        actionsReady = false
        return port.begin(background)
    }

    fun rendered(code: String?) {
        error = code
        displayed = code == null
        actionsReady = displayed
    }

    fun dismiss() {
        bridge?.frame?.releaseWorkspaceFocus()
    }
}

@Composable
internal fun MermaidViewer(viewer: EnlargedMermaid, enabled: Boolean, onClose: () -> Unit) {
    val close = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf<Boolean?>(null) }
    var placed by remember { mutableStateOf(false) }
    LaunchedEffect(viewer, enabled, placed) {
        if (enabled && placed && viewer.needsFocus && close.requestFocus()) viewer.needsFocus = false
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            CompactTextButton(onClose, Modifier.focusRequester(close).onPlaced { placed = true }) { Text("Close") }
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                val ready = enabled && viewer.actionsReady && viewer.diagramVisible
                if (viewer.diagramVisible) {
                    CompactTextButton({ viewer.bridge?.view("fit") }, enabled = ready) { Text("Fit") }
                    CompactTextButton({ viewer.bridge?.view("actual") }, enabled = ready) { Text("100%") }
                    CompactTextButton({ viewer.bridge?.view("zoomOut") }, enabled = ready) { Text("Zoom out") }
                    CompactTextButton({ viewer.bridge?.view("zoomIn") }, enabled = ready) { Text("Zoom in") }
                }
                val diagram = viewer.diagramVisible
                if (viewer.error == null) {
                    CompactTextButton({
                        viewer.sourceMode = diagram
                        if (diagram) viewer.dismiss()
                    }) { Text(if (diagram) "Source" else "Diagram") }
                }
                CompactTextButton({
                    scope.launch(start = CoroutineStart.UNDISPATCHED) { copied = copyBrowserText(viewer.source) }
                }) { Text("Copy source") }
                copied?.let { Text(if (it) "Copied" else "Clipboard unavailable", style = MaterialTheme.typography.labelSmall) }
            }
        }
        HorizontalDivider()
        val failure = viewer.error
        if (failure != null) {
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when (failure) {
                        "SYNTAX" -> "Invalid diagram"
                        "LIMIT" -> "Diagram too large"
                        "TIMEOUT" -> "Rendering timed out"
                        else -> "Diagram unavailable"
                    },
                    color = MaterialTheme.colorScheme.error,
                )
                if (failure !in listOf("SYNTAX", "LIMIT", "POLICY")) {
                    CompactTextButton({
                        viewer.sourceMode = false
                        viewer.error = null
                        viewer.retry++
                    }) { Text("Retry") }
                }
            }
        }
        if (viewer.diagramVisible) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                WorkspaceHtmlPlaceholder(viewer.placement, Modifier.fillMaxSize())
                if (!viewer.displayed) Text("Rendering diagram…", style = MaterialTheme.typography.bodySmall)
            }
        } else {
            SelectionContainer {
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
    val surface = MaterialTheme.colorScheme.surface
    val dark = surface.luminance() < 0.5f
    val background = "#" + (surface.toArgb() and 0xffffff).toString(16).padStart(6, '0')
    val bounds = viewer.placement.bounds().takeIf { uncovered && viewer.diagramVisible }
    val latestClose by rememberUpdatedState(onClose)
    val visible by rememberUpdatedState(bounds != null)
    key(viewer, viewer.retry) {
        val port = remember {
            createMermaidViewerPort(MermaidViewerDocument, background, {
                if (visible && viewer.diagramVisible && viewer.placement.bounds() != null) latestClose()
            }, viewer::rendered)
        }
        DisposableEffect(port) {
            viewer.bridge = port
            onDispose {
                if (viewer.bridge === port) viewer.bridge = null
                port.close()
            }
        }
        LaunchedEffect(port, dark, background) {
            if (viewer.error != null) return@LaunchedEffect
            val seq = viewer.begin(port, background)
            try {
                val result = MermaidSandbox.renderSvg(viewer.source, dark)
                port.display(seq, result.svg)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                viewer.rendered((failure as? MermaidRenderException)?.code ?: "RENDER")
            }
        }
        HtmlElementView(
            factory = { port.frame },
            modifier = workspaceFrameModifier(bounds, origin),
            update = { frame ->
                frame.showWorkspaceFrame(bounds != null && viewer.displayed)
                port.setVisible(bounds != null)
            },
            onRelease = { it.releaseWorkspaceFocus() },
        )
    }
}

internal external interface MermaidViewerPort : JsAny {
    val frame: HTMLIFrameElement
    fun begin(background: String): Double
    fun display(sequence: Double, svg: String)
    fun setVisible(visible: Boolean)
    fun view(action: String)
    fun close()
}

// One port per mounting. A newer render invalidates a pending display but not Escape on the old picture.
@JsFun("""(template, background, requestClose, result) => {
    const frame = document.createElement('iframe');
    frame.setAttribute('sandbox', 'allow-scripts');
    frame.setAttribute('data-kodex-mermaid', 'viewer');
    frame.setAttribute('referrerpolicy','no-referrer');
    frame.title = 'Mermaid diagram';
    frame.style.cssText = 'display:block;width:100%;height:100%;border:0;visibility:hidden';
    frame.style.backgroundColor = background;
    frame.tabIndex = -1;
    const random = crypto.getRandomValues(new Uint32Array(2));
    const viewerGen = (random[0] & 0xfffff) * 4294967296 + random[1] + 1;
    const nonce = btoa(String.fromCharCode(...crypto.getRandomValues(new Uint8Array(24))));
    let port, ready = false, closed = false, visible = false, pending, displayed = 0, timer, frozen = false;
    let version = {viewerGen, renderSeq:1, themeBg:background, preserveViewport:false};
    function close() {
        closed = true;
        pending = null;
        clearTimeout(timer);
        frame.onload = null;
        port?.close();
        removeEventListener('pagehide', hide);
        removeEventListener('pageshow', show);
    }
    function hide(event) {
        if (!event.persisted) return close();
        // Both ends of the channel survive in bfcache. Suspend only the outstanding deadline.
        frozen = true;
        clearTimeout(timer);
    }
    function show(event) {
        if (!event.persisted || !frozen) return;
        frozen = false;
        if (timer != null) timeout();
    }
    function fail(code) {
        if (closed) return;
        close();
        result(code);
    }
    function cancelTimeout() {
        clearTimeout(timer);
        timer = null;
    }
    function timeout() {
        clearTimeout(timer);
        timer = frozen ? 0 : setTimeout(() => fail('TIMEOUT'), 10000);
    }
    function flush() {
        if (!ready || closed) return;
        port.postMessage({...version, type:'setVisible', visible});
        if (pending) {
            timeout();
            port.postMessage({...version, type:'display', svg:pending});
            pending = null;
        }
    }
    frame.onload = () => {
        if (closed) return;
        if (port) return fail('BOOT');
        const channel = new MessageChannel();
        port = channel.port1;
        port.onmessageerror = () => fail('INVALID_OUTPUT');
        port.onmessage = ({data}) => {
            if (closed || data?.viewerGen !== viewerGen) return;
            if (!ready && data.type === 'viewerReady') {
                cancelTimeout();
                ready = true;
                return flush();
            }
            if (!ready) return;
            if (data.type === 'requestClose') {
                if (visible && frame.isConnected && frame.getRootNode().activeElement === frame) requestClose();
                return;
            }
            if (data.renderSeq !== version.renderSeq || data.themeBg !== version.themeBg ||
                data.preserveViewport !== version.preserveViewport) return;
            if (data.type === 'viewerError') return fail('INVALID_OUTPUT');
            if (data.type === 'displayed' && Number.isFinite(data.scale) && data.scale > 0) {
                cancelTimeout();
                displayed = data.renderSeq;
                result(null);
            }
        };
        frame.contentWindow.postMessage({...version, type:'attach'}, '*', [channel.port2]);
    };
    frame.srcdoc = template.replaceAll('__NONCE__', nonce);
    timeout();
    addEventListener('pagehide', hide);
    addEventListener('pageshow', show);
    let sequence = 0;
    return {
        frame, close,
        begin(themeBg) {
            if (ready) cancelTimeout();
            pending = null;
            version = {viewerGen, renderSeq:++sequence, themeBg, preserveViewport:sequence > 1};
            return sequence;
        },
        display(seq, svg) {
            if (closed || seq !== sequence || seq <= displayed) return;
            pending = svg;
            flush();
        },
        setVisible(value) {
            if (value !== visible) { visible = value; flush(); }
        },
        view(action) {
            if (!closed && ready && visible && displayed === sequence) port.postMessage({...version, type:'view', action});
        }
    };
}""")
internal external fun createMermaidViewerPort(
    template: String,
    background: String,
    requestClose: () -> Unit,
    result: (String?) -> Unit,
): MermaidViewerPort

@JsFun("(event) => event.composedPath()[0] instanceof HTMLCanvasElement")
internal external fun isWorkspaceCanvasKey(event: KeyboardEvent): Boolean

@JsFun("""() => {
    if (!document.hasFocus()) return null;
    let focused = document.activeElement;
    while (focused?.shadowRoot?.activeElement) focused = focused.shadowRoot.activeElement;
    return focused === document.body || focused instanceof HTMLCanvasElement ? focused : null;
}""")
internal external fun workspaceFocusHost(): HTMLElement?
