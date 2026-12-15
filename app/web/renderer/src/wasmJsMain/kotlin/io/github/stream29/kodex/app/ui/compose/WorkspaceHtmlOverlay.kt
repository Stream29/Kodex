@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.viewinterop.HtmlElementView
import io.github.stream29.kodex.app.ui.isUiEditorObscured
import io.github.stream29.kodex.app.ui.LocalBrowserFocusHost
import kotlin.io.encoding.Base64
import kotlin.math.roundToInt
import kotlinx.browser.document
import org.w3c.dom.HTMLIFrameElement

internal class WorkspaceHtmlPlacement {
    var workspaceOrigin by mutableStateOf(Offset.Zero)
    private var anchor by mutableStateOf<WorkspaceHtmlAnchor?>(null)

    fun attach(value: WorkspaceHtmlAnchor) { anchor = value }

    fun detach(value: WorkspaceHtmlAnchor) {
        if (anchor === value) anchor = null
    }

    fun bounds(): IntRect? = anchor?.let { if (it.obscured) null else it.bounds }
}

internal class WorkspaceHtmlAnchor {
    var bounds by mutableStateOf<IntRect?>(null)
    var obscured by mutableStateOf(false)
}

@Composable
internal fun WorkspaceHtmlPlaceholder(placement: WorkspaceHtmlPlacement, modifier: Modifier = Modifier) {
    val anchor = remember(placement) { WorkspaceHtmlAnchor() }
    val obscured = isUiEditorObscured()
    SideEffect { anchor.obscured = obscured }
    DisposableEffect(placement, anchor) {
        placement.attach(anchor)
        onDispose { placement.detach(anchor) }
    }
    Box(modifier.onGloballyPositioned { coordinates ->
        val origin = coordinates.positionInRoot()
        val size = coordinates.size
        anchor.bounds = if (size.width > 0 && size.height > 0 && origin.x.isFinite() && origin.y.isFinite()) {
            val left = origin.x.roundToInt()
            val top = origin.y.roundToInt()
            IntRect(left, top, left + size.width, top + size.height)
        } else {
            null
        }
    })
}

/**
 * Keep this at one call site above the dock, drawer and enlarged view. The browser resets an
 * iframe's document if its DOM node is detached, even if the same element is inserted again.
 */
@Composable
internal fun WorkspaceHtmlOverlay(
    srcdoc: String,
    title: String,
    placement: WorkspaceHtmlPlacement,
    visible: Boolean,
) {
    val density = LocalDensity.current
    val host = LocalBrowserFocusHost.current
    val bounds = placement.bounds().takeIf { visible }
    val source = remember(srcdoc) { "data:text/html;charset=utf-8;base64,${Base64.encode(srcdoc.encodeToByteArray())}" }
    val modifier = if (bounds == null) {
        // Do not unplace the interop view when a drawer, another tool, or a popup hides it.
        Modifier.size(with(density) { 1.toDp() })
    } else {
        Modifier.absoluteOffset {
            val origin = placement.workspaceOrigin
            IntOffset(bounds.left - origin.x.roundToInt(), bounds.top - origin.y.roundToInt())
        }.size(with(density) { bounds.width.toDp() }, with(density) { bounds.height.toDp() })
    }
    HtmlElementView(
        factory = {
            (document.createElement("iframe") as HTMLIFrameElement).apply {
                setAttribute("data-kodex-workspace-html", "")
                setAttribute("sandbox", "allow-scripts")
                setAttribute("referrerpolicy", "no-referrer")
                style.cssText = "display:block;width:100%;height:100%;border:0;background:white;visibility:hidden"
            }
        },
        modifier = modifier,
        update = { frame ->
            if (bounds == null) host?.relinquishFrame(frame)
            frame.title = title
            // Do not reassign src on geometry, title or visibility updates: it reloads the page.
            if (frame.getAttribute("src") != source) frame.src = source
            frame.style.visibility = if (bounds != null) "visible" else "hidden"
            frame.tabIndex = if (bounds != null) 0 else -1
        },
        onRelease = { frame -> host?.relinquishFrame(frame) },
    )
}
