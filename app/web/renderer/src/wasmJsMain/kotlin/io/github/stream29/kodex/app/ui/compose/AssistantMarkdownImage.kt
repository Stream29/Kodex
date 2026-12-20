@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.decodeToImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import com.mikepenz.markdown.model.ReferenceLinkHandler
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
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import kotlin.coroutines.coroutineContext
import kotlin.io.encoding.Base64
import kotlin.js.JsAny
import kotlin.js.Promise

internal data class MarkdownImage(val id: String, val label: String, val source: Source?) {
    sealed interface Source {
        data class EnvironmentFile(val location: EnvironmentFileLocation) : Source
        data class Recorded(val index: Long, val attachmentIndex: Int?) : Source
        data class Https(val url: String) : Source
        data class Embedded(val dataUrl: String) : Source
    }

    fun inlineContent() = InlineTextContent(Placeholder(9.em, 4.em, PlaceholderVerticalAlign.TextCenter)) {
        AssistantMarkdownImage(this, inline = true)
    }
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

private fun markdownImageSourceKey(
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

internal fun ASTNode.assistantMarkdownImage(
    content: String,
    links: ReferenceLinkHandler,
    imageEnvironment: MarkdownImageEnvironment?,
    recorded: MarkdownRecordedImages?,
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
    return MarkdownImage("kodex-image-$startOffset", label, source)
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
        if (node.type == MarkdownElementTypes.IMAGE) {
            put(node, node.assistantMarkdownImage(frame.source, frame.markdownState.referenceLinkHandler, imageEnvironment, recorded))
        } else {
            node.children.forEach(pending::addLast)
        }
    }
}

@Composable
internal fun AssistantMarkdownImage(image: MarkdownImage, inline: Boolean) {
    val imageEnvironment = LocalMarkdownImageEnvironment.current
    val recorded = LocalMarkdownRecordedImages.current
    val timing = LocalMarkdownImageTiming.current
    val uriHandler = LocalUriHandler.current
    val source = image.source
    val remote = source as? MarkdownImage.Source.Https
    val file = source as? MarkdownImage.Source.EnvironmentFile
    val viewport = LocalMarkdownViewport.current
    val sourceKey = markdownImageSourceKey(source, imageEnvironment, recorded)
    key(sourceKey) {
        val currentImageEnvironment by rememberUpdatedState(imageEnvironment)
        val currentRecorded by rememberUpdatedState(recorded)
        val currentTiming by rememberUpdatedState(timing)
        var allowed by remember { mutableStateOf(remote == null) }
        var attempt by remember { mutableIntStateOf(0) }
        var forceFresh by remember { mutableStateOf(false) }
        var loadState by remember { mutableStateOf<MarkdownImageLoadState>(MarkdownImageLoadState.Idle) }
        var aspectRatio by remember { mutableStateOf<Float?>(null) }
        val position = remember(viewport) { MarkdownDiagramPosition() }
        DisposableEffect(viewport, position) { onDispose { viewport?.remove(position) } }
        val visible = position.visibility == MermaidVisibility.Visible
        DisposableEffect(visible) {
            onDispose {
                if (visible) loadState = loadState.onOffscreen()
            }
        }
        val canLoadSource = when (source) {
            is MarkdownImage.Source.EnvironmentFile -> imageEnvironment != null
            is MarkdownImage.Source.Recorded -> recorded != null
            is MarkdownImage.Source.Embedded, is MarkdownImage.Source.Https -> true
            null -> false
        }
        val refresh = file != null && imageEnvironment?.refreshVisibleImages == true
        if (source != null && canLoadSource && visible && allowed && loadState.canStartLoad()) {
            LaunchedEffect(attempt, refresh) {
                val fresh = forceFresh
                forceFresh = false
                runMarkdownImageObserver(
                    isEnvironmentFile = file != null,
                    refreshVisibleImages = refresh,
                    initialPrevious = loadState.retainedReady(),
                    forceFreshInitial = fresh,
                    timing = currentTiming,
                    readEnvironment = { condition ->
                        val env = checkNotNull(currentImageEnvironment)
                        env.read(checkNotNull(file).location, condition)
                    },
                    loadNonEnvironment = { loadMarkdownBitmap(source, currentRecorded) },
                    onState = { loadState = it },
                    onBitmapReady = { loaded ->
                        val ratio = loaded.width.toFloat() / loaded.height
                        if (aspectRatio != ratio) viewport?.beforeResize(position)
                        aspectRatio = ratio
                    },
                )
            }
        }
        fun triggerRetry() {
            if (source == null || !canLoadSource || !allowed) return
            forceFresh = true
            loadState = MarkdownImageLoadState.Loading(loadState.retainedReady())
            attempt++
        }
        val picture = loadState.retainedReady()?.bitmap
        val failed = loadState as? MarkdownImageLoadState.Failed
        val primaryAction: (() -> Unit)? = when {
            remote != null && !allowed -> ({ allowed = true })
            remote != null && (picture != null || failed != null) -> ({ uriHandler.openUri(remote.url) })
            file != null && imageEnvironment != null -> ({ currentImageEnvironment?.open?.invoke(file.location) })
            else -> null
        }
        val primaryActionLabel = when {
            remote != null && !allowed -> "Load external image"
            remote != null -> "Open external image"
            file != null -> "Open file preview"
            else -> null
        }
        val interact = if (primaryAction == null) Modifier else Modifier
            .kodexFocusRing(MaterialTheme.shapes.extraSmall)
            .clickable(role = Role.Button, onClickLabel = primaryActionLabel, onClick = primaryAction)
        val statusText = when {
            failed != null -> failed.reason
            remote != null && !allowed -> "Load external image"
            source == null || !canLoadSource -> "Image unavailable"
            else -> "Loading image…"
        }
        DisableSelection {
            if (inline) {
                Row(
                    Modifier.fillMaxSize().onGloballyPositioned { coordinates ->
                        if (viewport != null) viewport.position(position, coordinates)
                        else position.visibility = if (coordinates.boundsInWindow().isEmpty) MermaidVisibility.Outside
                            else MermaidVisibility.Visible
                    },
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
                    if (failed != null && source != null && canLoadSource && allowed) {
                        CompactTextButton(
                            onClick = ::triggerRetry,
                            contentPadding = PaddingValues(horizontal = 4.dp),
                        ) {
                            Text("Retry", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            } else {
                val ratio = aspectRatio
                val reserve = Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxWidth()
                    .then(
                        if (ratio != null) Modifier.heightIn(min = 52.dp, max = 420.dp).aspectRatio(ratio)
                        else Modifier.height(52.dp),
                    )
                Column(Modifier.fillMaxWidth()) {
                    Box(
                        reserve.onGloballyPositioned { coordinates ->
                            if (viewport != null) viewport.position(position, coordinates)
                            else position.visibility = if (coordinates.boundsInWindow().isEmpty) MermaidVisibility.Outside
                                else MermaidVisibility.Visible
                        }.then(interact),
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
                    if (failed != null && source != null && canLoadSource && allowed) {
                        Row(
                            Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(top = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (picture != null) {
                                Text(
                                    failed.reason,
                                    Modifier.weight(1f, fill = false),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            CompactTextButton(onClick = ::triggerRetry) {
                                Text("Retry", style = MaterialTheme.typography.labelSmall)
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
