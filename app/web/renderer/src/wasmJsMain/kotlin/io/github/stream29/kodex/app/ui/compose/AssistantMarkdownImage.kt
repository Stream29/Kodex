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
import io.github.stream29.kodex.app.application.contract.EnvironmentFileConflictReason
import io.github.stream29.kodex.app.application.contract.EnvironmentFileKind
import io.github.stream29.kodex.app.application.contract.EnvironmentFileLocation
import io.github.stream29.kodex.app.application.contract.EnvironmentFilePayload
import io.github.stream29.kodex.app.application.contract.EnvironmentFileRead
import io.github.stream29.kodex.app.application.contract.EnvironmentFileUnavailableException
import io.github.stream29.kodex.app.application.contract.FileReadCondition
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.utils.images.detectImageInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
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
import kotlin.math.floor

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

internal data class MarkdownImageTiming(
    val requestTimeoutMs: Long = 20_000L,
    val pollIntervalMs: Long = 3_000L,
    val transientBackoffMs: List<Long> = listOf(3_000L, 6_000L, 12_000L),
    val initialNotFoundBackoffMs: List<Long> = listOf(3_000L, 6_000L),
)

internal val LocalMarkdownImageTiming = compositionLocalOf { MarkdownImageTiming() }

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
    initialPrevious: MarkdownImageLoadState.Ready?,
    forceFreshInitial: Boolean,
    timing: MarkdownImageTiming,
    readEnvironment: suspend (FileReadCondition) -> EnvironmentFileRead,
    loadNonEnvironment: suspend () -> ImageBitmap,
    decodeEnvironmentPayload: (EnvironmentFilePayload) -> ImageBitmap = ::decodeEnvironmentImagePayload,
    onState: (MarkdownImageLoadState) -> Unit,
    onBitmapReady: (ImageBitmap) -> Unit = {},
    sleep: suspend (Long) -> Unit = { delay(it) },
) {
    var currentReady: MarkdownImageLoadState.Ready? = initialPrevious
    var forceFresh = forceFreshInitial
    var transientFailures = 0
    var notFoundFailures = 0
    val observeEnvironment = isEnvironmentFile && refreshVisibleImages

    while (coroutineContext.isActive) {
        val previous = currentReady
        onState(MarkdownImageLoadState.Loading(previous))
        val condition = when {
            !isEnvironmentFile -> FileReadCondition.Once
            !observeEnvironment -> FileReadCondition.Once
            forceFresh || previous == null || previous.version == null -> FileReadCondition.Observe
            else -> FileReadCondition.IfChanged(previous.version)
        }
        forceFresh = false
        val outcome: MarkdownImageLoadState = try {
            withTimeoutOrNull(timing.requestTimeoutMs) {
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
                            val bitmap = decodeEnvironmentPayload(read.payload)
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

        when (outcome) {
            is MarkdownImageLoadState.Ready -> {
                currentReady = outcome
                transientFailures = 0
                notFoundFailures = 0
                onBitmapReady(outcome.bitmap)
                onState(outcome)
                if (!observeEnvironment || outcome.version == null) return
                sleep(timing.pollIntervalMs)
            }
            is MarkdownImageLoadState.Failed -> {
                currentReady = outcome.previous
                when (outcome.retryPolicy) {
                    MarkdownImageRetryPolicy.None -> {
                        onState(outcome)
                        return
                    }
                    MarkdownImageRetryPolicy.TransientBackoff -> {
                        notFoundFailures = 0
                        val delayMs = timing.transientBackoffMs.getOrNull(transientFailures)
                        if (delayMs == null) {
                            onState(outcome.copy(retryPolicy = MarkdownImageRetryPolicy.None))
                            return
                        }
                        transientFailures++
                        onState(outcome)
                        sleep(delayMs)
                    }
                    MarkdownImageRetryPolicy.InitialNotFoundBackoff -> {
                        transientFailures = 0
                        val delayMs = timing.initialNotFoundBackoffMs.getOrNull(notFoundFailures)
                        if (delayMs == null) {
                            onState(outcome.copy(retryPolicy = MarkdownImageRetryPolicy.None))
                            return
                        }
                        notFoundFailures++
                        onState(outcome)
                        sleep(delayMs)
                    }
                }
            }
            MarkdownImageLoadState.Idle, is MarkdownImageLoadState.Loading -> return
        }
    }
}

private data class EnvironmentImageKey(val readerOwner: Any, val location: EnvironmentFileLocation)
private data class RecordedImageKey(val owner: Any, val generation: Long, val index: Long, val attachmentIndex: Int?)
private data class EmbeddedImageKey(val dataUrl: String)
private data class HttpsImageKey(val url: String)

internal fun markdownImageSourceKey(
    source: MarkdownImage.Source?,
    imageEnvironment: MarkdownImageEnvironment?,
    recorded: MarkdownRecordedImages?,
): Any? = when (source) {
    is MarkdownImage.Source.EnvironmentFile ->
        imageEnvironment?.readerOwner?.let { EnvironmentImageKey(it, source.location) } ?: source
    is MarkdownImage.Source.Recorded ->
        recorded?.let { RecordedImageKey(it.owner, it.generation, source.index, source.attachmentIndex) } ?: source
    is MarkdownImage.Source.Embedded -> EmbeddedImageKey(source.dataUrl)
    is MarkdownImage.Source.Https -> HttpsImageKey(source.url)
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

internal val LocalMarkdownImageStateStore = staticCompositionLocalOf<MarkdownImageStateStore?> { null }

internal class MarkdownImageStateStore(private val scope: CoroutineScope) {
    private val slots = mutableMapOf<MarkdownImageOccurrenceKey, MarkdownImageSlot>()

    fun slotFor(key: MarkdownImageOccurrenceKey, initialAllowed: Boolean): MarkdownImageSlot =
        slots.getOrPut(key) { MarkdownImageSlot(scope, initialAllowed) }

    fun retainActive(activeKeys: Set<MarkdownImageOccurrenceKey>) {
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

    fun disposeAll() {
        slots.values.forEach(MarkdownImageSlot::dispose)
        slots.clear()
    }

    internal fun activeKeys(): Set<MarkdownImageOccurrenceKey> = slots.keys.toSet()
    internal fun slotIfPresent(key: MarkdownImageOccurrenceKey): MarkdownImageSlot? = slots[key]
}

internal class MarkdownImageMountHandle {
    var positioned: Boolean = false
    var isVisible: Boolean = false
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
    var aspectRatio by mutableStateOf<Float?>(null)
        private set

    private var activeMount: MarkdownImageMountHandle? = null
    private var observerJob: Job? = null
    private var observerRefresh: Boolean? = null
    private var settledForRefresh: Boolean? = null
    private var disposed = false

    private var source: MarkdownImage.Source? = null
    private var environment: MarkdownImageEnvironment? = null
    private var recorded: MarkdownRecordedImages? = null
    private var timing: MarkdownImageTiming = MarkdownImageTiming()
    private var canLoadSource: Boolean = false
    private var currentRefresh: Boolean = false

    val isObserving: Boolean
        get() = observerJob?.isActive == true

    fun attach(mount: MarkdownImageMountHandle) {
        if (disposed) return
        activeMount = mount
    }

    fun detach(mount: MarkdownImageMountHandle) {
        if (activeMount === mount) {
            activeMount = null
        }
    }

    fun updateInputs(
        mount: MarkdownImageMountHandle,
        source: MarkdownImage.Source?,
        environment: MarkdownImageEnvironment?,
        recorded: MarkdownRecordedImages?,
        timing: MarkdownImageTiming,
        canLoadSource: Boolean,
        refresh: Boolean,
        onBeforeResize: (() -> Unit)?,
    ) {
        if (disposed || activeMount !== mount) return
        this.source = source
        this.environment = environment
        this.recorded = recorded
        this.timing = timing
        this.canLoadSource = canLoadSource
        this.currentRefresh = refresh
        mount.onBeforeResize = onBeforeResize
        if (!canLoadSource || source == null) {
            observerJob?.cancel()
            observerJob = null
            observerRefresh = null
        }
    }

    fun onVisibilityUpdated(mount: MarkdownImageMountHandle, positioned: Boolean, visible: Boolean) {
        if (disposed || activeMount !== mount) return
        mount.positioned = positioned
        mount.isVisible = visible
        if (!positioned) return
        if (visible) {
            ensureObserving()
        } else {
            observerJob?.cancel()
            observerJob = null
            observerRefresh = null
            settledForRefresh = null
            val next = loadState.onOffscreen()
            if (next != loadState) loadState = next
        }
    }

    fun allow() {
        if (disposed || allowed) return
        allowed = true
        settledForRefresh = null
        val mount = activeMount
        if (mount != null && mount.positioned && mount.isVisible) {
            ensureObserving()
        }
    }

    fun triggerRetry() {
        if (disposed || source == null || !canLoadSource || !allowed) return
        loadState = MarkdownImageLoadState.Loading(loadState.retainedReady())
        startObserver(refresh = currentRefresh, forceFresh = true)
    }

    fun dispose() {
        disposed = true
        activeMount = null
        observerJob?.cancel()
        observerJob = null
        observerRefresh = null
        settledForRefresh = null
        loadState = MarkdownImageLoadState.Idle
    }

    private fun ensureObserving() {
        val currentSource = source ?: return
        if (!canLoadSource || !allowed) return
        if (observerJob?.isActive == true) {
            if (observerRefresh == currentRefresh) return
            startObserver(refresh = currentRefresh, forceFresh = false)
            return
        }
        if (settledForRefresh == currentRefresh) return
        if (!loadState.canStartLoad()) return
        if (currentSource is MarkdownImage.Source.EnvironmentFile && environment == null) return
        startObserver(refresh = currentRefresh, forceFresh = false)
    }

    private fun startObserver(refresh: Boolean, forceFresh: Boolean) {
        val currentSource = source ?: return
        val file = currentSource as? MarkdownImage.Source.EnvironmentFile
        observerJob?.cancel()
        observerRefresh = refresh
        settledForRefresh = null
        lateinit var launched: Job
        launched = scope.launch(start = CoroutineStart.LAZY) {
            var completedNormally = false
            try {
                runMarkdownImageObserver(
                    isEnvironmentFile = file != null,
                    refreshVisibleImages = refresh,
                    initialPrevious = loadState.retainedReady(),
                    forceFreshInitial = forceFresh,
                    timing = timing,
                    readEnvironment = { condition ->
                        val env = checkNotNull(environment)
                        env.read(checkNotNull(file).location, condition)
                    },
                    loadNonEnvironment = {
                        loadMarkdownBitmap(currentSource, recorded)
                    },
                    onState = { next ->
                        if (!disposed && observerJob === launched) {
                            loadState = next
                        }
                    },
                    onBitmapReady = { loaded ->
                        if (!disposed && observerJob === launched) {
                            val ratio = loaded.width.toFloat() / loaded.height
                            if (aspectRatio != ratio) activeMount?.onBeforeResize?.invoke()
                            aspectRatio = ratio
                        }
                    },
                )
                completedNormally = true
            } finally {
                if (observerJob === launched) {
                    observerJob = null
                    observerRefresh = null
                    if (completedNormally && !disposed) {
                        settledForRefresh = refresh
                    }
                }
            }
        }
        observerJob = launched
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
    val source = when {
        target == null -> null
        target.startsWith("kodex-media:") -> recorded?.let { target.recordedImageReference() }
        target.startsWith("data:", ignoreCase = true) -> target.takeIf { it.recordedImageHeader() != null }
            ?.let { MarkdownImage.Source.Embedded(it) }
        target.startsWith("https://", ignoreCase = true) && isSafeAssistantMarkdownUrl(target) ->
            MarkdownImage.Source.Https(target)
        else -> imageEnvironment?.resolve?.invoke(target)?.let { MarkdownImage.Source.EnvironmentFile(it) }
    }
    val label = resolveImageAlt(content)?.takeIf { it.isNotBlank() }
        ?: when (source) {
            is MarkdownImage.Source.EnvironmentFile -> environmentFileName(source.location.path)
            is MarkdownImage.Source.Https -> environmentFileName(source.url.substringBefore('#').substringBefore('?'))
            is MarkdownImage.Source.Recorded, is MarkdownImage.Source.Embedded -> "Image"
            null -> target?.takeUnless { it.startsWith("data:", ignoreCase = true) }
                ?.substringBefore('#')?.substringBefore('?')?.let(::environmentFileName)?.takeIf { it.isNotBlank() } ?: "Image"
        }
    return MarkdownImage(
        id = "kodex-image-$startOffset",
        label = label,
        source = source,
        navigationTarget = navigationTarget,
        startOffset = startOffset,
    )
}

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

internal fun markdownImages(
    frame: AssistantMarkdownFrame,
    imageEnvironment: MarkdownImageEnvironment?,
    recorded: MarkdownRecordedImages?,
): Map<ASTNode, MarkdownImage> = buildMap {
    val pending = ArrayDeque<ASTNode>()
    pending.add(frame.markdownState.node)
    while (pending.isNotEmpty()) {
        val node = pending.removeLast()
        val wrapped = pureLinkedImage(node, frame.source)
        if (wrapped != null) {
            val navigationTarget = resolveOuterLinkNavigationTarget(
                linkNode = node,
                source = frame.source,
                linkDefinitions = frame.linkDefinitions,
                imageEnvironment = imageEnvironment,
            )
            put(
                node,
                wrapped.assistantMarkdownImage(
                    content = frame.source,
                    links = frame.markdownState.referenceLinkHandler,
                    imageEnvironment = imageEnvironment,
                    recorded = recorded,
                    navigationTarget = navigationTarget,
                ),
            )
        } else if (node.type == MarkdownElementTypes.IMAGE) {
            put(
                node,
                node.assistantMarkdownImage(
                    content = frame.source,
                    links = frame.markdownState.referenceLinkHandler,
                    imageEnvironment = imageEnvironment,
                    recorded = recorded,
                ),
            )
        } else {
            node.children.asReversed().forEach(pending::addLast)
        }
    }
}

internal enum class MarkdownImagePrimaryKind {
    LoadExternalImage,
    Enlarge,
    OpenExternalImage,
    OpenFilePreview,
}

internal enum class MarkdownImageSecondaryKind {
    OpenFilePreview,
    OpenExternalImage,
    OpenLink,
    Retry,
}

internal data class MarkdownImageActionSpec(
    val primary: MarkdownImagePrimaryKind?,
    val secondaries: List<MarkdownImageSecondaryKind>,
    val viewerActions: List<EnlargedImageAction>,
)

internal fun deriveMarkdownImageActionSpec(
    source: MarkdownImage.Source?,
    navigationTarget: MarkdownImage.NavigationTarget?,
    allowed: Boolean,
    hasBitmap: Boolean,
    hasFailed: Boolean,
    canLoadSource: Boolean,
    hasSlot: Boolean,
    hasEnlargeProvider: Boolean,
    hasImageEnvironment: Boolean,
    htmlBundleRootFor: (EnvironmentFileLocation) -> String? = { null },
): MarkdownImageActionSpec {
    val file = source as? MarkdownImage.Source.EnvironmentFile
    val remote = source as? MarkdownImage.Source.Https
    // Authorization precedes bitmap availability so AwaitingConsent never bypasses consent.
    val awaitingConsent = remote != null && !allowed
    val canEnlarge = !awaitingConsent && hasBitmap && hasEnlargeProvider

    val primary: MarkdownImagePrimaryKind?
    val navigationDuplicatesSourceOrPrimary: Boolean
    when {
        awaitingConsent -> {
            primary = if (hasSlot) MarkdownImagePrimaryKind.LoadExternalImage else null
            navigationDuplicatesSourceOrPrimary = false
        }
        canEnlarge -> {
            primary = MarkdownImagePrimaryKind.Enlarge
            navigationDuplicatesSourceOrPrimary = when (navigationTarget) {
                is MarkdownImage.NavigationTarget.EnvironmentFile ->
                    file != null && hasImageEnvironment && file.location == navigationTarget.location
                is MarkdownImage.NavigationTarget.ExternalUrl ->
                    remote != null && allowed && remote.url == navigationTarget.url
                null -> false
            }
        }
        remote != null && (hasBitmap || hasFailed) -> {
            primary = MarkdownImagePrimaryKind.OpenExternalImage
            navigationDuplicatesSourceOrPrimary =
                (navigationTarget as? MarkdownImage.NavigationTarget.ExternalUrl)?.url == remote.url
        }
        file != null && hasImageEnvironment -> {
            primary = MarkdownImagePrimaryKind.OpenFilePreview
            navigationDuplicatesSourceOrPrimary =
                (navigationTarget as? MarkdownImage.NavigationTarget.EnvironmentFile)?.location == file.location
        }
        else -> {
            primary = null
            navigationDuplicatesSourceOrPrimary = false
        }
    }

    val hasNavigationAction = when (navigationTarget) {
        is MarkdownImage.NavigationTarget.ExternalUrl -> !navigationDuplicatesSourceOrPrimary
        is MarkdownImage.NavigationTarget.EnvironmentFile -> !navigationDuplicatesSourceOrPrimary && hasImageEnvironment
        null -> false
    }
    val hasRetry = hasFailed && source != null && canLoadSource && allowed && hasSlot

    val secondaries = buildList {
        if (canEnlarge) {
            if (file != null && hasImageEnvironment) add(MarkdownImageSecondaryKind.OpenFilePreview)
            else if (remote != null && allowed) add(MarkdownImageSecondaryKind.OpenExternalImage)
            if (hasNavigationAction) add(MarkdownImageSecondaryKind.OpenLink)
            if (hasRetry) add(MarkdownImageSecondaryKind.Retry)
        } else {
            if (hasRetry) add(MarkdownImageSecondaryKind.Retry)
            if (hasNavigationAction) add(MarkdownImageSecondaryKind.OpenLink)
        }
    }

    val viewerActions = if (canEnlarge) {
        buildList {
            if (file != null && hasImageEnvironment) {
                add(EnlargedImageAction.OpenFile("Open file preview", file.location, htmlBundleRootFor(file.location)))
            } else if (remote != null && allowed) {
                add(EnlargedImageAction.OpenExternalUrl("Open external image", remote.url))
            }
            if (hasNavigationAction) {
                when (navigationTarget) {
                    is MarkdownImage.NavigationTarget.ExternalUrl ->
                        add(EnlargedImageAction.OpenExternalUrl("Open link", navigationTarget.url))
                    is MarkdownImage.NavigationTarget.EnvironmentFile ->
                        add(
                            EnlargedImageAction.OpenFile(
                                "Open link",
                                navigationTarget.location,
                                htmlBundleRootFor(navigationTarget.location),
                            ),
                        )
                    null -> Unit
                }
            }
        }
    } else {
        emptyList()
    }

    return MarkdownImageActionSpec(primary, secondaries, viewerActions)
}

private data class MarkdownImageAction(
    val label: String,
    val waitForMenuExit: Boolean = false,
    val onClick: (FocusRequester) -> Unit,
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
    var expanded by remember { mutableStateOf(false) }
    var restoreFocus by remember { mutableStateOf(false) }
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
                .kodexFocusRing(shape)
                .semantics { contentDescription = "Image actions" }
                .clickable(role = Role.Button, onClickLabel = "Image actions") {
                    pendingHandoff?.cancel()
                    pendingHandoff = null
                    restoreFocus = false
                    expanded = true
                }
                .padding(horizontal = 6.dp, vertical = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                "…",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
            )
        }
        EditorDropdownMenu(
            expanded = expanded,
            onDismissRequest = {
                expanded = false
                restoreFocus = true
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
            actions.forEachIndexed { index, action ->
                key(action.label) {
                    CompactChoiceMenuItem(
                        label = action.label,
                        selected = false,
                        enabled = expanded,
                        autoFocus = index == 0,
                        onClick = {
                            if (expanded) {
                                expanded = false
                                restoreFocus = false
                                pendingHandoff?.cancel()
                                if (action.waitForMenuExit && scene != null) {
                                    val targetLabel = action.label
                                    pendingHandoff = scope.launch {
                                        snapshotFlow { scene.isTop }.first { it }
                                        val liveAction = latestActions.firstOrNull {
                                            it.label == targetLabel && it.waitForMenuExit
                                        }
                                        liveAction?.onClick?.invoke(triggerFocus)
                                    }
                                } else {
                                    pendingHandoff = null
                                    action.onClick(triggerFocus)
                                }
                            }
                        },
                    )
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
    val timing = LocalMarkdownImageTiming.current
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
        val mount = remember(slot) { MarkdownImageMountHandle() }
        val position = remember(viewport) { MarkdownDiagramPosition() }
        var positioned by remember(position) { mutableStateOf(false) }
        DisposableEffect(viewport, position) { onDispose { viewport?.remove(position) } }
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
        val refresh = file != null && imageEnvironment?.refreshVisibleImages == true
        val visible = position.visibility == MermaidVisibility.Visible
        if (slot != null) {
            SideEffect {
                slot.updateInputs(
                    mount = mount,
                    source = source,
                    environment = imageEnvironment,
                    recorded = recorded,
                    timing = timing,
                    canLoadSource = canLoadSource,
                    refresh = refresh,
                    onBeforeResize = viewport?.let { vp -> { vp.beforeResize(position) } },
                )
                slot.onVisibilityUpdated(mount, positioned, visible)
            }
        }
        val allowed = slot?.allowed ?: (remote == null)
        val loadState = slot?.loadState ?: MarkdownImageLoadState.Idle
        val aspectRatio = slot?.aspectRatio
        val picture = loadState.retainedReady()?.bitmap
        val failed = loadState as? MarkdownImageLoadState.Failed

        val actionSpec = deriveMarkdownImageActionSpec(
            source = source,
            navigationTarget = image.navigationTarget,
            allowed = allowed,
            hasBitmap = picture != null,
            hasFailed = failed != null,
            canLoadSource = canLoadSource,
            hasSlot = slot != null,
            hasEnlargeProvider = enlargeImage != null,
            hasImageEnvironment = imageEnvironment != null,
            htmlBundleRootFor = { loc -> imageEnvironment?.htmlBundleRootFor?.invoke(loc) },
        )
        val canEnlarge = actionSpec.primary == MarkdownImagePrimaryKind.Enlarge

        val invokeEnlarge: (FocusRequester) -> Unit = { requester ->
            val currentEnlarge = currentEnlargeImage
            val currentEnv = currentImageEnvironment
            val currentAllowed = slot?.allowed ?: (remote == null)
            val currentLoad = slot?.loadState ?: MarkdownImageLoadState.Idle
            val currentBitmap = currentLoad.retainedReady()?.bitmap
            val liveSpec = deriveMarkdownImageActionSpec(
                source = source,
                navigationTarget = image.navigationTarget,
                allowed = currentAllowed,
                hasBitmap = currentBitmap != null,
                hasFailed = currentLoad is MarkdownImageLoadState.Failed,
                canLoadSource = canLoadSource,
                hasSlot = slot != null,
                hasEnlargeProvider = currentEnlarge != null,
                hasImageEnvironment = currentEnv != null,
                htmlBundleRootFor = { loc -> currentEnv?.htmlBundleRootFor?.invoke(loc) },
            )
            if (currentEnlarge != null && liveSpec.primary == MarkdownImagePrimaryKind.Enlarge && currentBitmap != null) {
                currentEnlarge(currentBitmap, image.label, liveSpec.viewerActions, requester)
            }
        }

        val primaryAction: (() -> Unit)? = when (actionSpec.primary) {
            MarkdownImagePrimaryKind.LoadExternalImage -> slot?.let { s -> { s.allow() } }
            MarkdownImagePrimaryKind.Enlarge -> ({ invokeEnlarge(surfaceFocus) })
            MarkdownImagePrimaryKind.OpenExternalImage -> remote?.let { r -> { uriHandler.openUri(r.url) } }
            MarkdownImagePrimaryKind.OpenFilePreview -> file?.let { f -> { currentImageEnvironment?.open?.invoke(f.location) } }
            null -> null
        }
        val primaryActionLabel: String? = when (actionSpec.primary) {
            MarkdownImagePrimaryKind.LoadExternalImage -> "Load external image"
            MarkdownImagePrimaryKind.Enlarge -> "Enlarge"
            MarkdownImagePrimaryKind.OpenExternalImage -> "Open external image"
            MarkdownImagePrimaryKind.OpenFilePreview -> "Open file preview"
            null -> null
        }
        val navigationAction: (() -> Unit)? = when (val target = image.navigationTarget) {
            is MarkdownImage.NavigationTarget.ExternalUrl -> ({ uriHandler.openUri(target.url) })
            is MarkdownImage.NavigationTarget.EnvironmentFile ->
                if (imageEnvironment == null) null else ({ currentImageEnvironment?.open?.invoke(target.location) })
            null -> null
        }

        val secondaryActions = buildList {
            for (kind in actionSpec.secondaries) {
                when (kind) {
                    MarkdownImageSecondaryKind.OpenFilePreview ->
                        if (file != null && imageEnvironment != null) {
                            add(MarkdownImageAction("Open file preview") { currentImageEnvironment?.open?.invoke(file.location) })
                        }
                    MarkdownImageSecondaryKind.OpenExternalImage ->
                        if (remote != null) {
                            add(MarkdownImageAction("Open external image") { uriHandler.openUri(remote.url) })
                        }
                    MarkdownImageSecondaryKind.OpenLink ->
                        if (navigationAction != null) {
                            add(MarkdownImageAction("Open link") { navigationAction() })
                        }
                    MarkdownImageSecondaryKind.Retry ->
                        if (slot != null) {
                            add(MarkdownImageAction("Retry") { slot.triggerRetry() })
                        }
                }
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
            if (viewport != null) viewport.position(position, coordinates)
            else position.visibility = if (coordinates.boundsInWindow().isEmpty) MermaidVisibility.Outside
                else MermaidVisibility.Visible
            positioned = true
            slot?.onVisibilityUpdated(mount, positioned = true, visible = position.visibility == MermaidVisibility.Visible)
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
                            if (picture != null) {
                                Image(picture, image.label, Modifier.fillMaxSize(), contentScale = ContentScale.Inside)
                            } else {
                                Text(
                                    "${image.label}\n$statusText",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (failed != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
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
                                if (picture != null) {
                                    Image(picture, image.label, Modifier.fillMaxSize(), contentScale = ContentScale.Inside)
                                } else {
                                    Text(
                                        "${image.label}\n$statusText",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (failed != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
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
                        if (picture != null) {
                            Image(picture, image.label, Modifier.fillMaxSize(), contentScale = ContentScale.Inside)
                        } else {
                            Text(
                                "${image.label}\n$statusText",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (failed != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (secondaryActions.isNotEmpty()) {
                        val collapseThreshold = secondaryActionsCollapseThreshold(secondaryActions.size)
                        val useOverflowMenu = boxSize == null || boxSize.maxWidth < collapseThreshold
                        Row(
                            containerModifier.padding(top = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(if (useOverflowMenu) 4.dp else 8.dp),
                        ) {
                            if (failed != null && picture != null) {
                                Text(
                                    failed.reason,
                                    Modifier.weight(1f, fill = false),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    maxLines = if (useOverflowMenu) 1 else 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (useOverflowMenu) {
                                ImageActionsMenuButton(
                                    secondaryActions,
                                    if (boxSize != null) Modifier.widthIn(max = boxSize.maxWidth) else Modifier,
                                )
                            } else {
                                secondaryActions.forEach { action ->
                                    CompactTextButton(onClick = { action.onClick(surfaceFocus) }) {
                                        Text(action.label, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                var measuredWidthPx by remember { mutableIntStateOf(0) }
                val ratio = aspectRatio
                val reserve = Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxWidth()
                    .then(
                        if (ratio != null) Modifier.heightIn(min = 52.dp, max = 420.dp).aspectRatio(ratio)
                        else Modifier.height(52.dp),
                    )
                Column(Modifier.fillMaxWidth().onSizeChanged { measuredWidthPx = it.width }) {
                    Box(
                        reserve.then(trackVisibility).then(interact),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (picture != null) {
                            Image(picture, image.label, Modifier.fillMaxSize(), contentScale = ContentScale.Inside)
                        } else {
                            Text(
                                "${image.label}\n$statusText",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (failed != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    if (secondaryActions.isNotEmpty()) {
                        val availableDp = if (measuredWidthPx > 0) with(density) { measuredWidthPx.toDp() } else null
                        val collapseThreshold = secondaryActionsCollapseThreshold(secondaryActions.size)
                        val useOverflowMenu = availableDp != null && availableDp < collapseThreshold
                        Row(
                            Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(top = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(if (useOverflowMenu) 4.dp else 8.dp),
                        ) {
                            if (failed != null && picture != null) {
                                Text(
                                    failed.reason,
                                    Modifier.weight(1f, fill = false),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    maxLines = if (useOverflowMenu) 1 else 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (useOverflowMenu) {
                                ImageActionsMenuButton(secondaryActions)
                            } else {
                                secondaryActions.forEach { action ->
                                    CompactTextButton(onClick = { action.onClick(surfaceFocus) }) {
                                        Text(action.label, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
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
        is MarkdownImage.Source.Https -> readExternalImage(source.url)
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

private suspend fun readExternalImage(url: String): ImageBitmap {
    val abort = externalImageAbortController()
    try {
        val view = fetchExternalImage(url, abort, InlineImageMaxBytes).await()
        coroutineContext.ensureActive()
        val bytes = ByteArray(externalImageLength(view))
        for (offset in bytes.indices step 4) {
            val word = externalImageWord(view, offset)
            repeat(minOf(4, bytes.size - offset)) { index -> bytes[offset + index] = (word ushr (index * 8)).toByte() }
        }
        return decodeBoundedImage(bytes)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        error("External image unavailable. Open the original link to view it.")
    } finally {
        abortExternalImage(abort)
    }
}

@JsFun("() => new AbortController()")
private external fun externalImageAbortController(): JsAny

@JsFun("(controller) => controller.abort()")
private external fun abortExternalImage(controller: JsAny)

@JsFun("(view) => view.byteLength")
private external fun externalImageLength(view: JsAny): Int

@JsFun("(v, i) => i + 4 <= v.byteLength ? v.getUint32(i, true) | 0 : new Uint8Array(v.buffer, i).reduce((n,b,j) => n | (b << (j*8)), 0)")
private external fun externalImageWord(view: JsAny, offset: Int): Int

@JsFun("""(target, controller, limit) => (async () => {
    const url = new URL(target);
    if (url.protocol !== 'https:' || url.username || url.password) throw Error('Invalid image URL');
    const response = await fetch(url, {
        mode: 'cors', credentials: 'omit', referrerPolicy: 'no-referrer',
        redirect: 'error', signal: controller.signal
    });
    if (!response.ok || !response.body || Number(response.headers.get('Content-Length')) > limit) {
        throw Error('Image unavailable');
    }
    const reader = response.body.getReader();
    const chunks = [];
    let size = 0;
    try {
        for (;;) {
            const {done, value} = await reader.read();
            if (done) break;
            size += value.byteLength;
            if (size > limit) throw Error('Image is too large');
            chunks.push(value);
        }
    } finally {
        reader.releaseLock();
    }
    const bytes = new Uint8Array(size);
    let offset = 0;
    for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.byteLength; }
    return new DataView(bytes.buffer);
})()""")
private external fun fetchExternalImage(url: String, abort: JsAny, limit: Int): Promise<JsAny>
