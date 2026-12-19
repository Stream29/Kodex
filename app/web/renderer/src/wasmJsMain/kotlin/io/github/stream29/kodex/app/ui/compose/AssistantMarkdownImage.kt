@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package io.github.stream29.kodex.app.ui.compose

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.InlineTextContent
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
import io.github.stream29.kodex.app.application.contract.EnvironmentFileKind
import io.github.stream29.kodex.app.application.contract.EnvironmentFileTarget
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
        data class EnvironmentFile(val owner: Any, val target: EnvironmentFileTarget) : Source
        data class Recorded(val index: Long, val attachmentIndex: Int?) : Source
        data class Https(val url: String) : Source
        data class Embedded(val dataUrl: String) : Source
    }

    fun inlineContent() = InlineTextContent(Placeholder(9.em, 4.em, PlaceholderVerticalAlign.TextCenter)) {
        AssistantMarkdownImage(this, inline = true)
    }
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
        else -> imageEnvironment?.resolve?.invoke(target)?.let { MarkdownImage.Source.EnvironmentFile(imageEnvironment.owner, it) }
    }
    val label = resolveImageAlt(content)?.takeIf { it.isNotBlank() }
        ?: when (source) {
            is MarkdownImage.Source.EnvironmentFile -> environmentFileName(source.target.path)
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
    val uriHandler = LocalUriHandler.current
    val source = image.source
    val remote = source as? MarkdownImage.Source.Https
    val file = source as? MarkdownImage.Source.EnvironmentFile
    val viewport = LocalMarkdownViewport.current
    key(source, imageEnvironment?.owner, recorded?.owner, recorded?.generation) {
        var allowed by remember { mutableStateOf(remote == null) }
        var attempt by remember { mutableIntStateOf(0) }
        var failure by remember { mutableStateOf<String?>(null) }
        var aspectRatio by remember { mutableStateOf<Float?>(null) }
        val position = remember(viewport) { MarkdownDiagramPosition() }
        DisposableEffect(viewport, position) { onDispose { viewport?.remove(position) } }
        val visible = position.visibility == MermaidVisibility.Visible
        // Once invisible, drop both the bitmap and the in-flight read, not just its drawing.
        var bitmap by remember(visible, attempt) { mutableStateOf<ImageBitmap?>(null) }
        val refresh = file != null && imageEnvironment?.refreshVisibleImages == true
        if (source != null && visible && allowed && (refresh || failure == null)) {
            LaunchedEffect(attempt) {
                // A version belongs to this visible bitmap, never to a previous viewport or source.
                var version: String? = if (refresh) "" else null
                do {
                    var receivedVersion: String? = null
                    try {
                        withTimeoutOrNull<Unit>(20_000) {
                            val next = if (file != null) checkNotNull(imageEnvironment).read(file.target, version) else null
                            if (file == null || next != null) {
                                val loaded = if (next != null) {
                                    receivedVersion = next.version
                                    val payload = next.payload
                                    require(payload.kind == EnvironmentFileKind.Image && payload.binaryContent != null) {
                                        payload.reason ?: "This file is not a supported image."
                                    }
                                    checkNotNull(payload.binaryContent).decodeToImageBitmap().requireDisplayable()
                                } else loadMarkdownBitmap(source, recorded)
                                coroutineContext.ensureActive()
                                val ratio = loaded.width.toFloat() / loaded.height
                                if (aspectRatio != ratio) viewport?.beforeResize(position)
                                aspectRatio = ratio
                                bitmap = loaded
                                failure = null
                                if (refresh) version = receivedVersion.orEmpty()
                            }
                        } ?: error("Image request timed out.")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        ensureActive()
                        bitmap = null
                        if (refresh) version = receivedVersion.orEmpty()
                        failure = error.message?.takeIf(String::isNotBlank) ?: "Image unavailable."
                    }
                    if (refresh) delay(3_000)
                } while (refresh && isActive)
            }
        }
        val picture = bitmap
        val problem = failure
        val action: (() -> Unit)? = when {
            remote != null && !allowed -> ({ allowed = true })
            remote != null && (picture != null || problem != null) -> ({ uriHandler.openUri(remote.url) })
            file != null && imageEnvironment != null -> ({ imageEnvironment.open(file.target) })
            problem != null -> ({ failure = null; attempt++ })
            else -> null
        }
        val actionLabel = when {
            remote != null && !allowed -> "Load external image"
            remote != null -> "Open external image"
            file != null -> "Open file preview"
            else -> "Retry image"
        }
        Box(
            if (inline) Modifier.fillMaxSize() else Modifier.fillMaxWidth(),
        ) {
            val ratio = aspectRatio
            val reserve = if (inline) Modifier.fillMaxSize() else Modifier
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .then(if (ratio != null) Modifier.heightIn(min = 52.dp, max = 420.dp).aspectRatio(ratio)
                    else Modifier.height(52.dp))
            val interact = if (action == null) Modifier else Modifier.kodexFocusRing(MaterialTheme.shapes.extraSmall)
                .clickable(role = Role.Button, onClickLabel = actionLabel, onClick = action)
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
                    val status = when {
                        problem != null -> problem
                        remote != null && !allowed -> "Load external image"
                        source == null -> "Image unavailable"
                        else -> "Loading image…"
                    }
                    Text(
                        "${image.label}\n$status",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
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

private fun ImageBitmap.requireDisplayable(): ImageBitmap = apply {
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
