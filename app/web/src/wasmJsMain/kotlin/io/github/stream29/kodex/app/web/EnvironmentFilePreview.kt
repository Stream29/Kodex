package io.github.stream29.kodex.app.web

import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFileKind
import io.github.stream29.kodex.frontend.component.application.viewmodel.contract.EnvironmentFilePayload
import io.github.stream29.kodex.backend.http.EnvironmentTextMaxBytes
import io.github.stream29.kodex.env.protocol.isStrictUtf8
import io.github.stream29.kodex.utils.imageinspection.ImageDimensions
import io.github.stream29.kodex.utils.imageinspection.InvalidImageException
import io.github.stream29.kodex.utils.imageinspection.detectImageInfo
import io.github.stream29.kodex.utils.imageinspection.detectRawMediaMimeType
import io.github.stream29.kodex.utils.imageinspection.detectWebpDimensions

internal const val EnvironmentPreviewMaxBytes = 4L * 1024 * 1024
private const val EnvironmentImageMaxSide = 4096
private const val EnvironmentImageMaxPixels = 16_777_216L
private const val BinaryMime = "application/octet-stream"

/** @property bmp Cached BMP dimensions, or `null` if the probe was skipped or found no valid dimensions. */
private class EnvironmentFileType(path: String, bytes: ByteArray) {
    private val extension = path.environmentExtension()
    val textMime = environmentTextMime(extension)
    val imageMime = environmentImageMime(extension)
    val fontMime = environmentFontMime(extension)
    private val rawMedia = bytes.detectRawMediaMimeType()
    private val probeBmp = rawMedia == "image/bmp" && imageMime == null && fontMime == null
    val bmp = if (probeBmp) bytes.bmpDimensions() else null
    val detectedMedia = if (probeBmp && bmp == null) null else rawMedia
    val detectedFont = bytes.detectEnvironmentFontMime()
    val isImage = imageMime != null || detectedMedia?.startsWith("image/") == true
    val isFont = fontMime != null || detectedFont != null
    val textKind: EnvironmentFileKind? = when {
        isImage || isFont || detectedMedia != null -> null
        extension == "md" || extension == "markdown" -> EnvironmentFileKind.Markdown
        extension == "html" || extension == "htm" -> EnvironmentFileKind.Html
        else -> EnvironmentFileKind.Text
    }
}

internal fun hasWritableEnvironmentTextContent(path: String, bytes: ByteArray): Boolean =
    when (EnvironmentFileType(path, bytes).textKind) {
        EnvironmentFileKind.Text, EnvironmentFileKind.Markdown -> 0.toByte() !in bytes && isStrictUtf8(bytes)
        else -> false
    }

internal fun environmentFilePreview(path: String, bytes: ByteArray, maxBytes: Long): EnvironmentFilePayload {
    val type = EnvironmentFileType(path, bytes)
    val textMime = type.textMime
    val imageMime = type.imageMime
    val fontMime = type.fontMime
    val detectedMedia = type.detectedMedia
    val detectedFont = type.detectedFont
    val textLimit = minOf(maxBytes, EnvironmentTextMaxBytes)
    val limit = if (textMime != null || (detectedMedia == null && detectedFont == null)) textLimit else maxBytes
    val mime = detectedMedia ?: detectedFont ?: textMime ?: imageMime ?: fontMime ?: BinaryMime
    val size = bytes.size.toLong()
    if (size > limit) return tooLarge(path, mime, size, limit)

    fun unsupported(reason: String, mime: String = BinaryMime) =
        EnvironmentFilePayload(path, mime, EnvironmentFileKind.UnsupportedBinary, size, reason = reason)

    if (type.isImage) {
        if (detectedMedia?.startsWith("image/") != true || (imageMime != null && detectedMedia != imageMime) ||
            textMime != null || fontMime != null
        ) {
            return unsupported("Image signature does not match the file type.", detectedMedia ?: BinaryMime)
        }
        val dimensions = type.bmp ?: bytes.environmentImageDimensions(detectedMedia)
            ?: return unsupported("Invalid image dimensions or header.", detectedMedia)
        val (width, height) = dimensions
        if (width > EnvironmentImageMaxSide || height > EnvironmentImageMaxSide ||
            width.toLong() * height > EnvironmentImageMaxPixels
        ) {
            return EnvironmentFilePayload(
                path, detectedMedia, EnvironmentFileKind.TooLarge, size, imageWidth = width, imageHeight = height,
                reason = "Image exceeds the ${EnvironmentImageMaxSide}×$EnvironmentImageMaxSide preview limit.",
            )
        }
        return EnvironmentFilePayload(
            path, detectedMedia, EnvironmentFileKind.Image, size, binaryContent = bytes,
            imageWidth = width, imageHeight = height,
        )
    }
    if (type.isFont) {
        if (fontMime == null || fontMime != detectedFont || bytes.size < 12) {
            return unsupported("Web font signature does not match the file type.")
        }
        return EnvironmentFilePayload(
            path, fontMime, EnvironmentFileKind.UnsupportedBinary, size, binaryContent = bytes,
            reason = "Fonts are available in HTML previews.",
        )
    }
    val kind = type.textKind
    if (kind == null || 0.toByte() in bytes) {
        return unsupported("Binary files of this type cannot be previewed.", detectedMedia ?: BinaryMime)
    }
    val text = try {
        bytes.decodeEnvironmentText()
    } catch (_: CharacterCodingException) {
        return unsupported("File is not valid UTF-8.")
    }
    return EnvironmentFilePayload(path, textMime ?: "text/plain", kind, size, textContent = text)
}

private fun ByteArray.decodeEnvironmentText(): String {
    // Wasm's decoder can consume a leading BOM. Preserve every leading BOM for the shared codec.
    var offset = 0
    while (size - offset >= 3 && u8(offset) == 0xef && u8(offset + 1) == 0xbb && u8(offset + 2) == 0xbf) {
        offset += 3
    }
    return "\uFEFF".repeat(offset / 3) + decodeToString(startIndex = offset, throwOnInvalidSequence = true)
}

internal fun environmentFileTooLarge(path: String, size: Long, limit: Long): EnvironmentFilePayload {
    val extension = path.environmentExtension()
    return tooLarge(path, environmentTextMime(extension) ?: environmentImageMime(extension) ?: environmentFontMime(extension) ?: BinaryMime, size, limit)
}

private fun String.environmentExtension(): String = substringAfterLast('/').substringAfterLast('\\').substringAfterLast('.', "").lowercase()

private fun tooLarge(path: String, mime: String, size: Long, limit: Long) =
    EnvironmentFilePayload(path, mime, EnvironmentFileKind.TooLarge, size, reason = "File exceeds the $limit-byte preview limit.")

private fun environmentTextMime(extension: String): String? = when (extension) {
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

private fun environmentImageMime(extension: String): String? = when (extension) {
    "png" -> "image/png"
    "jpg", "jpeg", "jpe" -> "image/jpeg"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "bmp" -> "image/bmp"
    else -> null
}

private fun environmentFontMime(extension: String): String? = when (extension) {
    "woff" -> "font/woff"
    "woff2" -> "font/woff2"
    "ttf" -> "font/ttf"
    "otf" -> "font/otf"
    else -> null
}

private fun ByteArray.detectEnvironmentFontMime(): String? = when {
    hasAscii(0, "wOFF") -> "font/woff"
    hasAscii(0, "wOF2") -> "font/woff2"
    hasAscii(0, "OTTO") -> "font/otf"
    size >= 4 && littleEndian(0, 4) == 0x00000100 -> "font/ttf"
    else -> null
}

/**
 * @return Header dimensions, or `null` if the detector does not recognize the signature,
 * cannot parse the header, or finds invalid dimensions.
 */
private fun ByteArray.environmentImageDimensions(mime: String): ImageDimensions? = try {
    when (mime) {
        "image/webp" -> detectWebpDimensions()
        "image/bmp" -> bmpDimensions()
        else -> detectImageInfo()?.dimensions
    }
} catch (_: InvalidImageException) {
    null
}

/**
 * @return Normalized BMP dimensions, or `null` for a short header, an out-of-bounds or unsupported
 * DIB header, invalid dimensions, or a height whose absolute value cannot fit in an Int.
 */
private fun ByteArray.bmpDimensions(): ImageDimensions? {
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

/** @return Dimensions if both width and normalized height are positive, otherwise `null`. */
private fun positiveDimensions(width: Int, height: Int): ImageDimensions? =
    if (width > 0 && height > 0) ImageDimensions(width, height) else null

private fun ByteArray.hasAscii(offset: Int, value: String): Boolean =
    size >= offset + value.length && value.indices.all { u8(offset + it) == value[it].code }

private fun ByteArray.u8(index: Int): Int = this[index].toInt() and 0xff

private fun ByteArray.littleEndian(offset: Int, count: Int): Int {
    var value = 0
    for (i in 0 until count) value = value or (u8(offset + i) shl (i * 8))
    return value
}
