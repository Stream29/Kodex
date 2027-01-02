@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.decodeToImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.mikepenz.markdown.model.ReferenceLinkHandler
import com.mikepenz.markdown.utils.getUnescapedTextInNode
import com.mikepenz.markdown.utils.resolveImageAlt
import com.mikepenz.markdown.utils.resolveImageLink
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileConflictReason
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileKind
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileLocation
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFilePayload
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileRead
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileUnavailableException
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.FileReadCondition
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.browser.copyBrowserBytes
import io.github.stream29.kodex.app.web.renderer.ui.BrowserAbortController
import io.github.stream29.kodex.app.web.renderer.ui.browserFetch
import io.github.stream29.kodex.app.web.renderer.ui.jsObj
import io.github.stream29.kodex.utils.imageinspection.detectImageInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.findChildOfType
import org.intellij.markdown.ast.getTextInNode
import kotlin.coroutines.coroutineContext
import kotlin.io.encoding.Base64
import kotlin.js.JsAny
import kotlin.js.Promise
import kotlin.js.unsafeCast
import org.khronos.webgl.Uint8Array
import org.w3c.dom.url.URL
import org.w3c.fetch.Response
import kotlin.math.floor
import kotlin.math.roundToInt

internal data class MarkdownImage(
    val id: String,
    val label: String,
    val source: Source?,
    val navigationTarget: NavigationTarget? = null,
    val startOffset: Int? = null,
) {
    sealed interface Source {
        data class EnvironmentFile(val location: EnvironmentFileLocation) : Source
        data class Recorded(val index: Long, val attachmentIndex: Int?) : Source
        data class Https(val url: String) : Source
        data class Embedded(val dataUrl: String) : Source
    }

    sealed interface NavigationTarget {
        data class ExternalUrl(val url: String) : NavigationTarget
        data class EnvironmentFile(val location: EnvironmentFileLocation) : NavigationTarget
    }

    val hasInlineSlot: Boolean
        get() = source != null || navigationTarget != null

    fun inlineContent(
        placeholder: Placeholder = Placeholder(9.em, 4.em, PlaceholderVerticalAlign.TextCenter),
    ) = InlineTextContent(placeholder) {
        AssistantMarkdownImage(this, inline = true)
    }
}

internal data class TablePureImageBoxSize(
    val maxWidth: Dp,
    val maxHeight: Dp,
    val width: Dp,
    val height: Dp,
)

internal fun computeTablePureImageBoxSize(
    cellWidthDp: Dp,
    aspectRatio: Float?,
): TablePureImageBoxSize {
    val maxW = minOf(cellWidthDp, 640.dp).coerceAtLeast(1.dp)
    val maxH = minOf(cellWidthDp, 420.dp).coerceAtLeast(1.dp)
    if (aspectRatio == null || !aspectRatio.isFinite() || aspectRatio <= 0f) {
        return TablePureImageBoxSize(
            maxWidth = maxW,
            maxHeight = maxH,
            width = maxW,
            height = minOf(52.dp, maxH).coerceAtLeast(1.dp),
        )
    }
    val fitW = minOf(maxW, maxH * aspectRatio).coerceAtLeast(1.dp)
    val fitH = (fitW / aspectRatio).coerceAtLeast(1.dp)
    val minClickableHeight = minOf(28.dp, maxH)
    val boxH = fitH.coerceAtLeast(minClickableHeight).coerceAtMost(maxH)
    return TablePureImageBoxSize(
        maxWidth = maxW,
        maxHeight = maxH,
        width = fitW,
        height = boxH,
    )
}

internal fun tableInlineImagePlaceholder(
    cellWidthPx: Int,
    fontSize: TextUnit,
    density: Density,
): Placeholder? {
    if (cellWidthPx <= 0) return null
    val fontSp = if (fontSize.isSp && fontSize.value.isFinite() && fontSize.value > 0f) fontSize.value else 13f
    val maxEmSp = fontSp * 9f
    val cellSp = with(density) { cellWidthPx.toSp().value }
    if (!cellSp.isFinite() || cellSp <= 0f) return null
    val width = if (cellSp < maxEmSp) {
        val floored = (floor(cellSp * 100.0) / 100.0).toFloat()
        (if (floored > 0f) floored else cellSp).sp
    } else {
        9.em
    }
    return Placeholder(width, 4.em, PlaceholderVerticalAlign.TextCenter)
}

internal enum class MarkdownImageRetryPolicy {
    None,
    TransientBackoff,
    InitialNotFoundBackoff,
}

internal sealed interface MarkdownImageLoadState {
    data object Idle : MarkdownImageLoadState

    data class Loading(val previous: Ready? = null) : MarkdownImageLoadState

    data class Ready(
        val bitmap: ImageBitmap,
        val version: String?,
    ) : MarkdownImageLoadState

    data class Failed(
        val previous: Ready?,
        val reason: String,
        val retryPolicy: MarkdownImageRetryPolicy,
    ) : MarkdownImageLoadState
}

internal fun MarkdownImageLoadState.retainedReady(): MarkdownImageLoadState.Ready? = when (this) {
    MarkdownImageLoadState.Idle -> null
    is MarkdownImageLoadState.Loading -> previous
    is MarkdownImageLoadState.Ready -> this
    is MarkdownImageLoadState.Failed -> previous
}

internal fun MarkdownImageLoadState.onOffscreen(): MarkdownImageLoadState =
    if (this is MarkdownImageLoadState.Failed && previous == null && retryPolicy == MarkdownImageRetryPolicy.None) {
        this
    } else {
        MarkdownImageLoadState.Idle
    }

internal fun MarkdownImageLoadState.canStartLoad(): Boolean =
    !(this is MarkdownImageLoadState.Failed && previous == null && retryPolicy == MarkdownImageRetryPolicy.None)

private const val MarkdownImageRequestTimeoutMs = 20_000L
private const val MarkdownImagePollIntervalMs = 3_000L
private val MarkdownImageTransientBackoffMs = listOf(3_000L, 6_000L, 12_000L)
private val MarkdownImageInitialNotFoundBackoffMs = listOf(3_000L, 6_000L)

internal class MarkdownImageTimeoutException(
    message: String = "Image request timed out.",
) : Exception(message)

private class DeterministicImageException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

private val TransientBusinessErrorCodes = setOf(
    BusinessErrorCode.BUSY,
    BusinessErrorCode.UNAVAILABLE,
    BusinessErrorCode.DEADLINE_EXCEEDED,
)

internal fun Throwable.isTransientMarkdownImageFailure(): Boolean = when (this) {
    is MarkdownImageTimeoutException -> true
    is BusinessCallException -> failure == BusinessCallFailure.Transient ||
        reportedError?.code in TransientBusinessErrorCodes
    else -> false
}

internal fun classifyMarkdownImageFailure(
    error: Throwable,
    previous: MarkdownImageLoadState.Ready?,
    isEnvironmentFile: Boolean,
): MarkdownImageLoadState.Failed = when {
    error is EnvironmentFileUnavailableException -> MarkdownImageLoadState.Failed(
        previous = null,
        reason = error.message?.takeIf(String::isNotBlank) ?: when (error.reason) {
            EnvironmentFileConflictReason.NotFound -> "Image file not found."
            EnvironmentFileConflictReason.RevisionMismatch -> "Path is not a readable file."
        },
        retryPolicy = if (isEnvironmentFile && previous == null && error.reason == EnvironmentFileConflictReason.NotFound) {
            MarkdownImageRetryPolicy.InitialNotFoundBackoff
        } else {
            MarkdownImageRetryPolicy.None
        },
    )
    isEnvironmentFile && error.isTransientMarkdownImageFailure() -> MarkdownImageLoadState.Failed(
        previous = previous,
        reason = error.message?.takeIf(String::isNotBlank) ?: "Image unavailable.",
        retryPolicy = MarkdownImageRetryPolicy.TransientBackoff,
    )
    else -> MarkdownImageLoadState.Failed(
        previous = previous,
        reason = error.message?.takeIf(String::isNotBlank) ?: "Image unavailable.",
        retryPolicy = MarkdownImageRetryPolicy.None,
    )
}

internal fun decodeEnvironmentImagePayload(payload: EnvironmentFilePayload): ImageBitmap {
    val bytes = payload.binaryContent
    if (payload.kind != EnvironmentFileKind.Image || bytes == null) {
        throw DeterministicImageException(payload.reason ?: "This file is not a supported image.")
    }
    return try {
        bytes.decodeToImageBitmap().requireDisplayable()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        throw DeterministicImageException(
            error.message?.takeIf(String::isNotBlank) ?: "The image could not be displayed.",
            error,
        )
    }
}

internal suspend fun runMarkdownImageObserver(
    isEnvironmentFile: Boolean,
    refreshVisibleImages: Boolean,
    initialState: MarkdownImageLoadState,
    forceFreshInitial: Boolean,
    readEnvironment: suspend (FileReadCondition) -> EnvironmentFileRead,
    loadNonEnvironment: suspend () -> ImageBitmap,
    onState: (MarkdownImageLoadState) -> Unit,
    onBitmapReady: (ImageBitmap) -> Unit,
) {
    var current = initialState
    var forceFresh = forceFreshInitial
    var retryIndex = 0
    val observeEnvironment = isEnvironmentFile && refreshVisibleImages

    while (coroutineContext.isActive) {
        val previous = current.retainedReady()
        val condition = when {
            !isEnvironmentFile -> FileReadCondition.Once
            !observeEnvironment -> FileReadCondition.Once
            forceFresh || previous == null || previous.version == null -> FileReadCondition.Observe
            else -> FileReadCondition.IfChanged(previous.version)
        }
        forceFresh = false
        val steady = if (condition is FileReadCondition.IfChanged) {
            current as? MarkdownImageLoadState.Ready
        } else {
            null
        }
        if (steady == null) {
            onState(MarkdownImageLoadState.Loading(previous))
        }
        val outcome: MarkdownImageLoadState = try {
            withTimeoutOrNull(MarkdownImageRequestTimeoutMs) {
                if (isEnvironmentFile) {
                    when (val read = readEnvironment(condition)) {
                        EnvironmentFileRead.Unchanged -> {
                            if (previous != null && condition is FileReadCondition.IfChanged &&
                                condition.version == previous.version
                            ) {
                                previous
                            } else {
                                throw DeterministicImageException("Unexpected unchanged image response.")
                            }
                        }
                        is EnvironmentFileRead.Content -> {
                            val bitmap = decodeEnvironmentImagePayload(read.payload)
                            coroutineContext.ensureActive()
                            MarkdownImageLoadState.Ready(
                                bitmap = bitmap,
                                version = if (observeEnvironment) read.version else null,
                            )
                        }
                    }
                } else {
                    val bitmap = loadNonEnvironment()
                    coroutineContext.ensureActive()
                    MarkdownImageLoadState.Ready(bitmap = bitmap, version = null)
                }
            } ?: throw MarkdownImageTimeoutException()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            coroutineContext.ensureActive()
            classifyMarkdownImageFailure(error, previous, isEnvironmentFile)
        }

        current = outcome

        when (outcome) {
            is MarkdownImageLoadState.Ready -> {
                retryIndex = 0
                if (outcome !== steady) {
                    onBitmapReady(outcome.bitmap)
                    onState(outcome)
                }
                if (!observeEnvironment || outcome.version == null) return
                delay(MarkdownImagePollIntervalMs)
            }
            is MarkdownImageLoadState.Failed -> {
                val backoffMs = when (outcome.retryPolicy) {
                    MarkdownImageRetryPolicy.None -> null
                    MarkdownImageRetryPolicy.TransientBackoff -> MarkdownImageTransientBackoffMs
                    MarkdownImageRetryPolicy.InitialNotFoundBackoff -> MarkdownImageInitialNotFoundBackoffMs
                }
                if (backoffMs == null) {
                    onState(outcome)
                    return
                }
                val delayMs = backoffMs.getOrNull(retryIndex)
                if (delayMs == null) {
                    onState(
                        if (outcome.retryPolicy == MarkdownImageRetryPolicy.InitialNotFoundBackoff) {
                            outcome.copy(retryPolicy = MarkdownImageRetryPolicy.None)
                        } else {
                            outcome
                        },
                    )
                    return
                }
                retryIndex++
                onState(outcome)
                delay(delayMs)
            }
            MarkdownImageLoadState.Idle, is MarkdownImageLoadState.Loading -> return
        }
    }
}

private data class EnvironmentImageKey(val readerOwner: Any, val location: EnvironmentFileLocation)
private data class RecordedImageKey(val owner: Any, val generation: Long, val index: Long, val attachmentIndex: Int?)

/**
 * @param source `null` when the Markdown image node has no resolved source.
 * @param imageEnvironment `null` when no file reader environment is provided in this scope.
 * @param recorded `null` when no recorded image provider is available in this scope.
 * @return `null` when [source] is `null`; otherwise a structural key for slot identity.
 */
internal fun markdownImageSourceKey(
    source: MarkdownImage.Source?,
    imageEnvironment: MarkdownImageEnvironment?,
    recorded: MarkdownRecordedImages?,
): Any? = when (source) {
    is MarkdownImage.Source.EnvironmentFile ->
        imageEnvironment?.readerOwner?.let { EnvironmentImageKey(it, source.location) } ?: source
    is MarkdownImage.Source.Recorded ->
        recorded?.let { RecordedImageKey(it.owner, it.generation, source.index, source.attachmentIndex) } ?: source
    is MarkdownImage.Source.Embedded -> source
    is MarkdownImage.Source.Https -> source
    null -> null
}

internal data class MarkdownImageOccurrenceKey(
    val imageStartOffset: Int,
    val sourceKey: Any,
)

internal fun markdownImageOccurrenceKey(
    image: MarkdownImage,
    imageEnvironment: MarkdownImageEnvironment?,
    recorded: MarkdownRecordedImages?,
): MarkdownImageOccurrenceKey? {
    val offset = image.startOffset ?: return null
    val sourceKey = markdownImageSourceKey(image.source, imageEnvironment, recorded) ?: return null
    return MarkdownImageOccurrenceKey(offset, sourceKey)
}

internal class MarkdownImageReferenceLabelGroup(
    val labelStartOffset: Int,
    val occurrenceKeys: List<MarkdownImageOccurrenceKey>,
) {
    // Written during annotation when the matching FULL_REFERENCE_LINK is handed to the default renderer,
    // and read directly in the text composition that settles retired slots.
    var skipped by mutableStateOf(false)
}

internal class MarkdownImageProjection(
    val images: Map<ASTNode, MarkdownImage>,
    val activeOccurrenceKeys: Set<MarkdownImageOccurrenceKey>,
    val referenceLabelGroups: List<MarkdownImageReferenceLabelGroup>,
) {
    /**
     * @return the conditional group whose direct `LINK_LABEL` starts at [labelStartOffset],
     * or `null` when that label owns no keyed image candidates.
     */
    fun referenceLabelGroupAt(labelStartOffset: Int): MarkdownImageReferenceLabelGroup? =
        referenceLabelGroups.binarySearchBy(labelStartOffset) { it.labelStartOffset }
            .let { referenceLabelGroups.getOrNull(it) }
}

internal val EmptyMarkdownImageProjection = MarkdownImageProjection(
    images = emptyMap(),
    activeOccurrenceKeys = emptySet(),
    referenceLabelGroups = emptyList(),
)

internal val LocalMarkdownImageStateStore = staticCompositionLocalOf<MarkdownImageStateStore?> { null }

internal class MarkdownImageStateStore(private val scope: CoroutineScope) {
    private val slots = mutableMapOf<MarkdownImageOccurrenceKey, MarkdownImageSlot>()

    /** `null` when the active projection has no conditional reference-label groups or after [disposeAll]. */
    private var activeReferenceLabelGroups: List<MarkdownImageReferenceLabelGroup>? = null

    fun slotFor(key: MarkdownImageOccurrenceKey, initialAllowed: Boolean): MarkdownImageSlot =
        slots.getOrPut(key) { MarkdownImageSlot(scope, initialAllowed) }

    fun retainActive(
        activeKeys: Set<MarkdownImageOccurrenceKey>,
        referenceLabelGroups: List<MarkdownImageReferenceLabelGroup>,
    ) {
        activeReferenceLabelGroups = referenceLabelGroups.takeIf { it.isNotEmpty() }
        if (slots.isEmpty()) return
        val iterator = slots.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.key !in activeKeys) {
                entry.value.dispose()
                iterator.remove()
            }
        }
    }

    fun retireReferenceLabelGroup(
        expectedGroups: List<MarkdownImageReferenceLabelGroup>,
        group: MarkdownImageReferenceLabelGroup,
    ) {
        if (activeReferenceLabelGroups !== expectedGroups || slots.isEmpty()) return
        for (key in group.occurrenceKeys) {
            slots.remove(key)?.dispose()
        }
    }

    fun disposeAll() {
        activeReferenceLabelGroups = null
        slots.values.forEach(MarkdownImageSlot::dispose)
        slots.clear()
    }
}

/**
 * @property isVisible `null` only when this mount has not been positioned yet.
 * @property onBeforeResize `null` when no viewport resize-compensation callback is attached.
 */
internal class MarkdownImageMountHandle {
    var isVisible by mutableStateOf<Boolean?>(null)
    var onBeforeResize: (() -> Unit)? = null
}

internal class MarkdownImageSlot(
    private val scope: CoroutineScope,
    initialAllowed: Boolean,
) {
    var allowed by mutableStateOf(initialAllowed)
        private set
    var loadState by mutableStateOf<MarkdownImageLoadState>(MarkdownImageLoadState.Idle)
        private set

    /** `null` until a decoded bitmap reports a positive width and height. */
    var aspectRatio by mutableStateOf<Float?>(null)
        private set

    /** `null` when no mount is currently attached to this slot. */
    private var activeMount: MarkdownImageMountHandle? = null

    /** `null` when no observer coroutine is currently tracked as the active attempt. */
    private var observerJob: Job? = null
    private var settled = false
    private var disposed = false

    /**
     * `null` when there is currently no source eligible to attempt loading (including when a required reader is missing).
     * UI, keys, and navigation continue to use the original image source.
     */
    private var loadableSource: MarkdownImage.Source? = null

    /** `null` when no file reader environment is currently available for this slot. */
    private var environment: MarkdownImageEnvironment? = null

    /** `null` when no recorded image provider is currently available for this slot. */
    private var recorded: MarkdownRecordedImages? = null

    fun attach(mount: MarkdownImageMountHandle) {
        if (disposed) return
        activeMount = mount
    }

    fun detach(mount: MarkdownImageMountHandle) {
        if (activeMount === mount) {
            activeMount = null
        }
    }

    /**
     * @param loadableSource `null` when there is currently no source eligible to attempt loading.
     * @param environment `null` when no file reader environment is available in this composition scope.
     * @param recorded `null` when no recorded image provider is available in this composition scope.
     * @param onBeforeResize `null` when no viewport resize callback is attached.
     */
    fun updateInputs(
        mount: MarkdownImageMountHandle,
        loadableSource: MarkdownImage.Source?,
        environment: MarkdownImageEnvironment?,
        recorded: MarkdownRecordedImages?,
        onBeforeResize: (() -> Unit)?,
    ) {
        if (disposed || activeMount !== mount) return
        this.loadableSource = loadableSource
        this.environment = environment
        this.recorded = recorded
        mount.onBeforeResize = onBeforeResize
        if (loadableSource == null) {
            cancelObserver(clearSettled = false)
        }
    }

    fun onVisibilityUpdated(mount: MarkdownImageMountHandle) {
        if (disposed || activeMount !== mount) return
        when (mount.isVisible) {
            null -> return
            true -> ensureObserving()
            false -> {
                cancelObserver(clearSettled = true)
                val next = loadState.onOffscreen()
                if (next != loadState) loadState = next
            }
        }
    }

    fun allow() {
        if (disposed || allowed) return
        allowed = true
        settled = false
        if (activeMount?.isVisible == true) {
            ensureObserving()
        }
    }

    fun triggerRetry(mount: MarkdownImageMountHandle) {
        if (disposed || activeMount !== mount || mount.isVisible != true) return
        if (loadState !is MarkdownImageLoadState.Failed || loadableSource == null || !allowed) return
        loadState = MarkdownImageLoadState.Loading(loadState.retainedReady())
        startObserver(forceFresh = true)
    }

    fun dispose() {
        disposed = true
        activeMount = null
        cancelObserver(clearSettled = true)
        loadState = MarkdownImageLoadState.Idle
    }

    private fun cancelObserver(clearSettled: Boolean) {
        val previous = observerJob
        observerJob = null
        if (clearSettled) {
            settled = false
        }
        previous?.cancel()
    }

    private fun isCurrentObserver(job: Job): Boolean =
        !disposed && observerJob === job && job.isActive

    private fun ensureObserving() {
        if (loadableSource == null || !allowed) return
        if (observerJob?.isActive == true || settled) return
        if (!loadState.canStartLoad()) return
        startObserver(forceFresh = false)
    }

    private fun startObserver(forceFresh: Boolean) {
        val currentSource = loadableSource ?: return
        val file = currentSource as? MarkdownImage.Source.EnvironmentFile
        val refreshVisibleImages = file != null && environment?.refreshVisibleImages == true
        cancelObserver(clearSettled = true)
        val launched = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext.job
            runMarkdownImageObserver(
                isEnvironmentFile = file != null,
                refreshVisibleImages = refreshVisibleImages,
                initialState = loadState,
                forceFreshInitial = forceFresh,
                readEnvironment = { condition ->
                    val env = checkNotNull(environment)
                    env.read(checkNotNull(file).location, condition)
                },
                loadNonEnvironment = {
                    loadMarkdownBitmap(currentSource, recorded)
                },
                onState = { next ->
                    if (isCurrentObserver(self)) {
                        loadState = next
                    }
                },
                onBitmapReady = { loaded ->
                    if (isCurrentObserver(self)) {
                        val ratio = loaded.width.toFloat() / loaded.height
                        if (aspectRatio != ratio) activeMount?.onBeforeResize?.invoke()
                        aspectRatio = ratio
                    }
                },
            )
        }
        observerJob = launched
        launched.invokeOnCompletion { cause ->
            if (observerJob === launched) {
                observerJob = null
                settled = !disposed && cause == null
            }
        }
        launched.start()
    }
}

internal fun pureLinkedImage(node: ASTNode, source: String): ASTNode? {
    val container = when (node.type) {
        MarkdownElementTypes.INLINE_LINK,
        MarkdownElementTypes.FULL_REFERENCE_LINK ->
            node.findChildOfType(MarkdownElementTypes.LINK_TEXT)
        MarkdownElementTypes.SHORT_REFERENCE_LINK ->
            node.findChildOfType(MarkdownElementTypes.LINK_TEXT)
                ?: node.findChildOfType(MarkdownElementTypes.LINK_LABEL)
        else -> null
    } ?: return null
    val children = container.children
    val start = if (children.firstOrNull()?.type == MarkdownTokenTypes.LBRACKET) 1 else 0
    val end = if (children.lastOrNull()?.type == MarkdownTokenTypes.RBRACKET && children.size > start) {
        children.lastIndex
    } else {
        children.size
    }
    var image: ASTNode? = null
    for (i in start until end) {
        val child = children[i]
        if (child.type == MarkdownElementTypes.IMAGE) {
            if (image != null) return null
            image = child
        } else if (child.getTextInNode(source).isNotBlank()) {
            return null
        }
    }
    return image
}

internal fun resolveOuterLinkNavigationTarget(
    linkNode: ASTNode,
    source: String,
    linkDefinitions: Map<String, String>,
    imageEnvironment: MarkdownImageEnvironment?,
): MarkdownImage.NavigationTarget? {
    val rawDestination = when (linkNode.type) {
        MarkdownElementTypes.INLINE_LINK ->
            (linkNode.findChildOfType(MarkdownElementTypes.LINK_DESTINATION)
                ?: linkNode.findChildOfType(MarkdownElementTypes.AUTOLINK))
                ?.getUnescapedTextInNode(source)
                ?.removeSurrounding("<", ">")
        MarkdownElementTypes.FULL_REFERENCE_LINK,
        MarkdownElementTypes.SHORT_REFERENCE_LINK -> {
            val rawLabel = linkNode.findChildOfType(MarkdownElementTypes.LINK_LABEL)?.getTextInNode(source)
            val key = rawLabel?.let(::normalizeReferenceLinkLabel)?.takeIf(String::isNotEmpty)
            key?.let { linkDefinitions[it] }
        }
        else -> null
    }?.trim()?.takeIf(String::isNotEmpty) ?: return null

    return if (isSafeAssistantMarkdownUrl(rawDestination)) {
        MarkdownImage.NavigationTarget.ExternalUrl(rawDestination)
    } else {
        imageEnvironment?.resolve?.invoke(rawDestination)?.let {
            MarkdownImage.NavigationTarget.EnvironmentFile(it)
        }
    }
}

internal fun ASTNode.assistantMarkdownImage(
    content: String,
    links: ReferenceLinkHandler,
    imageEnvironment: MarkdownImageEnvironment?,
    recorded: MarkdownRecordedImages?,
    navigationTarget: MarkdownImage.NavigationTarget? = null,
): MarkdownImage {
    val target = resolveImageLink(content, links)?.removeSurrounding("<", ">")
    val isHttpsTarget: Boolean
    val passesHttpsPrefilter: Boolean
    if (target != null && target.trimStart().startsWith("https://", ignoreCase = true)) {
        isHttpsTarget = true
        passesHttpsPrefilter = isSafeAssistantMarkdownUrl(target)
    } else {
        isHttpsTarget = false
        passesHttpsPrefilter = false
    }
    val source = when {
        target == null -> null
        target.startsWith("kodex-media:") -> recorded?.let { target.recordedImageReference() }
        target.startsWith("data:", ignoreCase = true) -> target.takeIf { it.recordedImageHeader() != null }
            ?.let { MarkdownImage.Source.Embedded(it) }
        isHttpsTarget -> if (passesHttpsPrefilter && parseAnonymousHttpsImageUrl(target) != null) {
            MarkdownImage.Source.Https(target)
        } else {
            null
        }
        else -> imageEnvironment?.resolve?.invoke(target)?.let { MarkdownImage.Source.EnvironmentFile(it) }
    }
    val label = resolveImageAlt(content)?.takeIf { it.isNotBlank() }
        ?: when (source) {
            is MarkdownImage.Source.EnvironmentFile -> environmentFileName(source.location.path)
            is MarkdownImage.Source.Https -> environmentFileName(source.url.substringBefore('#').substringBefore('?'))
            is MarkdownImage.Source.Recorded, is MarkdownImage.Source.Embedded -> "Image"
            null -> when {
                target == null || target.startsWith("data:", ignoreCase = true) -> "Image"
                isHttpsTarget -> if (passesHttpsPrefilter) rejectedHttpsFallbackLabel(target) else "Image"
                else -> target.substringBefore('#').substringBefore('?')
                    .let(::environmentFileName).takeIf { it.isNotBlank() } ?: "Image"
            }
        }
    return MarkdownImage(
        id = "kodex-image-$startOffset",
        label = label,
        source = source,
        navigationTarget = navigationTarget,
        startOffset = startOffset,
    )
}

private fun rejectedHttpsFallbackLabel(target: String): String =
    target.substringBefore('#')
        .substringBefore('?')
        .substringAfter("://", missingDelimiterValue = "")
        .substringAfter('/', missingDelimiterValue = "")
        .trimEnd('/')
        .substringAfterLast('/')
        .takeIf(String::isNotBlank)
        ?: "Image"

private fun String.recordedImageReference(): MarkdownImage.Source.Recorded? {
    val record = removePrefix("kodex-media:")
    // Full commit index plus optional zero-based content index: never a file name.
    val index = record.substringBefore('/').takeIf { it.all { ch -> ch in '0'..'9' } }
        ?.toLongOrNull()?.takeIf { it > 0L } ?: return null
    val attachment = if ('/' in record) record.substringAfter('/').nonNegativeIndex() ?: return null else null
    return MarkdownImage.Source.Recorded(index, attachment)
}

private fun String.nonNegativeIndex(): Int? =
    takeIf { it.isNotEmpty() && it.all { ch -> ch in '0'..'9' } }?.toIntOrNull()

/**
 * @param frame `null` when Raw mode is active or parsing failed.
 * @param imageEnvironment `null` when no file reader environment is provided in this scope.
 * @param recorded `null` when no recorded image provider is available in this scope.
 */
internal fun projectMarkdownImages(
    frame: AssistantMarkdownFrame?,
    imageEnvironment: MarkdownImageEnvironment?,
    recorded: MarkdownRecordedImages?,
): MarkdownImageProjection {
    if (frame == null || frame.imageCandidates.isEmpty()) return EmptyMarkdownImageProjection
    val images = LinkedHashMap<ASTNode, MarkdownImage>(frame.imageCandidates.size)
    val activeKeys = LinkedHashSet<MarkdownImageOccurrenceKey>()
    var groups: MutableList<MarkdownImageReferenceLabelGroup>? = null
    var pendingLabelStart: Int? = null
    var pendingKeys: MutableList<MarkdownImageOccurrenceKey>? = null

    fun flushPendingGroup() {
        val labelStart = pendingLabelStart ?: return
        val keys = pendingKeys ?: return
        val target = groups ?: mutableListOf<MarkdownImageReferenceLabelGroup>().also { groups = it }
        target.add(MarkdownImageReferenceLabelGroup(labelStart, keys))
        pendingLabelStart = null
        pendingKeys = null
    }

    for (candidate in frame.imageCandidates) {
        val wrapper = candidate.wrapper
        val navigationTarget = wrapper?.let {
            resolveOuterLinkNavigationTarget(
                linkNode = it,
                source = frame.source,
                linkDefinitions = frame.linkDefinitions,
                imageEnvironment = imageEnvironment,
            )
        }
        val image = candidate.image.assistantMarkdownImage(
            content = frame.source,
            links = frame.markdownState.referenceLinkHandler,
            imageEnvironment = imageEnvironment,
            recorded = recorded,
            navigationTarget = navigationTarget,
        )
        images[wrapper ?: candidate.image] = image
        val occurrenceKey = markdownImageOccurrenceKey(image, imageEnvironment, recorded) ?: continue
        activeKeys.add(occurrenceKey)
        val labelStart = candidate.referenceLabelStartOffset
        if (labelStart == null) {
            flushPendingGroup()
            continue
        }
        if (pendingLabelStart != labelStart) {
            flushPendingGroup()
            pendingLabelStart = labelStart
            pendingKeys = mutableListOf(occurrenceKey)
        } else {
            pendingKeys!!.add(occurrenceKey)
        }
    }
    flushPendingGroup()
    return MarkdownImageProjection(images, activeKeys, groups.orEmpty())
}

internal enum class MarkdownImagePrimaryKind {
    LoadExternalImage,
    Enlarge,
    OpenExternalImage,
    OpenFilePreview,
}

/**
 * @param source null when the image has no resolved source.
 * @return null when the image has no primary action.
 */
private fun markdownImagePrimaryKind(
    source: MarkdownImage.Source?,
    allowed: Boolean,
    hasBitmap: Boolean,
    hasFailed: Boolean,
    hasEnlargeProvider: Boolean,
    hasImageEnvironment: Boolean,
    hasSlot: Boolean,
): MarkdownImagePrimaryKind? {
    val remote = source as? MarkdownImage.Source.Https
    val file = source as? MarkdownImage.Source.EnvironmentFile
    // Authorization precedes bitmap availability so AwaitingConsent never bypasses consent.
    if (remote != null && !allowed) {
        return if (hasSlot) MarkdownImagePrimaryKind.LoadExternalImage else null
    }
    return when {
        hasBitmap && hasEnlargeProvider -> MarkdownImagePrimaryKind.Enlarge
        remote != null && (hasBitmap || hasFailed) -> MarkdownImagePrimaryKind.OpenExternalImage
        file != null && hasImageEnvironment -> MarkdownImagePrimaryKind.OpenFilePreview
        else -> null
    }
}

/**
 * @param primary null when the image has no primary action.
 */
private inline fun forEachMarkdownImageTarget(
    image: MarkdownImage,
    primary: MarkdownImagePrimaryKind?,
    hasImageEnvironment: Boolean,
    onFile: (label: String, location: EnvironmentFileLocation) -> Unit,
    onUrl: (label: String, url: String) -> Unit,
) {
    val file = image.source as? MarkdownImage.Source.EnvironmentFile
    val remote = image.source as? MarkdownImage.Source.Https
    val sourceFile = if (hasImageEnvironment) file?.location else null
    val sourceUrl = when (primary) {
        MarkdownImagePrimaryKind.Enlarge,
        MarkdownImagePrimaryKind.OpenExternalImage -> remote?.url
        MarkdownImagePrimaryKind.LoadExternalImage,
        MarkdownImagePrimaryKind.OpenFilePreview,
        null -> null
    }
    if (primary == MarkdownImagePrimaryKind.Enlarge) {
        when {
            sourceFile != null -> onFile("Open file preview", sourceFile)
            sourceUrl != null -> onUrl("Open external image", sourceUrl)
        }
    }
    when (val target = image.navigationTarget) {
        is MarkdownImage.NavigationTarget.ExternalUrl -> {
            if (sourceUrl == null || (sourceUrl != target.url && !sameBrowserUrl(sourceUrl, target.url))) {
                onUrl("Open link", target.url)
            }
        }
        is MarkdownImage.NavigationTarget.EnvironmentFile -> {
            if (hasImageEnvironment && sourceFile != target.location) {
                onFile("Open link", target.location)
            }
        }
        null -> Unit
    }
}

/**
 * @property onClick `null` when this action stays listed in its slot but is currently disabled.
 */
private data class MarkdownImageAction(
    val label: String,
    val waitForMenuExit: Boolean = false,
    val onClick: ((FocusRequester) -> Unit)?,
)

private fun secondaryActionsCollapseThreshold(actionCount: Int): Dp = when {
    actionCount >= 3 -> 340.dp
    actionCount == 2 -> 260.dp
    else -> 160.dp
}

private val InlineOverlayMenuThreshold = 52.dp

@Composable
private fun ImageActionsMenuButton(
    actions: List<MarkdownImageAction>,
    modifier: Modifier = Modifier,
) {
    if (actions.isEmpty()) return
    val firstEnabledIndex = actions.indexOfFirst { it.onClick != null }
    val menuEnabled = firstEnabledIndex >= 0
    var expanded by remember(menuEnabled) { mutableStateOf(false) }
    var restoreFocus by remember(menuEnabled) { mutableStateOf(false) }
    val triggerFocus = remember { FocusRequester() }
    val scene = LocalSceneFocusScope.current
    val scope = rememberCoroutineScope()
    var pendingHandoff by remember { mutableStateOf<Job?>(null) }
    val latestActions by rememberUpdatedState(actions)
    val shape = RoundedCornerShape(6.dp)
    val colors = MaterialTheme.colorScheme
    DisposableEffect(Unit) {
        onDispose { pendingHandoff?.cancel() }
    }
    LaunchedEffect(restoreFocus, expanded) {
        if (restoreFocus && !expanded) {
            if (scene != null) {
                snapshotFlow { scene.isTop }.first { it }
            }
            withFrameNanos { }
            restoreFocus = false
            if (scene == null || !scene.hasFocus) {
                try { triggerFocus.requestFocus() } catch (_: IllegalStateException) { }
            }
        }
    }
    Box(modifier) {
        Box(
            Modifier
                .focusRequester(triggerFocus)
                .defaultMinSize(minWidth = 24.dp, minHeight = 24.dp)
                .clip(shape)
                .kodexFocusRing(shape, menuEnabled)
                .semantics { contentDescription = "Image actions" }
                .clickable(enabled = menuEnabled, role = Role.Button, onClickLabel = "Image actions") {
                    if (menuEnabled) {
                        pendingHandoff?.cancel()
                        pendingHandoff = null
                        restoreFocus = false
                        expanded = true
                    }
                }
                .padding(horizontal = 6.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "…",
                style = MaterialTheme.typography.labelSmall,
                color = if (menuEnabled) colors.onSurfaceVariant else colors.onSurface.copy(alpha = 0.38f),
                maxLines = 1,
                softWrap = false,
            )
        }
        EditorDropdownMenu(
            expanded = expanded,
            onDismissRequest = {
                if (expanded) {
                    expanded = false
                    restoreFocus = true
                }
            },
            modifier = Modifier.onPreviewKeyEvent { event ->
                if (expanded && event.type == KeyEventType.KeyDown && event.key == Key.Escape &&
                    !event.isShiftPressed && !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed
                ) {
                    expanded = false
                    restoreFocus = true
                    true
                } else {
                    false
                }
            },
        ) {
            val menuScene = LocalSceneFocusScope.current
            actions.forEachIndexed { index, action ->
                key(action.label) {
                    val actionClick = action.onClick
                    val first = expanded && index == firstEnabledIndex
                    val auto = remember(first) { first && menuScene?.hasFocus != true }
                    CompactChoiceMenuItem(
                        label = action.label,
                        selected = false,
                        enabled = expanded && actionClick != null,
                        modifier = if (first && !auto) Modifier.sceneFocusAnchor() else Modifier,
                        autoFocus = auto,
                        onClick = {
                            if (expanded && actionClick != null) {
                                val targetLabel = action.label
                                val waitForMenuExit = action.waitForMenuExit
                                val liveClick = latestActions.firstOrNull {
                                    it.label == targetLabel && it.waitForMenuExit == waitForMenuExit
                                }?.onClick ?: return@CompactChoiceMenuItem
                                expanded = false
                                restoreFocus = false
                                pendingHandoff?.cancel()
                                if (waitForMenuExit && scene != null) {
                                    pendingHandoff = scope.launch {
                                        snapshotFlow { scene.isTop }.first { it }
                                        val liveAction = latestActions.firstOrNull {
                                            it.label == targetLabel && it.waitForMenuExit
                                        }
                                        liveAction?.onClick?.invoke(triggerFocus)
                                    }
                                } else {
                                    pendingHandoff = null
                                    liveClick(triggerFocus)
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

/**
 * @param picture null when no retained bitmap is available and placeholder text should be shown.
 */
@Composable
private fun MarkdownImageContent(
    picture: ImageBitmap?,
    label: String,
    statusText: String,
    isFailure: Boolean,
) {
    if (picture != null) {
        Image(picture, label, Modifier.fillMaxSize(), contentScale = ContentScale.Inside)
    } else {
        Text(
            "$label\n$statusText",
            style = MaterialTheme.typography.bodySmall,
            color = if (isFailure) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * @param retainedFailure null when no failure reason should be shown alongside a retained bitmap.
 */
@Composable
private fun MarkdownImageSecondaryRow(
    actions: List<MarkdownImageAction>,
    surfaceFocus: FocusRequester,
    retainedFailure: String?,
    useOverflowMenu: Boolean,
    modifier: Modifier,
    menuModifier: Modifier = Modifier,
) {
    Row(
        modifier.padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (useOverflowMenu) 4.dp else 8.dp),
    ) {
        if (retainedFailure != null) {
            Text(
                retainedFailure,
                Modifier.weight(1f, fill = false),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                maxLines = if (useOverflowMenu) 1 else 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (useOverflowMenu) {
            ImageActionsMenuButton(actions, menuModifier)
        } else {
            actions.forEach { action ->
                val actionClick = action.onClick
                CompactTextButton(
                    onClick = { actionClick?.invoke(surfaceFocus) },
                    enabled = actionClick != null,
                ) {
                    Text(action.label, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
internal fun AssistantMarkdownImage(
    image: MarkdownImage,
    inline: Boolean,
    tableCellWidthPx: Int? = null,
) {
    val imageEnvironment = LocalMarkdownImageEnvironment.current
    val recorded = LocalMarkdownRecordedImages.current
    val uriHandler = LocalUriHandler.current
    val viewport = LocalMarkdownViewport.current
    val store = LocalMarkdownImageStateStore.current
    val enlargeImage = LocalEnlargeImage.current
    val density = LocalDensity.current
    val source = image.source
    val remote = source as? MarkdownImage.Source.Https
    val file = source as? MarkdownImage.Source.EnvironmentFile
    val sourceKey = markdownImageSourceKey(source, imageEnvironment, recorded)
    val occurrenceKey = if (store != null) markdownImageOccurrenceKey(image, imageEnvironment, recorded) else null

    key(occurrenceKey ?: sourceKey) {
        val currentImageEnvironment by rememberUpdatedState(imageEnvironment)
        val currentEnlargeImage by rememberUpdatedState(enlargeImage)
        val surfaceFocus = remember { FocusRequester() }
        val localScope = if (occurrenceKey == null && sourceKey != null) rememberCoroutineScope() else null
        val slot = when {
            sourceKey == null -> null
            occurrenceKey != null -> store!!.slotFor(occurrenceKey, initialAllowed = remote == null)
            else -> remember(sourceKey, localScope) {
                MarkdownImageSlot(checkNotNull(localScope), initialAllowed = remote == null)
            }
        }
        if (slot != null && occurrenceKey == null) {
            DisposableEffect(slot) {
                onDispose { slot.dispose() }
            }
        }
        val mount = remember(slot, viewport) { MarkdownImageMountHandle() }
        val position = if (viewport != null) remember(viewport) { MarkdownDiagramPosition() } else null
        if (viewport != null && position != null) {
            DisposableEffect(viewport, position) { onDispose { viewport.remove(position) } }
        }
        if (slot != null) {
            DisposableEffect(slot, mount) {
                slot.attach(mount)
                onDispose { slot.detach(mount) }
            }
        }
        val canLoadSource = when (source) {
            is MarkdownImage.Source.EnvironmentFile -> imageEnvironment != null
            is MarkdownImage.Source.Recorded -> recorded != null
            is MarkdownImage.Source.Embedded, is MarkdownImage.Source.Https -> true
            null -> false
        }
        val loadableSource = source.takeIf { canLoadSource }
        if (slot != null) {
            SideEffect {
                slot.updateInputs(
                    mount = mount,
                    loadableSource = loadableSource,
                    environment = imageEnvironment,
                    recorded = recorded,
                    onBeforeResize = if (viewport != null && position != null) ({ viewport.beforeResize(position) }) else null,
                )
                slot.onVisibilityUpdated(mount)
            }
        }
        val allowed = slot?.allowed ?: (remote == null)
        val loadState = slot?.loadState ?: MarkdownImageLoadState.Idle
        val aspectRatio = slot?.aspectRatio
        val isSurfaceVisible = slot != null && mount.isVisible == true
        val picture = loadState.retainedReady()?.bitmap
        val failed = loadState as? MarkdownImageLoadState.Failed
        val retainedFailure = if (picture != null) failed?.reason else null

        val primary = markdownImagePrimaryKind(
            source = source,
            allowed = allowed,
            hasBitmap = picture != null,
            hasFailed = failed != null,
            hasEnlargeProvider = enlargeImage != null,
            hasImageEnvironment = imageEnvironment != null,
            hasSlot = slot != null,
        )
        val canEnlarge = primary == MarkdownImagePrimaryKind.Enlarge

        val invokeEnlarge: (FocusRequester) -> Unit = { requester ->
            val currentEnlarge = currentEnlargeImage
            val currentEnv = currentImageEnvironment
            val currentAllowed = slot?.allowed ?: (remote == null)
            val currentLoad = slot?.loadState ?: MarkdownImageLoadState.Idle
            val currentBitmap = currentLoad.retainedReady()?.bitmap
            val livePrimary = markdownImagePrimaryKind(
                source = source,
                allowed = currentAllowed,
                hasBitmap = currentBitmap != null,
                hasFailed = currentLoad is MarkdownImageLoadState.Failed,
                hasEnlargeProvider = currentEnlarge != null,
                hasImageEnvironment = currentEnv != null,
                hasSlot = slot != null,
            )
            if (livePrimary == MarkdownImagePrimaryKind.Enlarge && currentEnlarge != null && currentBitmap != null) {
                val viewerActions: List<EnlargedImageAction> = buildList {
                    forEachMarkdownImageTarget(
                        image = image,
                        primary = livePrimary,
                        hasImageEnvironment = currentEnv != null,
                        onFile = { label, location ->
                            add(
                                EnlargedImageAction.OpenFile(
                                    label = label,
                                    location = location,
                                    htmlBundleRoot = currentEnv?.htmlBundleRootFor?.invoke(location),
                                ),
                            )
                        },
                        onUrl = { label, url ->
                            add(EnlargedImageAction.OpenExternalUrl(label = label, url = url))
                        },
                    )
                }
                currentEnlarge(currentBitmap, image.label, viewerActions, requester)
            }
        }

        val primaryAction: (() -> Unit)? = when (primary) {
            MarkdownImagePrimaryKind.LoadExternalImage -> slot?.let { s -> { s.allow() } }
            MarkdownImagePrimaryKind.Enlarge -> ({ invokeEnlarge(surfaceFocus) })
            MarkdownImagePrimaryKind.OpenExternalImage -> remote?.let { r -> { uriHandler.openUri(r.url) } }
            MarkdownImagePrimaryKind.OpenFilePreview -> file?.let { f -> { currentImageEnvironment?.open?.invoke(f.location) } }
            null -> null
        }
        val primaryActionLabel: String? = when (primary) {
            MarkdownImagePrimaryKind.LoadExternalImage -> "Load external image"
            MarkdownImagePrimaryKind.Enlarge -> "Enlarge"
            MarkdownImagePrimaryKind.OpenExternalImage -> "Open external image"
            MarkdownImagePrimaryKind.OpenFilePreview -> "Open file preview"
            null -> null
        }

        val retryAction = if (failed != null && source != null && canLoadSource && allowed) {
            slot?.let { retrySlot ->
                MarkdownImageAction(
                    label = "Retry",
                    onClick = if (isSurfaceVisible) ({ retrySlot.triggerRetry(mount) }) else null,
                )
            }
        } else {
            null
        }
        val secondaryActions = buildList {
            if (!canEnlarge) {
                retryAction?.let { add(it) }
            }
            forEachMarkdownImageTarget(
                image = image,
                primary = primary,
                hasImageEnvironment = imageEnvironment != null,
                onFile = { label, location ->
                    add(MarkdownImageAction(label) { currentImageEnvironment?.open?.invoke(location) })
                },
                onUrl = { label, url ->
                    add(MarkdownImageAction(label) { uriHandler.openUri(url) })
                },
            )
            if (canEnlarge) {
                retryAction?.let { add(it) }
            }
        }

        val interact = if (primaryAction == null) Modifier else Modifier
            .focusRequester(surfaceFocus)
            .kodexFocusRing(MaterialTheme.shapes.extraSmall)
            .clickable(role = Role.Button, onClickLabel = primaryActionLabel, onClick = primaryAction)
        val statusText = when {
            failed != null -> failed.reason
            remote != null && !allowed -> "Load external image"
            source == null || !canLoadSource -> "Image unavailable"
            else -> "Loading image…"
        }
        val trackVisibility = Modifier.onGloballyPositioned { coordinates ->
            if (viewport != null && position != null) {
                viewport.position(position, coordinates)
            }
            if (slot != null) {
                mount.isVisible = !coordinates.boundsInWindow().isEmpty
                slot.onVisibilityUpdated(mount)
            }
        }
        DisableSelection {
            if (inline) {
                var inlineWidthPx by remember { mutableIntStateOf(0) }
                val inlineOverlayMenu = inlineWidthPx > 0 && with(density) { inlineWidthPx.toDp() } < InlineOverlayMenuThreshold
                val inlineMenuActions = if (inlineOverlayMenu && canEnlarge) {
                    buildList {
                        add(MarkdownImageAction("Enlarge", waitForMenuExit = true, onClick = invokeEnlarge))
                        addAll(secondaryActions)
                    }
                } else {
                    secondaryActions
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .onSizeChanged { inlineWidthPx = it.width }
                        .then(trackVisibility),
                ) {
                    if (inlineOverlayMenu) {
                        Box(
                            Modifier.fillMaxSize().then(interact),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            MarkdownImageContent(picture, image.label, statusText, failed != null)
                        }
                        if (inlineMenuActions.isNotEmpty()) {
                            ImageActionsMenuButton(inlineMenuActions, Modifier.align(Alignment.CenterEnd))
                        }
                    } else {
                        Row(
                            Modifier.fillMaxSize(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Box(
                                Modifier.weight(1f).fillMaxHeight().then(interact),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                MarkdownImageContent(picture, image.label, statusText, failed != null)
                            }
                            if (inlineMenuActions.isNotEmpty()) {
                                ImageActionsMenuButton(inlineMenuActions)
                            }
                        }
                    }
                }
            } else if (tableCellWidthPx != null) {
                val boxSize = if (tableCellWidthPx > 0) {
                    computeTablePureImageBoxSize(with(density) { tableCellWidthPx.toDp() }, aspectRatio)
                } else {
                    null
                }
                val containerModifier = if (boxSize != null) {
                    Modifier.widthIn(max = boxSize.maxWidth).fillMaxWidth()
                } else {
                    Modifier.fillMaxWidth()
                }
                val surfaceModifier = if (boxSize != null) {
                    Modifier.size(boxSize.width, boxSize.height)
                } else {
                    Modifier.fillMaxWidth().height(32.dp)
                }
                Column(containerModifier) {
                    Box(
                        surfaceModifier.then(trackVisibility).then(interact),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        MarkdownImageContent(picture, image.label, statusText, failed != null)
                    }
                    if (secondaryActions.isNotEmpty()) {
                        val collapseThreshold = secondaryActionsCollapseThreshold(secondaryActions.size)
                        val useOverflowMenu = boxSize == null || boxSize.maxWidth < collapseThreshold
                        MarkdownImageSecondaryRow(
                            actions = secondaryActions,
                            surfaceFocus = surfaceFocus,
                            retainedFailure = retainedFailure,
                            useOverflowMenu = useOverflowMenu,
                            modifier = containerModifier,
                            menuModifier = if (boxSize != null) Modifier.widthIn(max = boxSize.maxWidth) else Modifier,
                        )
                    }
                }
            } else {
                var measuredWidthPx by remember { mutableIntStateOf(0) }
                val ratio = aspectRatio
                val reserve = Modifier
                    .sizeIn(maxWidth = 640.dp, minHeight = 52.dp, maxHeight = 420.dp)
                    .fillMaxWidth()
                    .layout { measurable, constraints ->
                        val h = if (ratio != null && ratio.isFinite() && ratio > 0f) {
                            (constraints.maxWidth / ratio).coerceIn(
                                constraints.minHeight.toFloat(),
                                constraints.maxHeight.toFloat(),
                            ).roundToInt()
                        } else {
                            constraints.minHeight
                        }
                        val placeable = measurable.measure(
                            constraints.copy(minHeight = h, maxHeight = h),
                        )
                        layout(placeable.width, placeable.height) {
                            placeable.placeRelative(0, 0)
                        }
                    }
                Column(Modifier.fillMaxWidth().onSizeChanged { measuredWidthPx = it.width }) {
                    Box(
                        reserve.then(trackVisibility).then(interact),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        MarkdownImageContent(picture, image.label, statusText, failed != null)
                    }
                    if (secondaryActions.isNotEmpty()) {
                        val availableDp = if (measuredWidthPx > 0) with(density) { measuredWidthPx.toDp() } else null
                        val collapseThreshold = secondaryActionsCollapseThreshold(secondaryActions.size)
                        val useOverflowMenu = availableDp != null && availableDp < collapseThreshold
                        MarkdownImageSecondaryRow(
                            actions = secondaryActions,
                            surfaceFocus = surfaceFocus,
                            retainedFailure = retainedFailure,
                            useOverflowMenu = useOverflowMenu,
                            modifier = Modifier.widthIn(max = 640.dp).fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}

private suspend fun loadMarkdownBitmap(
    source: MarkdownImage.Source,
    recorded: MarkdownRecordedImages?,
): ImageBitmap =
    when (source) {
        is MarkdownImage.Source.EnvironmentFile -> error("Expected a recorded, embedded or external image.")
        is MarkdownImage.Source.Recorded -> {
            val history = checkNotNull(recorded)
            val data = history.read(history.generation, source.index, source.attachmentIndex)
                ?: error("Recorded image unavailable.")
            decodeRecordedImage(data)
        }
        is MarkdownImage.Source.Embedded -> decodeRecordedImage(source.dataUrl)
        is MarkdownImage.Source.Https -> decodeBoundedImage(readExternalImage(source.url))
    }.requireDisplayable()

internal fun ImageBitmap.requireDisplayable(): ImageBitmap = apply {
    check(width > 0 && height > 0) { "The image could not be displayed." }
}

private const val InlineImageMaxBytes = 4 * 1024 * 1024
private const val InlineImageMaxSide = 4096

// A recorded URL is data, not permission to follow an arbitrary URL from history.
private fun String.recordedImageHeader(): String? = when {
    startsWith("data:image/png;base64,", ignoreCase = true) -> "image/png"
    startsWith("data:image/jpeg;base64,", ignoreCase = true) -> "image/jpeg"
    startsWith("data:image/gif;base64,", ignoreCase = true) -> "image/gif"
    else -> null
}

private fun decodeRecordedImage(data: String): ImageBitmap {
    val mime = data.recordedImageHeader() ?: error("No stored raster image is available.")
    val start = data.indexOf(',') + 1
    require(data.length - start <= (InlineImageMaxBytes + 2) / 3 * 4) { "Image exceeds the preview size limit." }
    return decodeBoundedImage(Base64.decode(data, startIndex = start), mime)
}

private fun decodeBoundedImage(bytes: ByteArray, expectedMime: String? = null): ImageBitmap {
    require(bytes.size <= InlineImageMaxBytes) { "Image exceeds the preview size limit." }
    val info = bytes.detectImageInfo() ?: error("Image type is not supported.")
    require(expectedMime == null || expectedMime == info.mimeType.mime) { "Image signature does not match its type." }
    val (width, height) = info.dimensions
    require(width <= InlineImageMaxSide && height <= InlineImageMaxSide) { "Image exceeds the preview size limit." }
    return bytes.decodeToImageBitmap()
}

private suspend fun readExternalImage(url: String): ByteArray {
    val abort = BrowserAbortController()
    try {
        val parsedUrl = parseAnonymousHttpsImageUrl(url) ?: error("Invalid image URL")
        val response = browserFetch(
            parsedUrl,
            jsObj { init ->
                init.mode = "cors"
                init.credentials = "omit"
                init.referrerPolicy = "no-referrer"
                init.redirect = "error"
                init.signal = abort.signal
            },
        ).await<Response>()
        coroutineContext.ensureActive()
        val declaredLen = response.headers.get("Content-Length")?.trim()?.toDoubleOrNull()
        val body = response.body?.unsafeCast<ReadableStreamExt>()
        if (!response.ok || body == null || (declaredLen != null && declaredLen.isFinite() && declaredLen > InlineImageMaxBytes.toDouble())) {
            error("Image unavailable")
        }
        val reader = body.getReader()
        val chunks = mutableListOf<Uint8Array>()
        var total = 0
        try {
            while (true) {
                val step = reader.read().await<ReadableStreamReadResultExt>()
                if (step.done) break
                val value = step.value as? Uint8Array ?: error("Image unavailable")
                val length = value.byteLength
                if (length > InlineImageMaxBytes - total) error("Image is too large")
                total += length
                chunks.add(value)
            }
        } finally {
            reader.releaseLock()
        }
        coroutineContext.ensureActive()
        val bytes = ByteArray(total)
        var offset = 0
        for (chunk in chunks) {
            val length = chunk.byteLength
            if (length > 0) copyBrowserBytes(chunk, 0, bytes, offset, length)
            offset += length
        }
        check(offset == total) { "External image length mismatch." }
        return bytes
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        error("External image unavailable. Open the original link to view it.")
    } finally {
        abort.abort()
    }
}

private external interface ReadableStreamExt : JsAny {
    fun getReader(): ReadableStreamReaderExt
}

private external interface ReadableStreamReaderExt : JsAny {
    fun read(): Promise<ReadableStreamReadResultExt>
    fun releaseLock()
}

private external interface ReadableStreamReadResultExt : JsAny {
    val done: Boolean
    val value: JsAny?
}

/**
 * @return canonical `https:` URL eligible for anonymous fetching, or `null` if [target] cannot be fetched anonymously.
 */
private fun parseAnonymousHttpsImageUrl(target: String): String? = try {
    val parsed = URL(target)
    if (parsed.protocol == "https:" && parsed.username.isEmpty() && parsed.password.isEmpty()) parsed.href else null
} catch (_: Throwable) {
    null
}

private fun sameBrowserUrl(source: String, target: String): Boolean = try {
    URL(source).href == URL(target).href
} catch (_: Throwable) {
    false
}
