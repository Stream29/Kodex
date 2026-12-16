package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.decodeToImageBitmap
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.app.ui.isUiEditorObscured
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun WorkspacePreviewPane(
    state: WorkspacePreviewState,
    viewModel: WorkspacePreviewViewModel,
    htmlPlacement: WorkspaceHtmlPlacement,
    environmentName: String?,
    onCollapse: () -> Unit,
    onToggleExpanded: () -> Unit,
    focusExpansionButton: Boolean,
    onExpansionButtonFocused: () -> Unit,
) {
    val file = state as? WorkspacePreviewState.File
    val review = state as? WorkspacePreviewState.Review
    val payload = (file?.loadState as? WorkspaceFileLoadState.Loaded)?.payload
    val patch = review?.patches?.getOrNull(review.selectedIndex)
    val title = when (state) {
        WorkspacePreviewState.Empty -> "Preview"
        is WorkspacePreviewState.File -> workspaceFileName(state.target.path)
        is WorkspacePreviewState.Review -> "Review"
    }
    val owner = file?.target ?: review?.let { it.sourceAgentId to it.turnLabel }
    var detailsOpen by remember(owner) { mutableStateOf(false) }
    var editing by remember(owner, payload) { mutableStateOf(false) }
    val location = file?.let {
        val device = environmentName?.takeIf(String::isNotBlank)
            ?: it.target.environmentName?.takeIf(String::isNotBlank) ?: "Unknown device"
        "$device:${payload?.canonicalPath ?: it.target.path}"
    }
    val html = payload?.kind == WorkspaceFileKind.Html
    val bundle = (file?.htmlBundleState as? WorkspaceHtmlBundleState.Loaded)?.bundle
    val canEnlarge = html && bundle != null && file.documentMode == DocumentPreviewMode.Render

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)) {
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 4.dp).heightIn(min = 38.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall,
            )
            if (review != null && patch != null) {
                WorkspaceReviewSelector(review, patch, viewModel::selectReviewPatch, Modifier.weight(1.35f))
            }
            if (payload?.textContent != null && payload.contentSha256 != null &&
                (payload.kind == WorkspaceFileKind.Text || file.documentMode == DocumentPreviewMode.Raw)
            ) {
                CompactTextButton({ editing = true }, contentPadding = PaddingValues(horizontal = 5.dp)) {
                    Text("Edit", style = MaterialTheme.typography.labelSmall)
                }
            }
            if (file != null && (html || payload?.kind == WorkspaceFileKind.Markdown)) {
                WorkspaceModeControl(file.documentMode, viewModel::setMode)
            }
            if (file != null && canEnlarge) {
                val focus = remember(file.target) { FocusRequester() }
                val shouldFocus = focusExpansionButton && !isUiEditorObscured()
                LaunchedEffect(focus, shouldFocus) {
                    if (shouldFocus) {
                        withFrameNanos { }
                        if (focus.requestFocus()) onExpansionButtonFocused()
                    }
                }
                ToolWindowIconButton(
                    if (file.expandedInApp) "Restore preview to sidebar" else "Enlarge preview",
                    if (file.expandedInApp) ToolWindowIcon.Restore else ToolWindowIcon.Enlarge,
                    onToggleExpanded, modifier = Modifier.focusRequester(focus), size = 26.dp,
                )
            }
            if (file != null && html) {
                val device = environmentName?.takeIf(String::isNotBlank)
                    ?: file.target.environmentName?.takeIf(String::isNotBlank)
                val label = device?.let { "Open at $it" } ?: "Open on device"
                CompactTextButton(
                    viewModel::openHtmlLocally,
                    modifier = Modifier.widthIn(max = 112.dp).semantics { contentDescription = label },
                    enabled = file.openLocalState != WorkspaceOpenLocalState.Opening,
                    contentPadding = PaddingValues(horizontal = 4.dp),
                ) {
                    Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
                }
            }
            if (file != null) {
                ToolWindowIconButton(
                    "Refresh file", ToolWindowIcon.Refresh, viewModel::retryFile, size = 26.dp,
                )
            }
            if (location != null || review != null) {
                ToolWindowIconButton(
                    "Preview details", ToolWindowIcon.Details, { detailsOpen = true }, size = 26.dp,
                )
            }
            ToolWindowIconButton(
                if (file?.expandedInApp == true) "Collapse preview" else "Collapse right sidebar",
                ToolWindowIcon.Collapse, onCollapse, size = 26.dp,
            )
        }
        HorizontalDivider()
        if (file != null && html) {
                val result = file.openLocalState
                val message = when (result) {
                    WorkspaceOpenLocalState.Idle -> null
                    WorkspaceOpenLocalState.Opening -> "Opening…"
                    is WorkspaceOpenLocalState.Finished -> result.result.message
                        ?: if (result.result.started) "Device launcher accepted the request." else "The device could not open the file."
                    is WorkspaceOpenLocalState.Failed -> result.message
                }
                if (message != null) {
                    Text(
                        message, Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = when (result) {
                            is WorkspaceOpenLocalState.Failed -> MaterialTheme.colorScheme.error
                            is WorkspaceOpenLocalState.Finished -> if (!result.result.started) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            if (bundle != null && file.documentMode == DocumentPreviewMode.Render && bundle.warnings.isNotEmpty()) {
                WorkspacePaneMessage(
                    "${bundle.warnings.size} HTML resource or reference warnings. See Preview details.",
                )
            }
        }
        when (state) {
            WorkspacePreviewState.Empty ->
                WorkspacePaneMessage("Open a file or recorded change from Files or a conversation.")
            is WorkspacePreviewState.File ->
                key(state.target, state.documentMode) {
                    WorkspaceFileBody(state, viewModel::retryFile, htmlPlacement)
                }
            is WorkspacePreviewState.Review -> if (patch == null) {
                WorkspacePaneMessage("No recorded file changes.")
            } else {
                key(state.sourceAgentId, state.turnLabel, state.selectedIndex, patch.path) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        WorkspacePatchDiff(patch.patches, patch.path)
                    }
                }
            }
        }
    }
    if (editing && payload != null) {
        WorkspaceTextEditor(payload, viewModel) { editing = false }
    }
    if (detailsOpen) {
        EditorDialog(onDismissRequest = { detailsOpen = false }) {
            Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(
                    Modifier.widthIn(max = 440.dp).heightIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Text(if (review != null) "Review details" else "Preview details", style = MaterialTheme.typography.titleSmall)
                    KodexSelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (location != null) Text(location)
                            if (payload != null) {
                                Text(workspaceSize(payload.sizeBytes))
                                payload.mimeType?.let { Text(it) }
                                val width = payload.imageWidth
                                val height = payload.imageHeight
                                if (width != null && height != null) Text("$width × $height pixels")
                            }
                            if (review != null) {
                                Text(review.sourceTitle)
                                Text(listOfNotNull(review.environmentName, review.turnLabel).joinToString(" / "))
                                patch?.path?.let { Text(it) }
                            }
                            if (bundle != null && bundle.warnings.isNotEmpty()) {
                                Text("HTML warnings", style = MaterialTheme.typography.titleSmall)
                                bundle.warnings.forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                            }
                        }
                    }
                    CompactTextButton({ detailsOpen = false }, Modifier.align(Alignment.End).sceneFocusAnchor()) { Text("Close") }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceTextEditor(original: WorkspaceFilePayload, viewModel: WorkspacePreviewViewModel, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    var text by remember(original) { mutableStateOf(checkNotNull(original.textContent)) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val changed = text != original.textContent
    EditorDialog(onDismissRequest = { if (!saving && !changed) close() }) {
        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(Modifier.widthIn(max = 800.dp).fillMaxHeight(0.85f).padding(16.dp)) {
                Text(original.canonicalPath, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleSmall)
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it; error = null },
                    readOnly = saving,
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(vertical = 8.dp).sceneFocusAnchor(),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = browserMonospaceFontFamily()),
                )
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Row(Modifier.align(Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                    CompactTextButton(close, enabled = !saving) { Text(if (changed) "Discard changes" else "Cancel") }
                    Button(
                        enabled = changed && !saving,
                        onClick = {
                            if (!saving) {
                                saving = true
                                error = null
                                scope.launch {
                                    try {
                                        viewModel.saveText(original, text)
                                        close()
                                    } catch (cancelled: CancellationException) {
                                        throw cancelled
                                    } catch (failure: Exception) {
                                        error = describeFrontendFailure(failure)
                                    } finally {
                                        saving = false
                                    }
                                }
                            }
                        },
                    ) { Text(if (saving) "Saving…" else "Save") }
                }
            }
        }
    }
}

@Composable
private fun WorkspaceModeControl(current: DocumentPreviewMode, onSelect: (DocumentPreviewMode) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = MaterialTheme.shapes.small, color = colors.surfaceContainerLow) {
        Row {
            for (mode in DocumentPreviewMode.entries) {
                val selectedMode = current == mode
                CompactTextButton(
                    onClick = { onSelect(mode) },
                    modifier = Modifier.semantics { selected = selectedMode },
                    colors = ButtonDefaults.textButtonColors(
                        containerColor = if (selectedMode) colors.secondaryContainer else colors.surfaceContainerLow,
                        contentColor = if (selectedMode) colors.onSecondaryContainer else colors.onSurfaceVariant,
                    ),
                    contentPadding = PaddingValues(horizontal = 5.dp),
                ) { Text(mode.name, style = MaterialTheme.typography.labelSmall) }
            }
        }
    }
}

@Composable
private fun WorkspaceReviewSelector(
    review: WorkspacePreviewState.Review,
    selected: WorkspaceReviewPatch,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val duplicateNames = remember(review.patches) {
        review.patches.groupingBy { workspaceFileName(it.path) }.eachCount()
    }
    val name = workspaceFileName(selected.path)
    if (review.patches.size == 1) {
        Text(
            name, modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    } else {
        var expanded by remember(review.sourceAgentId, review.turnLabel, review.patches) { mutableStateOf(false) }
        Box(modifier) {
            CompactTextButton(
                { expanded = true },
                Modifier.semantics { contentDescription = "Changed files: ${selected.path}" },
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) {
                Text(name, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall)
                Icon(ToolWindowIcon.ChevronDown.vector, contentDescription = null, modifier = Modifier.size(16.dp))
            }
            EditorDropdownMenu(expanded, onDismissRequest = { expanded = false }, Modifier.widthIn(max = 300.dp)) {
                review.patches.forEachIndexed { index, patch ->
                    val shortName = workspaceFileName(patch.path)
                    val label = if (duplicateNames[shortName] == 1) shortName else patch.path
                    val isSelected = index == review.selectedIndex
                    val colors = MaterialTheme.colorScheme
                    val shape = MaterialTheme.shapes.extraSmall
                    DropdownMenuItem(
                        text = {
                            Text(
                                label, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                color = if (isSelected) colors.onSecondaryContainer else LocalContentColor.current,
                            )
                        },
                        onClick = { expanded = false; onSelect(index) },
                        modifier = (if (isSelected) Modifier.background(colors.secondaryContainer, shape) else Modifier)
                            .sceneFocusAnchor(expanded && isSelected)
                            .kodexFocusRing(shape).semantics { this.selected = isSelected },
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkspaceFileBody(
    file: WorkspacePreviewState.File,
    retry: () -> Unit,
    htmlPlacement: WorkspaceHtmlPlacement,
) {
    when (val load = file.loadState) {
        WorkspaceFileLoadState.Loading -> WorkspacePaneMessage("Loading file…")
        is WorkspaceFileLoadState.Failed -> WorkspacePaneMessage(load.message, onRetry = retry, error = true)
        is WorkspaceFileLoadState.Loaded -> {
            val payload = load.payload
            when (payload.kind) {
                WorkspaceFileKind.Text -> WorkspaceTextPreview(payload.textContent)
                WorkspaceFileKind.Markdown -> if (file.documentMode == DocumentPreviewMode.Raw) {
                    WorkspaceTextPreview(payload.textContent)
                } else {
                    val text = payload.textContent
                    if (text == null) WorkspacePaneMessage("Text is unavailable.")
                    else key(text) { WorkspaceMarkdownPreview(text) }
                }
                WorkspaceFileKind.Html -> if (file.documentMode == DocumentPreviewMode.Raw) {
                    WorkspaceTextPreview(payload.textContent)
                } else {
                    when (val bundle = file.htmlBundleState) {
                        WorkspaceHtmlBundleState.Idle, WorkspaceHtmlBundleState.Loading ->
                            WorkspacePaneMessage("Preparing HTML preview…")
                        is WorkspaceHtmlBundleState.Failed -> WorkspacePaneMessage(bundle.message, onRetry = retry, error = true)
                        is WorkspaceHtmlBundleState.Loaded -> WorkspaceHtmlPlaceholder(htmlPlacement, Modifier.fillMaxSize())
                    }
                }
                WorkspaceFileKind.Image -> WorkspaceImagePreview(payload, workspaceFileName(file.target.path))
                WorkspaceFileKind.TooLarge -> WorkspacePaneMessage(payload.reason ?: "This file is too large to preview.")
                WorkspaceFileKind.UnsupportedBinary ->
                    WorkspacePaneMessage(payload.reason ?: "Preview is not supported for this file type.")
            }
        }
    }
}

@Composable
internal fun WorkspaceMarkdownPreview(text: String, scroll: ScrollState = rememberScrollState()) {
    val scope = rememberCoroutineScope()
    val viewport = remember(scroll, scope, text) { MarkdownViewport(scroll, scope) }
    DisposableEffect(viewport) { onDispose { viewport.close() } }
    Box(Modifier.fillMaxSize().onGloballyPositioned { viewport.clip(it.boundsInWindow()) }) {
        Box(Modifier.fillMaxSize().verticalScroll(scroll).padding(10.dp)) {
            CompositionLocalProvider(LocalAssistantMarkdownRaw provides false, LocalMarkdownViewport provides viewport) {
                AssistantMarkdownText(text)
            }
        }
    }
}

internal val LocalMarkdownViewport = staticCompositionLocalOf<MarkdownViewport?> { null }

internal class MarkdownDiagramPosition {
    var visibility by mutableStateOf(MermaidVisibility.Outside)
    var top = 0f
    var height = 0
    val bottom get() = top + height
}

internal fun mermaidVisibility(top: Float, bottom: Float, clip: Rect): MermaidVisibility = when {
    clip.isEmpty || bottom <= clip.top - clip.height || top >= clip.bottom + clip.height -> MermaidVisibility.Outside
    bottom <= clip.top || top >= clip.bottom -> MermaidVisibility.Nearby
    else -> MermaidVisibility.Visible
}

internal class MarkdownViewport(private val scroll: ScrollState, private val scope: CoroutineScope) {
    private var bounds = Rect.Zero
    private val blocks = mutableSetOf<MarkdownDiagramPosition>()
    private var correction: Job? = null

    fun clip(rect: Rect) {
        if (bounds == rect) return
        bounds = rect
        blocks.forEach { it.visibility = mermaidVisibility(it.top, it.bottom, bounds) }
    }

    fun beforeResize(block: MarkdownDiagramPosition) {
        if (block !in blocks || block.bottom > bounds.top || correction?.isActive == true || scroll.isScrollInProgress) return
        // A visible diagram has a stable leading edge. For ordinary Markdown, the
        // preceding diagram's trailing edge locates the same point in the text.
        val first = blocks.filter { it.visibility == MermaidVisibility.Visible }.minByOrNull { it.top }
        val anchor = first ?: blocks.filter { it.bottom <= bounds.top }.maxByOrNull { it.bottom } ?: return
        fun offset() = if (first == null) anchor.bottom else anchor.top
        val before = offset()
        val origin = scroll.value
        val clip = bounds
        correction = scope.launch {
            withFrameNanos { }
            if (anchor in blocks && bounds == clip && scroll.value == origin && !scroll.isScrollInProgress) {
                scroll.dispatchRawDelta(offset() - before)
            }
        }
    }

    fun position(block: MarkdownDiagramPosition, coordinates: LayoutCoordinates) {
        blocks.add(block)
        block.top = coordinates.positionInWindow().y
        block.height = coordinates.size.height
        block.visibility = mermaidVisibility(block.top, block.bottom, bounds)
    }

    fun remove(block: MarkdownDiagramPosition) { blocks.remove(block) }
    fun close() { correction?.cancel() }
}

@Composable
private fun WorkspaceTextPreview(text: String?) {
    if (text == null) WorkspacePaneMessage("Text is unavailable.")
    else if (text.isEmpty()) WorkspacePaneMessage("Empty file")
    else {
        val numbers = remember(text) { (1..(1 + text.count { it == '\n' })).joinToString("\n") }
        val style = MaterialTheme.typography.bodySmall.copy(fontFamily = browserMonospaceFontFamily())
        Row(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(10.dp)) {
            Text(numbers, Modifier.padding(end = 10.dp), style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Box(Modifier.weight(1f).horizontalScroll(rememberScrollState())) {
                KodexSelectionContainer { Text(text, style = style, softWrap = false) }
            }
        }
    }
}

@Composable
private fun WorkspaceImagePreview(payload: WorkspaceFilePayload, title: String) {
    val bitmap = remember(payload.binaryContent) {
        payload.binaryContent?.let { bytes -> runCatching { bytes.decodeToImageBitmap() }.getOrNull() }
    }
    if (bitmap == null) WorkspacePaneMessage("This image could not be displayed.", error = true)
    else Image(
        bitmap, contentDescription = title, modifier = Modifier.fillMaxSize().padding(10.dp),
        contentScale = ContentScale.Inside,
    )
}

internal fun workspaceFileName(path: String): String =
    path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifBlank { path }
