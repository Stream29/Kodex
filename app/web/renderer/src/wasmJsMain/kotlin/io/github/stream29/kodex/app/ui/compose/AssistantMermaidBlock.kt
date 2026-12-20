@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode

internal fun mermaidFenceSource(content: String, node: ASTNode): String? {
    if (node.type != MarkdownElementTypes.CODE_FENCE ||
        node.findChildOfType(MarkdownTokenTypes.CODE_FENCE_END) == null
    ) return null
    val info = node.findChildOfType(MarkdownTokenTypes.FENCE_LANG)?.getTextInNode(content) ?: return null
    if (!info.trimStart().takeWhile { !it.isWhitespace() }.toString().equals("mermaid", ignoreCase = true)) return null
    // The marker has already separated list and blockquote prefixes. Only the two
    // line breaks adjacent to the delimiters belong to the fence rather than the source.
    val body = buildString {
        for (token in node.children) {
            if (token.type == MarkdownTokenTypes.CODE_FENCE_CONTENT || token.type == MarkdownTokenTypes.EOL) {
                append(content, token.startOffset, token.endOffset)
            }
        }
    }.removePrefix("\n").removeSuffix("\n").removeSuffix("\r")
    return body.takeUnless(String::isBlank)
}

internal enum class MermaidVisibility { Outside, Nearby, Visible }

internal fun mermaidErrorMessage(code: String): String = when (code) {
    "SYNTAX" -> "Invalid diagram"
    "INPUT_LIMIT" -> "Diagram too large"
    "RASTER_LIMIT" -> "Inline preview too large"
    "RASTER" -> "Inline preview unavailable"
    "TIMEOUT" -> "Rendering timed out"
    else -> "Diagram unavailable"
}

@Composable
internal fun AssistantMermaidBlock(source: String, style: TextStyle, cache: MermaidCache) {
    val colors = MaterialTheme.colorScheme
    val viewport = LocalMarkdownViewport.current
    val block = remember(viewport) { MarkdownDiagramPosition() }
    DisposableEffect(viewport, block) { onDispose { viewport?.remove(block) } }
    val key = MermaidKey(source, colors.surface.luminance() < 0.5f, LocalDensity.current.density.coerceAtMost(2f))
    var showSource by remember { mutableStateOf(false) }
    val visible = block.visibility == MermaidVisibility.Visible
    val requested = !showSource && block.visibility != MermaidVisibility.Outside
    var subscription by remember(cache, key, requested) {
        mutableStateOf<MermaidCache.Subscription?>(null)
    }
    if (requested) {
        DisposableEffect(cache, key) {
            val reader = cache.subscribe(key, visible)
            subscription = reader
            onDispose { reader.release() }
        }
        SideEffect { subscription?.setVisible(visible) }
    }
    val png = subscription?.entry?.png
    val error = if (subscription == null) cache.sourceError(source) else subscription?.entry?.error
    val sourceRejected = isMermaidSourceError(error)
    val canRetry = isMermaidRetryableError(error)
    var natural by remember(cache, source, key.dark) { mutableStateOf(cache.naturalSize(key)) }
    var simplified by remember(cache, source, key.dark) { mutableStateOf(false) }
    if (png != null) SideEffect {
        natural = Size(png.width, png.height)
        simplified = png.simplified
    }
    val size = png?.let { Size(it.width, it.height) } ?: natural
    val sourceVisible = showSource || error != null
    val simplifiedLabels = png?.simplified ?: simplified
    val layout = Triple(size, simplifiedLabels, sourceVisible)
    val previous = remember(block) { mutableStateOf(layout) }
    SideEffect {
        if (previous.value != layout) viewport?.beforeResize(block)
        previous.value = layout
    }
    val enlarge = LocalEnlargeMermaid.current
    val requester = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf<Boolean?>(null) }
    Column(
        Modifier.fillMaxWidth().padding(vertical = 6.dp).background(colors.surfaceContainer)
            .onGloballyPositioned { coordinates ->
                if (viewport != null) viewport.position(block, coordinates)
                else block.visibility = if (coordinates.boundsInWindow().isEmpty) {
                    MermaidVisibility.Outside
                } else MermaidVisibility.Visible
            },
    ) {
        DisableSelection {
            FlowRow(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                if (error == null) {
                    MermaidModeButton("Diagram", !sourceVisible) { showSource = false }
                } else if (canRetry) {
                    CompactTextButton({ subscription?.retry() }) { Text("Retry") }
                }
                MermaidModeButton("Source", sourceVisible) { if (!sourceVisible) showSource = true }
                CompactTextButton({
                    scope.launch(start = CoroutineStart.UNDISPATCHED) { copied = copyBrowserText(source) }
                }) { Text("Copy") }
                if (enlarge != null && !sourceRejected) {
                    CompactTextButton({ enlarge(source, requester) }, Modifier.focusRequester(requester)) { Text("Enlarge") }
                }
            }
            if (error != null) {
                Text(
                    mermaidErrorMessage(error),
                    Modifier.padding(horizontal = 8.dp), color = colors.error, style = MaterialTheme.typography.bodyMedium,
                )
            }
            copied?.let {
                Text(
                    if (it) "Copied" else "Copy failed. Select the source to copy it.",
                    Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!sourceVisible) {
                if (simplifiedLabels) {
                    Text(
                        "Simplified labels",
                        Modifier.padding(start = 8.dp).background(colors.secondaryContainer, MaterialTheme.shapes.small)
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                        color = colors.onSecondaryContainer, style = MaterialTheme.typography.labelSmall,
                    )
                }
                MermaidDrawing(png, size)
            }
        }
        if (sourceVisible) AssistantCodeText(source, style)
    }
}

@Composable
private fun MermaidModeButton(label: String, active: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    CompactTextButton(
        onClick, Modifier.semantics { selected = active },
        colors = if (active) ButtonDefaults.textButtonColors(
            containerColor = colors.secondaryContainer, contentColor = colors.onSecondaryContainer,
        ) else ButtonDefaults.textButtonColors(),
    ) { Text(label) }
}

@Composable
private fun MermaidDrawing(png: MermaidPng?, natural: Size?) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
        if (natural == null) {
            Box(Modifier.height(96.dp), contentAlignment = Alignment.Center) { Text("Rendering diagram…") }
        } else {
            val scale = (maxWidth.value / natural.width).coerceIn(0.55f, 1f)
            val dimensions = Modifier.size((natural.width * scale).dp, (natural.height * scale).dp)
            Box(Modifier.horizontalScroll(rememberScrollState())) {
                if (png == null) Spacer(dimensions)
                else Image(png.bitmap, "Mermaid diagram", dimensions, filterQuality = FilterQuality.Medium)
            }
        }
    }
}
