package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.Image
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.decodeToImageBitmap
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.application.contract.*
import io.github.stream29.kodex.app.ui.BrowserEnvironmentDocumentEditor
import io.github.stream29.kodex.app.ui.EnvironmentDocumentInput
import io.github.stream29.kodex.app.ui.browser.browserMonospaceFontFamily
import io.github.stream29.kodex.app.ui.isUiEditorObscured
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun EnvironmentPreviewPane(
    state: EnvironmentPreviewState,
    viewModel: EnvironmentPreviewViewModel,
    fileReader: EnvironmentFileReader?,
    referenceEnvironments: List<ReferenceEnvironment>,
    htmlPlacement: EnvironmentHtmlPlacement,
    environmentName: String?,
    onCollapse: () -> Unit,
    onToggleExpanded: () -> Unit,
    focusExpansionButton: Boolean,
    onExpansionButtonFocused: () -> Unit,
    onDocumentBack: () -> (() -> Unit)? = { null },
    onEnlargeImageFile: ((ImageBitmap, String, FocusRequester) -> Unit)? = null,
) {
    val file = state as? EnvironmentPreviewState.File
    val review = state as? EnvironmentPreviewState.Review
    val payload = (file?.loadState as? EnvironmentFileLoadState.Loaded)?.payload
    val imagePayload = payload?.takeIf { it.kind == EnvironmentFileKind.Image }
    val decodedImageBitmap = remember(imagePayload) {
        imagePayload?.binaryContent?.let { bytes ->
            runCatching { bytes.decodeToImageBitmap().requireDisplayable() }.getOrNull()
        }
    }
    val patch = review?.patches?.getOrNull(review.selectedIndex)
    val title = when (state) {
        EnvironmentPreviewState.Empty -> "Preview"
        is EnvironmentPreviewState.File -> environmentFileName(state.location.path)
        is EnvironmentPreviewState.Review -> "Review"
    }
    val owner = file?.identity ?: file?.location ?: review?.let { it.sourceAgentId to it.turnLabel }
    var detailsOpen by remember(owner) { mutableStateOf(false) }
    val session = file?.editSession
    val identity = file?.identity
    val input = if (session != null && identity != null) remember(identity) { EnvironmentDocumentInput() } else null
    var focusDocumentOnEdit by remember(owner) { mutableStateOf(false) }
    val saveState = session?.saveState
    val saving = saveState is EnvironmentSaveState.Saving
    val conflict = saveState is EnvironmentSaveState.Failed && saveState.isConflict
    val readOnly = saving || session?.isReconciling == true
    val obscured = isUiEditorObscured()
    fun currentEdit(): EnvironmentEditSession? = (viewModel.state.value as? EnvironmentPreviewState.File)
        ?.takeIf { it.identity == identity }?.editSession
    fun isEditReadOnly(): Boolean =
        currentEdit()?.let { it.saveState is EnvironmentSaveState.Saving || it.isReconciling } != false
    fun updateDraft(text: String): Long? {
        if (identity != null && currentEdit()?.draftText != text) viewModel.updateDraft(identity, text)
        return currentEdit()?.takeIf { it.draftText == text }?.draftRevision
    }
    val device = environmentName?.takeIf(String::isNotBlank)
    val location = file?.let { "${device ?: "Unknown device"}:${payload?.canonicalPath ?: it.location.path}" }
    val html = payload?.kind == EnvironmentFileKind.Html
    val bundle = (file?.htmlBundleState as? EnvironmentHtmlBundleState.Loaded)?.bundle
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
                EnvironmentReviewSelector(review, patch, viewModel::selectReviewPatch, Modifier.weight(1.35f))
            }
            if (session != null && input != null && identity != null) {
                CompactTextButton(
                    onClick = save@{
                        val draft = input.textForSave() ?: return@save
                        val current = currentEdit() ?: return@save
                        if (current.isDirty || draft != current.draftText) {
                            viewModel.saveText(identity, draft)
                            if (currentEdit()?.saveState is EnvironmentSaveState.Saving) input.lock()
                        }
                    },
                    // The button must admit a same-frame DOM change even before the dirty flag renders.
                    modifier = Modifier.semantics { contentDescription = "Save document" },
                    enabled = !readOnly && !obscured && !input.composing &&
                        !conflict && saveState !is EnvironmentSaveState.OutcomeUnknown,
                    contentPadding = PaddingValues(horizontal = 5.dp),
                ) {
                    Text(if (saving) "Saving…" else "Save", style = MaterialTheme.typography.labelSmall)
                }
                CompactTextButton(
                    {
                        if (!input.composing && currentEdit() != null) {
                            input.textForSave()?.let(::updateDraft)
                            viewModel.exitEdit()
                        }
                    },
                    enabled = !readOnly && !obscured && !input.composing,
                    contentPadding = PaddingValues(horizontal = 5.dp),
                ) {
                    Icon(ToolWindowIcon.Close.vector, "Exit editing", Modifier.size(16.dp))
                }
            } else if (file?.canEdit == true) {
                CompactTextButton({
                    viewModel.beginEdit()
                    focusDocumentOnEdit = currentEdit() != null
                }, contentPadding = PaddingValues(horizontal = 5.dp)) {
                    Text("Edit", style = MaterialTheme.typography.labelSmall)
                }
            }
            if (session == null && file != null && (html || payload?.kind == EnvironmentFileKind.Markdown)) {
                EnvironmentModeControl(file.documentMode, viewModel::setMode)
            }
            if (file != null && canEnlarge) {
                val focus = remember(file.location) { FocusRequester() }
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
            if (session == null && file != null && decodedImageBitmap != null && onEnlargeImageFile != null) {
                val imageFocus = remember(file.location) { FocusRequester() }
                ToolWindowIconButton(
                    "Enlarge preview",
                    ToolWindowIcon.Enlarge,
                    { onEnlargeImageFile(decodedImageBitmap, title, imageFocus) },
                    modifier = Modifier.focusRequester(imageFocus),
                    size = 26.dp,
                )
            }
            if (file != null && html) {
                val label = device?.let { "Open at $it" } ?: "Open on device"
                CompactTextButton(
                    viewModel::openHtmlLocally,
                    modifier = Modifier.widthIn(max = 112.dp).semantics { contentDescription = label },
                    enabled = file.openLocalState != EnvironmentOpenLocalState.Opening,
                    contentPadding = PaddingValues(horizontal = 4.dp),
                ) {
                    Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
                }
            }
            if (file != null && session == null) {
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
                    EnvironmentOpenLocalState.Idle -> null
                    EnvironmentOpenLocalState.Opening -> "Opening…"
                    is EnvironmentOpenLocalState.Finished -> result.result.message
                        ?: if (result.result.started) "Device launcher accepted the request."
                        else "Could not confirm whether the device opened the file. Check the device before retrying."
                    is EnvironmentOpenLocalState.Failed -> result.message
                }
                if (message != null) {
                    Text(
                        message, Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = when (result) {
                            is EnvironmentOpenLocalState.Failed -> MaterialTheme.colorScheme.error
                            is EnvironmentOpenLocalState.Finished -> if (!result.result.started) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            if (bundle != null && file.documentMode == DocumentPreviewMode.Render && bundle.warnings.isNotEmpty()) {
                EnvironmentPaneMessage(
                    "${bundle.warnings.size} HTML resource or reference warnings. See Preview details.",
                )
            }
        }
        when (state) {
            EnvironmentPreviewState.Empty ->
                EnvironmentPaneMessage("Open a file or recorded change from Files or a conversation.")
            is EnvironmentPreviewState.File -> if (session != null && input != null && identity != null) {
                key(identity) {
                    EnvironmentDocumentSaveFeedback(session, input, viewModel, ::currentEdit)
                    BrowserEnvironmentDocumentEditor(
                        input, session.draftText, session.draftRevision, "Edit $title", readOnly,
                        requestInitialFocus = focusDocumentOnEdit,
                        onInitialFocusConsumed = { focusDocumentOnEdit = false },
                        onDraft = ::updateDraft,
                        onBack = onDocumentBack,
                        isReadOnly = ::isEditReadOnly,
                    )
                }
            } else {
                state.readOnlyReason?.let { EnvironmentPaneMessage(it) }
                key(state.location, state.documentMode) {
                    EnvironmentFileBody(
                        file = state,
                        viewModel = viewModel,
                        fileReader = fileReader,
                        referenceEnvironments = referenceEnvironments,
                        htmlPlacement = htmlPlacement,
                        decodedImageBitmap = decodedImageBitmap,
                        onEnlargeImageFile = onEnlargeImageFile,
                    )
                }
            }
            is EnvironmentPreviewState.Review -> if (patch == null) {
                EnvironmentPaneMessage("No recorded file changes.")
            } else {
                key(state.sourceAgentId, state.turnLabel, state.selectedIndex, patch.path) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        EnvironmentPatchDiff(patch.patches, patch.path)
                    }
                }
            }
        }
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
                                Text(environmentSize(payload.sizeBytes))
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
private fun EnvironmentDocumentSaveFeedback(
    session: EnvironmentEditSession,
    input: EnvironmentDocumentInput,
    viewModel: EnvironmentPreviewViewModel,
    currentEdit: () -> EnvironmentEditSession?,
) {
    val save = session.saveState
    session.notice?.let { EnvironmentPaneMessage(it) }
    when (save) {
        is EnvironmentSaveState.Failed -> EnvironmentPaneMessage(save.message, error = true)
        is EnvironmentSaveState.OutcomeUnknown -> {
            EnvironmentPaneMessage(save.message, error = true)
            CompactTextButton({
                if (!input.composing) {
                    viewModel.reconcileSave()
                    if (currentEdit()?.isReconciling == true) input.lock()
                }
            }, enabled = !session.isReconciling && !input.composing) {
                Text(if (session.isReconciling) "Checking disk…" else "Check disk version")
            }
        }
        EnvironmentSaveState.Idle, is EnvironmentSaveState.Saving -> Unit
    }
    if (save !is EnvironmentSaveState.Failed || !save.isConflict) return

    val scope = rememberCoroutineScope()
    var copyStatus by remember { mutableStateOf<Boolean?>(null) }
    var confirmReload by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        CompactTextButton({
            val text = input.committedText() ?: session.draftText
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                copyStatus = copyBrowserText(text)
            }
        }, contentPadding = PaddingValues(horizontal = 5.dp)) { Text("Copy draft") }
        CompactTextButton(
            { if (!input.composing) confirmReload = true },
            enabled = !session.isReconciling && !input.composing,
            contentPadding = PaddingValues(horizontal = 5.dp),
        ) { Text(if (session.isReconciling) "Reloading…" else "Reload disk version") }
    }
    copyStatus?.let { EnvironmentPaneMessage(if (it) "Draft copied." else "Could not copy draft.", error = !it) }
    if (confirmReload) {
        EnvironmentDraftConfirmation(
            "Reload disk version?",
            "This replaces your current draft with the file on disk.",
            confirmLabel = "Reload disk version",
            onKeepEditing = { confirmReload = false },
            onConfirm = {
                confirmReload = false
                viewModel.reloadDiskVersion()
                if (currentEdit()?.isReconciling == true) input.lock()
            },
        )
    }
}

@Composable
internal fun EnvironmentDraftConfirmation(
    title: String,
    message: String,
    confirmLabel: String,
    onKeepEditing: () -> Unit,
    onConfirm: () -> Unit,
) {
    EditorDialog(onDismissRequest = onKeepEditing) {
        Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Column(
                Modifier.widthIn(max = 440.dp).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(message, style = MaterialTheme.typography.bodyMedium)
                Row(Modifier.align(Alignment.End), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    CompactTextButton(onKeepEditing, Modifier.sceneFocusAnchor().semantics { contentDescription = "Keep editing" }) { Text("Keep editing") }
                    CompactTextButton(onConfirm, Modifier.semantics { contentDescription = confirmLabel }) { Text(confirmLabel, color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

@Composable
private fun EnvironmentModeControl(current: DocumentPreviewMode, onSelect: (DocumentPreviewMode) -> Unit) {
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
private fun EnvironmentReviewSelector(
    review: EnvironmentPreviewState.Review,
    selected: EnvironmentReviewPatch,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val duplicateNames = remember(review.patches) {
        review.patches.groupingBy { environmentFileName(it.path) }.eachCount()
    }
    val name = environmentFileName(selected.path)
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
                    val shortName = environmentFileName(patch.path)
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
private fun EnvironmentFileBody(
    file: EnvironmentPreviewState.File,
    viewModel: EnvironmentPreviewViewModel,
    fileReader: EnvironmentFileReader?,
    referenceEnvironments: List<ReferenceEnvironment>,
    htmlPlacement: EnvironmentHtmlPlacement,
    decodedImageBitmap: ImageBitmap?,
    onEnlargeImageFile: ((ImageBitmap, String, FocusRequester) -> Unit)?,
) {
    when (val load = file.loadState) {
        EnvironmentFileLoadState.Loading -> EnvironmentPaneMessage("Loading file…")
        is EnvironmentFileLoadState.Failed -> EnvironmentPaneMessage(load.message, onRetry = viewModel::retryFile, error = true)
        is EnvironmentFileLoadState.Loaded -> {
            val payload = load.payload
            when (payload.kind) {
                EnvironmentFileKind.Text -> EnvironmentTextPreview(payload.textContent)
                EnvironmentFileKind.Markdown -> if (file.documentMode == DocumentPreviewMode.Raw) {
                    EnvironmentTextPreview(payload.textContent)
                } else {
                    val text = payload.textContent
                    if (text == null) EnvironmentPaneMessage("Text is unavailable.")
                    else key(text) {
                        val baseDirectory = environmentDirectoryName(payload.canonicalPath)
                        val openLocation: (EnvironmentFileLocation) -> Unit = remember(
                            viewModel,
                            file.location.environmentId,
                            file.htmlBundleRoot,
                        ) {
                            previewMarkdownOpenLocation(viewModel, file.location.environmentId, file.htmlBundleRoot)
                        }
                        val openReference: (String) -> Boolean = remember(
                            referenceEnvironments,
                            file.location.environmentId,
                            baseDirectory,
                            openLocation,
                        ) {
                            previewMarkdownLinkOpener(
                                referenceEnvironments = referenceEnvironments,
                                defaultEnvironmentId = file.location.environmentId,
                                baseDirectory = baseDirectory,
                                openLocation = openLocation,
                            )
                        }
                        val images = remember(
                            fileReader,
                            referenceEnvironments,
                            file.location.environmentId,
                            file.htmlBundleRoot,
                            baseDirectory,
                            openLocation,
                        ) {
                            fileReader?.let { reader ->
                                markdownImageEnvironment(
                                    reader = reader,
                                    environments = referenceEnvironments,
                                    defaultEnvironmentId = file.location.environmentId,
                                    baseDirectory = baseDirectory,
                                    open = openLocation,
                                    refreshVisibleImages = false,
                                    htmlBundleRootFor = { location ->
                                        file.htmlBundleRoot?.takeIf { location.environmentId == file.location.environmentId }
                                    },
                                )
                            }
                        }
                        CompositionLocalProvider(
                            LocalMarkdownImageEnvironment provides images,
                            LocalMarkdownLinkOpener provides openReference,
                        ) {
                            EnvironmentMarkdownPreview(text)
                        }
                    }
                }
                EnvironmentFileKind.Html -> if (file.documentMode == DocumentPreviewMode.Raw) {
                    EnvironmentTextPreview(payload.textContent)
                } else {
                    when (val bundle = file.htmlBundleState) {
                        EnvironmentHtmlBundleState.Idle, EnvironmentHtmlBundleState.Loading ->
                            EnvironmentPaneMessage("Preparing HTML preview…")
                        is EnvironmentHtmlBundleState.Failed ->
                            EnvironmentPaneMessage(bundle.message, onRetry = viewModel::retryFile, error = true)
                        is EnvironmentHtmlBundleState.Loaded -> EnvironmentHtmlPlaceholder(htmlPlacement, Modifier.fillMaxSize())
                    }
                }
                EnvironmentFileKind.Image -> EnvironmentImagePreview(
                    bitmap = decodedImageBitmap,
                    title = environmentFileName(file.location.path),
                    onEnlarge = onEnlargeImageFile,
                )
                EnvironmentFileKind.TooLarge -> EnvironmentPaneMessage(payload.reason ?: "This file is too large to preview.")
                EnvironmentFileKind.UnsupportedBinary ->
                    EnvironmentPaneMessage(payload.reason ?: "Preview is not supported for this file type.")
            }
        }
    }
}

@Composable
internal fun EnvironmentMarkdownPreview(text: String, scroll: ScrollState = rememberScrollState()) {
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
private fun EnvironmentTextPreview(text: String?) {
    if (text == null) EnvironmentPaneMessage("Text is unavailable.")
    else if (text.isEmpty()) EnvironmentPaneMessage("Empty file")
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
private fun EnvironmentImagePreview(
    bitmap: ImageBitmap?,
    title: String,
    onEnlarge: ((ImageBitmap, String, FocusRequester) -> Unit)? = null,
) {
    if (bitmap == null) {
        EnvironmentPaneMessage("This image could not be displayed.", error = true)
    } else {
        val bodyFocus = remember { FocusRequester() }
        val interact = if (onEnlarge == null) {
            Modifier
        } else {
            Modifier
                .focusRequester(bodyFocus)
                .kodexFocusRing(MaterialTheme.shapes.extraSmall)
                .clickable(role = Role.Button, onClickLabel = "Enlarge") {
                    onEnlarge(bitmap, title, bodyFocus)
                }
        }
        Box(
            Modifier.fillMaxSize().padding(10.dp).then(interact),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                bitmap,
                contentDescription = title,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Inside,
            )
        }
    }
}

internal fun environmentFileName(path: String): String =
    path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').ifBlank { path }

internal fun previewMarkdownOpenLocation(
    viewModel: EnvironmentPreviewViewModel,
    currentEnvironmentId: String,
    currentHtmlBundleRoot: String?,
): (EnvironmentFileLocation) -> Unit = { location ->
    val htmlBundleRoot = currentHtmlBundleRoot?.takeIf { location.environmentId == currentEnvironmentId }
    viewModel.openFile(location, htmlBundleRoot = htmlBundleRoot)
}

internal fun previewMarkdownLinkOpener(
    referenceEnvironments: List<ReferenceEnvironment>,
    defaultEnvironmentId: String,
    baseDirectory: String,
    openLocation: (EnvironmentFileLocation) -> Unit,
): (String) -> Boolean = open@{ reference ->
    val resolved = referenceEnvironments.resolveReference(
        defaultEnvironmentId = defaultEnvironmentId,
        baseDirectory = baseDirectory,
        reference = reference,
    ) ?: return@open false
    openLocation(resolved)
    true
}

internal fun environmentDirectoryName(path: String): String {
    val separator = maxOf(path.lastIndexOf('/'), path.lastIndexOf('\\'))
    return when {
        separator == 0 || (separator == 2 && path[1] == ':') -> path.take(separator + 1)
        separator > 0 -> path.take(separator)
        else -> ""
    }
}
