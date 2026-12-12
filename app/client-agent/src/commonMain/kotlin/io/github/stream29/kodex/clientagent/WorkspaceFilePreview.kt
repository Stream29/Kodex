package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.WorkspaceFileContent
import io.github.stream29.kodex.env.protocol.WorkspaceFilePreviewKind
import io.github.stream29.kodex.utils.images.InvalidImageException
import io.github.stream29.kodex.utils.images.detectImageInfo
import io.github.stream29.kodex.utils.images.detectRawMediaMimeType
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlin.io.encoding.Base64

private const val WorkspaceMaxBytes = 2L * 1024 * 1024
private const val WorkspaceTextMaxBytes = 512L * 1024
private const val WorkspaceImageMaxSide = 4096
private const val WorkspaceImageMaxPixels = 16_777_216L
private const val SniffBytes = 12L
private const val BinaryMime = "application/octet-stream"

internal suspend fun readWorkspaceFilePreview(
    fileSystem: CoroutineFileSystem,
    file: ResolvedEnvironmentPath,
    fileName: String,
    size: Long,
    requestedLimit: Long,
): WorkspaceFileContent {
    val extension = fileName.substringAfterLast('.', "").lowercase()
    val textMime = workspaceTextMime(extension)
    val imageMime = workspaceImageMime(extension)
    val fontMime = workspaceFontMime(extension)
    val guessedMime = textMime ?: imageMime ?: fontMime ?: BinaryMime
    val hardLimit = minOf(requestedLimit, WorkspaceMaxBytes)
    val textLimit = minOf(hardLimit, WorkspaceTextMaxBytes)
    val metadataLimit = if (textMime != null) textLimit else hardLimit
    if (size > metadataLimit) return tooLarge(file.logical, guessedMime, size, metadataLimit)

    return fileSystem.useSource(file.physical) { source ->
        val prefix = source.readWorkspacePrefix(minOf(SniffBytes, metadataLimit + 1))
        val detectedMedia = prefix.detectRawMediaMimeType()
        val detectedFont = prefix.detectWorkspaceFontMime()
        val limit = if (textMime != null || (detectedMedia == null && detectedFont == null)) textLimit else hardLimit
        val mime = detectedMedia ?: detectedFont ?: guessedMime
        if (size > limit || prefix.size > limit) {
            return@useSource tooLarge(file.logical, mime, maxOf(size, prefix.size.toLong()), limit)
        }
        val bytes = prefix + source.readWorkspacePrefix(limit + 1 - prefix.size)
        if (bytes.size > limit) return@useSource tooLarge(file.logical, mime, maxOf(size, bytes.size.toLong()), limit)
        classifyWorkspaceFile(file.logical, bytes, extension, textMime, imageMime, fontMime, detectedMedia, detectedFont)
    }
}

/** Unlike readBytes(maxByteCount), this leaves further bytes unread instead of requiring EOF. */
private suspend fun CoroutineRawSource.readWorkspacePrefix(maxBytes: Long): ByteArray {
    val buffer = Buffer()
    while (buffer.size < maxBytes) {
        if (readAtMostTo(buffer, minOf(8192L, maxBytes - buffer.size)) == -1L) break
    }
    return buffer.readByteArray()
}

private fun classifyWorkspaceFile(
    path: String,
    bytes: ByteArray,
    extension: String,
    textMime: String?,
    imageMime: String?,
    fontMime: String?,
    detectedMedia: String?,
    detectedFont: String?,
): WorkspaceFileContent {
    val size = bytes.size.toLong()
    fun unsupported(reason: String, mime: String = BinaryMime) =
        WorkspaceFileContent(path, mime, WorkspaceFilePreviewKind.UnsupportedBinary, size, reason = reason)

    if (imageMime != null || detectedMedia?.startsWith("image/") == true) {
        if (detectedMedia?.startsWith("image/") != true || (imageMime != null && detectedMedia != imageMime) ||
            textMime != null || fontMime != null
        ) {
            return unsupported("Image signature does not match the file type.", detectedMedia ?: BinaryMime)
        }
        val dimensions = bytes.workspaceImageDimensions(detectedMedia)
            ?: return unsupported("Invalid image dimensions or header.", detectedMedia)
        val (width, height) = dimensions
        if (width > WorkspaceImageMaxSide || height > WorkspaceImageMaxSide ||
            width.toLong() * height > WorkspaceImageMaxPixels
        ) {
            return WorkspaceFileContent(
                path, detectedMedia, WorkspaceFilePreviewKind.TooLarge, size, imageWidth = width, imageHeight = height,
                reason = "Image exceeds the ${WorkspaceImageMaxSide}×$WorkspaceImageMaxSide preview limit.",
            )
        }
        return WorkspaceFileContent(
            path, detectedMedia, WorkspaceFilePreviewKind.Image, size, dataBase64 = Base64.encode(bytes),
            imageWidth = width, imageHeight = height,
        )
    }
    if (fontMime != null || detectedFont != null) {
        if (fontMime == null || fontMime != detectedFont || bytes.size < 12) {
            return unsupported("Web font signature does not match the file type.")
        }
        return WorkspaceFileContent(path, fontMime, WorkspaceFilePreviewKind.Text, size, dataBase64 = Base64.encode(bytes))
    }
    if (detectedMedia != null || 0.toByte() in bytes) {
        return unsupported("Binary files of this type cannot be previewed.", detectedMedia ?: BinaryMime)
    }
    val text = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        return unsupported("File is not valid UTF-8.")
    }
    val kind = when (extension) {
        "md", "markdown" -> WorkspaceFilePreviewKind.Markdown
        "html", "htm" -> WorkspaceFilePreviewKind.Html
        else -> WorkspaceFilePreviewKind.Text
    }
    return WorkspaceFileContent(path, textMime ?: "text/plain", kind, size, textContent = text)
}

private fun tooLarge(path: String, mime: String, size: Long, limit: Long) =
    WorkspaceFileContent(path, mime, WorkspaceFilePreviewKind.TooLarge, size, reason = "File exceeds the $limit-byte preview limit.")

private fun workspaceTextMime(extension: String): String? = when (extension) {
    "md", "markdown" -> "text/markdown"
    "html", "htm" -> "text/html"
    "svg" -> "image/svg+xml"
    "css" -> "text/css"
    "js", "mjs", "cjs" -> "text/javascript"
    "json" -> "application/json"
    "xml" -> "application/xml"
    "txt" -> "text/plain"
    else -> null
}

private fun workspaceImageMime(extension: String): String? = when (extension) {
    "png" -> "image/png"
    "jpg", "jpeg", "jpe" -> "image/jpeg"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "bmp" -> "image/bmp"
    else -> null
}

private fun workspaceFontMime(extension: String): String? = when (extension) {
    "woff" -> "font/woff"
    "woff2" -> "font/woff2"
    "ttf" -> "font/ttf"
    "otf" -> "font/otf"
    else -> null
}

private fun ByteArray.detectWorkspaceFontMime(): String? = when {
    hasAscii(0, "wOFF") -> "font/woff"
    hasAscii(0, "wOF2") -> "font/woff2"
    hasAscii(0, "OTTO") -> "font/otf"
    size >= 4 && littleEndian(0, 4) == 0x00000100 -> "font/ttf"
    else -> null
}

private fun ByteArray.workspaceImageDimensions(mime: String): Pair<Int, Int>? = try {
    when (mime) {
        "image/webp" -> webpDimensions()
        "image/bmp" -> bmpDimensions()
        else -> detectImageInfo()?.dimensions?.let { it.width to it.height }
    }
} catch (_: InvalidImageException) {
    null
}

private fun ByteArray.webpDimensions(): Pair<Int, Int>? {
    if (size < 20) return null
    val riffEnd = littleEndian(4, 4).toLong() + 8
    val chunkSize = littleEndian(16, 4)
    if (riffEnd > size || chunkSize < 0 || 20L + chunkSize + (chunkSize and 1) > riffEnd) return null
    return when {
        hasAscii(12, "VP8X") && chunkSize == 10 -> littleEndian(24, 3) + 1 to littleEndian(27, 3) + 1
        hasAscii(12, "VP8L") && chunkSize >= 5 && u8(20) == 0x2f -> {
            val bits = littleEndian(21, 4)
            (bits and 0x3fff) + 1 to ((bits ushr 14) and 0x3fff) + 1
        }
        hasAscii(12, "VP8 ") && chunkSize >= 10 && (u8(20) and 1) == 0 &&
            u8(23) == 0x9d && u8(24) == 1 && u8(25) == 0x2a ->
            positiveDimensions(littleEndian(26, 2) and 0x3fff, littleEndian(28, 2) and 0x3fff)
        else -> null
    }
}

private fun ByteArray.bmpDimensions(): Pair<Int, Int>? {
    if (size < 26) return null
    val dibSize = littleEndian(14, 4)
    if (14L + dibSize > size) return null
    return when (dibSize) {
        12 -> positiveDimensions(littleEndian(18, 2), littleEndian(20, 2))
        40, 52, 56, 64, 108, 124 -> {
            val height = littleEndian(22, 4)
            if (height == Int.MIN_VALUE) null else positiveDimensions(littleEndian(18, 4), kotlin.math.abs(height))
        }
        else -> null
    }
}

private fun positiveDimensions(width: Int, height: Int): Pair<Int, Int>? =
    if (width > 0 && height > 0) width to height else null

private fun ByteArray.hasAscii(offset: Int, value: String): Boolean =
    size >= offset + value.length && value.indices.all { u8(offset + it) == value[it].code }

private fun ByteArray.u8(index: Int): Int = this[index].toInt() and 0xff

private fun ByteArray.littleEndian(offset: Int, count: Int): Int {
    var value = 0
    for (i in 0 until count) value = value or (u8(offset + i) shl (i * 8))
    return value
}
