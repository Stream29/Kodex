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
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.app.web.renderer.ui.isDarkSurface
import kotlin.js.JsAny
import kotlinx.coroutines.CancellationException
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLIFrameElement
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
            mounted = createMermaidViewerPort(MermaidViewerDocument, background, {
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

internal external interface MermaidViewerPort : JsAny {
    val frame: HTMLIFrameElement
    fun begin(background: String): Double
    fun display(sequence: Double, svg: String)
    fun setVisible(visible: Boolean)
    fun view(action: String)
    fun close()
}

// One port per mounting. A newer render invalidates a pending display but not Escape on the old picture.
@JsFun("""(template, background, requestClose, result, viewport) => {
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
    let sequence = 0, showId = 0;
    let version = {viewerGen, renderSeq:1, themeBg:background};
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
        port.postMessage({...version, type:'setVisible', visible, showId});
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
            if (data.renderSeq !== version.renderSeq || data.themeBg !== version.themeBg) return;
            if (data.type === 'viewerError') return fail('INVALID_OUTPUT');
            if (data.type === 'viewport' && visible && data.showId === showId &&
                displayed > 0 && displayed === sequence && typeof data.usable === 'boolean') {
                return viewport(data.usable);
            }
            if (data.type === 'displayed' && Number.isFinite(data.scale) && data.scale > 0) {
                cancelTimeout();
                displayed = data.renderSeq;
                result(null);
            }
        };
        frame.contentWindow.postMessage({...version, type:'attach'}, '*', [channel.port2]);
    };
    frame.srcdoc = template.replaceAll('__NONCE__', nonce);
    return {
        frame, close,
        begin(themeBg) {
            if (closed) return 0;
            if (!sequence) {
                addEventListener('pagehide', hide);
                addEventListener('pageshow', show);
                if (!ready) timeout();
            }
            if (ready) cancelTimeout();
            pending = null;
            version = {viewerGen, renderSeq:++sequence, themeBg};
            return sequence;
        },
        display(seq, svg) {
            if (closed || seq !== sequence || seq <= displayed) return;
            pending = svg;
            flush();
        },
        setVisible(value) {
            if (closed || value === visible) return;
            visible = value;
            if (visible) ++showId;
            else viewport(false);
            flush();
        },
        view(action) {
            if (!closed && ready && visible && frame.isConnected && displayed > 0 && displayed === sequence) {
                port.postMessage({...version, type:'view', action});
            }
        }
    };
}""")
internal external fun createMermaidViewerPort(
    template: String,
    background: String,
    requestClose: () -> Unit,
    result: (String?) -> Unit,
    viewport: (Boolean) -> Unit,
): MermaidViewerPort

@JsFun("(event) => event.composedPath()[0] instanceof HTMLCanvasElement")
internal external fun isEnvironmentCanvasKey(event: KeyboardEvent): Boolean

@JsFun("""() => {
    if (!document.hasFocus()) return null;
    let focused = document.activeElement;
    while (focused?.shadowRoot?.activeElement) focused = focused.shadowRoot.activeElement;
    return focused === document.body || focused instanceof HTMLCanvasElement ? focused : null;
}""")
internal external fun environmentFocusHost(): HTMLElement?
