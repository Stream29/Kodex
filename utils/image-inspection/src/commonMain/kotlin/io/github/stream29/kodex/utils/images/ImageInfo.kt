package io.github.stream29.kodex.utils.images

public actual fun ByteArray.detectImageInfo(): ImageInfo? {
    val mimeType = detectImageMimeType() ?: return null
    return ImageInfo(
        mimeType = mimeType,
        dimensions = when (mimeType) {
            ImageMimeType.Png -> pngDimensions()
            ImageMimeType.Jpeg -> jpegDimensions()
            ImageMimeType.Gif -> gifDimensions()
        },
    )
}

public actual fun ByteArray.requireImageInfo(): ImageInfo =
    detectImageInfo() ?: throw UnsupportedImageFormatException()

public actual fun ByteArray.detectWebpDimensions(): ImageDimensions? {
    if (!hasAsciiAt(0, "RIFF") || !hasAsciiAt(8, "WEBP")) return null
    if (size < 20) invalidImage("truncated WebP header")
    val riffSize = u32LE(4)
    if (riffSize < 12L) invalidImage("invalid WebP RIFF size")
    val riffEnd = riffSize + 8L
    if (riffEnd > size.toLong()) invalidImage("truncated WebP RIFF container")
    val chunkSize = u32LE(16)
    val paddedChunkEnd = 20L + chunkSize + (chunkSize and 1L)
    if (paddedChunkEnd > riffEnd) invalidImage("truncated WebP chunk")
    return when {
        hasAsciiAt(12, "VP8X") -> {
            if (chunkSize != 10L) invalidImage("invalid WebP VP8X chunk size")
            dimensionsFromInts(u24LE(24) + 1, u24LE(27) + 1, "WebP")
        }
        hasAsciiAt(12, "VP8L") -> {
            if (chunkSize < 5L || u8(20) != 0x2f) invalidImage("invalid WebP VP8L header")
            val bits = u32LE(21)
            dimensionsFromLongs((bits and 0x3fffL) + 1L, ((bits ushr 14) and 0x3fffL) + 1L, "WebP")
        }
        hasAsciiAt(12, "VP8 ") -> {
            if (chunkSize < 10L) invalidImage("truncated WebP VP8 header")
            if ((u8(20) and 1) != 0) invalidImage("non-keyframe WebP VP8 stream")
            if (u8(23) != 0x9d || u8(24) != 0x01 || u8(25) != 0x2a) {
                invalidImage("invalid WebP VP8 start code")
            }
            dimensionsFromInts(u16LE(26) and 0x3fff, u16LE(28) and 0x3fff, "WebP")
        }
        else -> invalidImage("unsupported WebP chunk header")
    }
}

private fun ByteArray.pngDimensions(): ImageDimensions {
    if (size < 24) invalidImage("truncated PNG header")
    if (!hasAsciiAt(12, "IHDR")) invalidImage("missing PNG IHDR chunk")
    return dimensionsFromLongs(u32BE(16), u32BE(20), "PNG")
}

private fun ByteArray.gifDimensions(): ImageDimensions {
    if (size < 10) invalidImage("truncated GIF header")
    return dimensionsFromInts(u16LE(6), u16LE(8), "GIF")
}

private fun ByteArray.jpegDimensions(): ImageDimensions {
    var offset = 2
    while (offset < size) {
        while (offset < size && u8(offset) != 0xff) {
            offset++
        }
        while (offset < size && u8(offset) == 0xff) {
            offset++
        }
        if (offset >= size) break

        val marker = u8(offset)
        offset++
        if (marker == 0xd9 || marker == 0xda) break
        if (marker == 0x01 || marker in 0xd0..0xd7) continue

        if (offset + 2 > size) invalidImage("truncated JPEG segment length")
        val segmentLength = u16BE(offset)
        offset += 2
        if (segmentLength < 2) invalidImage("invalid JPEG segment length")

        val payloadLength = segmentLength - 2
        val segmentStart = offset
        val segmentEnd = segmentStart + payloadLength
        if (segmentEnd > size) invalidImage("truncated JPEG segment")

        if (marker.isJpegStartOfFrame()) {
            if (payloadLength < 6) invalidImage("truncated JPEG size segment")
            return dimensionsFromInts(
                width = u16BE(segmentStart + 3),
                height = u16BE(segmentStart + 1),
                format = "JPEG",
            )
        }
        offset = segmentEnd
    }
    invalidImage("missing JPEG size segment")
}

private fun Int.isJpegStartOfFrame(): Boolean =
    this in 0xc0..0xcf && this != 0xc4 && this != 0xc8 && this != 0xcc

private fun dimensionsFromInts(width: Int, height: Int, format: String): ImageDimensions =
    dimensionsFromLongs(width.toLong(), height.toLong(), format)

private fun dimensionsFromLongs(width: Long, height: Long, format: String): ImageDimensions {
    if (width !in 1..Int.MAX_VALUE.toLong() || height !in 1..Int.MAX_VALUE.toLong()) {
        invalidImage("$format dimensions are out of range")
    }
    return ImageDimensions(width.toInt(), height.toInt())
}

private fun invalidImage(reason: String): Nothing =
    throw InvalidImageException(reason)
